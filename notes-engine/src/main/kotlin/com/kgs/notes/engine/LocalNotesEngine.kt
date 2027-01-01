package com.kgs.notes.engine

import java.io.InputStream
import java.io.StringReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LocalNotesEngine private constructor(
    private val root: Path,
    private val realRoot: Path,
    private val realMetadataRoot: Path,
    private val realAttachmentMetadataRoot: Path,
    private val realVaultRoot: Path,
    private val clock: Clock,
    private val ioDispatcher: CoroutineDispatcher,
    loadedNotes: Map<NoteId, StoredNote>,
    loadedAttachments: Map<AttachmentId, StoredAttachment>,
    loadedCategories: Set<String>,
    loadedUnreadable: List<UnreadableRecord>,
) : NotesEngine {
    private val metadataRoot = root.resolve(".kgs/notes")
    private val attachmentMetadataRoot = root.resolve(".kgs/attachments")
    private val attachmentVaultRoot = root.resolve(".kgs-notes-attachments")
    private val mutex = Mutex()
    private val notes = loadedNotes.toMutableMap()
    private val attachments = ConcurrentHashMap(loadedAttachments)
    private val attachmentsByNote = HashMap<NoteId, MutableSet<AttachmentId>>().apply {
        loadedAttachments.values.forEach { attachment ->
            getOrPut(attachment.noteId) { linkedSetOf() }.add(attachment.id)
        }
    }
    private var retainedCategories: Set<String> = loadedCategories
    private val mutableLibrary = MutableStateFlow(snapshotOf(notes.values, retainedCategories))
    private val mutableSources = MutableStateFlow(listOf(LOCAL_SOURCE_DESCRIPTOR))
    private val mutableUnreadable = MutableStateFlow(loadedUnreadable)
    override val unreadableRecords: StateFlow<List<UnreadableRecord>> = mutableUnreadable.asStateFlow()

    override val library: StateFlow<LibrarySnapshot> = mutableLibrary.asStateFlow()
    override val sources: StateFlow<List<SourceDescriptor>> = mutableSources.asStateFlow()

    private suspend fun <T> withIoLock(block: () -> T): T = withContext(ioDispatcher) {
        mutex.withLock { block() }
    }

    override suspend fun createDraft(category: String, sourceId: SourceId): NoteId = withIoLock {
        require(sourceId == LocalSourceId) { "LocalNotesEngine only owns the Local Source" }
        val now = clock.instant()
        val id = NoteId(UUID.randomUUID().toString())
        val relativePath = ".kgs/drafts/${id.value}.md"
        val stored = StoredNote(
            id = id,
            title = DEFAULT_NOTE_TITLE,
            category = normalizeCategory(category),
            favorite = false,
            state = NoteState.DRAFT,
            createdAt = now,
            updatedAt = now,
            trashedAt = null,
            titleFixed = false,
            relativePath = relativePath,
            markdown = "",
        )
        writeNoteContent(relativePath, "")
        persistMetadata(stored)
        notes[id] = stored
        publish()
        id
    }

    override suspend fun attachSource(source: Source) {
        throw UnsupportedOperationException("Use ConnectedNotesEngine for external Sources")
    }

    override suspend fun removeSource(id: SourceId) {
        throw UnsupportedOperationException("Use ConnectedNotesEngine for external Sources")
    }

    override suspend fun refreshSources() = Unit

    override suspend fun synchronize(id: NoteId) = Unit

    override suspend fun moveToSource(id: NoteId, sourceId: SourceId): NoteId {
        require(sourceId == LocalSourceId) { "Use ConnectedNotesEngine for external Sources" }
        return id
    }

    override suspend fun note(id: NoteId): Note? = mutex.withLock {
        notes[id]?.toPublic()
    }

    /** Confirms a transferred Note as canonical local Markdown without changing its identity. */
    internal suspend fun retainTransferredNote(note: Note) = withIoLock {
        val previous = notes[note.id]
        val title = normalizeNoteTitle(note.title)
        val category = normalizeCategory(note.category)
        val relativePath = availableContentPath(title, category, note.id, previous?.relativePath.orEmpty())
        val stored = StoredNote(
            id = note.id,
            title = title,
            category = category,
            favorite = note.favorite,
            pinned = note.pinned,
            state = note.state,
            createdAt = note.createdAt,
            updatedAt = note.updatedAt,
            trashedAt = note.trashedAt,
            titleFixed = true,
            relativePath = relativePath,
            markdown = rewriteManagedAttachmentTargets(note.markdown, note.id, relativePath),
        )
        writeNoteContent(relativePath, stored.markdown)
        persistMetadata(stored)
        notes[note.id] = stored
        if (previous != null && previous.relativePath != relativePath) {
            contentPath(previous.relativePath).deleteIfExists()
        }
        publish()
    }

    override suspend fun updateContent(id: NoteId, markdown: String) = withIoLock {
        val current = notes[id] ?: return@withIoLock
        if (markdown == current.markdown) return@withIoLock
        val title = if (current.titleFixed) current.title else deriveAutomaticTitle(markdown)
        val state = when {
            current.state == NoteState.TRASHED -> NoteState.TRASHED
            markdown.isBlank() && !current.titleFixed -> NoteState.DRAFT
            else -> NoteState.ACTIVE
        }
        val desiredPath = if (state == NoteState.DRAFT) {
            current.relativePath
        } else {
            availableContentPath(title, current.category, current.id, current.relativePath)
        }
        val storedMarkdown = rewriteManagedAttachmentTargets(
            markdown = markdown,
            noteId = id,
            toNotePath = desiredPath,
        )
        writeNoteContent(desiredPath, storedMarkdown)
        val updated = current.copy(
            title = title,
            state = state,
            updatedAt = clock.instant(),
            relativePath = desiredPath,
            markdown = storedMarkdown,
        )
        persistMetadata(updated)
        if (desiredPath != current.relativePath) contentPath(current.relativePath).deleteIfExists()
        notes[id] = updated
        publish()
    }

    override suspend fun rename(id: NoteId, title: String) = withIoLock {
        val current = notes[id] ?: return@withIoLock
        val cleanTitle = normalizeNoteTitle(title)
        val desiredPath = if (current.state == NoteState.DRAFT && current.markdown.isBlank()) {
            current.relativePath
        } else {
            availableContentPath(cleanTitle, current.category, current.id, current.relativePath)
        }
        // A rename can relocate the file (for example after a Category change made while in Trash),
        // so portable attachment targets must follow the file like they do for content updates.
        val storedMarkdown = rewriteManagedAttachmentTargets(
            markdown = current.markdown,
            noteId = id,
            toNotePath = desiredPath,
        )
        writeNoteContent(desiredPath, storedMarkdown)
        val updated = current.copy(
            title = cleanTitle,
            titleFixed = true,
            state = if (current.state == NoteState.DRAFT) NoteState.ACTIVE else current.state,
            relativePath = desiredPath,
            updatedAt = clock.instant(),
            markdown = storedMarkdown,
        )
        persistMetadata(updated)
        if (desiredPath != current.relativePath) contentPath(current.relativePath).deleteIfExists()
        notes[id] = updated
        publish()
    }

    override suspend fun setCategory(id: NoteId, category: String) = withIoLock {
        val current = notes[id] ?: return@withIoLock
        val normalized = normalizeCategory(category)
        if (current.category == normalized) return@withIoLock
        val desiredPath = if (current.state != NoteState.ACTIVE) {
            current.relativePath
        } else {
            availableContentPath(current.title, normalized, current.id, current.relativePath)
        }
        val storedMarkdown = rewriteManagedAttachmentTargets(
            markdown = current.markdown,
            noteId = id,
            toNotePath = desiredPath,
        )
        writeNoteContent(desiredPath, storedMarkdown)
        val updated = current.copy(
            category = normalized,
            relativePath = desiredPath,
            updatedAt = clock.instant(),
            markdown = storedMarkdown,
        )
        persistMetadata(updated)
        if (desiredPath != current.relativePath) contentPath(current.relativePath).deleteIfExists()
        notes[id] = updated
        publish()
    }

    override suspend fun importManagedAttachment(
        noteId: NoteId,
        attachment: AttachmentImport,
    ): ManagedAttachment = withContext(ioDispatcher) {
        mutex.withLock {
            requireNotNull(notes[noteId]) { "Cannot attach a file to a missing Note" }
        }
        val id = AttachmentId(UUID.randomUUID().toString())
        val extension = safeAttachmentExtension(attachment.displayName, attachment.mediaType)
        val storageName = id.value + extension.takeIf(String::isNotBlank)?.let { ".$it" }.orEmpty()
        val relativePath = ".kgs-notes-attachments/${noteId.value}/$storageName"
        val targetPath = attachmentContentPath(relativePath)
        val displayName = normalizeAttachmentDisplayName(attachment.displayName)
        val mediaType = normalizeMediaType(attachment.mediaType)

        attachmentVaultRoot.createDirectories()
        val temporary = Files.createTempFile(attachmentVaultRoot, ".kgs-tmp-", ".tmp")
        var moved = false
        try {
            attachment.openContent().use { content ->
                Files.newOutputStream(
                    temporary,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE,
                ).use { output ->
                    content.copyTo(output)
                }
            }
            syncFile(temporary)
            mutex.withLock {
                val note = requireNotNull(notes[noteId]) { "Cannot attach a file to a missing Note" }
                val stored = StoredAttachment(
                    id = id,
                    noteId = noteId,
                    displayName = displayName,
                    mediaType = mediaType,
                    relativePath = relativePath,
                    createdAt = clock.instant(),
                )
                targetPath.parent.createDirectories()
                require(!Files.isSymbolicLink(targetPath.parent) && targetPath.parent.toRealPath().startsWith(realVaultRoot)) {
                    "Attachment path left the Attachment Vault"
                }
                moveAtomically(temporary, targetPath)
                moved = true
                try {
                    persistAttachmentMetadata(stored)
                } catch (failure: Exception) {
                    targetPath.deleteIfExists()
                    deleteEmptyDirectories(attachmentVaultRoot.resolve(noteId.value), realVaultRoot)
                    throw failure
                }
                attachments[id] = stored
                attachmentsByNote.getOrPut(noteId) { linkedSetOf() }.add(id)
                stored.toPublic(markdownTarget(note.relativePath, relativePath))
            }
        } finally {
            if (!moved) temporary.deleteIfExists()
        }
    }

    override suspend fun managedAttachments(noteId: NoteId): List<ManagedAttachment> = mutex.withLock {
        val note = notes[noteId] ?: return@withLock emptyList()
        val ids = attachmentsByNote[noteId] ?: return@withLock emptyList()
        ids.mapNotNull(attachments::get)
            .sortedBy(StoredAttachment::createdAt)
            .map { it.toPublic(markdownTarget(note.relativePath, it.relativePath)) }
    }

    override fun openManagedAttachment(id: AttachmentId): InputStream? {
        val stored = attachments[id] ?: return null
        return openStoredAttachment(stored)
    }

    override fun openManagedAttachment(noteId: NoteId, id: AttachmentId): InputStream? {
        val stored = attachments[id] ?: return null
        if (stored.noteId != noteId) return null
        return openStoredAttachment(stored)
    }

    override fun managedAttachmentMediaType(noteId: NoteId, id: AttachmentId): String? {
        val stored = attachments[id] ?: return null
        return if (stored.noteId == noteId) stored.mediaType else null
    }

    internal fun attachmentNoteId(id: AttachmentId): NoteId? = attachments[id]?.noteId

    private fun openStoredAttachment(stored: StoredAttachment): InputStream? {
        val path = try {
            attachmentContentPath(stored.relativePath)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            val real = path.toRealPath()
            if (!real.startsWith(realVaultRoot) || real == realVaultRoot) return null
            Files.newInputStream(real)
        } catch (_: NoSuchFileException) {
            null
        }
    }

    override suspend fun togglePin(id: NoteId) = updateMetadata(id) { it.copy(pinned = !it.pinned) }

    override suspend fun toggleFavorite(id: NoteId) = updateMetadata(id) { current ->
        current.copy(favorite = !current.favorite, updatedAt = clock.instant())
    }

    override suspend fun moveToTrash(id: NoteId) = updateMetadata(id) { current ->
        current.copy(state = NoteState.TRASHED, trashedAt = clock.instant(), updatedAt = clock.instant())
    }

    override suspend fun restore(id: NoteId) = updateMetadata(id) { current ->
        current.copy(state = NoteState.ACTIVE, trashedAt = null, updatedAt = clock.instant())
    }

    override suspend fun deletePermanently(id: NoteId) = withIoLock {
        val removed = notes[id] ?: return@withIoLock
        // Metadata first: an interrupted deletion leaves an orphan file, never a record without content,
        // and memory changes only after the durable record is gone.
        metadataPath(id).deleteIfExists()
        notes.remove(id)
        try {
            contentPath(removed.relativePath).deleteIfExists()
            val removedIds = attachmentsByNote.remove(id).orEmpty()
            removedIds.forEach { attachmentId ->
                val attachment = attachments.remove(attachmentId) ?: return@forEach
                attachmentContentPath(attachment.relativePath).deleteIfExists()
                attachmentMetadataPath(attachment.id).deleteIfExists()
            }
            deleteEmptyDirectories(attachmentVaultRoot.resolve(id.value), realVaultRoot)
        } finally {
            publish()
        }
    }

    override suspend fun close(id: NoteId) = withIoLock {
        val current = notes[id] ?: return@withIoLock
        if (current.state == NoteState.DRAFT && current.markdown.isBlank() && !current.titleFixed) {
            metadataPath(id).deleteIfExists()
            notes.remove(id)
            contentPath(current.relativePath).deleteIfExists()
            publish()
        } else if (!current.titleFixed) {
            val closed = current.copy(titleFixed = true)
            persistMetadata(closed)
            notes[id] = closed
            publish()
        }
    }

    override suspend fun copyToLocal(id: NoteId, markdown: String?): NoteId = withIoLock {
        val note = requireNotNull(notes[id]?.toPublic()) { "Cannot copy a missing Note" }
        copyNoteLocked(note, markdown ?: note.markdown, attachmentsOf = id)
    }

    /**
     * Creates an independent ACTIVE Local Note from [note]. Managed attachments of [attachmentsOf] are copied
     * and every relative target in [markdown] is rebased to the copy, so neither Note depends on the other.
     */
    internal suspend fun copyNote(note: Note, markdown: String, attachmentsOf: NoteId?): NoteId = withIoLock {
        copyNoteLocked(note, markdown, attachmentsOf)
    }

    private fun copyNoteLocked(note: Note, markdown: String, attachmentsOf: NoteId?): NoteId {
        val id = NoteId(UUID.randomUUID().toString())
        val title = normalizeNoteTitle(note.title)
        val category = normalizeCategory(note.category)
        val relativePath = availableContentPath(title, category, id, "")
        val copies = if (attachmentsOf != null) {
            attachmentsByNote[attachmentsOf].orEmpty()
                .mapNotNull(attachments::get)
                .sortedBy(StoredAttachment::createdAt)
        } else {
            emptyList()
        }
        var content = markdown
        val written = mutableListOf<StoredAttachment>()
        try {
            copies.forEach { original ->
                val copyId = AttachmentId(UUID.randomUUID().toString())
                val extension = original.relativePath.substringAfterLast('/')
                    .substringAfterLast('.', "")
                    .lowercase()
                    .takeIf { SafeExtensionPattern.matches(it) }
                    .orEmpty()
                val storageName = copyId.value + extension.takeIf(String::isNotBlank)?.let { ".$it" }.orEmpty()
                val copy = original.copy(id = copyId, noteId = id, relativePath = ".kgs-notes-attachments/${id.value}/$storageName")
                val sourcePath = attachmentContentPath(original.relativePath)
                require(!Files.isSymbolicLink(sourcePath) && Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
                    "Attachment file is not a regular file"
                }
                val realSource = sourcePath.toRealPath()
                require(realSource.startsWith(realVaultRoot) && realSource != realVaultRoot) {
                    "Attachment file left the Attachment Vault"
                }
                Files.newInputStream(realSource).use {
                    writeStreamAtomically(attachmentContentPath(copy.relativePath), it)
                }
                persistAttachmentMetadata(copy)
                written += copy
                if (content.contains(original.relativePath)) {
                    content = replaceVaultTargets(content, original.relativePath, markdownTarget(relativePath, copy.relativePath))
                }
            }
            val now = clock.instant()
            val stored = StoredNote(
                id = id,
                title = title,
                category = category,
                favorite = note.favorite,
                state = NoteState.ACTIVE,
                createdAt = note.createdAt,
                updatedAt = now,
                trashedAt = null,
                titleFixed = true,
                relativePath = relativePath,
                markdown = content,
            )
            writeNoteContent(relativePath, content)
            persistMetadata(stored)
            notes[id] = stored
        } catch (failure: Exception) {
            // Leave the original untouched and no half-made copy behind.
            written.forEach {
                attachmentContentPath(it.relativePath).deleteIfExists()
                attachmentMetadataPath(it.id).deleteIfExists()
            }
            deleteEmptyDirectories(attachmentVaultRoot.resolve(id.value), realVaultRoot)
            contentPath(relativePath).deleteIfExists()
            metadataPath(id).deleteIfExists()
            throw failure
        }
        if (written.isNotEmpty()) {
            val bucket = attachmentsByNote.getOrPut(id) { linkedSetOf() }
            written.forEach {
                attachments[it.id] = it
                bucket.add(it.id)
            }
        }
        publish()
        return id
    }

    override suspend fun rescueUnreadableRecord(recordId: String): NoteId = withContext(ioDispatcher) {
        val record = mutex.withLock {
            requireNotNull(mutableUnreadable.value.firstOrNull { it.id == recordId }) {
                "This record is no longer listed"
            }
        }
        val metadata = record.files.firstOrNull()?.let { readEvidenceText(it, realRoot) }
        val title = "Recovered: " + (record.title ?: record.noteId?.value ?: "note")
        val now = clock.instant()
        val shell = Note(NoteId(""), LocalSourceId, NoteSyncState.LOCAL_SOURCE, title, "", "", false, NoteState.ACTIVE, now, now)
        when (record.kind) {
            UnreadableRecordKind.LOCAL_ATTACHMENT -> {
                val bytesPath = record.files.drop(1).firstOrNull()?.let { Paths.get(it).toAbsolutePath().normalize() }
                val safeBytesPath = bytesPath?.takeIf {
                    !Files.isSymbolicLink(it) &&
                        Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) &&
                        runCatching { it.toRealPath().startsWith(realVaultRoot) }.getOrDefault(false)
                }?.let { runCatching { it.toRealPath() }.getOrNull() }
                if (record.hasContent && safeBytesPath != null) {
                    val noteId = copyNote(shell, "", attachmentsOf = null)
                    val imported = importManagedAttachment(
                        noteId,
                        AttachmentImport(
                            displayName = record.title ?: safeBytesPath.fileName.toString(),
                            mediaType = metadataProperty(metadata, "mediaType") ?: "application/octet-stream",
                        ) { Files.newInputStream(safeBytesPath) },
                    )
                    val image = imported.mediaType.startsWith("image/")
                    updateContent(noteId, (if (image) "!" else "") + "[${imported.displayName}](${imported.markdownTarget})\n")
                    noteId
                } else {
                    copyNote(shell, fencedEvidence(record, metadata), attachmentsOf = null)
                }
            }
            else -> {
                val content = if (record.hasContent) record.files.drop(1).firstOrNull()?.let { readEvidenceText(it, realRoot) } else null
                copyNote(shell, content ?: fencedEvidence(record, metadata), attachmentsOf = null)
            }
        }
    }

    override suspend fun discardUnreadableRecord(recordId: String) = withIoLock {
        val record = requireNotNull(mutableUnreadable.value.firstOrNull { it.id == recordId }) {
            "This record is no longer listed"
        }
        val ownedPaths = currentOwnedRealPathsLocked()
        record.files.forEach { raw ->
            val path = Paths.get(raw).toAbsolutePath().normalize()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@forEach
            require(!Files.isSymbolicLink(path)) { "Refusing to delete symbolic link" }
            val real = path.toRealPath()
            require(real.startsWith(realRoot) && real != realRoot) { "Refusing to delete file outside Local Source" }
            if (real !in ownedPaths) {
                Files.deleteIfExists(path)
            }
        }
        mutableUnreadable.value = mutableUnreadable.value.filterNot { it.id == recordId }
    }

    private fun currentOwnedRealPathsLocked(): Set<Path> {
        val owned = HashSet<Path>((notes.size + attachments.size) * 2)
        fun addSafe(path: Path) {
            if (!Files.isSymbolicLink(path) && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { path.toRealPath() }.getOrNull()?.let(owned::add)
            }
        }
        notes.values.forEach { note ->
            addSafe(metadataPath(note.id))
            addSafe(contentPath(note.relativePath))
        }
        attachments.values.forEach { attachment ->
            addSafe(attachmentMetadataPath(attachment.id))
            addSafe(attachmentContentPath(attachment.relativePath))
        }
        return owned
    }

    /** Non-suspending access used only while [ConnectedNotesEngine.open] recovers transfers, before the engine is shared. */
    internal fun noteAtOpen(id: NoteId): Note? = notes[id]?.toPublic()

    internal fun hasAttachmentsAtOpen(id: NoteId): Boolean = attachmentsByNote[id]?.isNotEmpty() == true

    /** Removes a transfer shadow while opening; see [noteAtOpen]. */
    internal fun discardAtOpen(id: NoteId, publish: Boolean = true) {
        val removed = notes[id] ?: return
        metadataPath(id).deleteIfExists()
        notes.remove(id)
        contentPath(removed.relativePath).deleteIfExists()
        val removedIds = attachmentsByNote.remove(id).orEmpty()
        removedIds.forEach { attachmentId ->
            val attachment = attachments.remove(attachmentId) ?: return@forEach
            attachmentContentPath(attachment.relativePath).deleteIfExists()
            attachmentMetadataPath(attachment.id).deleteIfExists()
        }
        deleteEmptyDirectories(attachmentVaultRoot.resolve(id.value), realVaultRoot)
        if (publish) publish()
    }

    /** Gives a Local Note that collides with a Working Copy its own identity while opening; see [noteAtOpen]. */
    internal fun rekeyAtOpen(id: NoteId, publish: Boolean = true): NoteId {
        val current = requireNotNull(notes[id])
        val newId = NoteId(UUID.randomUUID().toString())
        val moved = current.copy(id = newId)
        persistMetadata(moved)
        val movedIds = attachmentsByNote.remove(id)
        if (!movedIds.isNullOrEmpty()) {
            val newBucket = attachmentsByNote.getOrPut(newId) { linkedSetOf() }
            movedIds.forEach { attachmentId ->
                val attachment = attachments[attachmentId] ?: return@forEach
                val rekeyed = attachment.copy(noteId = newId)
                persistAttachmentMetadata(rekeyed)
                attachments[attachment.id] = rekeyed
                newBucket.add(attachment.id)
            }
        }
        metadataPath(id).deleteIfExists()
        notes.remove(id)
        notes[newId] = moved
        if (publish) publish()
        return newId
    }

    internal fun publishAfterOpen() {
        publish()
    }

    private suspend fun updateMetadata(id: NoteId, transform: (StoredNote) -> StoredNote) = withIoLock {
        val current = notes[id] ?: return@withIoLock
        val updated = transform(current)
        persistMetadata(updated)
        notes[id] = updated
        publish()
    }

    override suspend fun createCategory(sourceId: SourceId, category: String): String {
        require(sourceId == LocalSourceId) { "LocalNotesEngine only owns the Local Source" }
        val normalized = normalizedCategoryPath(category)
        withIoLock {
            retainCategories(retainedCategories + normalized)
            publish()
        }
        return normalized
    }

    override suspend fun renameCategory(sourceId: SourceId, category: String, newCategory: String): Set<NoteId> {
        val target = normalizedCategoryPath(newCategory)
        val changed = replaceCategoryAssignments(sourceId, category, target)
        withIoLock {
            retainCategories(retainedCategories.replacingCategory(category, target))
            publish()
        }
        return changed
    }

    override suspend fun deleteCategory(sourceId: SourceId, category: String): Set<NoteId> {
        val changed = replaceCategoryAssignments(sourceId, category, "")
        withIoLock {
            retainCategories(retainedCategories.replacingCategory(category, ""))
            publish()
        }
        return changed
    }

    private fun retainCategories(categories: Set<String>) {
        if (categories == retainedCategories) return
        writeTextAtomically(root.resolve(CATEGORIES_PATH), categories.sorted().joinToString("\n"))
        retainedCategories = categories
    }

    private fun publish() {
        mutableLibrary.value = snapshotOf(notes.values, retainedCategories)
    }

    private fun persistMetadata(note: StoredNote) {
        val target = metadataPath(note.id)
        require(!Files.isSymbolicLink(metadataRoot) && metadataRoot.toRealPath() == realMetadataRoot) {
            "Metadata directory left Local Source"
        }
        val properties = Properties().apply {
            setProperty("schema", "1")
            setProperty("id", note.id.value)
            setProperty("title", note.title)
            setProperty("category", note.category)
            setProperty("favorite", note.favorite.toString())
            setProperty("pinned", note.pinned.toString())
            setProperty("state", note.state.name)
            setProperty("createdAt", note.createdAt.toString())
            setProperty("updatedAt", note.updatedAt.toString())
            setProperty("trashedAt", note.trashedAt?.toString().orEmpty())
            setProperty("titleFixed", note.titleFixed.toString())
            setProperty("relativePath", note.relativePath)
        }
        writePropertiesAtomically(target, properties)
    }

    private fun persistAttachmentMetadata(attachment: StoredAttachment) {
        val target = attachmentMetadataPath(attachment.id)
        require(!Files.isSymbolicLink(attachmentMetadataRoot) && attachmentMetadataRoot.toRealPath() == realAttachmentMetadataRoot) {
            "Attachment metadata directory left Local Source"
        }
        val properties = Properties().apply {
            setProperty("schema", "1")
            setProperty("id", attachment.id.value)
            setProperty("noteId", attachment.noteId.value)
            setProperty("displayName", attachment.displayName)
            setProperty("mediaType", attachment.mediaType)
            setProperty("relativePath", attachment.relativePath)
            setProperty("createdAt", attachment.createdAt.toString())
        }
        writePropertiesAtomically(target, properties)
    }

    private fun metadataPath(id: NoteId): Path {
        require(isSafeStorageId(id.value)) { "Invalid note id" }
        val resolved = metadataRoot.resolve("${id.value}.properties").normalize()
        require(resolved.startsWith(metadataRoot) && resolved != metadataRoot) {
            "Metadata path left Local Source metadata directory"
        }
        return resolved
    }

    private fun attachmentMetadataPath(id: AttachmentId): Path {
        require(isSafeStorageId(id.value)) { "Invalid attachment id" }
        val resolved = attachmentMetadataRoot.resolve("${id.value}.properties").normalize()
        require(resolved.startsWith(attachmentMetadataRoot) && resolved != attachmentMetadataRoot) {
            "Attachment metadata path left Local Source attachments directory"
        }
        return resolved
    }

    private fun writeNoteContent(relativePath: String, content: String) {
        val target = contentPath(relativePath)
        target.parent.createDirectories()
        require((target.parent == root || !Files.isSymbolicLink(target.parent)) && target.parent.toRealPath().startsWith(realRoot)) {
            "Note content path left the Local Source"
        }
        writeTextAtomically(target, content)
    }

    private fun contentPath(relativePath: String): Path {
        val resolved = root.resolve(relativePath).normalize()
        require(resolved.startsWith(root) && resolved != root) { "Note content path left the Local Source" }
        return resolved
    }

    private fun attachmentContentPath(relativePath: String): Path {
        val resolved = root.resolve(relativePath).normalize()
        require(resolved.startsWith(attachmentVaultRoot) && resolved != attachmentVaultRoot) {
            "Attachment path left the Attachment Vault"
        }
        return resolved
    }

    private fun availableContentPath(
        title: String,
        category: String,
        id: NoteId,
        currentPath: String,
    ): String {
        val directory = category.takeIf(String::isNotBlank)?.let(root::resolve) ?: root
        val stem = sanitizeFilename(title)
        var candidate = directory.resolve("$stem.md")
        var suffix = 2
        while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && root.relativize(candidate).toString() != currentPath) {
            val ownedByThisNote = notes[id]?.relativePath == root.relativize(candidate).toString()
            if (ownedByThisNote) break
            candidate = directory.resolve("$stem ($suffix).md")
            suffix += 1
        }
        return root.relativize(candidate).toString()
    }

    private fun rewriteManagedAttachmentTargets(
        markdown: String,
        noteId: NoteId,
        toNotePath: String,
    ): String {
        val attachmentIds = attachmentsByNote[noteId]
        if (attachmentIds.isNullOrEmpty() || !markdown.contains(".kgs-notes-attachments/")) {
            return markdown
        }
        // Rewrite every relative spelling of each managed attachment, not only the one expected for
        // the prior path: this also repairs targets left stale by earlier relocations.
        var content = markdown
        for (attachmentId in attachmentIds) {
            val attachment = attachments[attachmentId] ?: continue
            if (!content.contains(attachment.relativePath)) continue
            content = replaceVaultTargets(content, attachment.relativePath, markdownTarget(toNotePath, attachment.relativePath))
        }
        return content
    }

    private fun replaceVaultTargets(markdown: String, vaultRelativePath: String, target: String): String =
        vaultTargetPattern(vaultRelativePath).replace(markdown) { target }

    private fun vaultTargetPattern(vaultRelativePath: String) =
        Regex("(?<![A-Za-z0-9_./%-])(?:\\./)?(?:\\.\\./)*" + Regex.escape(vaultRelativePath) + "(?![A-Za-z0-9_./%-])")

    private fun markdownTarget(noteRelativePath: String, attachmentRelativePath: String): String {
        val noteDirectory = root.resolve(noteRelativePath).normalize().parent
        val attachmentPath = attachmentContentPath(attachmentRelativePath)
        return noteDirectory.relativize(attachmentPath).joinToString("/") { it.toString() }
    }

    companion object {
        private const val CATEGORIES_PATH = ".kgs/categories.txt"
        private val LOCAL_SOURCE_DESCRIPTOR = SourceDescriptor(
            id = LocalSourceId,
            name = "Local Source",
            capabilities = SourceCapabilities(
                markdown = true,
                categories = true,
                favorites = true,
                attachments = true,
                writable = true,
            ),
        )

        fun open(
            root: Path,
            clock: Clock = Clock.systemUTC(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): LocalNotesEngine {
            val normalizedRoot = root.toAbsolutePath().normalize()
            normalizedRoot.createDirectories()
            val metadataRoot = normalizedRoot.resolve(".kgs/notes").createDirectories()
            normalizedRoot.resolve(".kgs/drafts").createDirectories()
            val attachmentMetadataRoot = normalizedRoot.resolve(".kgs/attachments").createDirectories()
            val attachmentVaultRoot = normalizedRoot.resolve(".kgs-notes-attachments").createDirectories()
            val realRoot = normalizedRoot.toRealPath()
            val realMetadataRoot = metadataRoot.toRealPath()
            val realAttachmentMetadataRoot = attachmentMetadataRoot.toRealPath()
            val realVaultRoot = attachmentVaultRoot.toRealPath()

            val unreadable = mutableListOf<UnreadableRecord>()
            val loadedMetadataPaths = mutableListOf<Path>()
            val loaded = loadNotes(
                normalizedRoot,
                realRoot,
                realMetadataRoot,
                realAttachmentMetadataRoot,
                realVaultRoot,
                loadedMetadataPaths,
                unreadable,
            )
            val loadedAttachments = loadAttachments(
                normalizedRoot,
                realRoot,
                realMetadataRoot,
                realAttachmentMetadataRoot,
                realVaultRoot,
                loadedMetadataPaths,
                unreadable,
            )
            val ownedPaths = collectOwnedRealPaths(normalizedRoot, loadedMetadataPaths, loaded, loadedAttachments)
            val sanitizedUnreadable = unreadable.map { record ->
                val filteredFiles = record.files.filter { fileStr ->
                    val candidate = Paths.get(fileStr)
                    val real = runCatching {
                        if (!Files.isSymbolicLink(candidate)) candidate.toRealPath() else null
                    }.getOrNull()
                    real == null || real !in ownedPaths
                }
                val contentStripped = record.files.drop(1).any { it !in filteredFiles }
                record.copy(
                    files = filteredFiles,
                    hasContent = if (contentStripped) false else record.hasContent,
                )
            }.sortedBy { it.id }

            val categoriesPath = normalizedRoot.resolve(CATEGORIES_PATH)
            val categories = if (
                !Files.isSymbolicLink(categoriesPath) &&
                Files.isRegularFile(categoriesPath, LinkOption.NOFOLLOW_LINKS) &&
                runCatching { categoriesPath.toRealPath().startsWith(realRoot) }.getOrDefault(false)
            ) {
                categoriesPath.readText().lineSequence().filter(String::isNotBlank).toSet()
            } else {
                emptySet()
            }

            return LocalNotesEngine(
                root = normalizedRoot,
                realRoot = realRoot,
                realMetadataRoot = realMetadataRoot,
                realAttachmentMetadataRoot = realAttachmentMetadataRoot,
                realVaultRoot = realVaultRoot,
                clock = clock,
                ioDispatcher = ioDispatcher,
                loadedNotes = loaded,
                loadedAttachments = loadedAttachments,
                loadedCategories = categories,
                loadedUnreadable = sanitizedUnreadable,
            )
        }

        suspend fun openAsync(
            root: Path,
            clock: Clock = Clock.systemUTC(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): LocalNotesEngine = withContext(ioDispatcher) { open(root, clock, ioDispatcher) }

        private fun collectOwnedRealPaths(
            root: Path,
            loadedMetadataPaths: List<Path>,
            notes: Map<NoteId, StoredNote>,
            attachments: Map<AttachmentId, StoredAttachment>,
        ): Set<Path> {
            val owned = HashSet<Path>((notes.size + attachments.size) * 2)
            fun addSafe(path: Path) {
                if (!Files.isSymbolicLink(path) && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { path.toRealPath() }.getOrNull()?.let(owned::add)
                }
            }
            loadedMetadataPaths.forEach(::addSafe)
            notes.values.forEach { note ->
                addSafe(root.resolve(note.relativePath).normalize())
            }
            attachments.values.forEach { attachment ->
                addSafe(root.resolve(attachment.relativePath).normalize())
            }
            return owned
        }

        private fun isAllowedNoteContentPath(root: Path, normalized: Path): Boolean {
            if (!normalized.startsWith(root) || normalized == root) return false
            if (normalized.startsWith(root.resolve(".kgs/notes"))) return false
            if (normalized.startsWith(root.resolve(".kgs/attachments"))) return false
            if (normalized.startsWith(root.resolve(".kgs-notes-attachments"))) return false
            return true
        }

        private fun isAllowedNoteRealPath(
            realRoot: Path,
            realMetadataRoot: Path,
            realAttachmentMetadataRoot: Path,
            realVaultRoot: Path,
            realPath: Path,
        ): Boolean = realPath.startsWith(realRoot) &&
            realPath != realRoot &&
            !realPath.startsWith(realMetadataRoot) &&
            !realPath.startsWith(realAttachmentMetadataRoot) &&
            !realPath.startsWith(realVaultRoot)

        private fun loadNotes(
            root: Path,
            realRoot: Path,
            realMetadataRoot: Path,
            realAttachmentMetadataRoot: Path,
            realVaultRoot: Path,
            loadedMetadataPaths: MutableList<Path>,
            unreadable: MutableList<UnreadableRecord>,
        ): Map<NoteId, StoredNote> {
            val metadataRoot = root.resolve(".kgs/notes")
            if (!Files.isDirectory(metadataRoot, LinkOption.NOFOLLOW_LINKS)) return emptyMap()
            val loaded = linkedMapOf<NoteId, StoredNote>()
            listPropertyRecords(metadataRoot).forEach { path ->
                try {
                    val note = readStoredNote(
                        root,
                        realRoot,
                        realMetadataRoot,
                        realAttachmentMetadataRoot,
                        realVaultRoot,
                        path,
                        loaded.keys,
                    )
                    loaded[note.id] = note
                    loadedMetadataPaths.add(path)
                } catch (failure: RecordLoadFailure) {
                    unreadable += failure.toRecord(
                        UnreadableRecordKind.LOCAL_NOTE,
                        path,
                        root,
                        realRoot,
                        realMetadataRoot,
                        realAttachmentMetadataRoot,
                        realVaultRoot,
                    )
                }
            }
            return loaded
        }

        /** Reads a record's metadata, classifying every failure instead of dropping the record silently. */
        private fun loadRecordProperties(metadataPath: Path, expectedRealDir: Path): Properties {
            if (Files.isSymbolicLink(metadataPath)) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Metadata file is a symbolic link", metadataPath = metadataPath)
            }
            val realMeta = try {
                metadataPath.toRealPath()
            } catch (failure: java.io.IOException) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", metadataPath = metadataPath)
            }
            if (!realMeta.startsWith(expectedRealDir) || realMeta == expectedRealDir) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Metadata file leaves metadata directory", metadataPath = metadataPath)
            }
            val properties = Properties()
            try {
                Files.newBufferedReader(realMeta, StandardCharsets.UTF_8).use(properties::load)
            } catch (failure: java.io.IOException) {
                // Malformed UTF-8 is a damaged record; any other I/O problem means the file is inaccessible.
                val reason = if (failure is CharacterCodingException) UnreadableReason.MALFORMED_METADATA else UnreadableReason.INACCESSIBLE
                throw RecordLoadFailure(reason, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", metadataPath = metadataPath)
            } catch (failure: IllegalArgumentException) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Unreadable properties: ${failure.message.orEmpty()}", metadataPath = metadataPath)
            }
            val schema = properties.getProperty("schema")
            if (schema != "1") {
                val reason = if ((schema?.trim()?.toIntOrNull() ?: 0) > 1) UnreadableReason.UNSUPPORTED_VERSION else UnreadableReason.MALFORMED_METADATA
                throw RecordLoadFailure(reason, "schema=${schema ?: "(missing)"}", properties, metadataPath)
            }
            return properties
        }

        private fun <T> parsingRecord(properties: Properties, metadataPath: Path, block: () -> T): T = try {
            block()
        } catch (failure: RecordLoadFailure) {
            throw failure
        } catch (failure: Exception) {
            throw RecordLoadFailure(
                UnreadableReason.MALFORMED_METADATA,
                "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}",
                properties,
                metadataPath,
            )
        }

        private fun readStoredNote(
            root: Path,
            realRoot: Path,
            realMetadataRoot: Path,
            realAttachmentMetadataRoot: Path,
            realVaultRoot: Path,
            metadataPath: Path,
            existingIds: Set<NoteId>,
        ): StoredNote {
            val properties = loadRecordProperties(metadataPath, realMetadataRoot)
            val parsed = parsingRecord(properties, metadataPath) {
                val relativePath = requireNotNull(properties.getProperty("relativePath")) { "relativePath is missing" }
                val contentPath = root.resolve(relativePath).normalize()
                require(isAllowedNoteContentPath(root, contentPath)) { "relativePath is outside allowed note storage" }
                val rawId = properties.getProperty("id") ?: metadataPath.nameWithoutExtension
                require(isSafeStorageId(rawId)) { "Invalid note id" }
                val id = NoteId(rawId)
                require(id !in existingIds) { "Duplicate note id ${id.value}" }
                ParsedNoteMeta(
                    id = id,
                    title = properties.getProperty("title", DEFAULT_NOTE_TITLE),
                    category = normalizeCategory(properties.getProperty("category", "")),
                    favorite = properties.getProperty("favorite", "false").toBoolean(),
                    pinned = properties.getProperty("pinned", "false").toBoolean(),
                    state = NoteState.valueOf(properties.getProperty("state", NoteState.ACTIVE.name)),
                    createdAt = Instant.parse(properties.getProperty("createdAt")),
                    updatedAt = Instant.parse(properties.getProperty("updatedAt")),
                    trashedAt = properties.getProperty("trashedAt").takeUnless(String?::isNullOrBlank)?.let(Instant::parse),
                    titleFixed = properties.getProperty("titleFixed", "true").toBoolean(),
                    relativePath = relativePath,
                    contentPath = contentPath,
                )
            }
            val contentPath = parsed.contentPath
            if (Files.isSymbolicLink(contentPath)) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Content file ${parsed.relativePath} is a symbolic link", properties, metadataPath)
            }
            if (!Files.exists(contentPath, LinkOption.NOFOLLOW_LINKS)) {
                throw RecordLoadFailure(UnreadableReason.MISSING_CONTENT, "Content file ${parsed.relativePath} is missing", properties, metadataPath)
            }
            if (!Files.isRegularFile(contentPath, LinkOption.NOFOLLOW_LINKS)) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "Content file ${parsed.relativePath} is not a regular file", properties, metadataPath)
            }
            val realContent = try {
                contentPath.toRealPath()
            } catch (failure: java.io.IOException) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", properties, metadataPath)
            }
            if (!isAllowedNoteRealPath(realRoot, realMetadataRoot, realAttachmentMetadataRoot, realVaultRoot, realContent)) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Content file ${parsed.relativePath} leaves the Local Source", properties, metadataPath)
            }
            val markdown = try {
                realContent.readText()
            } catch (failure: java.io.IOException) {
                throw RecordLoadFailure(
                    UnreadableReason.INACCESSIBLE,
                    "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}",
                    properties,
                    metadataPath,
                    contentPath,
                )
            }
            return StoredNote(
                id = parsed.id,
                title = parsed.title,
                category = parsed.category,
                favorite = parsed.favorite,
                pinned = parsed.pinned,
                state = parsed.state,
                createdAt = parsed.createdAt,
                updatedAt = parsed.updatedAt,
                trashedAt = parsed.trashedAt,
                titleFixed = parsed.titleFixed,
                relativePath = parsed.relativePath,
                markdown = markdown,
            )
        }

        private fun loadAttachments(
            root: Path,
            realRoot: Path,
            realMetadataRoot: Path,
            realAttachmentMetadataRoot: Path,
            realVaultRoot: Path,
            loadedMetadataPaths: MutableList<Path>,
            unreadable: MutableList<UnreadableRecord>,
        ): Map<AttachmentId, StoredAttachment> {
            val metadataRoot = root.resolve(".kgs/attachments")
            if (!Files.isDirectory(metadataRoot, LinkOption.NOFOLLOW_LINKS)) return emptyMap()
            val loaded = linkedMapOf<AttachmentId, StoredAttachment>()
            listPropertyRecords(metadataRoot).forEach { path ->
                try {
                    val attachment = readStoredAttachment(
                        root,
                        realAttachmentMetadataRoot,
                        realVaultRoot,
                        path,
                        loaded.keys,
                    )
                    loaded[attachment.id] = attachment
                    loadedMetadataPaths.add(path)
                } catch (failure: RecordLoadFailure) {
                    unreadable += failure.toRecord(
                        UnreadableRecordKind.LOCAL_ATTACHMENT,
                        path,
                        root,
                        realRoot,
                        realMetadataRoot,
                        realAttachmentMetadataRoot,
                        realVaultRoot,
                    )
                }
            }
            return loaded
        }

        private fun readStoredAttachment(
            root: Path,
            realAttachmentMetadataRoot: Path,
            realVaultRoot: Path,
            metadataPath: Path,
            existingIds: Set<AttachmentId>,
        ): StoredAttachment {
            val vaultRoot = root.resolve(".kgs-notes-attachments")
            val properties = loadRecordProperties(metadataPath, realAttachmentMetadataRoot)
            val (attachment, contentPath) = parsingRecord(properties, metadataPath) {
                val relativePath = requireNotNull(properties.getProperty("relativePath")) { "relativePath is missing" }
                val resolved = root.resolve(relativePath).normalize()
                require(resolved.startsWith(vaultRoot) && resolved != vaultRoot) { "relativePath leaves the Attachment Vault" }
                val rawId = properties.getProperty("id") ?: metadataPath.nameWithoutExtension
                require(isSafeStorageId(rawId)) { "Invalid attachment id" }
                val id = AttachmentId(rawId)
                require(id !in existingIds) { "Duplicate attachment id ${id.value}" }
                val rawNoteId = requireNotNull(properties.getProperty("noteId")) { "noteId is missing" }
                require(isSafeStorageId(rawNoteId)) { "Invalid attachment noteId" }
                StoredAttachment(
                    id = id,
                    noteId = NoteId(rawNoteId),
                    displayName = normalizeAttachmentDisplayName(properties.getProperty("displayName", "Attachment")),
                    mediaType = normalizeMediaType(properties.getProperty("mediaType", "application/octet-stream")),
                    relativePath = relativePath,
                    createdAt = Instant.parse(properties.getProperty("createdAt")),
                ) to resolved
            }
            if (Files.isSymbolicLink(contentPath)) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Attachment file ${attachment.relativePath} is a symbolic link", properties, metadataPath)
            }
            if (!Files.exists(contentPath, LinkOption.NOFOLLOW_LINKS)) {
                throw RecordLoadFailure(UnreadableReason.MISSING_CONTENT, "Attachment file ${attachment.relativePath} is missing", properties, metadataPath)
            }
            if (!Files.isRegularFile(contentPath, LinkOption.NOFOLLOW_LINKS)) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "Attachment file ${attachment.relativePath} is not a regular file", properties, metadataPath)
            }
            val realContent = try {
                contentPath.toRealPath()
            } catch (failure: java.io.IOException) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", properties, metadataPath)
            }
            if (!realContent.startsWith(realVaultRoot) || realContent == realVaultRoot) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Attachment file ${attachment.relativePath} leaves the Attachment Vault", properties, metadataPath)
            }
            if (!Files.isReadable(realContent)) {
                throw RecordLoadFailure(
                    UnreadableReason.INACCESSIBLE,
                    "Attachment file ${attachment.relativePath} is not readable",
                    properties,
                    metadataPath,
                    contentPath,
                )
            }
            return attachment
        }

        private fun readEvidenceText(rawPath: String, expectedRealRoot: Path): String? = runCatching {
            val path = Paths.get(rawPath).toAbsolutePath().normalize()
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
            val real = path.toRealPath()
            if (!real.startsWith(expectedRealRoot) || real == expectedRealRoot) return null
            // Malformed bytes are replaced, never rejected: the user gets whatever is still legible.
            String(Files.readAllBytes(real), StandardCharsets.UTF_8)
        }.getOrNull()

        private fun metadataProperty(metadata: String?, name: String): String? = metadata?.let {
            runCatching { Properties().apply { load(StringReader(it)) }.getProperty(name) }.getOrNull()
        }

        private fun fencedEvidence(record: UnreadableRecord, metadata: String?): String {
            val fence = "~~~~~~"
            return buildString {
                append("Recovered record ").append(record.id).append(" (").append(record.reason.name).append(")\n\n")
                append(record.detail).append("\n\n")
                append(fence).append("properties\n").append(metadata ?: "(metadata unreadable)").append('\n').append(fence).append('\n')
            }
        }

        private fun RecordLoadFailure.toRecord(
            kind: UnreadableRecordKind,
            metadataPath: Path,
            root: Path,
            realRoot: Path,
            realMetadataRoot: Path,
            realAttachmentMetadataRoot: Path,
            realVaultRoot: Path,
        ): UnreadableRecord {
            val props = properties
            val vaultRoot = root.resolve(".kgs-notes-attachments")
            val candidateContent = contentPath ?: props?.getProperty("relativePath")
                ?.let { runCatching { root.resolve(it).normalize() }.getOrNull() }
            val content = candidateContent?.takeIf { candidate ->
                if (Files.isSymbolicLink(candidate) || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    return@takeIf false
                }
                val real = runCatching { candidate.toRealPath() }.getOrNull() ?: return@takeIf false
                when (kind) {
                    UnreadableRecordKind.LOCAL_ATTACHMENT ->
                        candidate.startsWith(vaultRoot) && candidate != vaultRoot &&
                            real.startsWith(realVaultRoot) && real != realVaultRoot
                    else ->
                        isAllowedNoteContentPath(root, candidate) &&
                            isAllowedNoteRealPath(realRoot, realMetadataRoot, realAttachmentMetadataRoot, realVaultRoot, real)
                }
            }
            val readable = content != null && Files.isReadable(content)
            val title = when (kind) {
                UnreadableRecordKind.LOCAL_ATTACHMENT -> props?.getProperty("displayName")
                else -> props?.getProperty("title")
            }
            val noteId = when (kind) {
                UnreadableRecordKind.LOCAL_ATTACHMENT -> props?.getProperty("noteId")
                else -> props?.getProperty("id") ?: metadataPath.nameWithoutExtension
            }
            val prefix = if (kind == UnreadableRecordKind.LOCAL_ATTACHMENT) "local-attachment:" else "local-note:"
            return UnreadableRecord(
                id = prefix + metadataPath.fileName.toString(),
                kind = kind,
                reason = reason,
                noteId = noteId?.takeIf(String::isNotBlank)?.let(::NoteId),
                sourceId = LocalSourceId,
                title = title?.takeIf(String::isNotBlank),
                detail = "${metadataPath.fileName}: $message",
                files = listOfNotNull(metadataPath, content).map { it.toAbsolutePath().toString() },
                hasContent = readable,
            )
        }

        private fun normalizeCategory(value: String): String = value
            .replace('\\', '/')
            .split('/')
            .map(String::trim)
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/") { sanitizeFilename(it) }

        private fun normalizeAttachmentDisplayName(value: String): String {
            val clean = value
                .replace(ControlAndFormatChars, "")
                .lineSequence()
                .firstOrNull()
                .orEmpty()
                .trim()
                .ifBlank { "Attachment" }
            val count = clean.codePointCount(0, clean.length)
            return if (count <= 160) clean else clean.substring(0, clean.offsetByCodePoints(0, 160))
        }

        private fun normalizeMediaType(value: String): String = value
            .trim()
            .lowercase()
            .takeIf { MediaTypePattern.matches(it) }
            ?: "application/octet-stream"

        private fun safeAttachmentExtension(displayName: String, mediaType: String): String {
            val fromName = displayName.substringAfterLast('.', "")
                .lowercase()
                .takeIf { SafeExtensionPattern.matches(it) }
            return fromName ?: when (normalizeMediaType(mediaType)) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                else -> ""
            }
        }

        private fun snapshotOf(notes: Collection<StoredNote>, categories: Set<String>): LibrarySnapshot {
            fun summariesFor(state: NoteState) = notes
                .filter { it.state == state }
                .map(StoredNote::summary)
                .sortedByDescending(NoteSummary::updatedAt)

            return LibrarySnapshot(
                active = summariesFor(NoteState.ACTIVE),
                trash = summariesFor(NoteState.TRASHED),
                categories = if (categories.isEmpty()) emptyMap() else mapOf(LocalSourceId to categories),
            )
        }

        private fun deleteEmptyDirectories(path: Path, expectedRealRoot: Path) {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return
            val realStart = runCatching { path.toRealPath() }.getOrNull() ?: return
            if (!realStart.startsWith(expectedRealRoot) || realStart == expectedRealRoot) return
            val candidates = Files.walk(path).use { paths ->
                paths.iterator().asSequence().toList()
            }.sortedDescending()
            candidates.forEach { candidate ->
                if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) return@forEach
                val realCandidate = runCatching { candidate.toRealPath() }.getOrNull() ?: return@forEach
                if (!realCandidate.startsWith(expectedRealRoot) || realCandidate == expectedRealRoot) return@forEach
                val isEmpty = Files.newDirectoryStream(candidate).use { !it.iterator().hasNext() }
                if (isEmpty) candidate.deleteIfExists()
            }
        }
    }
}

/** Why one stored record could not be loaded; the record stays on disk untouched. */
internal class RecordLoadFailure(
    val reason: UnreadableReason,
    message: String,
    val properties: Properties? = null,
    val metadataPath: Path? = null,
    val contentPath: Path? = null,
) : Exception(message)

private class ParsedNoteMeta(
    val id: NoteId,
    val title: String,
    val category: String,
    val favorite: Boolean,
    val pinned: Boolean,
    val state: NoteState,
    val createdAt: Instant,
    val updatedAt: Instant,
    val trashedAt: Instant?,
    val titleFixed: Boolean,
    val relativePath: String,
    val contentPath: Path,
)

private data class StoredAttachment(
    val id: AttachmentId,
    val noteId: NoteId,
    val displayName: String,
    val mediaType: String,
    val relativePath: String,
    val createdAt: Instant,
) {
    fun toPublic(markdownTarget: String): ManagedAttachment = ManagedAttachment(
        id = id,
        noteId = noteId,
        displayName = displayName,
        mediaType = mediaType,
        markdownTarget = markdownTarget,
        createdAt = createdAt,
    )
}

private data class StoredNote(
    val id: NoteId,
    val title: String,
    val category: String,
    val favorite: Boolean,
    val state: NoteState,
    val createdAt: Instant,
    val updatedAt: Instant,
    val trashedAt: Instant?,
    val titleFixed: Boolean,
    val relativePath: String,
    val markdown: String,
    val pinned: Boolean = false,
) {
    val summary: NoteSummary = run {
        val (preview, snippet) = notePreviewAndSnippet(markdown, title)
        NoteSummary(
            id = id,
            sourceId = LocalSourceId,
            syncState = NoteSyncState.LOCAL_SOURCE,
            title = title,
            snippet = snippet,
            previewMarkdown = preview,
            category = category,
            favorite = favorite,
            pinned = pinned,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    fun toPublic(): Note = Note(
        id = id,
        sourceId = LocalSourceId,
        syncState = NoteSyncState.LOCAL_SOURCE,
        title = title,
        markdown = markdown,
        category = category,
        favorite = favorite,
        pinned = pinned,
        state = state,
        createdAt = createdAt,
        updatedAt = updatedAt,
        trashedAt = trashedAt,
    )
}
