package com.kgs.notes.engine

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.jupiter.api.io.TempDir

class EngineHardeningTest {
    @TempDir
    lateinit var root: Path

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)

    private val localRoot get() = root.resolve("local")
    private val workingRoot get() = root.resolve("working")

    // ------------------------------------------------------------------ scoped attachments

    @Test
    fun `scoped attachment access enforces Note ownership and exposes stored mediaType`() = runBlocking {
        val engine: NotesEngine = ConnectedNotesEngine.open(localRoot, workingRoot)
        val noteA = engine.createDraft()
        engine.updateContent(noteA, "Note A")
        val noteB = engine.createDraft()
        engine.updateContent(noteB, "Note B")

        val att = engine.importManagedAttachment(
            noteA,
            AttachmentImport("diagram.png", "image/png") { ByteArrayInputStream(png) },
        )

        assertContentEquals(png, assertNotNull(engine.openManagedAttachment(noteA, att.id)).use { it.readBytes() })
        assertEquals("image/png", engine.managedAttachmentMediaType(noteA, att.id))
        assertContentEquals(png, assertNotNull(engine.openManagedAttachment(att.id)).use { it.readBytes() })

        assertNull(engine.openManagedAttachment(noteB, att.id))
        assertNull(engine.managedAttachmentMediaType(noteB, att.id))
        assertNull(engine.openManagedAttachment(NoteId("missing-note"), att.id))
        assertNull(engine.managedAttachmentMediaType(NoteId("missing-note"), att.id))
    }

    @Test
    fun `Working Copies and hidden Local rollback shadows deny attachment access`() = runBlocking {
        val source = FakeSource(
            SourceId("cloud"),
            listOf(SourceNote("1", "r0", "Remote", "Remote body", "", false, Instant.EPOCH, false)),
        )
        val engine = ConnectedNotesEngine.open(localRoot, workingRoot).also {
            it.attachSource(source)
            it.refreshSources()
        }
        val remoteWorkingCopyId = engine.library.value.active.single().id

        val localId = engine.createDraft()
        engine.updateContent(localId, "Has attachment")
        engine.close(localId)
        val att = engine.importManagedAttachment(
            localId,
            AttachmentImport("photo.png", "image/png") { ByteArrayInputStream(png) },
        )

        // Unrelated Working Copy cannot access a Local Note's attachment.
        assertNull(engine.openManagedAttachment(remoteWorkingCopyId, att.id))
        assertNull(engine.managedAttachmentMediaType(remoteWorkingCopyId, att.id))

        // Simulate a hidden Local rollback shadow with attachments behind a Working Copy sharing the same NoteId.
        val wcProperties = Properties().apply {
            setProperty("schema", "2")
            setProperty("id", localId.value)
            setProperty("sourceId", source.descriptor.id.value)
            setProperty("remoteId", "99")
            setProperty("revision", "r1")
            setProperty("title", "Has attachment")
            setProperty("markdown", "Has attachment")
            setProperty("category", "")
            setProperty("favorite", "false")
            setProperty("pinned", "false")
            setProperty("state", NoteState.ACTIVE.name)
            setProperty("createdAt", "2026-08-24T08:00:00Z")
            setProperty("updatedAt", "2026-08-24T08:00:00Z")
            setProperty("trashedAt", "")
            setProperty("titleFixed", "true")
            setProperty("readOnly", "false")
            setProperty("syncState", NoteSyncState.SYNCED.name)
            setProperty("pendingRemoteDeletion", "false")
            setProperty("syncFailed", "false")
            setProperty("baseMarkdown", "Has attachment")
            setProperty("baseTitle", "Has attachment")
            setProperty("baseCategory", "")
            setProperty("baseFavorite", "false")
            setProperty("contentUnavailable", "false")
            setProperty("transfer", "TO_EXTERNAL")
            setProperty("attempts", "0")
        }
        writePropertiesAtomically(workingRoot.resolve("notes/${localId.value}.properties"), wcProperties)

        val reopened = ConnectedNotesEngine.open(localRoot, workingRoot)
        assertEquals(source.descriptor.id, assertNotNull(reopened.note(localId)).sourceId)
        assertTrue(reopened.managedAttachments(localId).isEmpty())
        assertNull(reopened.openManagedAttachment(att.id))
        assertNull(reopened.openManagedAttachment(localId, att.id))
        assertNull(reopened.managedAttachmentMediaType(localId, att.id))
    }

    // ------------------------------------------------------------------ path traversal, vault escape & symlinks

    @Test
    fun `path traversal in Local and Working Copy ids is quarantined without escaping storage`() = runBlocking {
        val outside = root.resolve("outside-secret.md")
        outside.writeText("TOP SECRET")

        Files.createDirectories(localRoot.resolve(".kgs/notes"))
        Files.createDirectories(workingRoot.resolve("notes"))

        localRoot.resolve(".kgs/notes/evil-local.properties").writeText(
            """
            schema=1
            id=../../outside-secret
            title=Evil
            category=
            favorite=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            titleFixed=true
            relativePath=../../outside-secret.md
            """.trimIndent(),
        )
        workingRoot.resolve("notes/evil-wc.properties").writeText(
            """
            schema=2
            id=../../outside-secret
            sourceId=cloud
            remoteId=1
            revision=r1
            title=Evil WC
            markdown=Evil body
            category=
            favorite=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            titleFixed=true
            readOnly=false
            syncState=SAVED_LOCALLY
            pendingRemoteDeletion=false
            attempts=0
            """.trimIndent(),
        )

        val engine = ConnectedNotesEngine.open(localRoot, workingRoot)
        assertTrue(engine.library.value.active.isEmpty())
        assertEquals(2, engine.unreadableRecords.value.size)

        val localRecord = engine.unreadableRecords.value.single { it.kind == UnreadableRecordKind.LOCAL_NOTE }
        val wcRecord = engine.unreadableRecords.value.single { it.kind == UnreadableRecordKind.WORKING_COPY }
        assertEquals(UnreadableReason.MALFORMED_METADATA, localRecord.reason)
        assertEquals(UnreadableReason.MALFORMED_METADATA, wcRecord.reason)
        assertFalse(localRecord.hasContent)
        assertTrue(localRecord.files.none { it.contains("outside-secret.md") })

        engine.discardUnreadableRecord(localRecord.id)
        engine.discardUnreadableRecord(wcRecord.id)
        assertTrue(engine.unreadableRecords.value.isEmpty())
        assertTrue(outside.exists())
        assertEquals("TOP SECRET", outside.readText())
    }

    @Test
    fun `attachment vault escape via relativePath is rejected and never reads outside files`() = runBlocking {
        val outside = root.resolve("secret.md")
        outside.writeText("OUTSIDE SECRET")

        val initial = LocalNotesEngine.open(localRoot)
        val noteId = initial.createDraft()
        initial.updateContent(noteId, "# Private note\n\nSensitive body")
        initial.close(noteId)

        localRoot.resolve(".kgs/attachments/escape-note.properties").writeText(
            """
            schema=1
            id=escape-note
            noteId=${noteId.value}
            displayName=stolen.md
            mediaType=text/plain
            relativePath=Private note.md
            createdAt=2026-08-24T08:00:00Z
            """.trimIndent(),
        )
        localRoot.resolve(".kgs/attachments/escape-parent.properties").writeText(
            """
            schema=1
            id=escape-parent
            noteId=${noteId.value}
            displayName=outside.md
            mediaType=text/plain
            relativePath=../secret.md
            createdAt=2026-08-24T08:00:00Z
            """.trimIndent(),
        )

        val reopened = LocalNotesEngine.open(localRoot)
        assertNull(reopened.openManagedAttachment(AttachmentId("escape-note")))
        assertNull(reopened.openManagedAttachment(noteId, AttachmentId("escape-note")))
        assertNull(reopened.managedAttachmentMediaType(noteId, AttachmentId("escape-note")))
        assertNull(reopened.openManagedAttachment(AttachmentId("escape-parent")))
        assertTrue(reopened.managedAttachments(noteId).isEmpty())

        assertEquals(2, reopened.unreadableRecords.value.size)
        reopened.unreadableRecords.value.forEach { record ->
            assertEquals(UnreadableRecordKind.LOCAL_ATTACHMENT, record.kind)
            assertEquals(UnreadableReason.MALFORMED_METADATA, record.reason)
            assertFalse(record.hasContent)
            reopened.discardUnreadableRecord(record.id)
        }
        assertEquals("# Private note\n\nSensitive body", assertNotNull(reopened.note(noteId)).markdown)
        assertTrue(localRoot.resolve("Private note.md").exists())
        assertTrue(outside.exists())
        assertEquals("OUTSIDE SECRET", outside.readText())
    }

    @Test
    fun `symlinks in Local notes, Attachment Vault, and Working Copy store are blocked`() = runBlocking {
        val outside = root.resolve("outside-target.txt")
        outside.writeText("DO NOT LEAK")

        val engine = ConnectedNotesEngine.open(localRoot, workingRoot)
        val noteWithSymBody = engine.createDraft()
        engine.updateContent(noteWithSymBody, "Symlink note")
        engine.close(noteWithSymBody)

        val noteWithSymAtt = engine.createDraft()
        engine.updateContent(noteWithSymAtt, "Attachment host")
        engine.close(noteWithSymAtt)
        val att = engine.importManagedAttachment(
            noteWithSymAtt,
            AttachmentImport("a.png", "image/png") { ByteArrayInputStream(png) },
        )

        // Replace live attachment with a symlink while the engine is open -> runtime open must refuse it.
        val attFile = Files.list(localRoot.resolve(".kgs-notes-attachments/${noteWithSymAtt.value}")).use { s ->
            s.iterator().asSequence().single()
        }
        Files.delete(attFile)
        Files.createSymbolicLink(attFile, outside)
        assertNull(engine.openManagedAttachment(att.id))
        assertNull(engine.openManagedAttachment(noteWithSymAtt, att.id))

        // Replace note body file with a symlink to outside.
        val noteFile = localRoot.resolve("Symlink note.md")
        Files.delete(noteFile)
        Files.createSymbolicLink(noteFile, outside)

        // Schema-1 Working Copy pointing at a symlink in working/content.
        val wcId = "wc-symlink-test"
        workingRoot.resolve("notes/$wcId.properties").writeText(
            """
            schema=1
            id=$wcId
            sourceId=cloud
            remoteId=1
            revision=r1
            title=Sym WC
            category=
            favorite=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            syncState=SAVED_LOCALLY
            """.trimIndent(),
        )
        Files.createSymbolicLink(workingRoot.resolve("content/$wcId.md"), outside)

        val reopened = ConnectedNotesEngine.open(localRoot, workingRoot)
        assertNull(reopened.note(noteWithSymBody))
        assertNull(reopened.note(NoteId(wcId)))
        assertNull(reopened.openManagedAttachment(att.id))
        assertNull(reopened.openManagedAttachment(noteWithSymAtt, att.id))

        assertEquals(3, reopened.unreadableRecords.value.size)
        reopened.unreadableRecords.value.forEach { record ->
            assertEquals(UnreadableReason.MALFORMED_METADATA, record.reason)
            assertFalse(record.hasContent)
            val rescued = reopened.rescueUnreadableRecord(record.id)
            assertFalse(assertNotNull(reopened.note(rescued)).markdown.contains("DO NOT LEAK"))
            reopened.discardUnreadableRecord(record.id)
        }
        assertTrue(outside.exists())
        assertEquals("DO NOT LEAK", outside.readText())
    }

    @Test
    fun `discarding corrupt or duplicate records preserves healthy Note files`() = runBlocking {
        val engine = LocalNotesEngine.open(localRoot)
        val healthyId = engine.createDraft()
        engine.updateContent(healthyId, "Healthy content")
        engine.close(healthyId)

        // Corrupt metadata pointing to healthy note's content file.
        localRoot.resolve(".kgs/notes/corrupt-ref.properties").writeText(
            """
            schema=1
            id=corrupt-ref
            title=Corrupt
            category=
            favorite=false
            state=INVALID_STATE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            titleFixed=true
            relativePath=Healthy content.md
            """.trimIndent(),
        )
        // Duplicate ID metadata file sorting after healthyId.properties.
        localRoot.resolve(".kgs/notes/zzzz-duplicate.properties").writeText(
            """
            schema=1
            id=${healthyId.value}
            title=Duplicate
            category=
            favorite=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            titleFixed=true
            relativePath=Healthy content.md
            """.trimIndent(),
        )
        // Hostile record targeting internal metadata directory.
        localRoot.resolve(".kgs/notes/internal-target.properties").writeText(
            """
            schema=1
            id=internal-target
            title=Internal
            category=
            favorite=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            titleFixed=true
            relativePath=.kgs/notes/${healthyId.value}.properties
            """.trimIndent(),
        )

        val reopened = LocalNotesEngine.open(localRoot)
        assertEquals("Healthy content", assertNotNull(reopened.note(healthyId)).markdown)
        assertEquals(3, reopened.unreadableRecords.value.size)
        reopened.unreadableRecords.value.forEach { record ->
            assertEquals(UnreadableReason.MALFORMED_METADATA, record.reason)
            assertFalse(record.hasContent)
            assertTrue(record.files.none { Paths.get(it).fileName.toString() == "Healthy content.md" })
            assertTrue(record.files.none { Paths.get(it).fileName.toString() == "${healthyId.value}.properties" })
            reopened.discardUnreadableRecord(record.id)
        }

        val afterDiscard = LocalNotesEngine.open(localRoot)
        assertTrue(afterDiscard.unreadableRecords.value.isEmpty())
        assertEquals("Healthy content", assertNotNull(afterDiscard.note(healthyId)).markdown)
        assertTrue(localRoot.resolve("Healthy content.md").exists())
        assertTrue(localRoot.resolve(".kgs/notes/${healthyId.value}.properties").exists())
    }

    @Test
    fun `corrupted Working Copy with huge attempts count is quarantined without OOM`() = runBlocking {
        Files.createDirectories(workingRoot.resolve("notes"))
        workingRoot.resolve("notes/huge-attempts.properties").writeText(
            """
            schema=2
            id=huge-attempts
            sourceId=cloud
            remoteId=
            revision=
            title=Huge attempts
            markdown=Body text
            category=
            favorite=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            titleFixed=true
            readOnly=false
            syncState=SAVED_LOCALLY
            pendingRemoteDeletion=false
            attempts=2147483647
            """.trimIndent(),
        )

        val engine = ConnectedNotesEngine.open(localRoot, workingRoot)
        assertNull(engine.note(NoteId("huge-attempts")))
        val record = engine.unreadableRecords.value.single()
        assertEquals(UnreadableRecordKind.WORKING_COPY, record.kind)
        assertEquals(UnreadableReason.MALFORMED_METADATA, record.reason)
        assertFalse(workingRoot.resolve("notes/huge-attempts.properties").exists())
    }

    // ------------------------------------------------------------------ filename byte bounds & preview bounds

    @Test
    fun `80-character CJK and emoji titles save and reopen without ENAMETOOLONG`() = runBlocking {
        val cjkTitle = "漢".repeat(80)
        val emojiTitle = "🌿".repeat(80)

        val engine = LocalNotesEngine.open(localRoot)
        val cjkId = engine.createDraft()
        engine.updateContent(cjkId, "$cjkTitle\n\nCJK body")
        engine.close(cjkId)

        val emojiId1 = engine.createDraft()
        engine.updateContent(emojiId1, "$emojiTitle\n\nEmoji body 1")
        engine.close(emojiId1)

        val emojiId2 = engine.createDraft()
        engine.updateContent(emojiId2, "$emojiTitle\n\nEmoji body 2")
        engine.close(emojiId2)

        val mdFiles = Files.list(localRoot).use { s ->
            s.iterator().asSequence().filter { it.extension == "md" }.toList()
        }
        assertEquals(3, mdFiles.size)
        mdFiles.forEach { file ->
            assertTrue(file.fileName.toString().toByteArray(StandardCharsets.UTF_8).size <= 255)
        }

        val reopened = LocalNotesEngine.open(localRoot)
        assertEquals(cjkTitle, assertNotNull(reopened.note(cjkId)).title)
        assertEquals("$cjkTitle\n\nCJK body", assertNotNull(reopened.note(cjkId)).markdown)
        assertEquals(emojiTitle, assertNotNull(reopened.note(emojiId1)).title)
        assertEquals("$emojiTitle\n\nEmoji body 1", assertNotNull(reopened.note(emojiId1)).markdown)
        assertEquals(emojiTitle, assertNotNull(reopened.note(emojiId2)).title)
        assertEquals("$emojiTitle\n\nEmoji body 2", assertNotNull(reopened.note(emojiId2)).markdown)
    }

    @Test
    fun `single-pass preview and snippet bound huge lines cleanly`() = runBlocking {
        val engine = LocalNotesEngine.open(localRoot)
        val id = engine.createDraft()
        val hugeFirstLine = "a".repeat(200_000)
        engine.updateContent(id, "$hugeFirstLine\n<u>**Second** line</u>\nThird line")
        val summary = engine.library.value.active.single()
        assertEquals(4096, summary.previewMarkdown.length)
        assertEquals("Second line", summary.snippet)
    }

    // ------------------------------------------------------------------ concurrency & dispatcher

    @Test
    fun `concurrent local edits, refreshes, and moves complete without CME or lost edits`() = runBlocking {
        val initialRemote = (1..15).map { i ->
            SourceNote(
                remoteId = "r-$i",
                revision = "rev-0",
                title = "Remote $i",
                markdown = "Remote body $i",
                category = "Cloud",
                favorite = false,
                modifiedAt = Instant.parse("2026-08-24T08:00:00Z"),
                readOnly = false,
            )
        }
        val source = ThreadSafeSource(SourceId("cloud"), initialRemote)
        val engine = ConnectedNotesEngine.open(localRoot, workingRoot).also {
            it.attachSource(source)
            it.refreshSources()
        }

        val localIds = (1..8).map { i ->
            val id = engine.createDraft(category = "Local")
            engine.updateContent(id, "Local $i initial")
            engine.close(id)
            id
        }
        val moveIds = (1..4).map { i ->
            val id = engine.createDraft()
            engine.updateContent(id, "Moving note $i")
            engine.close(id)
            id
        }

        coroutineScope {
            val editJobs = localIds.mapIndexed { idx, id ->
                async(Dispatchers.Default) {
                    repeat(15) { step ->
                        engine.updateContent(id, "Local $idx step $step")
                        if (step % 5 == 0) engine.toggleFavorite(id)
                        assertNotNull(engine.note(id))
                        assertTrue(engine.library.value.active.isNotEmpty())
                    }
                }
            }
            val refreshJob = async(Dispatchers.Default) {
                repeat(12) { round ->
                    source.editRemotely("r-${(round % 15) + 1}") { it.copy(markdown = "Remote updated $round") }
                    engine.refreshSources()
                }
            }
            val moveJobs = moveIds.map { id ->
                async(Dispatchers.Default) {
                    engine.moveToSource(id, source.descriptor.id)
                }
            }
            editJobs.awaitAll()
            refreshJob.await()
            moveJobs.awaitAll()
        }

        localIds.forEachIndexed { idx, id ->
            val note = assertNotNull(engine.note(id))
            assertEquals(LocalSourceId, note.sourceId)
            assertEquals("Local $idx step 14", note.markdown)
        }
        moveIds.forEachIndexed { idx, id ->
            val note = assertNotNull(engine.note(id))
            assertEquals(source.descriptor.id, note.sourceId)
            assertEquals("Moving note ${idx + 1}", note.markdown)
        }

        val reopened = ConnectedNotesEngine.open(localRoot, workingRoot)
        assertTrue(reopened.unreadableRecords.value.isEmpty())
        assertEquals(15 + localIds.size + moveIds.size, reopened.library.value.active.size)
    }

    @Test
    fun `disk mutations and attachment streaming run on configured ioDispatcher without holding mutex`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "kgs-test-io") }
        val baseDispatcher = executor.asCoroutineDispatcher()
        val dispatches = AtomicInteger(0)
        val ioDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                baseDispatcher.dispatch(context, block)
            }
        }
        try {
            val callerThread = Thread.currentThread().name
            val engine = ConnectedNotesEngine.openAsync(localRoot, workingRoot, ioDispatcher = ioDispatcher)
            assertTrue(dispatches.get() >= 1)

            val beforeWrites = dispatches.get()
            val noteA = engine.createDraft()
            engine.updateContent(noteA, "Note A")
            val noteB = engine.createDraft()
            engine.updateContent(noteB, "Note B")
            assertTrue(dispatches.get() >= beforeWrites + 4)

            val streamThread = AtomicReference<String>()
            val streamStarted = CompletableDeferred<Unit>()
            val releaseStream = CountDownLatch(1)

            val importJob = async {
                engine.importManagedAttachment(
                    noteA,
                    AttachmentImport("slow.png", "image/png") {
                        streamThread.set(Thread.currentThread().name)
                        streamStarted.complete(Unit)
                        assertTrue(releaseStream.await(5, TimeUnit.SECONDS))
                        ByteArrayInputStream(png)
                    },
                )
            }

            streamStarted.await()
            assertTrue(streamThread.get().startsWith("kgs-test-io"))
            assertTrue(streamThread.get() != callerThread)

            // Engine mutex must stay unblocked while attachment bytes stream on ioDispatcher.
            assertEquals("Note B", assertNotNull(engine.note(noteB)).markdown)
            releaseStream.countDown()

            val imported = importJob.await()
            assertContentEquals(png, assertNotNull(engine.openManagedAttachment(noteA, imported.id)).use { it.readBytes() })
        } finally {
            baseDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `KeyedMutex serializes per key and evicts entries after completion and cancellation`() = runBlocking {
        val keyed = KeyedMutex<String>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val holder = launch(Dispatchers.Default) {
            keyed.withLock("k1") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val waiter = launch(Dispatchers.Default) {
            keyed.withLock("k1") {}
        }
        Thread.sleep(20)
        waiter.cancel(CancellationException("cancelled"))
        waiter.join()
        release.complete(Unit)
        holder.join()

        val counters = IntArray(8)
        coroutineScope {
            (0 until 64).map { i ->
                async(Dispatchers.Default) {
                    val bucket = i % counters.size
                    repeat(20) {
                        keyed.withLock("bucket-$bucket") {
                            counters[bucket] += 1
                        }
                    }
                }
            }.awaitAll()
        }

        counters.forEach { assertEquals(160, it) }
        assertEquals(0, keyed.activeKeyCount)
    }

    // ------------------------------------------------------------------ no-op guards & schema-2 knownRemoteIds

    @Test
    fun `no-op updateContent and setCategory do not bump updatedAt or dirty synced Notes`() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-08-24T08:00:00Z"))
        val source = FakeSource(
            SourceId("cloud"),
            listOf(
                SourceNote(
                    remoteId = "1",
                    revision = "r1",
                    title = "Remote",
                    markdown = "Unchanged body",
                    category = "Work",
                    favorite = false,
                    modifiedAt = clock.instant(),
                    readOnly = false,
                ),
            ),
        )
        val engine = ConnectedNotesEngine.open(localRoot, workingRoot, clock = clock).also {
            it.attachSource(source)
            it.refreshSources()
        }

        val localId = engine.createDraft(category = "Home")
        engine.updateContent(localId, "Stable local body")
        val localBefore = assertNotNull(engine.note(localId))

        val remoteId = engine.library.value.active.single { it.sourceId == source.descriptor.id }.id
        val remoteBefore = assertNotNull(engine.note(remoteId))
        assertEquals(NoteSyncState.SYNCED, remoteBefore.syncState)

        clock.advanceSeconds(120)

        engine.updateContent(localId, "Stable local body")
        engine.setCategory(localId, "Home")
        assertEquals(localBefore.updatedAt, assertNotNull(engine.note(localId)).updatedAt)

        engine.updateContent(remoteId, "Unchanged body")
        engine.setCategory(remoteId, "Work")
        val remoteAfter = assertNotNull(engine.note(remoteId))
        assertEquals(remoteBefore.updatedAt, remoteAfter.updatedAt)
        assertEquals(NoteSyncState.SYNCED, remoteAfter.syncState)
    }

    @Test
    fun `legacy schema-2 attempt knownRemoteIds is read compatibly and new records persist top-level knownRemoteIds`() = runBlocking {
        // Part A: backward-compatible read of legacy attempt.0.knownRemoteIds.
        val body = "Shared draft body"
        val existing = SourceNote("1", "r0", "Idea", body, "", false, Instant.parse("2026-08-24T07:00:00Z"), false)
        val newlyCreated = SourceNote("2", "r1", "Idea", body, "", false, Instant.parse("2026-08-24T08:00:00Z"), false)
        val legacySource = FakeSource(SourceId("legacy-cloud"), listOf(existing, newlyCreated))

        val legacyId = UUID.randomUUID().toString()
        Files.createDirectories(workingRoot.resolve("notes"))
        workingRoot.resolve("notes/$legacyId.properties").writeText(
            """
            schema=2
            id=$legacyId
            sourceId=legacy-cloud
            remoteId=
            revision=
            title=Idea
            markdown=$body
            category=
            favorite=false
            pinned=false
            state=ACTIVE
            createdAt=2026-08-24T08:00:00Z
            updatedAt=2026-08-24T08:00:00Z
            trashedAt=
            titleFixed=true
            readOnly=false
            syncState=SAVED_LOCALLY
            pendingRemoteDeletion=false
            syncFailed=true
            contentUnavailable=false
            attempts=1
            attempt.0.kind=CREATE
            attempt.0.title=Idea
            attempt.0.category=
            attempt.0.favorite=false
            attempt.0.markdownSha256=${sha256Hex(body)}
            attempt.0.modified=${Instant.parse("2026-08-24T08:00:00Z").epochSecond}
            attempt.0.knownRemoteIds=1
            """.trimIndent(),
        )

        val engine = ConnectedNotesEngine.open(localRoot, workingRoot).also {
            it.attachSource(legacySource)
        }
        engine.synchronize(NoteId(legacyId))
        val adopted = assertNotNull(engine.note(NoteId(legacyId)))
        assertEquals(NoteSyncState.SYNCED, adopted.syncState)
        assertNull(adopted.attention)
        assertEquals(2, legacySource.serverNotes.size)
        assertEquals(0, legacySource.creates)

        // Part B: new unconfirmed create persists deduplicated top-level knownRemoteIds only.
        val freshStore = root.resolve("dedup-store")
        val source = FakeSource(
            SourceId("cloud"),
            listOf(
                SourceNote("10", "r0", "Old 10", "Body 10", "", false, Instant.EPOCH, false),
                SourceNote("11", "r0", "Old 11", "Body 11", "", false, Instant.EPOCH, false),
            ),
        )
        val freshEngine = ConnectedNotesEngine.open(freshStore.resolve("local"), freshStore.resolve("working")).also {
            it.attachSource(source)
            it.refreshSources()
        }
        val newId = freshEngine.createDraft(sourceId = source.descriptor.id)
        freshEngine.updateContent(newId, "Created offline")
        freshEngine.close(newId)
        source.loseNextResponse = true
        freshEngine.synchronize(newId)

        val savedProps = Properties().apply {
            Files.newBufferedReader(freshStore.resolve("working/notes/${newId.value}.properties"), StandardCharsets.UTF_8)
                .use(::load)
        }
        val savedKnown = savedProps.getProperty("knownRemoteIds")?.split('\n')?.filter(String::isNotEmpty)?.toSet()
        assertEquals(setOf("10", "11"), savedKnown)
        assertNull(savedProps.getProperty("attempt.0.knownRemoteIds"))

        val reopened = ConnectedNotesEngine.open(freshStore.resolve("local"), freshStore.resolve("working")).also {
            it.attachSource(source)
        }
        reopened.synchronize(newId)
        assertEquals(NoteSyncState.SYNCED, assertNotNull(reopened.note(newId)).syncState)
        assertEquals(3, source.serverNotes.size)
        assertEquals(1, source.creates)
    }

    private class MutableClock(private var current: Instant) : Clock() {
        fun advanceSeconds(seconds: Long) {
            current = current.plusSeconds(seconds)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
    }

    private class ThreadSafeSource(
        sourceId: SourceId,
        initial: List<SourceNote>,
    ) : Source {
        override val descriptor = SourceDescriptor(sourceId, "Concurrent cloud", SourceCapabilities(true, true, true, false, true))
        private val lock = Mutex()
        private val server = MutableStateFlow(initial)
        private val visible = MutableStateFlow<List<SourceNote>>(emptyList())
        override val notes: StateFlow<List<SourceNote>> = visible
        private var nextId = 100
        private var rev = 1

        suspend fun editRemotely(remoteId: String, change: (SourceNote) -> SourceNote) = lock.withLock {
            server.value = server.value.map {
                if (it.remoteId == remoteId) change(it).copy(revision = "rev-${++rev}") else it
            }
        }

        override suspend fun refresh() = lock.withLock {
            visible.value = server.value
        }

        override suspend fun createNote(note: SourceNoteDraft): SourceNote = lock.withLock {
            val created = SourceNote(
                remoteId = "created-${nextId++}",
                revision = "rev-${++rev}",
                title = note.title,
                markdown = note.markdown,
                category = note.category,
                favorite = note.favorite,
                modifiedAt = note.modifiedAt,
                readOnly = false,
            )
            server.value = server.value + created
            visible.value = server.value
            created
        }

        override suspend fun updateNote(remoteId: String, expectedRevision: String, note: SourceNoteDraft): SourceNote = lock.withLock {
            val current = server.value.single { it.remoteId == remoteId }
            if (current.revision != expectedRevision) throw SourceConflictException()
            val updated = current.copy(
                revision = "rev-${++rev}",
                title = note.title,
                markdown = note.markdown,
                category = note.category,
                favorite = note.favorite,
                modifiedAt = note.modifiedAt,
            )
            server.value = server.value.map { if (it.remoteId == remoteId) updated else it }
            visible.value = server.value
            updated
        }

        override suspend fun deleteNote(remoteId: String, expectedRevision: String) = lock.withLock {
            val current = server.value.singleOrNull { it.remoteId == remoteId } ?: return@withLock
            if (current.revision != expectedRevision) throw SourceConflictException()
            server.value = server.value.filterNot { it.remoteId == remoteId }
            visible.value = server.value
        }
    }
}
