package com.kgs.notes.nextcloud

import com.kgs.notes.engine.Source
import com.kgs.notes.engine.SourceCapabilities
import com.kgs.notes.engine.SourceConflictException
import com.kgs.notes.engine.SourceDescriptor
import com.kgs.notes.engine.SourceId
import com.kgs.notes.engine.SourceNote
import com.kgs.notes.engine.SourceNoteDraft
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NotesCapabilities(
    val apiVersion: String,
)

data class NotesSettings(
    val fileSuffix: String,
)

data class RemoteNote(
    val id: Long,
    val etag: String,
    val title: String,
    val markdown: String,
    val category: String,
    val favorite: Boolean,
    val modifiedAt: Instant,
    val readOnly: Boolean,
    /** The server reported `error=true`: it could not read this Note's file, so [markdown] holds no Note content. */
    val contentUnavailable: Boolean = false,
)

sealed interface NotesListing {
    data class Snapshot(
        val notes: List<RemoteNote>,
        val etag: String? = null,
    ) : NotesListing

    data object NotModified : NotesListing
}

interface NextcloudNotesApi {
    suspend fun capabilities(): NotesCapabilities

    suspend fun notes(): List<RemoteNote>

    suspend fun notes(ifNoneMatch: String?): NotesListing = NotesListing.Snapshot(notes())

    suspend fun note(id: Long): RemoteNote

    suspend fun create(note: RemoteNoteDraft): RemoteNote

    suspend fun update(id: Long, expectedEtag: String, note: RemoteNoteDraft): RemoteNote

    suspend fun delete(id: Long)

    /** Sends only `favorite` (permitted on read-only Notes); content, title, Category and `modified` stay untouched. */
    suspend fun updateFavorite(id: Long, favorite: Boolean): RemoteNote =
        throw UnsupportedOperationException("Favorite-only updates are unavailable")

    suspend fun updateSettings(fileSuffix: String): NotesSettings
}

data class RemoteNoteDraft(
    val title: String,
    val markdown: String,
    val category: String,
    val favorite: Boolean,
    val modifiedAt: Instant,
)

class UnsupportedNotesApi(
    val actualVersion: String,
    val minimumVersion: String,
) : IllegalStateException(
    "Nextcloud Notes API $actualVersion is unsupported; $minimumVersion or newer is required",
)

class NextcloudNotesSource(
    sourceName: String,
    private val api: NextcloudNotesApi,
    sourceId: SourceId = SourceId("nextcloud"),
    private val capabilitiesCacheNanos: Long = TimeUnit.MINUTES.toNanos(15),
) : Source {
    override val descriptor = SourceDescriptor(
        id = sourceId,
        name = sourceName,
        capabilities = SourceCapabilities(
            markdown = true,
            categories = true,
            favorites = true,
            attachments = false,
            writable = true,
        ),
    )

    private val stateLock = Any()
    private var cachedListingEtag: String? = null
    private var mutationEpoch: Long = 0L
    private var verifiedCapabilitiesAtNanos: Long? = null

    private val mutableRemoteNotes = MutableStateFlow<List<RemoteNote>>(emptyList())
    val remoteNotes: StateFlow<List<RemoteNote>> = mutableRemoteNotes.asStateFlow()
    private val mutableNotes = MutableStateFlow<List<SourceNote>>(emptyList())
    override val notes: StateFlow<List<SourceNote>> = mutableNotes.asStateFlow()

    override suspend fun refresh() {
        val now = System.nanoTime()
        val needsCapabilitiesCheck = synchronized(stateLock) {
            val verifiedAt = verifiedCapabilitiesAtNanos
            verifiedAt == null || (now - verifiedAt) >= capabilitiesCacheNanos
        }
        if (needsCapabilitiesCheck) {
            val capabilities = api.capabilities()
            if (NotesApiVersion(capabilities.apiVersion) < MINIMUM_API_VERSION) {
                throw UnsupportedNotesApi(
                    actualVersion = capabilities.apiVersion,
                    minimumVersion = MINIMUM_API_VERSION.toString(),
                )
            }
            synchronized(stateLock) {
                verifiedCapabilitiesAtNanos = System.nanoTime()
            }
        }
        val (etagToSend, startEpoch) = synchronized(stateLock) {
            cachedListingEtag to mutationEpoch
        }
        when (val listing = api.notes(etagToSend)) {
            NotesListing.NotModified -> return
            is NotesListing.Snapshot -> {
                val sourceNotes = listing.notes.map { it.toSourceNote() }
                synchronized(stateLock) {
                    mutableRemoteNotes.value = listing.notes
                    mutableNotes.value = sourceNotes
                    cachedListingEtag = if (mutationEpoch == startEpoch) listing.etag else null
                }
            }
        }
    }

    override suspend fun createNote(note: SourceNoteDraft): SourceNote {
        val created = api.create(
            RemoteNoteDraft(
                title = note.title,
                markdown = note.markdown,
                category = note.category,
                favorite = note.favorite,
                modifiedAt = note.modifiedAt,
            ),
        )
        val published = created.toSourceNote()
        synchronized(stateLock) {
            mutableRemoteNotes.value = mutableRemoteNotes.value
                .filterNot { it.id == created.id } + created
            mutableNotes.value = mutableNotes.value
                .filterNot { it.remoteId == published.remoteId } + published
            cachedListingEtag = null
            mutationEpoch += 1
        }
        return published
    }

    override suspend fun updateNote(
        remoteId: String,
        expectedRevision: String,
        note: SourceNoteDraft,
    ): SourceNote {
        val id = parseRemoteNoteId(remoteId)
        val updated = try {
            api.update(
                id = id,
                expectedEtag = expectedRevision,
                note = RemoteNoteDraft(
                    title = note.title,
                    markdown = note.markdown,
                    category = note.category,
                    favorite = note.favorite,
                    modifiedAt = note.modifiedAt,
                ),
            )
        } catch (failure: NextcloudApiException) {
            if (failure.statusCode == 412) throw SourceConflictException()
            throw failure
        }
        val published = updated.toSourceNote()
        synchronized(stateLock) {
            mutableRemoteNotes.value = mutableRemoteNotes.value
                .filterNot { it.id == updated.id } + updated
            mutableNotes.value = mutableNotes.value
                .filterNot { it.remoteId == published.remoteId } + published
            cachedListingEtag = null
            mutationEpoch += 1
        }
        return published
    }

    override suspend fun deleteNote(remoteId: String, expectedRevision: String) {
        val id = parseRemoteNoteId(remoteId)
        // An already absent Note (deleted elsewhere, or an accepted DELETE whose response was lost)
        // is the requested outcome. Every other failure stays an unconfirmed deletion.
        val current = try {
            api.note(id)
        } catch (failure: NextcloudApiException) {
            if (failure.statusCode != 404) throw failure
            null
        }
        if (current != null) {
            if (current.etag != expectedRevision) throw SourceConflictException()
            try {
                api.delete(id)
            } catch (failure: NextcloudApiException) {
                if (failure.statusCode != 404) throw failure
            }
        }
        val normalizedRemoteId = id.toString()
        synchronized(stateLock) {
            mutableRemoteNotes.value = mutableRemoteNotes.value.filterNot { it.id == id }
            mutableNotes.value = mutableNotes.value.filterNot { it.remoteId == normalizedRemoteId }
            cachedListingEtag = null
            mutationEpoch += 1
        }
    }

    override suspend fun updateFavorite(remoteId: String, favorite: Boolean): SourceNote {
        val id = parseRemoteNoteId(remoteId)
        val updated = api.updateFavorite(id, favorite)
        val published = updated.toSourceNote()
        synchronized(stateLock) {
            mutableRemoteNotes.value = mutableRemoteNotes.value
                .filterNot { it.id == updated.id } + updated
            mutableNotes.value = mutableNotes.value
                .filterNot { it.remoteId == published.remoteId } + published
            cachedListingEtag = null
            mutationEpoch += 1
        }
        return published
    }

    suspend fun setFileSuffix(fileSuffix: String): String {
        require(fileSuffix == ".md" || fileSuffix == ".txt")
        return api.updateSettings(fileSuffix).fileSuffix
    }

    private fun parseRemoteNoteId(remoteId: String): Long =
        remoteId.toLongOrNull()?.takeIf { it > 0L }
            ?: throw IllegalArgumentException("Invalid Nextcloud Note identity")

    private fun RemoteNote.toSourceNote(): SourceNote = SourceNote(
        remoteId = id.toString(),
        revision = etag,
        title = title,
        markdown = markdown,
        category = category,
        favorite = favorite,
        modifiedAt = modifiedAt,
        readOnly = readOnly,
        contentUnavailable = contentUnavailable,
    )

    private data class NotesApiVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
    ) : Comparable<NotesApiVersion> {
        constructor(value: String) : this(
            major = value.part(0),
            minor = value.part(1),
            patch = value.part(2),
        )

        override fun compareTo(other: NotesApiVersion): Int = compareValuesBy(
            this,
            other,
            NotesApiVersion::major,
            NotesApiVersion::minor,
            NotesApiVersion::patch,
        )

        override fun toString(): String = if (patch == 0) "$major.$minor" else "$major.$minor.$patch"

        private companion object {
            fun String.part(index: Int): Int = split('.')
                .getOrNull(index)
                ?.takeWhile(Char::isDigit)
                ?.toIntOrNull()
                ?: 0
        }
    }

    private companion object {
        // ETags, conditional updates, read-only flags, and settings arrived in 1.2.
        val MINIMUM_API_VERSION = NotesApiVersion("1.2")
    }
}
