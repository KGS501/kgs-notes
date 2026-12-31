package com.kgs.notes.engine

import java.io.InputStream
import java.io.StringReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.extension
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owns local Notes plus durable, offline-first Working Copies for external Sources.
 * Source implementations stay responsible for protocol choreography; this class never persists credentials.
 *
 * Durability rules:
 * - Each Working Copy is one record (schema 2) holding body, synchronized base and sync metadata; it is replaced
 *   atomically, so a crash leaves either the previous or the next complete generation.
 * - Every issued create/update is recorded before it is sent; such attempts are kept until the Source state is
 *   known, so a lost response is recognized as this device's own write instead of a conflict or a duplicate.
 * - A remote Note is only adopted as the result of an uncertain create when its identity is proven by the whole
 *   payload; otherwise the ambiguity is kept for manual recovery.
 * - Ownership transfers are recorded (transfer marker) before the first remote mutation; the source side stays
 *   as a hidden rollback copy until the destination confirms.
 *
 * Lock order: [transfers] → per-Source operation lock → per-Note ownership lock → [mutex] → Local engine lock.
 */
class ConnectedNotesEngine private constructor(
    private val local: LocalNotesEngine,
    private val workingCopyRoot: Path,
    private val realWorkingCopyRoot: Path,
    private val realRecoveryRoot: Path,
    private val clock: Clock,
    private val ioDispatcher: CoroutineDispatcher,
    loadedWorkingCopies: Map<NoteId, WorkingCopy>,
    loadedCategories: Map<SourceId, Set<String>>,
    loadedUnreadable: List<UnreadableRecord>,
    private val quarantinedIds: Set<NoteId>,
) : NotesEngine {
    private val metadataRoot = workingCopyRoot.resolve("notes")
    private val contentRoot = workingCopyRoot.resolve("content")
    private val baseRoot = workingCopyRoot.resolve("base")
    private val recoveryRoot = workingCopyRoot.resolve(RECOVERY_DIRECTORY)
    private val mutex = Mutex()
    private val sourceOperations = KeyedMutex<SourceId>()
    private val ownership = KeyedMutex<NoteId>()
    private val transfers = Mutex()
    private val workingCopies = loadedWorkingCopies.toMutableMap()
    private val workingCopyIds: MutableSet<NoteId> = ConcurrentHashMap.newKeySet<NoteId>().apply {
        addAll(loadedWorkingCopies.keys)
    }
    private val editingNotes = mutableSetOf<NoteId>()
    private val attachedSources = linkedMapOf<SourceId, Source>()
    /** Sources whose complete snapshot was reconciled in this process; creates need it to know pre-existing Notes. */
    private val refreshedSources: MutableSet<Source> = Collections.newSetFromMap(IdentityHashMap())
    /** When each Source's last complete snapshot was reconciled; throttles re-checks triggered by saves. */
    private val snapshotTimes = IdentityHashMap<Source, Instant>()
    /** External Sources cannot store an empty Category, so this device keeps it until removed. */
    private var retainedCategories: Map<SourceId, Set<String>> = loadedCategories
    private val mutableLibrary = MutableStateFlow(snapshotLocked())
    private val mutableSources = MutableStateFlow(local.sources.value)
    private var workingCopyRecords = loadedUnreadable
    private val mutableUnreadable = MutableStateFlow(local.unreadableRecords.value + workingCopyRecords)

    override val library: StateFlow<LibrarySnapshot> = mutableLibrary.asStateFlow()
    override val sources: StateFlow<List<SourceDescriptor>> = mutableSources.asStateFlow()
    override val unreadableRecords: StateFlow<List<UnreadableRecord>> = mutableUnreadable.asStateFlow()

    private suspend fun <T> withIoLock(block: suspend () -> T): T = withContext(ioDispatcher) {
        mutex.withLock { block() }
    }

    override suspend fun createDraft(category: String, sourceId: SourceId): NoteId {
        if (sourceId == LocalSourceId) {
            val id = local.createDraft(category, sourceId)
            publish()
            return id
        }
        return withIoLock {
            requireNotNull(attachedSources[sourceId]) { "The selected Source is not connected" }
            val now = clock.instant()
            val id = NoteId(UUID.randomUUID().toString())
            val workingCopy = WorkingCopy(
                id = id,
                sourceId = sourceId,
                remoteId = "",
                revision = "",
                title = DEFAULT_NOTE_TITLE,
                markdown = "",
                category = normalizeCategory(category),
                favorite = false,
                state = NoteState.DRAFT,
                createdAt = now,
                updatedAt = now,
                trashedAt = null,
                titleFixed = false,
                readOnly = false,
                syncState = NoteSyncState.SAVED_LOCALLY,
                base = SyncBase.NONE,
                pendingRemoteDeletion = false,
            )
            putLocked(workingCopy)
            id
        }
    }

    override suspend fun attachSource(source: Source) = mutex.withLock {
        require(source.descriptor.id != LocalSourceId) { "Local Source is owned by the engine" }
        attachedSources[source.descriptor.id]?.let { old ->
            refreshedSources.remove(old)
            snapshotTimes.remove(old)
        }
        attachedSources[source.descriptor.id] = source
        mutableSources.value = local.sources.value + attachedSources.values.map(Source::descriptor)
    }

    override suspend fun removeSource(id: SourceId) {
        require(id != LocalSourceId) { "The Local Source cannot be removed" }
        // Serialized with transfers and synchronization of this Source: none can be mid-flight below.
        transfers.withLock {
            sourceOperations.withLock(id) {
                withIoLock {
                    val copies = workingCopies.values.filter { it.sourceId == id }
                    check(copies.none { it.id in editingNotes }) { "Close this Source's Notes before removing it" }
                    check(copies.all(WorkingCopy::isSettled)) {
                        "Save, move, or export pending Notes before removing this Source"
                    }
                    copies.forEach { removeWorkingCopyLocked(it.id) }
                    attachedSources.remove(id)?.let { old ->
                        refreshedSources.remove(old)
                        snapshotTimes.remove(old)
                    }
                    retainCategories(retainedCategories - id)
                    mutableSources.value = local.sources.value + attachedSources.values.map(Source::descriptor)
                    publishLocked()
                }
            }
        }
    }

    override suspend fun createCategory(sourceId: SourceId, category: String): String {
        if (sourceId == LocalSourceId) return local.createCategory(sourceId, category).also { publish() }
        val normalized = normalizedCategoryPath(category)
        withIoLock {
            val source = requireNotNull(attachedSources[sourceId]) { "Reconnect this Source to manage its Categories" }
            require(source.descriptor.capabilities.categories) { "This Source cannot change Categories" }
            retainCategories(retainedCategories + (sourceId to (retainedCategories[sourceId].orEmpty() + normalized)))
            publishLocked()
        }
        return normalized
    }

    override suspend fun renameCategory(sourceId: SourceId, category: String, newCategory: String): Set<NoteId> {
        val target = normalizedCategoryPath(newCategory)
        if (sourceId == LocalSourceId) return local.renameCategory(sourceId, category, target).also { publish() }
        return replaceCategoryAssignments(sourceId, category, target).also { replaceRetainedCategory(sourceId, category, target) }
    }

    override suspend fun deleteCategory(sourceId: SourceId, category: String): Set<NoteId> {
        if (sourceId == LocalSourceId) return local.deleteCategory(sourceId, category).also { publish() }
        return replaceCategoryAssignments(sourceId, category, "").also { replaceRetainedCategory(sourceId, category, "") }
    }

    private suspend fun replaceRetainedCategory(sourceId: SourceId, category: String, target: String) = withIoLock {
        val replaced = retainedCategories[sourceId].orEmpty().replacingCategory(category, target)
        retainCategories(if (replaced.isEmpty()) retainedCategories - sourceId else retainedCategories + (sourceId to replaced))
        publishLocked()
    }

    private fun retainCategories(categories: Map<SourceId, Set<String>>) {
        if (categories == retainedCategories) return
        writeTextAtomically(
            workingCopyRoot.resolve(CATEGORIES_FILE),
            categories.flatMap { (sourceId, paths) -> paths.sorted().map { "${sourceId.value}\t$it" } }.joinToString("\n"),
        )
        retainedCategories = categories
    }

    override suspend fun refreshSources() {
        val connected = mutex.withLock { attachedSources.values.toList() }
        var firstFailure: Exception? = null
        connected.forEach { source ->
            try {
                sourceOperations.withLock(source.descriptor.id) {
                    withContext(NonCancellable) { refreshAndReconcile(source) }
                }
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // One unavailable Source must not block the other Sources, and
                // its durable Working Copies remain intact for the next retry.
                if (firstFailure == null) firstFailure = failure
            }
        }
        firstFailure?.let { throw it }
    }

    /** Callers hold this Source's operation lock. Throws when the Source cannot be read. */
    private suspend fun refreshAndReconcile(source: Source) {
        source.refresh()
        withIoLock {
            if (attachedSources[source.descriptor.id] !== source) return@withIoLock
            reconcile(source.descriptor.id, source.notes.value)
            refreshedSources += source
            snapshotTimes[source] = clock.instant()
            publishLocked()
        }
    }

    /** Re-checking a Note that waits for remote changes needs at most one snapshot per [RECHECK_INTERVAL_SECONDS]. */
    private suspend fun snapshotIsRecent(source: Source): Boolean = mutex.withLock {
        val at = snapshotTimes[source] ?: return@withLock false
        Duration.between(at, clock.instant()).seconds < RECHECK_INTERVAL_SECONDS
    }

    override suspend fun synchronize(id: NoteId) {
        val sourceId = mutex.withLock { workingCopies[id]?.sourceId } ?: return
        sourceOperations.withLock(sourceId) {
            // Finish an issued write and retain the returned remote identity even
            // if its caller is cancelled. A replacement create must not duplicate it.
            withContext(NonCancellable) { synchronizeRemote(id) }
        }
        currentCoroutineContext().ensureActive()
    }

    /** Callers hold this Note's Source operation lock. */
    private suspend fun synchronizeRemote(id: NoteId) {
        repeat(MAX_WRITE_ROUNDS) { round ->
            val start = mutex.withLock { workingCopies[id] } ?: return
            val source = mutex.withLock { attachedSources[start.sourceId] } ?: return
            // A Conflict or a missing remote Note can resolve remotely; look again before writing.
            if (round == 0 && (start.problem == NoteAttention.CONFLICT || start.problem == NoteAttention.REMOTE_MISSING ||
                    start.contentUnavailable) && !snapshotIsRecent(source)
            ) {
                if (!refreshOrMarkOffline(id, source)) return
            }
            if (!resolveUncertainCreate(id, source)) return
            val needsSnapshot = mutex.withLock {
                val current = workingCopies[id] ?: return
                current.remoteId.isBlank() && source !in refreshedSources && current.needsWrite()
            }
            if (needsSnapshot) {
                // Creates record which remote Notes already existed; that needs one complete snapshot first.
                if (!refreshOrMarkOffline(id, source)) return
                if (!resolveUncertainCreate(id, source)) return
            }
            val request = withIoLock { prepareWrite(id, source) } ?: return
            val result = try {
                Result.success(issueWrite(request))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            val failure = result.exceptionOrNull()
            if (failure is SourceConflictException) {
                // A rejected revision is only a Conflict when the Source changed the same fields.
                // Reconcile against a fresh snapshot (field by field, recognizing this device's own
                // unconfirmed writes) and retry with the advanced revision.
                val refreshed = try {
                    refreshAndReconcile(source)
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                val advanced = withIoLock {
                    val current = workingCopies[id] ?: return@withIoLock false
                    when {
                        !refreshed -> {
                            putLocked(current.copy(syncState = current.syncState.settledAfterSync(), syncFailed = true))
                            false
                        }
                        current.syncState == NoteSyncState.NEEDS_ATTENTION || current.syncState == NoteSyncState.SYNCED -> false
                        current.revision == request.copy.revision && current.remoteId == request.copy.remoteId -> {
                            putLocked(current.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.CONFLICT))
                            false
                        }
                        else -> true
                    }
                }
                if (advanced) return@repeat
                return
            }
            withIoLock { applyWriteResult(id, request, result) }
            completeTransfer(id)
            return
        }
    }

    /** Refreshes [source]; on failure marks the Note as waiting for the Source. Returns whether it succeeded. */
    private suspend fun refreshOrMarkOffline(id: NoteId, source: Source): Boolean = try {
        refreshAndReconcile(source)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        withIoLock {
            workingCopies[id]?.let { putLocked(it.copy(syncState = it.syncState.settledAfterSync(), syncFailed = true)) }
        }
        false
    }

    private fun prepareWrite(id: NoteId, source: Source): WriteRequest? {
        val current = workingCopies[id] ?: return null
        if (attachedSources[current.sourceId] !== source) return null
        if (current.problem == NoteAttention.UNCERTAIN_CREATE || current.contentUnavailable) return null
        if (current.problem == NoteAttention.CONFLICT || current.problem == NoteAttention.REMOTE_MISSING) return null
        if (current.state == NoteState.DRAFT && current.markdown.isBlank() && !current.titleFixed) return null
        if (current.syncState == NoteSyncState.SYNCED) return null
        if (current.state == NoteState.TRASHED && current.remoteId.isBlank() && !current.hasCreateAttempts()) {
            // Never published: Trash keeps it on this device only.
            putLocked(current.copy(syncState = NoteSyncState.SYNCED, pendingRemoteDeletion = false, syncFailed = false))
            return null
        }
        if (current.readOnly) {
            val favoriteOnly = current.remoteId.isNotBlank() && current.favorite != current.base.favorite
            val otherChanges = current.hasNonFavoriteChanges()
            if (!favoriteOnly) {
                putLocked(
                    if (otherChanges) {
                        current.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.READ_ONLY_CHANGES)
                    } else {
                        current.copy(syncState = NoteSyncState.SYNCED, problem = null, syncFailed = false)
                    },
                )
                return null
            }
            val syncing = current.copy(syncState = NoteSyncState.SYNCING)
            putLocked(syncing)
            return WriteRequest(source, syncing, WriteKind.FAVORITE, WriteAttempt.favoriteOnly(current.favorite))
        }
        val kind = when {
            current.pendingRemoteDeletion && current.remoteId.isNotBlank() -> WriteKind.DELETE
            current.remoteId.isBlank() -> WriteKind.CREATE
            else -> WriteKind.UPDATE
        }
        // Record what a write sends before issuing it. If its response is lost, later attempts
        // recognize the Source copy as this device's own write instead of publishing a duplicate
        // or reporting a Conflict. Earlier unconfirmed attempts stay until the Source state is known.
        val attempt = when (kind) {
            WriteKind.CREATE -> WriteAttempt.of(current, WriteKind.CREATE)
            WriteKind.UPDATE -> WriteAttempt.of(current, WriteKind.UPDATE)
            else -> null
        }
        val knownRemoteIds = when (kind) {
            WriteKind.CREATE -> current.createKnownRemoteIds ?: knownRemoteIdsLocked(current.sourceId, source)
            else -> current.createKnownRemoteIds
        }
        val syncing = current.copy(
            syncState = NoteSyncState.SYNCING,
            attempts = if (attempt == null) current.attempts else (current.attempts.filterNot { it == attempt } + attempt).takeLast(MAX_ATTEMPTS),
            createKnownRemoteIds = knownRemoteIds,
        )
        putLocked(syncing)
        return WriteRequest(source, syncing, kind, attempt)
    }

    private fun knownRemoteIdsLocked(sourceId: SourceId, source: Source): Set<String> =
        source.notes.value.mapTo(linkedSetOf(), SourceNote::remoteId) +
            workingCopies.values.filter { it.sourceId == sourceId && it.remoteId.isNotBlank() }.map(WorkingCopy::remoteId)

    private suspend fun issueWrite(request: WriteRequest): SyncOutcome {
        val copy = request.copy
        return when (request.kind) {
            WriteKind.DELETE -> {
                request.source.deleteNote(remoteId = copy.remoteId, expectedRevision = copy.revision)
                SyncOutcome.Deleted
            }
            WriteKind.CREATE -> SyncOutcome.Upserted(request.source.createNote(copy.toSourceDraft()))
            WriteKind.UPDATE -> SyncOutcome.Upserted(
                request.source.updateNote(remoteId = copy.remoteId, expectedRevision = copy.revision, note = copy.toSourceDraft()),
            )
            WriteKind.FAVORITE -> SyncOutcome.Upserted(request.source.updateFavorite(copy.remoteId, copy.favorite))
        }
    }

    private fun applyWriteResult(id: NoteId, request: WriteRequest, result: Result<SyncOutcome>) {
        val current = workingCopies[id] ?: return
        val outcome = result.getOrElse { failure ->
            val safe = when {
                failure is SourceConflictException ->
                    current.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.CONFLICT)
                request.kind == WriteKind.FAVORITE && failure is UnsupportedOperationException ->
                    current.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.READ_ONLY_CHANGES)
                // The write may or may not have reached the Source: its attempt stays recorded.
                else -> current.copy(syncState = current.syncState.settledAfterSync(), syncFailed = true)
            }
            putLocked(safe)
            return
        }
        val synced = when (outcome) {
            is SyncOutcome.Upserted -> {
                val confirmed = outcome.note.let { note ->
                    // A write response whose body could not be read still confirms what was sent.
                    if (note.contentUnavailable) {
                        note.copy(markdown = request.copy.markdown, readOnly = current.readOnly, contentUnavailable = false)
                    } else note
                }
                when (val merged = merge(current, confirmed, request.attempt, confirmed = true)) {
                    is Merge.Conflicted -> merged.copy
                    is Merge.Merged -> merged.copy.copy(
                        titleFixed = current.titleFixed || request.kind != WriteKind.FAVORITE,
                    )
                }
            }
            SyncOutcome.Deleted -> current.copy(
                remoteId = "",
                revision = "",
                syncState = if (current.state == NoteState.TRASHED) NoteSyncState.SYNCED else NoteSyncState.SAVED_LOCALLY,
                pendingRemoteDeletion = false,
                syncFailed = false,
                attempts = emptyList(),
                createKnownRemoteIds = null,
                problem = null,
                base = SyncBase.NONE,
            )
        }
        putLocked(synced)
    }

    /**
     * Looks for the Source copy of a create whose response never arrived. Returns false when the
     * outcome is still unknown (Source unreachable or identity ambiguous), so no create is issued blindly.
     * Callers hold this Source's operation lock.
     */
    private suspend fun resolveUncertainCreate(id: NoteId, source: Source): Boolean {
        val needed = mutex.withLock {
            val current = workingCopies[id] ?: return true
            current.remoteId.isBlank() && (current.hasCreateAttempts() || current.problem == NoteAttention.UNCERTAIN_CREATE)
        }
        if (!needed) return true
        val alreadyAmbiguous = mutex.withLock { workingCopies[id]?.problem == NoteAttention.UNCERTAIN_CREATE }
        if (alreadyAmbiguous && snapshotIsRecent(source)) return false
        if (!refreshOrMarkOffline(id, source)) return false
        return mutex.withLock {
            val current = workingCopies[id] ?: return@withLock true
            current.problem != NoteAttention.UNCERTAIN_CREATE
        }
    }

    // ---------------------------------------------------------------- reconciliation

    /** Applies a complete Source snapshot. Callers hold [mutex] and this Source's operation lock. */
    private suspend fun reconcile(sourceId: SourceId, remoteNotes: List<SourceNote>) {
        resolveCreatesLocked(sourceId, remoteNotes)
        val existingByRemoteId = HashMap<String, WorkingCopy>()
        val sourceCopies = ArrayList<WorkingCopy>()
        for (copy in workingCopies.values) {
            if (copy.sourceId == sourceId) {
                sourceCopies.add(copy)
                if (copy.remoteId.isNotBlank()) {
                    existingByRemoteId[copy.remoteId] = copy
                }
            }
        }
        val remoteIds = HashSet<String>(remoteNotes.size * 2)
        for (remote in remoteNotes) {
            remoteIds.add(remote.remoteId)
            val id = stableWorkingCopyId(sourceId, remote.remoteId)
            val existing = existingByRemoteId[remote.remoteId]
                ?: workingCopies[id]?.takeIf { it.sourceId == sourceId && it.remoteId.isBlank() && !it.hasCreateAttempts() }
            if (existing == null) {
                // Never overwrite quarantined evidence or another record (such as a Note moved to Local) owning this id.
                val newId = if (id in quarantinedIds || workingCopies.containsKey(id) || local.note(id) != null) {
                    NoteId(UUID.randomUUID().toString())
                } else id
                val created = if (remote.contentUnavailable) {
                    WorkingCopy.placeholder(newId, sourceId, remote)
                } else {
                    WorkingCopy.fromRemote(newId, sourceId, remote)
                }
                putLocked(created, publish = false)
                existingByRemoteId[remote.remoteId] = created
                continue
            }
            val reconciled = reconcileExisting(existing, remote)
            if (reconciled != existing) {
                putLocked(reconciled, publish = false)
                if (reconciled.remoteId.isNotBlank()) {
                    existingByRemoteId[reconciled.remoteId] = reconciled
                }
            }
        }
        for (snapshotCopy in sourceCopies) {
            val existing = workingCopies[snapshotCopy.id] ?: continue
            if (existing.remoteId.isNotBlank() && existing.remoteId !in remoteIds) {
                when {
                    existing.transfer == Transfer.TO_LOCAL -> finishMoveToLocalLocked(existing.id)
                    // An authoritative absence confirms a pending deletion, including one whose response was lost.
                    existing.pendingRemoteDeletion -> putLocked(
                        existing.copy(
                            remoteId = "",
                            revision = "",
                            pendingRemoteDeletion = false,
                            syncState = if (existing.state == NoteState.TRASHED) NoteSyncState.SYNCED else NoteSyncState.SAVED_LOCALLY,
                            syncFailed = false,
                            attempts = emptyList(),
                            createKnownRemoteIds = null,
                            problem = null,
                            base = SyncBase.NONE,
                        ),
                        publish = false,
                    )
                    existing.syncState == NoteSyncState.SYNCED && existing.id !in editingNotes && !existing.hasLocalChanges() ->
                        putLocked(
                            existing.copy(
                                remoteId = "",
                                revision = "",
                                state = NoteState.TRASHED,
                                trashedAt = existing.trashedAt ?: clock.instant(),
                                pendingRemoteDeletion = false,
                            ),
                            publish = false,
                        )
                    existing.problem != NoteAttention.REMOTE_MISSING -> putLocked(
                        existing.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.REMOTE_MISSING),
                        publish = false,
                    )
                }
            }
        }
        for (snapshotCopy in sourceCopies) {
            val copy = workingCopies[snapshotCopy.id] ?: continue
            when (copy.transfer) {
                Transfer.TO_EXTERNAL -> completeTransferLocked(copy.id)
                // The remote Note survived an interrupted move to Local: it stays authoritative.
                Transfer.TO_LOCAL -> if (copy.remoteId.isNotBlank() && copy.remoteId in remoteIds) {
                    discardShadowLocked(copy.id)
                    putLocked(copy.copy(transfer = null), publish = false)
                }
                null -> Unit
            }
        }
    }

    private fun reconcileExisting(existing: WorkingCopy, remote: SourceNote): WorkingCopy =
        reconcileBody(existing, remote).withPermissionsOf(remote)

    /**
     * Permissions follow every healthy snapshot, even when the body is kept for an open editor or the revision
     * is unchanged, so the write boundary and the UI agree with the Source.
     */
    private fun WorkingCopy.withPermissionsOf(remote: SourceNote): WorkingCopy {
        if (remote.contentUnavailable || readOnly == remote.readOnly) return this
        val updated = copy(readOnly = remote.readOnly)
        val blocked = updated.readOnly && updated.remoteId.isNotBlank() && updated.hasNonFavoriteChanges()
        return when {
            blocked -> updated.copy(syncState = NoteSyncState.NEEDS_ATTENTION)
            updated.problem == NoteAttention.READ_ONLY_CHANGES || (updated.problem == null && updated.syncState == NoteSyncState.NEEDS_ATTENTION) ->
                updated.copy(
                    problem = null,
                    syncState = if (updated.hasLocalChanges()) NoteSyncState.SAVED_LOCALLY else NoteSyncState.SYNCED,
                )
            else -> updated
        }
    }

    private fun reconcileBody(existing: WorkingCopy, remote: SourceNote): WorkingCopy = when {
        // A read error never replaces the last good body, base, revision or permissions.
        remote.contentUnavailable -> if (existing.contentUnavailable) existing else existing.copy(contentUnavailable = true)
        existing.revision == remote.revision && !existing.contentUnavailable ->
            if (existing.problem == NoteAttention.REMOTE_MISSING) {
                existing.copy(problem = null, syncState = if (existing.hasLocalChanges()) NoteSyncState.SAVED_LOCALLY else NoteSyncState.SYNCED)
            } else existing
        existing.syncState == NoteSyncState.SYNCED && existing.id in editingNotes && !existing.contentUnavailable -> existing
        else -> when (val merged = merge(existing, remote, existing.attempts.lastOrNull { it.matches(remote) })) {
            is Merge.Conflicted -> merged.copy
            // An open editor shows its base; never swap the body underneath it.
            is Merge.Merged -> if (existing.id in editingNotes && merged.copy.markdown != existing.markdown) existing else merged.copy
        }
    }

    /**
     * Links unconfirmed creates of [sourceId] to the remote Note they produced, when that identity is proven
     * by the complete payload. Same-body Notes alone never prove identity. Callers hold [mutex].
     */
    private fun resolveCreatesLocked(sourceId: SourceId, remoteNotes: List<SourceNote>) {
        val pending = workingCopies.values.filter {
            it.sourceId == sourceId && it.remoteId.isBlank() &&
                (it.hasCreateAttempts() || it.problem == NoteAttention.UNCERTAIN_CREATE)
        }
        if (pending.isEmpty()) return

        // Remote Notes owned by another record cannot be this create, unless that record is a
        // clean, automatically imported candidate shown during an earlier ambiguity.
        val owners = HashMap<String, WorkingCopy>()
        for (copy in workingCopies.values) {
            if (copy.sourceId == sourceId && copy.remoteId.isNotBlank()) {
                owners[copy.remoteId] = copy
            }
        }
        val stableIds = HashMap<String, NoteId>(remoteNotes.size * 2)
        for (remote in remoteNotes) {
            stableIds[remote.remoteId] = stableWorkingCopyId(sourceId, remote.remoteId)
        }
        val remoteHashes = HashMap<String, String>()
        fun remoteSha256(remote: SourceNote): String =
            remoteHashes.getOrPut(remote.remoteId) { sha256Hex(remote.markdown) }

        // Every remote Note that might be this create counts towards ambiguity, including automatically
        // imported candidates that are open or were edited since: being unsafe to adopt never proves absence.
        fun isImportedCandidate(owner: WorkingCopy, remote: SourceNote) =
            owner.id == stableIds[remote.remoteId] && owner.problem == null &&
                owner.attempts.isEmpty() && owner.transfer == null

        fun adoptable(remote: SourceNote): Boolean {
            val owner = owners[remote.remoteId] ?: return true
            return owner.isCleanImport() && owner.id !in editingNotes
        }

        fun matchesCreate(attempt: WriteAttempt, remote: SourceNote): Boolean {
            if (remote.contentUnavailable) return false
            if (attempt.category != null && remote.category != attempt.category) return false
            if (attempt.favorite != null && remote.favorite != attempt.favorite) return false
            if (attempt.title != null && !titleMatches(attempt.title, remote.title)) return false
            return attempt.markdownSha256 == null || remoteSha256(remote) == attempt.markdownSha256
        }

        fun couldHaveProduced(attempt: WriteAttempt, remote: SourceNote): Boolean {
            if (remote.contentUnavailable) return true
            if (attempt.category != null && remote.category != attempt.category) return false
            return attempt.markdownSha256 == null || remoteSha256(remote) == attempt.markdownSha256
        }

        pending.forEach { copy ->
            val creates = copy.attempts.filter { it.kind == WriteKind.CREATE }
            val knownRemoteIds = copy.createKnownRemoteIds
            val candidates = remoteNotes.filter { remote ->
                val owner = owners[remote.remoteId]
                owner == null || isImportedCandidate(owner, remote)
            }
            fun unknownBefore(remote: SourceNote): Boolean = knownRemoteIds?.contains(remote.remoteId) != true
            var strong = candidates.filter { remote ->
                unknownBefore(remote) && creates.any { matchesCreate(it, remote) }
            }
            val weak = candidates.filter { remote ->
                unknownBefore(remote) && creates.any { couldHaveProduced(it, remote) }
            }
            if (strong.size > 1) {
                strong = strong.filter { remote ->
                    creates.any { matchesCreate(it, remote) && it.modifiedEpochSecond == remote.modifiedAt.epochSecond }
                }.takeIf { it.size == 1 } ?: strong
            }
            when {
                // A single proven match that is open or edited stays unresolved until it is safe to adopt.
                strong.size == 1 && adoptable(strong.single()) -> {
                    val remote = strong.single()
                    owners[remote.remoteId]?.takeIf { it.id != copy.id }?.let { removeWorkingCopyLocked(it.id) }
                    val attempt = creates.last { matchesCreate(it, remote) }
                    val linked = when (
                        val merged = merge(
                            copy.copy(remoteId = remote.remoteId),
                            remote,
                            attempt,
                            remoteMarkdownSha256 = remoteHashes[remote.remoteId],
                        )
                    ) {
                        is Merge.Merged -> merged.copy
                        is Merge.Conflicted -> merged.copy.copy(remoteId = remote.remoteId, revision = remote.revision)
                    }
                    val adopted = linked.copy(problem = linked.problem.takeUnless { it == NoteAttention.UNCERTAIN_CREATE })
                    putLocked(adopted, publish = false)
                    owners[remote.remoteId] = adopted
                }
                strong.isEmpty() && weak.isEmpty() -> {
                    // The complete snapshot holds nothing this create could have produced: it never landed.
                    val remaining = copy.attempts.filterNot { it.kind == WriteKind.CREATE }
                    putLocked(
                        copy.copy(
                            attempts = remaining,
                            createKnownRemoteIds = if (remaining.any { it.kind == WriteKind.CREATE }) copy.createKnownRemoteIds else null,
                            problem = copy.problem.takeUnless { it == NoteAttention.UNCERTAIN_CREATE },
                            syncState = if (copy.syncState == NoteSyncState.NEEDS_ATTENTION && copy.problem == NoteAttention.UNCERTAIN_CREATE) {
                                NoteSyncState.SAVED_LOCALLY
                            } else copy.syncState,
                        ),
                        publish = false,
                    )
                }
                else -> putLocked(
                    copy.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.UNCERTAIN_CREATE),
                    publish = false,
                )
            }
        }
    }

    /**
     * Three-way merge of [existing] with a newer [remote] snapshot against the last synchronized base.
     * When [own] is set, [remote] holds that write from this device: its fields are adopted unless they were
     * edited again locally, which keeps server adjustments (such as unique titles) and later local edits.
     */
    private fun merge(
        existing: WorkingCopy,
        remote: SourceNote,
        own: WriteAttempt?,
        confirmed: Boolean = false,
        remoteMarkdownSha256: String? = null,
    ): Merge {
        val base = existing.base
        var conflict = false
        var remoteChanged = false
        fun <T> field(local: T, remoteValue: T, baseValue: T?, ownSent: Boolean?, localIsOwn: Boolean): T {
            // A confirmed response is this write's result even if the Source adjusted the value.
            if (ownSent == true || (confirmed && ownSent != null)) return if (localIsOwn) remoteValue else local
            return when {
                local == remoteValue -> remoteValue
                baseValue != null && remoteValue == baseValue -> local
                baseValue != null && local == baseValue -> { remoteChanged = true; remoteValue }
                else -> { conflict = true; remoteChanged = true; local }
            }
        }
        val ownHash = own?.markdownSha256
        val ownMarkdown = ownHash?.let { (remoteMarkdownSha256 ?: sha256Hex(remote.markdown)) == it }
        val localMarkdownIsOwn = if (ownHash != null && (ownMarkdown == true || confirmed)) {
            if (ownMarkdown == true && existing.markdown == remote.markdown) true
            else sha256Hex(existing.markdown) == ownHash
        } else {
            false
        }
        val markdown = field(existing.markdown, remote.markdown, base.markdown, ownMarkdown, localMarkdownIsOwn)
        val title = if (!existing.titleFixed && markdown == remote.markdown) {
            remote.title
        } else {
            field(existing.title, remote.title, base.title, own?.title?.let { titleMatches(it, remote.title) }, own?.title == existing.title)
        }
        val category = field(
            existing.category,
            remote.category,
            base.category,
            own?.category?.let { it == remote.category },
            own?.category == existing.category,
        )
        val favorite = field(
            existing.favorite,
            remote.favorite,
            base.favorite,
            own?.favorite?.let { it == remote.favorite },
            own?.favorite == existing.favorite,
        )
        // Another client changed a Note this device is deleting: keep it and ask instead.
        if (conflict || (existing.pendingRemoteDeletion && remoteChanged && own == null)) {
            return Merge.Conflicted(existing.copy(syncState = NoteSyncState.NEEDS_ATTENTION, problem = NoteAttention.CONFLICT))
        }
        val merged = existing.copy(
            remoteId = remote.remoteId,
            revision = remote.revision,
            title = title,
            markdown = markdown,
            category = category,
            favorite = favorite,
            readOnly = remote.readOnly,
            base = SyncBase(remote.markdown, remote.title, remote.category, remote.favorite),
            attempts = emptyList(),
            createKnownRemoteIds = null,
            contentUnavailable = false,
            syncFailed = false,
            problem = null,
            state = if (existing.state == NoteState.DRAFT && (markdown.isNotBlank() || existing.titleFixed)) NoteState.ACTIVE else existing.state,
            // A create that landed after the Note was trashed must be deleted again.
            pendingRemoteDeletion = existing.pendingRemoteDeletion || (own?.kind == WriteKind.CREATE && existing.state == NoteState.TRASHED),
        )
        val pending = merged.hasLocalChanges()
        return Merge.Merged(
            merged.copy(
                updatedAt = if (pending) existing.updatedAt else remote.modifiedAt,
                syncState = when {
                    remote.readOnly && merged.hasNonFavoriteChanges() -> NoteSyncState.NEEDS_ATTENTION
                    pending -> NoteSyncState.SAVED_LOCALLY
                    else -> NoteSyncState.SYNCED
                },
                problem = if (remote.readOnly && merged.hasNonFavoriteChanges()) NoteAttention.READ_ONLY_CHANGES else null,
            ),
        )
    }

    // ---------------------------------------------------------------- transfers

    override suspend fun moveToSource(id: NoteId, sourceId: SourceId): NoteId = transfers.withLock {
        val initial = requireNotNull(note(id)) { "Cannot move a missing Note" }
        if (initial.sourceId == sourceId) return@withLock id
        require(initial.sourceId == LocalSourceId || sourceId == LocalSourceId) {
            "Move this Note to the Local Source before choosing another external Source"
        }
        if (initial.readOnly) throw ReadOnlyNoteException()
        require(initial.state != NoteState.TRASHED) { "Restore this Note before moving it" }
        val externalId = if (sourceId == LocalSourceId) initial.sourceId else sourceId
        sourceOperations.withLock(externalId) {
            val source = mutex.withLock {
                requireNotNull(attachedSources[externalId]) { "Connect this Source before moving the Note" }
            }
            require(source.descriptor.capabilities.writable) { "This Source is read-only" }
            // Retain the result of issued writes even when the caller leaves the editor.
            withContext(NonCancellable) {
                if (sourceId == LocalSourceId) moveToLocal(id, source) else moveToExternal(id, sourceId, source)
            }
        }.also { currentCoroutineContext().ensureActive() }
    }

    /** Callers hold the transfer lock and this Source's operation lock. */
    private suspend fun moveToExternal(id: NoteId, sourceId: SourceId, source: Source): NoteId {
        // Know which remote Notes already exist, so a lost create can be identified later.
        if (mutex.withLock { source !in refreshedSources }) refreshAndReconcile(source)
        val installed = ownership.withLock(id) {
            withIoLock {
                check(attachedSources[sourceId] === source) { "Connect this Source before moving the Note" }
                val original = requireNotNull(local.note(id)) { "Cannot move a missing Note" }
                require(original.state != NoteState.TRASHED) { "Restore this Note before moving it" }
                require(local.managedAttachments(id).isEmpty()) {
                    "Notes with Managed Attachments cannot move to this Source yet"
                }
                // Durable transfer intent: from here on the Note is owned by the destination (listed there as
                // TRANSFER_PENDING), imports into it are refused, and the Local original stays as rollback.
                val pending = WorkingCopy(
                    id = id,
                    sourceId = sourceId,
                    remoteId = "",
                    revision = "",
                    title = original.title,
                    markdown = original.markdown,
                    category = original.category,
                    favorite = original.favorite,
                    pinned = original.pinned,
                    state = if (original.state == NoteState.DRAFT) NoteState.ACTIVE else original.state,
                    createdAt = original.createdAt,
                    updatedAt = original.updatedAt,
                    trashedAt = null,
                    titleFixed = true,
                    readOnly = false,
                    syncState = NoteSyncState.SYNCING,
                    base = SyncBase.NONE,
                    pendingRemoteDeletion = false,
                    transfer = Transfer.TO_EXTERNAL,
                )
                val attempt = WriteAttempt.of(pending, WriteKind.CREATE)
                val recorded = pending.copy(
                    attempts = listOf(attempt),
                    createKnownRemoteIds = knownRemoteIdsLocked(sourceId, source),
                )
                putLocked(recorded)
                recorded
            }
        }
        val failure = try {
            val confirmed = source.createNote(installed.toSourceDraft())
            withIoLock {
                applyWriteResult(
                    id,
                    WriteRequest(source, installed, WriteKind.CREATE, installed.attempts.single()),
                    Result.success(SyncOutcome.Upserted(confirmed)),
                )
            }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure
        }
        if (failure == null) {
            completeTransfer(id)
            return id
        }
        // Did the create land? Only a complete snapshot can tell.
        val refreshed = try {
            refreshAndReconcile(source)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        withIoLock {
            val after = workingCopies[id] ?: throw failure
            when {
                after.remoteId.isNotBlank() -> Unit
                refreshed && !after.hasCreateAttempts() && after.problem == null -> {
                    // Nothing reached the Source: roll back to the Local original, keeping edits made meanwhile.
                    if (after.toPublic().copy(syncState = installed.syncState) != installed.toPublic()) {
                        local.retainTransferredNote(after.toPublic().copy(sourceId = LocalSourceId, syncState = NoteSyncState.LOCAL_SOURCE))
                    }
                    removeWorkingCopyLocked(id)
                    publishLocked()
                    throw failure
                }
                else -> {
                    putLocked(after.copy(syncState = after.syncState.settledAfterSync(), syncFailed = true))
                    throw TransferPendingException(failure)
                }
            }
        }
        completeTransfer(id)
        return id
    }

    /** Callers hold the transfer lock and this Source's operation lock. */
    private suspend fun moveToLocal(id: NoteId, source: Source): NoteId {
        val original = withIoLock {
            val remote = requireNotNull(workingCopies[id]) { "Cannot move a missing Note" }
            if (remote.readOnly) throw ReadOnlyNoteException()
            check(remote.remoteId.isNotBlank() || (!remote.hasCreateAttempts() && remote.problem != NoteAttention.UNCERTAIN_CREATE)) {
                "The Source has not confirmed this Note yet; copy it to the Local Source instead"
            }
            // Durable intent first, then the hidden Local rollback copy.
            val marked = remote.copy(transfer = Transfer.TO_LOCAL)
            putLocked(marked)
            local.retainTransferredNote(marked.toLocalNote())
            marked
        }
        var current = original
        var deleted = current.remoteId.isBlank()
        var conflicted = false
        var rounds = 0
        while (!deleted && !conflicted) {
            withIoLock {
                workingCopies[id]?.takeIf { it.transfer != Transfer.TO_LOCAL }?.let { latest ->
                    putLocked(latest.copy(transfer = Transfer.TO_LOCAL))
                    local.retainTransferredNote(latest.toLocalNote())
                }
            }
            try {
                source.deleteNote(current.remoteId, current.revision)
                deleted = true
            } catch (_: SourceConflictException) {
                rounds += 1
                val refreshed = try {
                    refreshAndReconcile(source)
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                val after = mutex.withLock { workingCopies[id] }
                conflicted = !refreshed || after == null || rounds >= MAX_WRITE_ROUNDS ||
                    after.syncState == NoteSyncState.NEEDS_ATTENTION || after.revision == current.revision ||
                    after.base.markdown != current.base.markdown || after.base.title != current.base.title ||
                    after.base.category != current.base.category || after.base.favorite != current.base.favorite
                if (after != null) current = after
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Outcome unknown: the Working Copy stays authoritative with its marker; the next complete
                // snapshot either finishes the move (remote absent) or rolls it back (remote present).
                throw failure
            }
        }
        if (conflicted) {
            withIoLock {
                workingCopies[id]?.let { latest ->
                    discardShadowLocked(id)
                    putLocked(latest.copy(transfer = null))
                }
            }
            return keepBothSides(id, source, original)
        }
        withIoLock { finishMoveToLocalLocked(id) }
        return id
    }

    /** The remote copy is gone: the newest Working Copy generation becomes the Local Note. Callers hold [mutex]. */
    private suspend fun finishMoveToLocalLocked(id: NoteId) {
        val latest = workingCopies[id] ?: return
        local.retainTransferredNote(latest.toLocalNote())
        editingNotes.remove(id)
        removeWorkingCopyLocked(id)
        publishLocked()
    }

    /**
     * The Source changed concurrently. Keep both sides: the edits move to the Local Source as a new Note, and the
     * Source version stays where it is as an ordinary Working Copy. The Local copy is taken in the same critical
     * section that adopts the remote version, so edits saved while the refresh was awaited are included.
     */
    private suspend fun keepBothSides(id: NoteId, source: Source, original: WorkingCopy): NoteId {
        val refreshed = try {
            source.refresh()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        return withIoLock {
            val current = workingCopies[id] ?: original
            val localId = NoteId(UUID.randomUUID().toString())
            local.retainTransferredNote(current.toLocalNote().copy(id = localId, state = NoteState.ACTIVE, trashedAt = null))
            val remote = if (refreshed && attachedSources[source.descriptor.id] === source) {
                source.notes.value.firstOrNull { it.remoteId == current.remoteId && current.remoteId.isNotBlank() }
            } else null
            if (workingCopies.containsKey(id) && remote != null && !remote.contentUnavailable) {
                putLocked(
                    current.copy(
                        revision = remote.revision,
                        title = remote.title,
                        markdown = remote.markdown,
                        category = remote.category,
                        favorite = remote.favorite,
                        readOnly = remote.readOnly,
                        updatedAt = remote.modifiedAt,
                        createdAt = original.createdAt,
                        base = SyncBase(remote.markdown, remote.title, remote.category, remote.favorite),
                        syncState = NoteSyncState.SYNCED,
                        problem = null,
                        attempts = emptyList(),
                        createKnownRemoteIds = null,
                        pendingRemoteDeletion = false,
                        state = NoteState.ACTIVE,
                        trashedAt = null,
                        syncFailed = false,
                        transfer = null,
                    ),
                    publish = false,
                )
            }
            editingNotes.remove(id)
            publishLocked()
            localId
        }
    }

    private suspend fun completeTransfer(id: NoteId) = withIoLock { completeTransferLocked(id) }

    /** Removes the Local rollback copy once the destination confirmed the Note. Callers hold [mutex]. */
    private suspend fun completeTransferLocked(id: NoteId) {
        val current = workingCopies[id] ?: return
        if (current.transfer != Transfer.TO_EXTERNAL || current.remoteId.isBlank()) return
        // Never delete attachment bytes; the rollback copy stays hidden until they are dealt with.
        if (local.managedAttachments(id).isNotEmpty()) return
        try {
            local.deletePermanently(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return // Retried on the next refresh or reopen; the marker keeps the rollback copy hidden.
        }
        putLocked(current.copy(transfer = null))
    }

    private suspend fun discardShadowLocked(id: NoteId) {
        if (local.note(id) != null && local.managedAttachments(id).isEmpty()) local.deletePermanently(id)
    }

    // ---------------------------------------------------------------- reading and editing

    override suspend fun note(id: NoteId): Note? = mutex.withLock {
        workingCopies[id]?.toPublic() ?: local.note(id)
    }

    override suspend fun openEditingSession(id: NoteId): Note? = mutex.withLock {
        val current = workingCopies[id]?.toPublic() ?: local.note(id) ?: return@withLock null
        if (current.state != NoteState.TRASHED) editingNotes += id
        current
    }

    override suspend fun updateContent(id: NoteId, markdown: String) = withIoLock {
        val current = workingCopies[id]
        if (current != null) {
            if (current.readOnly) throw ReadOnlyNoteException()
            if (markdown == current.markdown) return@withIoLock
            val title = if (current.titleFixed) current.title else deriveAutomaticTitle(markdown)
            putLocked(
                current.copy(
                    title = title,
                    markdown = markdown,
                    // Trash is an explicit intent that only restore() reverses, as for Local Notes.
                    state = when {
                        current.state == NoteState.TRASHED -> NoteState.TRASHED
                        markdown.isBlank() && !current.titleFixed -> NoteState.DRAFT
                        else -> NoteState.ACTIVE
                    },
                    updatedAt = clock.instant(),
                    syncState = current.syncState.afterLocalEdit(),
                ),
            )
        } else {
            val before = local.library.value
            local.updateContent(id, markdown)
            if (local.library.value !== before) publishLocked()
        }
    }

    override suspend fun rename(id: NoteId, title: String) = withIoLock {
        val current = workingCopies[id]
        if (current != null) {
            if (current.readOnly) throw ReadOnlyNoteException()
            putLocked(
                current.copy(
                    title = normalizeNoteTitle(title),
                    titleFixed = true,
                    state = if (current.state == NoteState.DRAFT) NoteState.ACTIVE else current.state,
                    updatedAt = clock.instant(),
                    syncState = current.syncState.afterLocalEdit(),
                ),
            )
        } else {
            local.rename(id, title)
            publishLocked()
        }
    }

    override suspend fun setCategory(id: NoteId, category: String) = withIoLock {
        val current = workingCopies[id]
        if (current != null) {
            if (current.readOnly) throw ReadOnlyNoteException()
            val normalized = normalizeCategory(category)
            if (current.category == normalized) return@withIoLock
            putLocked(
                current.copy(
                    category = normalized,
                    updatedAt = clock.instant(),
                    syncState = current.syncState.afterLocalEdit(),
                ),
            )
        } else {
            val before = local.library.value
            local.setCategory(id, category)
            if (local.library.value !== before) publishLocked()
        }
    }

    override suspend fun importManagedAttachment(
        noteId: NoteId,
        attachment: AttachmentImport,
    ): ManagedAttachment = ownership.withLock(noteId) {
        // Serialized with ownership transfers: a Note that is moving (or moved) to an external Source is refused.
        mutex.withLock {
            workingCopies[noteId]?.let { copy ->
                if (copy.readOnly) throw ReadOnlyNoteException()
                throw IllegalArgumentException("External Source attachments are not available yet")
            }
        }
        local.importManagedAttachment(noteId, attachment)
    }

    override suspend fun managedAttachments(noteId: NoteId): List<ManagedAttachment> = mutex.withLock {
        if (noteId in workingCopies) emptyList() else local.managedAttachments(noteId)
    }

    override fun openManagedAttachment(id: AttachmentId): InputStream? {
        val owner = local.attachmentNoteId(id) ?: return null
        if (owner in workingCopyIds) return null
        return local.openManagedAttachment(owner, id)
    }

    override fun openManagedAttachment(noteId: NoteId, id: AttachmentId): InputStream? {
        if (noteId in workingCopyIds) return null
        return local.openManagedAttachment(noteId, id)
    }

    override fun managedAttachmentMediaType(noteId: NoteId, id: AttachmentId): String? {
        if (noteId in workingCopyIds) return null
        return local.managedAttachmentMediaType(noteId, id)
    }

    override suspend fun togglePin(id: NoteId) = withIoLock {
        val current = workingCopies[id]
        if (current != null) {
            putLocked(current.copy(pinned = !current.pinned))
        } else {
            local.togglePin(id)
            publishLocked()
        }
    }

    override suspend fun toggleFavorite(id: NoteId) = withIoLock {
        // Permitted on read-only Notes: it synchronizes through a favorite-only request.
        val current = workingCopies[id]
        if (current != null) {
            putLocked(
                current.copy(
                    favorite = !current.favorite,
                    updatedAt = clock.instant(),
                    syncState = current.syncState.afterLocalEdit(),
                ),
            )
        } else {
            local.toggleFavorite(id)
            publishLocked()
        }
    }

    override suspend fun moveToTrash(id: NoteId) = withIoLock {
        val current = workingCopies[id]
        if (current != null) {
            if (current.readOnly) throw ReadOnlyNoteException()
            editingNotes.remove(id)
            putLocked(
                current.copy(
                    state = NoteState.TRASHED,
                    trashedAt = clock.instant(),
                    updatedAt = clock.instant(),
                    syncState = current.syncState.afterLocalEdit(),
                    pendingRemoteDeletion = current.remoteId.isNotBlank(),
                ),
            )
        } else {
            local.moveToTrash(id)
            publishLocked()
        }
    }

    override suspend fun restore(id: NoteId) = withIoLock {
        val current = workingCopies[id]
        if (current != null) {
            putLocked(
                current.copy(
                    state = NoteState.ACTIVE,
                    trashedAt = null,
                    updatedAt = clock.instant(),
                    syncState = current.syncState.afterLocalEdit(),
                    pendingRemoteDeletion = false,
                ),
            )
        } else {
            local.restore(id)
            publishLocked()
        }
    }

    override suspend fun deletePermanently(id: NoteId) {
        val external = mutex.withLock { workingCopies[id] }
        if (external != null) {
            if (external.readOnly && external.remoteId.isNotBlank()) throw ReadOnlyNoteException()
            val mayExistRemotely = external.remoteId.isNotBlank() || external.hasCreateAttempts() ||
                external.problem == NoteAttention.UNCERTAIN_CREATE
            if (mayExistRemotely) {
                // Durable tombstone first: whatever the Source answers, the intent survives a restart.
                withIoLock {
                    workingCopies[id]?.let { current ->
                        editingNotes.remove(id)
                        putLocked(
                            current.copy(
                                state = NoteState.TRASHED,
                                trashedAt = current.trashedAt ?: clock.instant(),
                                pendingRemoteDeletion = current.remoteId.isNotBlank(),
                                syncState = NoteSyncState.SAVED_LOCALLY,
                            ),
                        )
                    }
                }
                synchronize(id)
                val afterDelete = mutex.withLock { workingCopies[id] }
                check(afterDelete == null || afterDelete.isConfirmedAbsentRemotely()) { "The Source did not confirm deletion" }
            }
        }
        withIoLock {
            val present = workingCopies[id]
            if (present != null) {
                if (present.readOnly && present.remoteId.isNotBlank()) throw ReadOnlyNoteException()
                check(present.isConfirmedAbsentRemotely()) { "The Source did not confirm deletion" }
                // Remove any hidden Local transfer copy first, so a stop in between cannot resurrect it.
                if (local.note(id) != null) local.deletePermanently(id)
                editingNotes.remove(id)
                removeWorkingCopyLocked(present.id)
                publishLocked()
            } else {
                local.deletePermanently(id)
                publishLocked()
            }
        }
    }

    override suspend fun close(id: NoteId) = withIoLock {
        editingNotes.remove(id)
        val current = workingCopies[id]
        if (current != null) {
            if (current.state == NoteState.DRAFT && current.markdown.isBlank() && !current.titleFixed && current.attempts.isEmpty()) {
                removeWorkingCopyLocked(id)
                publishLocked()
            } else if (!current.titleFixed) {
                putLocked(current.copy(titleFixed = true))
            }
        } else {
            val before = local.library.value
            local.close(id)
            if (local.library.value !== before) publishLocked()
        }
    }

    override suspend fun copyToLocal(id: NoteId, markdown: String?): NoteId {
        val external = mutex.withLock { workingCopies[id] }
        val copy = if (external != null) {
            local.copyNote(external.toPublic(), markdown ?: external.markdown, attachmentsOf = null)
        } else {
            local.copyToLocal(id, markdown)
        }
        publish()
        return copy
    }

    // ---------------------------------------------------------------- recovery inventory

    override suspend fun rescueUnreadableRecord(recordId: String): NoteId = withContext(ioDispatcher) {
        if (!recordId.startsWith(WORKING_COPY_RECORD_PREFIX)) {
            return@withContext local.rescueUnreadableRecord(recordId).also {
                publish()
                publishUnreadable()
            }
        }
        val record = mutex.withLock {
            requireNotNull(workingCopyRecords.firstOrNull { it.id == recordId }) {
                "This record is no longer listed"
            }
        }
        val evidence = record.files.map { Paths.get(it).toAbsolutePath().normalize() }
        val metadata = evidence.firstOrNull { it.extension == "properties" }
            ?.let { readEvidence(it, realWorkingCopyRoot) }
        val content = evidence.firstOrNull { it.parent?.fileName?.toString() == "content" || it.fileName.toString() == "content.md" }
            ?.let { readEvidence(it, realWorkingCopyRoot) }
            ?: metadata?.let { text -> runCatching { Properties().apply { load(StringReader(text)) }.getProperty("markdown") }.getOrNull() }
        val markdown = content ?: buildString {
            append("Recovered record ").append(record.id).append(" (").append(record.reason.name).append(")\n\n")
            append(record.detail).append("\n\n~~~~~~properties\n").append(metadata ?: "(metadata unreadable)").append("\n~~~~~~\n")
        }
        val now = clock.instant()
        val shell = Note(
            NoteId(""),
            LocalSourceId,
            NoteSyncState.LOCAL_SOURCE,
            "Recovered: " + (record.title ?: "note"),
            "",
            "",
            false,
            NoteState.ACTIVE,
            now,
            now,
        )
        local.copyNote(shell, markdown, attachmentsOf = null).also { publish() }
    }

    override suspend fun discardUnreadableRecord(recordId: String) {
        if (!recordId.startsWith(WORKING_COPY_RECORD_PREFIX)) {
            local.discardUnreadableRecord(recordId)
            publishUnreadable()
            return
        }
        withIoLock {
            val record = requireNotNull(workingCopyRecords.firstOrNull { it.id == recordId }) {
                "This record is no longer listed"
            }
            record.files.forEach { raw ->
                val path = Paths.get(raw).toAbsolutePath().normalize()
                if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@forEach
                require(!Files.isSymbolicLink(path)) { "Refusing to delete symbolic link" }
                val real = path.toRealPath()
                require(real.startsWith(realWorkingCopyRoot) && real != realWorkingCopyRoot) {
                    "Refusing to delete file outside working copy store"
                }
                Files.deleteIfExists(path)
            }
            val suffix = recordId.removePrefix(WORKING_COPY_RECORD_PREFIX)
            if (suffix.isNotEmpty() && !suffix.contains('/') && !suffix.contains('\\') && suffix != "." && suffix != "..") {
                val directory = recoveryRoot.resolve(suffix).normalize()
                if (directory.parent == recoveryRoot &&
                    !Files.isSymbolicLink(recoveryRoot) &&
                    Files.exists(directory, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(directory) &&
                    Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                ) {
                    val realDir = directory.toRealPath()
                    require(realDir.parent == realRecoveryRoot && realDir.startsWith(realRecoveryRoot)) {
                        "Recovery directory is not a direct child of recoveryRoot"
                    }
                    val descriptor = directory.resolve(RECOVERY_DESCRIPTOR)
                    if (Files.exists(descriptor, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(descriptor)) {
                        Files.deleteIfExists(descriptor)
                    }
                    val children = Files.newDirectoryStream(directory).use { it.toList() }
                    children.forEach { child ->
                        if (Files.exists(child, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(child)) {
                            val realChild = child.toRealPath()
                            if (realChild.startsWith(realDir) && realChild != realDir) {
                                Files.deleteIfExists(child)
                            }
                        }
                    }
                    directory.deleteIfExists()
                }
            }
            workingCopyRecords = workingCopyRecords.filterNot { it.id == recordId }
            publishUnreadableLocked()
        }
    }

    private suspend fun publishUnreadable() = mutex.withLock {
        publishUnreadableLocked()
    }

    private fun publishUnreadableLocked() {
        mutableUnreadable.value = local.unreadableRecords.value + workingCopyRecords
    }

    // ---------------------------------------------------------------- persistence

    /** Persists one complete generation and publishes it. Callers hold [mutex]. */
    private fun putLocked(note: WorkingCopy, publish: Boolean = true) {
        persist(note)
        workingCopies[note.id] = note
        workingCopyIds.add(note.id)
        if (publish) publishLocked()
    }

    private fun removeWorkingCopyLocked(id: NoteId) {
        workingCopies.remove(id)
        workingCopyIds.remove(id)
        metadataPath(id).deleteIfExists()
        contentPath(id).deleteIfExists()
        basePath(id).deleteIfExists()
    }

    private suspend fun publish() = mutex.withLock {
        publishLocked()
    }

    private fun publishLocked() {
        mutableLibrary.value = snapshotLocked()
    }

    private fun snapshotLocked(): LibrarySnapshot {
        val external = workingCopies.values
        val localSnapshot = local.library.value
        val active = ArrayList<NoteSummary>(localSnapshot.active.size + external.size)
        val trash = ArrayList<NoteSummary>(localSnapshot.trash.size)
        for (item in localSnapshot.active) {
            if (item.id !in workingCopies) active.add(item)
        }
        for (item in localSnapshot.trash) {
            if (item.id !in workingCopies) trash.add(item)
        }
        for (copy in external) {
            when (copy.state) {
                NoteState.ACTIVE -> active.add(copy.summary)
                NoteState.TRASHED -> trash.add(copy.summary)
                NoteState.DRAFT -> Unit
            }
        }
        active.sortByDescending(NoteSummary::updatedAt)
        trash.sortByDescending(NoteSummary::updatedAt)
        return LibrarySnapshot(
            active = active,
            trash = trash,
            categories = localSnapshot.categories + retainedCategories,
        )
    }

    private fun persist(note: WorkingCopy) {
        writePropertiesAtomically(metadataPath(note.id), note.toProperties())
        // Schema 1 kept body and base in separate files; the schema 2 record above supersedes them.
        contentPath(note.id).deleteIfExists()
        basePath(note.id).deleteIfExists()
    }

    private fun metadataPath(id: NoteId): Path {
        require(isSafeStorageId(id.value)) { "Invalid working copy id" }
        val resolved = metadataRoot.resolve("${id.value}.properties").normalize()
        require(resolved.startsWith(metadataRoot) && resolved != metadataRoot) {
            "Metadata path left working copy store"
        }
        return resolved
    }

    private fun contentPath(id: NoteId): Path {
        require(isSafeStorageId(id.value)) { "Invalid working copy id" }
        val resolved = contentRoot.resolve("${id.value}.md").normalize()
        require(resolved.startsWith(contentRoot) && resolved != contentRoot) {
            "Content path left working copy store"
        }
        return resolved
    }

    private fun basePath(id: NoteId): Path {
        require(isSafeStorageId(id.value)) { "Invalid working copy id" }
        val resolved = baseRoot.resolve("${id.value}.md").normalize()
        require(resolved.startsWith(baseRoot) && resolved != baseRoot) {
            "Base path left working copy store"
        }
        return resolved
    }

    private fun WorkingCopy.toLocalNote() = toPublic().copy(
        sourceId = LocalSourceId,
        syncState = NoteSyncState.LOCAL_SOURCE,
        readOnly = false,
        attention = null,
        syncFailed = false,
    )

    private data class WriteRequest(val source: Source, val copy: WorkingCopy, val kind: WriteKind, val attempt: WriteAttempt?)

    private sealed interface SyncOutcome {
        data class Upserted(val note: SourceNote) : SyncOutcome
        data object Deleted : SyncOutcome
    }

    private sealed interface Merge {
        data class Merged(val copy: WorkingCopy) : Merge
        data class Conflicted(val copy: WorkingCopy) : Merge
    }

    companion object {
        private const val CATEGORIES_FILE = "categories.tsv"
        private const val RECOVERY_DIRECTORY = "recovery"
        private const val RECOVERY_DESCRIPTOR = "record.kgs-recovery"
        private const val WORKING_COPY_RECORD_PREFIX = "working-copy:"
        private const val MAX_WRITE_ROUNDS = 3
        private const val MAX_ATTEMPTS = 16
        private const val RECHECK_INTERVAL_SECONDS = 30L

        private fun loadRetainedCategories(root: Path, realRoot: Path): Map<SourceId, Set<String>> {
            val file = root.resolve(CATEGORIES_FILE)
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return emptyMap()
            val realFile = runCatching { file.toRealPath() }.getOrNull() ?: return emptyMap()
            if (!realFile.startsWith(realRoot) || realFile == realRoot) return emptyMap()
            return realFile.readText().lineSequence()
                .mapNotNull { line -> line.split('\t', limit = 2).takeIf { it.size == 2 && it[1].isNotBlank() } }
                .groupBy({ SourceId(it[0]) }, { it[1] })
                .mapValues { (_, paths) -> paths.toSet() }
        }

        fun open(
            localRoot: Path,
            workingCopyRoot: Path,
            clock: Clock = Clock.systemUTC(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ConnectedNotesEngine {
            val normalizedWorkingRoot = workingCopyRoot.toAbsolutePath().normalize()
            normalizedWorkingRoot.createDirectories()
            val notesDir = normalizedWorkingRoot.resolve("notes").createDirectories()
            normalizedWorkingRoot.resolve("content").createDirectories()
            normalizedWorkingRoot.resolve("base").createDirectories()
            val realWorkingCopyRoot = normalizedWorkingRoot.toRealPath()
            val realMetadataRoot = notesDir.toRealPath()
            val recoveryDir = normalizedWorkingRoot.resolve(RECOVERY_DIRECTORY)
            val realRecoveryRoot = if (
                !Files.isSymbolicLink(recoveryDir) &&
                Files.isDirectory(recoveryDir, LinkOption.NOFOLLOW_LINKS)
            ) {
                val resolved = recoveryDir.toRealPath()
                if (resolved.startsWith(realWorkingCopyRoot)) resolved else realWorkingCopyRoot.resolve(RECOVERY_DIRECTORY)
            } else {
                realWorkingCopyRoot.resolve(RECOVERY_DIRECTORY)
            }
            val local = LocalNotesEngine.open(localRoot, clock, ioDispatcher)
            val unreadable = mutableListOf<UnreadableRecord>()
            val quarantined = mutableSetOf<NoteId>()
            val loaded = loadWorkingCopies(
                normalizedWorkingRoot,
                realWorkingCopyRoot,
                realMetadataRoot,
                realRecoveryRoot,
                unreadable,
                quarantined,
            ).toMutableMap()
            recoverTransfersAtOpen(local, normalizedWorkingRoot, loaded)
            val loadedCategories = loadRetainedCategories(normalizedWorkingRoot, realWorkingCopyRoot)
            return ConnectedNotesEngine(
                local = local,
                workingCopyRoot = normalizedWorkingRoot,
                realWorkingCopyRoot = realWorkingCopyRoot,
                realRecoveryRoot = realRecoveryRoot,
                clock = clock,
                ioDispatcher = ioDispatcher,
                loadedWorkingCopies = loaded,
                loadedCategories = loadedCategories,
                loadedUnreadable = unreadable.sortedBy { it.id },
                quarantinedIds = quarantined,
            )
        }

        suspend fun openAsync(
            localRoot: Path,
            workingCopyRoot: Path,
            clock: Clock = Clock.systemUTC(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ConnectedNotesEngine = withContext(ioDispatcher) {
            open(localRoot, workingCopyRoot, clock, ioDispatcher)
        }

        /**
         * Settles Local/Working Copy pairs that share a NoteId after an interrupted transfer, before anyone can
         * observe them: a confirmed destination drops its rollback copy; an older version without a marker never
         * silently becomes canonical again.
         */
        private fun recoverTransfersAtOpen(local: LocalNotesEngine, root: Path, loaded: MutableMap<NoteId, WorkingCopy>) {
            var localMutated = false
            loaded.values.toList().forEach { copy ->
                val shadow = local.noteAtOpen(copy.id)
                fun clearMarker() {
                    val cleared = copy.copy(transfer = null)
                    runCatching { writePropertiesAtomically(root.resolve("notes/${copy.id.value}.properties"), cleared.toProperties()) }
                        .onSuccess { loaded[copy.id] = cleared }
                }
                when {
                    copy.transfer == Transfer.TO_EXTERNAL && copy.remoteId.isNotBlank() -> {
                        if (shadow != null && !local.hasAttachmentsAtOpen(copy.id)) {
                            runCatching { local.discardAtOpen(copy.id, publish = false) }
                                .onSuccess { localMutated = true }
                        }
                        if (local.noteAtOpen(copy.id) == null) clearMarker()
                    }
                    copy.transfer == Transfer.TO_EXTERNAL -> Unit // Unconfirmed: keep the rollback copy hidden.
                    copy.transfer == Transfer.TO_LOCAL -> if (shadow == null) clearMarker() // Resolved by the next snapshot.
                    shadow != null -> {
                        // A record from an earlier version. The Working Copy was created from the Local Note (or
                        // vice versa) and edits after that went to the Working Copy, so an identical or older
                        // shadow is redundant. Anything else stays as an independent Local Note.
                        val redundant = !local.hasAttachmentsAtOpen(copy.id) && (
                            (shadow.markdown == copy.markdown && shadow.title == copy.title) || !shadow.updatedAt.isAfter(copy.updatedAt)
                            )
                        runCatching {
                            if (redundant) local.discardAtOpen(copy.id, publish = false) else local.rekeyAtOpen(copy.id, publish = false)
                        }.onSuccess { localMutated = true }
                    }
                }
            }
            if (localMutated) local.publishAfterOpen()
        }

        private fun loadWorkingCopies(
            root: Path,
            realRoot: Path,
            realMetadataRoot: Path,
            realRecoveryRoot: Path,
            unreadable: MutableList<UnreadableRecord>,
            quarantined: MutableSet<NoteId>,
        ): Map<NoteId, WorkingCopy> {
            val metadataRoot = root.resolve("notes")
            val recoveryRoot = root.resolve(RECOVERY_DIRECTORY)
            val loaded = linkedMapOf<NoteId, WorkingCopy>()
            if (!Files.isSymbolicLink(metadataRoot) && Files.isDirectory(metadataRoot, LinkOption.NOFOLLOW_LINKS)) {
                listPropertyRecords(metadataRoot).forEach { path ->
                    try {
                        val copy = readWorkingCopy(root, realRoot, realMetadataRoot, path)
                        if (copy.id in loaded) {
                            throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Duplicate working copy id ${copy.id.value}")
                        }
                        loaded[copy.id] = copy
                    } catch (failure: RecordLoadFailure) {
                        val stem = path.nameWithoutExtension
                        quarantined += NoteId(stem)
                        failure.properties?.getProperty("id")?.let { quarantined += NoteId(it) }
                        unreadable += quarantineWorkingCopy(root, realRoot, realRecoveryRoot, path, failure)
                    }
                }
            }
            if (!Files.isSymbolicLink(recoveryRoot) && Files.isDirectory(recoveryRoot, LinkOption.NOFOLLOW_LINKS)) {
                val recoveryDirs = mutableListOf<Path>()
                Files.newDirectoryStream(recoveryRoot).use { dirs ->
                    for (dir in dirs) {
                        if (!Files.isSymbolicLink(dir) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                            val realDir = runCatching { dir.toRealPath() }.getOrNull()
                            if (realDir != null && realDir.parent == realRecoveryRoot && realDir.startsWith(realRecoveryRoot)) {
                                recoveryDirs.add(dir)
                            }
                        }
                    }
                }
                recoveryDirs.sort()
                recoveryDirs.forEach { directory ->
                    val known = unreadable.any { it.id == WORKING_COPY_RECORD_PREFIX + directory.fileName }
                    if (known) return@forEach
                    val record = readRecoveryRecord(directory, realRecoveryRoot) ?: return@forEach
                    val restored = record.takeIf { it.reason == UnreadableReason.UNSUPPORTED_VERSION }
                        ?.let { restoreSupportedRecord(root, realRoot, realRecoveryRoot, directory, loaded) }
                    if (restored != null) {
                        loaded[restored.id] = restored
                    } else {
                        unreadable += record
                        record.noteId?.let(quarantined::add)
                    }
                }
            }
            return loaded
        }

        /**
         * Moves the evidence of an unreadable Working Copy (byte-identical rename) out of the live store, so a
         * refresh importing the same remote Note cannot overwrite it, and describes it for the recovery inventory.
         */
        private fun quarantineWorkingCopy(
            root: Path,
            realRoot: Path,
            realRecoveryRoot: Path,
            metadataPath: Path,
            failure: RecordLoadFailure,
        ): UnreadableRecord {
            val stem = metadataPath.nameWithoutExtension
            val candidateFiles = buildList {
                add(metadataPath)
                if (isSafeStorageId(stem)) {
                    add(root.resolve("content/$stem.md").normalize())
                    add(root.resolve("base/$stem.md").normalize())
                }
            }
            val sourceFiles = candidateFiles.filter { candidate ->
                !Files.isSymbolicLink(candidate) &&
                    Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS) &&
                    runCatching { candidate.toRealPath().startsWith(realRoot) }.getOrDefault(false)
            }
            val properties = failure.properties
            val hasInlineContent = properties?.getProperty("markdown") != null
            val describe = { files: List<Path>, id: String ->
                UnreadableRecord(
                    id = WORKING_COPY_RECORD_PREFIX + id,
                    kind = UnreadableRecordKind.WORKING_COPY,
                    reason = failure.reason,
                    noteId = NoteId(properties?.getProperty("id") ?: stem),
                    sourceId = properties?.getProperty("sourceId")?.takeIf(String::isNotBlank)?.let(::SourceId),
                    title = properties?.getProperty("title")?.takeIf(String::isNotBlank),
                    detail = "${metadataPath.fileName}: ${failure.message.orEmpty()}",
                    files = files.map { it.toAbsolutePath().toString() },
                    hasContent = hasInlineContent || files.any { it.parent?.fileName?.toString() == "content" || it.fileName.toString() == "content.md" },
                )
            }
            val safeStem = if (isSafeStorageId(stem)) stem else "record"
            val directoryName = "$safeStem-${UUID.randomUUID().toString().take(8)}"
            val recoveryRoot = root.resolve(RECOVERY_DIRECTORY)
            val directory = recoveryRoot.resolve(directoryName).normalize()
            return try {
                require(!Files.isSymbolicLink(recoveryRoot)) { "Recovery directory is a symbolic link" }
                require(directory.parent == recoveryRoot) { "Recovery directory escaped recoveryRoot" }
                directory.createDirectories()
                val realDir = directory.toRealPath()
                require(realDir.parent == realRecoveryRoot && realDir.startsWith(realRecoveryRoot)) {
                    "Recovery directory escaped realRecoveryRoot"
                }
                val moved = sourceFiles.map { file ->
                    val name = when (file.parent.fileName.toString()) {
                        "content" -> "content.md"
                        "base" -> "base.md"
                        else -> file.fileName.toString()
                    }
                    val target = directory.resolve(name)
                    Files.move(file, target)
                    target
                }
                val record = describe(moved, directoryName)
                runCatching { writePropertiesAtomically(directory.resolve(RECOVERY_DESCRIPTOR), record.toProperties()) }
                record
            } catch (_: Exception) {
                // Cannot move it (for example, no permission): list it in place; its id stays quarantined.
                runCatching { directory.deleteIfExists() }
                describe(sourceFiles, "notes/$stem")
            }
        }

        /**
         * A record quarantined only because its schema was newer than this version (for example after a
         * downgrade) returns to the live store once it can be read, unless its identity was reused meanwhile.
         */
        private fun restoreSupportedRecord(
            root: Path,
            realRoot: Path,
            realRecoveryRoot: Path,
            directory: Path,
            loaded: Map<NoteId, WorkingCopy>,
        ): WorkingCopy? {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return null
            val realDir = runCatching { directory.toRealPath() }.getOrNull() ?: return null
            if (realDir.parent != realRecoveryRoot || !realDir.startsWith(realRecoveryRoot)) return null
            val evidence = runCatching { listPropertyRecords(directory) }.getOrNull()?.singleOrNull() ?: return null
            if (Files.isSymbolicLink(evidence)) return null
            val realEvidence = runCatching { evidence.toRealPath() }.getOrNull() ?: return null
            if (!realEvidence.startsWith(realDir)) return null
            val copy = try {
                readWorkingCopy(root, realRoot, realRecoveryRoot, evidence)
            } catch (_: RecordLoadFailure) {
                return null
            }
            val notesRoot = root.resolve("notes")
            val live = notesRoot.resolve("${copy.id.value}.properties").normalize()
            if (!live.startsWith(notesRoot) || live == notesRoot) return null
            if (copy.id in loaded || Files.exists(live, LinkOption.NOFOLLOW_LINKS)) return null
            return runCatching {
                Files.move(evidence, live)
                val descriptor = directory.resolve(RECOVERY_DESCRIPTOR)
                if (!Files.isSymbolicLink(descriptor)) descriptor.deleteIfExists()
                directory.deleteIfExists()
                copy
            }.getOrNull()
        }

        private fun readRecoveryRecord(directory: Path, realRecoveryRoot: Path): UnreadableRecord? {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return null
            val realDir = runCatching { directory.toRealPath() }.getOrNull() ?: return null
            if (realDir.parent != realRecoveryRoot || !realDir.startsWith(realRecoveryRoot)) return null

            fun safeChildFiles(excludeDescriptor: Boolean): List<Path> {
                val result = mutableListOf<Path>()
                Files.newDirectoryStream(directory).use { stream ->
                    for (entry in stream) {
                        if (excludeDescriptor && entry.fileName.toString() == RECOVERY_DESCRIPTOR) continue
                        if (!Files.isSymbolicLink(entry) && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                            val realEntry = runCatching { entry.toRealPath() }.getOrNull()
                            if (realEntry != null && realEntry.startsWith(realDir) && realEntry != realDir) {
                                result.add(entry)
                            }
                        }
                    }
                }
                result.sort()
                return result
            }

            return runCatching {
                val descriptorPath = directory.resolve(RECOVERY_DESCRIPTOR)
                require(!Files.isSymbolicLink(descriptorPath) && Files.isRegularFile(descriptorPath, LinkOption.NOFOLLOW_LINKS))
                val realDescriptor = descriptorPath.toRealPath()
                require(realDescriptor.startsWith(realDir))
                val descriptor = Properties().apply {
                    Files.newBufferedReader(realDescriptor, StandardCharsets.UTF_8).use(::load)
                }
                val files = safeChildFiles(excludeDescriptor = true)
                UnreadableRecord(
                    id = WORKING_COPY_RECORD_PREFIX + directory.fileName,
                    kind = UnreadableRecordKind.WORKING_COPY,
                    reason = UnreadableReason.valueOf(descriptor.getProperty("reason")),
                    noteId = descriptor.getProperty("noteId")?.takeIf(String::isNotBlank)?.let(::NoteId),
                    sourceId = descriptor.getProperty("sourceId")?.takeIf(String::isNotBlank)?.let(::SourceId),
                    title = descriptor.getProperty("title")?.takeIf(String::isNotBlank),
                    detail = descriptor.getProperty("detail").orEmpty(),
                    files = files.map { it.toAbsolutePath().toString() },
                    hasContent = descriptor.getProperty("hasContent", "false").toBoolean(),
                )
            }.getOrElse {
                // Even without our descriptor the preserved files stay discoverable.
                val files = runCatching { safeChildFiles(excludeDescriptor = false) }.getOrDefault(emptyList())
                UnreadableRecord(
                    id = WORKING_COPY_RECORD_PREFIX + directory.fileName,
                    kind = UnreadableRecordKind.WORKING_COPY,
                    reason = UnreadableReason.MALFORMED_METADATA,
                    noteId = null,
                    sourceId = null,
                    title = null,
                    detail = "Preserved files in ${directory.fileName}",
                    files = files.map { it.toAbsolutePath().toString() },
                    hasContent = files.any { it.fileName.toString() == "content.md" },
                )
            }
        }

        private fun UnreadableRecord.toProperties() = Properties().apply {
            setProperty("reason", reason.name)
            setProperty("noteId", noteId?.value.orEmpty())
            setProperty("sourceId", sourceId?.value.orEmpty())
            setProperty("title", title.orEmpty())
            setProperty("detail", detail)
            setProperty("hasContent", hasContent.toString())
        }

        private fun readEvidence(path: Path, expectedRealRoot: Path): String? = runCatching {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
            val real = path.toRealPath()
            if (!real.startsWith(expectedRealRoot) || real == expectedRealRoot) return null
            String(Files.readAllBytes(real), StandardCharsets.UTF_8)
        }.getOrNull()

        private fun readWorkingCopy(
            root: Path,
            realRoot: Path,
            expectedMetadataRealDir: Path,
            metadataPath: Path,
        ): WorkingCopy {
            if (Files.isSymbolicLink(metadataPath) || !Files.isRegularFile(metadataPath, LinkOption.NOFOLLOW_LINKS)) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Metadata file is not a regular file")
            }
            val realMeta = try {
                metadataPath.toRealPath()
            } catch (failure: java.io.IOException) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}")
            }
            if (!realMeta.startsWith(expectedMetadataRealDir) || realMeta == expectedMetadataRealDir) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Metadata file leaves working copy store")
            }
            val properties = Properties()
            try {
                Files.newBufferedReader(realMeta, StandardCharsets.UTF_8).use(properties::load)
            } catch (failure: CharacterCodingException) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Malformed text: ${failure.message.orEmpty()}")
            } catch (failure: java.io.IOException) {
                throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}")
            } catch (failure: IllegalArgumentException) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Unreadable properties: ${failure.message.orEmpty()}")
            }
            val schema = properties.getProperty("schema")?.trim()
            val version = schema?.toIntOrNull()
            if (version == null || version < 1) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "schema=${schema ?: "(missing)"}", properties)
            }
            if (version > ConnectedNotesEngineSchema) {
                throw RecordLoadFailure(UnreadableReason.UNSUPPORTED_VERSION, "schema=$schema", properties)
            }
            val rawId = properties.getProperty("id") ?: metadataPath.nameWithoutExtension
            if (!isSafeStorageId(rawId)) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "Invalid working copy id", properties)
            }
            val id = NoteId(rawId)
            val markdown: String
            val baseMarkdown: String?
            if (version == 1) {
                val contentRoot = root.resolve("content")
                val baseRoot = root.resolve("base")
                val realContentRoot = realRoot.resolve("content")
                val realBaseRoot = realRoot.resolve("base")
                val legacyContent = contentRoot.resolve("${id.value}.md").normalize()
                val legacyBase = baseRoot.resolve("${id.value}.md").normalize()
                if (!legacyContent.startsWith(contentRoot) || legacyContent == contentRoot) {
                    throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "content path leaves store", properties)
                }
                if (Files.isSymbolicLink(legacyContent)) {
                    throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "content/${id.value}.md is a symbolic link", properties)
                }
                if (!Files.exists(legacyContent, LinkOption.NOFOLLOW_LINKS)) {
                    throw RecordLoadFailure(UnreadableReason.MISSING_CONTENT, "content/${id.value}.md is missing", properties)
                }
                if (!Files.isRegularFile(legacyContent, LinkOption.NOFOLLOW_LINKS)) {
                    throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "content/${id.value}.md is not a regular file", properties)
                }
                val realLegacyContent = try {
                    legacyContent.toRealPath()
                } catch (failure: java.io.IOException) {
                    throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", properties)
                }
                if (!realLegacyContent.startsWith(realContentRoot) || realLegacyContent == realContentRoot) {
                    throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "content/${id.value}.md leaves store", properties)
                }
                try {
                    markdown = realLegacyContent.readText()
                    baseMarkdown = if (Files.exists(legacyBase, LinkOption.NOFOLLOW_LINKS)) {
                        if (!legacyBase.startsWith(baseRoot) || Files.isSymbolicLink(legacyBase) || !Files.isRegularFile(legacyBase, LinkOption.NOFOLLOW_LINKS)) {
                            throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "base/${id.value}.md is unsafe", properties)
                        }
                        val realLegacyBase = legacyBase.toRealPath()
                        if (!realLegacyBase.startsWith(realBaseRoot) || realLegacyBase == realBaseRoot) {
                            throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "base/${id.value}.md leaves store", properties)
                        }
                        realLegacyBase.readText()
                    } else null
                } catch (failure: RecordLoadFailure) {
                    throw failure
                } catch (failure: java.io.IOException) {
                    throw RecordLoadFailure(UnreadableReason.INACCESSIBLE, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", properties)
                }
            } else {
                markdown = properties.getProperty("markdown")
                    ?: throw RecordLoadFailure(UnreadableReason.MISSING_CONTENT, "markdown is missing", properties)
                baseMarkdown = properties.getProperty("baseMarkdown")
            }
            return try {
                val stored = NoteSyncState.valueOf(properties.getProperty("syncState", NoteSyncState.SAVED_LOCALLY.name))
                    .let { if (it == NoteSyncState.SYNCING) NoteSyncState.SAVED_LOCALLY else it }
                val title = properties.getProperty("title", DEFAULT_NOTE_TITLE)
                // External Categories are kept verbatim; Local naming rules apply only when moving into Local.
                val category = properties.getProperty("category", "")
                val favorite = properties.getProperty("favorite", "false").toBoolean()
                val attempts: List<WriteAttempt>
                val createKnownRemoteIds: Set<String>?
                if (version == 1) {
                    attempts = listOfNotNull(properties.getProperty("uncertainWriteMarkdownSha256")?.let { hash ->
                        WriteAttempt(
                            kind = if (properties.getProperty("remoteId").isNullOrBlank()) WriteKind.CREATE else WriteKind.UPDATE,
                            title = properties.getProperty("uncertainWriteTitle", ""),
                            category = properties.getProperty("uncertainWriteCategory", ""),
                            favorite = null,
                            markdownSha256 = hash,
                            modifiedEpochSecond = null,
                        )
                    })
                    createKnownRemoteIds = null
                } else {
                    val count = properties.getProperty("attempts", "0").toInt()
                    require(count in 0..MAX_ATTEMPTS) { "attempts=$count is out of range" }
                    attempts = (0 until count).map { WriteAttempt.read(properties, "attempt.$it.") }
                    val topLevelKnown = parseKnownRemoteIds(properties.getProperty("knownRemoteIds"))
                    createKnownRemoteIds = topLevelKnown ?: (0 until count).firstNotNullOfOrNull { idx ->
                        parseKnownRemoteIds(properties.getProperty("attempt.$idx.knownRemoteIds"))
                    }
                }
                // Schema 1 wrote body, base and flags separately. A body that differs from its base was never
                // confirmed, whatever a stale SYNCED flag says.
                val syncState = if (version == 1 && stored == NoteSyncState.SYNCED && markdown != (baseMarkdown ?: "")) {
                    NoteSyncState.SAVED_LOCALLY
                } else stored
                val dedupedBaseMarkdown = if (baseMarkdown == markdown) markdown else baseMarkdown
                val base = if (version == 1) {
                    if (syncState == NoteSyncState.SYNCED) SyncBase(markdown, title, category, favorite)
                    else SyncBase(dedupedBaseMarkdown, null, null, null)
                } else {
                    val rawBaseTitle = properties.getProperty("baseTitle")
                    val rawBaseCategory = properties.getProperty("baseCategory")
                    SyncBase(
                        dedupedBaseMarkdown,
                        if (rawBaseTitle == title) title else rawBaseTitle,
                        if (rawBaseCategory == category) category else rawBaseCategory,
                        properties.getProperty("baseFavorite")?.toBoolean(),
                    )
                }
                WorkingCopy(
                    id = id,
                    sourceId = SourceId(requireNotNull(properties.getProperty("sourceId")) { "sourceId is missing" }),
                    remoteId = properties.getProperty("remoteId", ""),
                    revision = properties.getProperty("revision", ""),
                    title = title,
                    markdown = markdown,
                    category = category,
                    favorite = favorite,
                    pinned = properties.getProperty("pinned", "false").toBoolean(),
                    state = NoteState.valueOf(properties.getProperty("state", NoteState.ACTIVE.name)),
                    createdAt = Instant.parse(properties.getProperty("createdAt")),
                    updatedAt = Instant.parse(properties.getProperty("updatedAt")),
                    trashedAt = properties.getProperty("trashedAt").takeUnless(String?::isNullOrBlank)?.let(Instant::parse),
                    titleFixed = properties.getProperty("titleFixed", "true").toBoolean(),
                    readOnly = properties.getProperty("readOnly", "false").toBoolean(),
                    syncState = syncState,
                    base = base,
                    pendingRemoteDeletion = properties.getProperty("pendingRemoteDeletion", "false").toBoolean(),
                    syncFailed = properties.getProperty("syncFailed", "false").toBoolean(),
                    attempts = attempts,
                    createKnownRemoteIds = createKnownRemoteIds,
                    problem = properties.getProperty("problem")?.takeIf(String::isNotBlank)?.let(NoteAttention::valueOf),
                    contentUnavailable = properties.getProperty("contentUnavailable", "false").toBoolean(),
                    transfer = properties.getProperty("transfer")?.takeIf(String::isNotBlank)?.let(Transfer::valueOf),
                )
            } catch (failure: RecordLoadFailure) {
                throw failure
            } catch (failure: Exception) {
                throw RecordLoadFailure(UnreadableReason.MALFORMED_METADATA, "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}", properties)
            }
        }

        private fun parseKnownRemoteIds(raw: String?): Set<String>? =
            raw?.split('\n')?.filter(String::isNotEmpty)?.toSet()

        private fun stableWorkingCopyId(sourceId: SourceId, remoteId: String): NoteId = NoteId(
            UUID.nameUUIDFromBytes(
                "${sourceId.value}\n$remoteId".toByteArray(StandardCharsets.UTF_8),
            ).toString(),
        )

        private fun normalizeCategory(value: String): String = value
            .replace('\\', '/')
            .split('/')
            .map(String::trim)
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { part ->
                part.replace(InvalidFilenameChars, " ")
                    .replace(WhitespaceRun, " ")
                    .trim(' ', '.')
            }
            .filter(String::isNotBlank)
            .joinToString("/")
    }
}

private enum class WriteKind { CREATE, UPDATE, DELETE, FAVORITE }

/** Which side holds the authoritative copy while an ownership transfer is unfinished. */
private enum class Transfer {
    /** Moving Local → external: the Working Copy is authoritative; the Local Note is a hidden rollback copy until confirmed. */
    TO_EXTERNAL,
    /** Moving external → Local: the Working Copy stays authoritative until the remote deletion is confirmed. */
    TO_LOCAL,
}

/** The last state confirmed by the Source; null fields are unknown (records from schema 1). */
private data class SyncBase(
    val markdown: String?,
    val title: String?,
    val category: String?,
    val favorite: Boolean?,
) {
    companion object {
        val NONE = SyncBase(null, null, null, null)
    }
}

private fun NoteSyncState.afterLocalEdit() =
    if (this == NoteSyncState.NEEDS_ATTENTION) NoteSyncState.NEEDS_ATTENTION else NoteSyncState.SAVED_LOCALLY

private fun NoteSyncState.settledAfterSync() = if (this == NoteSyncState.SYNCING) NoteSyncState.SAVED_LOCALLY else this

private data class WorkingCopy(
    val id: NoteId,
    val sourceId: SourceId,
    val remoteId: String,
    val revision: String,
    val title: String,
    val markdown: String,
    val category: String,
    val favorite: Boolean,
    val state: NoteState,
    val createdAt: Instant,
    val updatedAt: Instant,
    val trashedAt: Instant?,
    val titleFixed: Boolean,
    val readOnly: Boolean,
    val syncState: NoteSyncState,
    val base: SyncBase,
    val pendingRemoteDeletion: Boolean,
    val pinned: Boolean = false,
    val syncFailed: Boolean = false,
    /** Writes issued since the last confirmed Source state whose responses are unconfirmed. */
    val attempts: List<WriteAttempt> = emptyList(),
    /** For pending creates: remote Notes that already existed before the create was issued. */
    val createKnownRemoteIds: Set<String>? = null,
    /** A recorded reason this Note needs the user; nothing was overwritten. */
    val problem: NoteAttention? = null,
    /** The Source last reported a body read error; the cached body is kept and writes pause. */
    val contentUnavailable: Boolean = false,
    val transfer: Transfer? = null,
) {
    fun hasCreateAttempts() = attempts.any { it.kind == WriteKind.CREATE }

    fun hasNonFavoriteChanges() = markdown != base.markdown || title != base.title || category != base.category ||
        pendingRemoteDeletion

    fun hasLocalChanges() = hasNonFavoriteChanges() || favorite != base.favorite || remoteId.isBlank()

    fun needsWrite() = syncState != NoteSyncState.SYNCED

    fun isCleanImport() = syncState == NoteSyncState.SYNCED && problem == null && attempts.isEmpty() && transfer == null &&
        !hasLocalChanges() && state == NoteState.ACTIVE

    fun isSettled() = syncState == NoteSyncState.SYNCED && !pendingRemoteDeletion && transfer == null &&
        attempts.isEmpty() && problem == null

    /** Nothing of this Note can still exist remotely as far as the Source confirmed. */
    fun isConfirmedAbsentRemotely() = remoteId.isBlank() && !pendingRemoteDeletion && !hasCreateAttempts() &&
        problem != NoteAttention.UNCERTAIN_CREATE

    val attention: NoteAttention? = problem
        ?: NoteAttention.TRANSFER_PENDING.takeIf { transfer == Transfer.TO_EXTERNAL && remoteId.isBlank() }
        ?: NoteAttention.REMOTE_CONTENT_UNAVAILABLE.takeIf { contentUnavailable }
        ?: NoteAttention.READ_ONLY_CHANGES.takeIf { readOnly && remoteId.isNotBlank() && hasNonFavoriteChanges() }

    val summary: NoteSummary = run {
        val (preview, snippet) = notePreviewAndSnippet(markdown, title)
        NoteSummary(
            id = id,
            sourceId = sourceId,
            syncState = syncState,
            title = title,
            snippet = snippet,
            previewMarkdown = preview,
            category = category,
            favorite = favorite,
            pinned = pinned,
            createdAt = createdAt,
            updatedAt = updatedAt,
            syncFailed = syncFailed,
            readOnly = readOnly,
            attention = attention,
        )
    }

    fun toPublic() = Note(
        id = id,
        sourceId = sourceId,
        syncState = syncState,
        title = title,
        markdown = markdown,
        category = category,
        favorite = favorite,
        pinned = pinned,
        state = state,
        createdAt = createdAt,
        updatedAt = updatedAt,
        trashedAt = trashedAt,
        syncFailed = syncFailed,
        readOnly = readOnly,
        attention = attention,
    )

    fun toSourceDraft() = SourceNoteDraft(
        title = title,
        markdown = markdown,
        category = category,
        favorite = favorite,
        modifiedAt = updatedAt,
    )

    fun toProperties() = Properties().apply {
        setProperty("schema", ConnectedNotesEngineSchema.toString())
        setProperty("id", id.value)
        setProperty("sourceId", sourceId.value)
        setProperty("remoteId", remoteId)
        setProperty("revision", revision)
        setProperty("title", title)
        setProperty("markdown", markdown)
        setProperty("category", category)
        setProperty("favorite", favorite.toString())
        setProperty("pinned", pinned.toString())
        setProperty("state", state.name)
        setProperty("createdAt", createdAt.toString())
        setProperty("updatedAt", updatedAt.toString())
        setProperty("trashedAt", trashedAt?.toString().orEmpty())
        setProperty("titleFixed", titleFixed.toString())
        setProperty("readOnly", readOnly.toString())
        setProperty("syncState", syncState.name)
        setProperty("pendingRemoteDeletion", pendingRemoteDeletion.toString())
        setProperty("syncFailed", syncFailed.toString())
        base.markdown?.let { setProperty("baseMarkdown", it) }
        base.title?.let { setProperty("baseTitle", it) }
        base.category?.let { setProperty("baseCategory", it) }
        base.favorite?.let { setProperty("baseFavorite", it.toString()) }
        problem?.let { setProperty("problem", it.name) }
        setProperty("contentUnavailable", contentUnavailable.toString())
        transfer?.let { setProperty("transfer", it.name) }
        createKnownRemoteIds?.let { setProperty("knownRemoteIds", it.joinToString("\n")) }
        setProperty("attempts", attempts.size.toString())
        attempts.forEachIndexed { index, attempt -> attempt.write(this, "attempt.$index.") }
    }

    companion object {
        fun fromRemote(id: NoteId, sourceId: SourceId, remote: SourceNote) = WorkingCopy(
            id = id,
            sourceId = sourceId,
            remoteId = remote.remoteId,
            revision = remote.revision,
            title = remote.title,
            markdown = remote.markdown,
            category = remote.category,
            favorite = remote.favorite,
            state = NoteState.ACTIVE,
            createdAt = remote.modifiedAt,
            updatedAt = remote.modifiedAt,
            trashedAt = null,
            titleFixed = true,
            readOnly = remote.readOnly,
            syncState = NoteSyncState.SYNCED,
            base = SyncBase(remote.markdown, remote.title, remote.category, remote.favorite),
            pendingRemoteDeletion = false,
        )

        /** A remote Note first seen while its body cannot be read: listed, but nothing is adopted as a base. */
        fun placeholder(id: NoteId, sourceId: SourceId, remote: SourceNote) = fromRemote(id, sourceId, remote).copy(
            revision = "",
            markdown = "",
            readOnly = false,
            base = SyncBase("", remote.title, remote.category, remote.favorite),
            contentUnavailable = true,
        )
    }
}

private const val ConnectedNotesEngineSchema = 2

/** What one issued write sent; null fields were not part of it. */
private data class WriteAttempt(
    val kind: WriteKind,
    val title: String?,
    val category: String?,
    val favorite: Boolean?,
    val markdownSha256: String?,
    val modifiedEpochSecond: Long?,
) {
    /** The whole payload is present in [remote]; Sources may rename a create to keep titles unique ("Title (2)"). */
    fun matches(remote: SourceNote): Boolean {
        if (remote.contentUnavailable) return false
        if (category != null && remote.category != category) return false
        if (favorite != null && remote.favorite != favorite) return false
        if (title != null && !titleMatches(title, remote.title)) return false
        return markdownSha256 == null || sha256Hex(remote.markdown) == markdownSha256
    }

    fun write(properties: Properties, prefix: String) {
        properties.setProperty(prefix + "kind", kind.name)
        title?.let { properties.setProperty(prefix + "title", it) }
        category?.let { properties.setProperty(prefix + "category", it) }
        favorite?.let { properties.setProperty(prefix + "favorite", it.toString()) }
        markdownSha256?.let { properties.setProperty(prefix + "markdownSha256", it) }
        modifiedEpochSecond?.let { properties.setProperty(prefix + "modified", it.toString()) }
    }

    companion object {
        fun of(copy: WorkingCopy, kind: WriteKind) = WriteAttempt(
            kind = kind,
            title = copy.title,
            category = copy.category,
            favorite = copy.favorite,
            markdownSha256 = sha256Hex(copy.markdown),
            modifiedEpochSecond = copy.updatedAt.epochSecond,
        )

        fun favoriteOnly(favorite: Boolean) = WriteAttempt(WriteKind.FAVORITE, null, null, favorite, null, null)

        fun read(properties: Properties, prefix: String) = WriteAttempt(
            kind = WriteKind.valueOf(properties.getProperty(prefix + "kind")),
            title = properties.getProperty(prefix + "title"),
            category = properties.getProperty(prefix + "category"),
            favorite = properties.getProperty(prefix + "favorite")?.toBoolean(),
            markdownSha256 = properties.getProperty(prefix + "markdownSha256"),
            modifiedEpochSecond = properties.getProperty(prefix + "modified")?.toLong(),
        )
    }
}
