package com.kgs.notes.nextcloud

import com.kgs.notes.engine.SourceNoteDraft
import com.kgs.notes.engine.SourceConflictException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

class NextcloudNotesSourceTest {
    @Test
    fun `the final chunk can reference Notes already returned in earlier chunks`() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            server.enqueue(MockResponse().setBody("""{"ocs":{"data":{"capabilities":{"notes":{"api_version":["1.3"]}}}}}"""))
            server.enqueue(MockResponse().setHeader("X-Notes-Chunk-Cursor", "next-page").setBody(
                """[{"id":1,"etag":"first","title":"First","content":"One","category":"","modified":1787558400}]""",
            ))
            server.enqueue(MockResponse().setBody(
                """[{"id":2,"etag":"second","title":"Second","content":"Two","category":"","modified":1787558400},{"id":1}]""",
            ))
            val client = OkHttpClient.Builder().sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager).build()
            val source = NextcloudNotesSource("Paged Source", HttpNextcloudNotesApi(
                NextcloudCredentials(server.url("/").toString(), "test-user", "test-password"), client,
            ))

            source.refresh()

            assertEquals(listOf("1", "2"), source.notes.value.map { it.remoteId })
            server.takeRequest(1, TimeUnit.SECONDS)
            server.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("/index.php/apps/notes/api/v1/notes?chunkSize=100&chunkCursor=next-page", server.takeRequest(1, TimeUnit.SECONDS)?.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a create whose connection drops is never resent by the transport`() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            val note = """{"id":5,"etag":"e","title":"Idea","content":"Idea","category":"","modified":1787558400}"""
            // A preceding request leaves a pooled connection, as during a normal sync.
            server.enqueue(MockResponse().setBody(note))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setBody(note))
            val client = OkHttpClient.Builder().sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager).build()
            val api = HttpNextcloudNotesApi(NextcloudCredentials(server.url("/").toString(), "test-user", "test-password"), client)

            api.note(5)
            assertFailsWith<java.io.IOException> {
                api.create(RemoteNoteDraft("Idea", "Idea", "", false, Instant.parse("2026-08-24T08:00:00Z")))
            }

            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `stock servers must expose the conflict-safe Notes API before refresh`() = runBlocking {
        val source = NextcloudNotesSource(
            sourceName = "Home cloud",
            api = FakeNotesApi(apiVersion = "1.1"),
        )

        val error = assertFailsWith<UnsupportedNotesApi> { source.refresh() }

        assertEquals("1.2", error.minimumVersion)
    }

    @Test
    fun `API 1_2 and 1_3 already support safe Note editing`() = runBlocking {
        for (version in listOf("1.2", "1.3")) {
            val source = NextcloudNotesSource("Compatible cloud", FakeNotesApi(apiVersion = version))
            source.refresh()
            source.createNote(SourceNoteDraft("Test", "Synthetic content", "", false, Instant.now()))
            assertEquals(1, source.notes.value.size)
        }
    }

    @Test
    fun `a compatible stock server publishes its remote note snapshot`() = runBlocking {
        val remote = RemoteNote(
            id = 42,
            etag = "etag-42",
            title = "Field notes",
            markdown = "# Field notes",
            category = "Trips/Forest",
            favorite = true,
            modifiedAt = Instant.parse("2026-08-22T08:00:00Z"),
            readOnly = false,
        )
        val source = NextcloudNotesSource(
            sourceName = "Home cloud",
            api = FakeNotesApi(apiVersion = "1.4", remoteNotes = listOf(remote)),
        )

        source.refresh()

        assertEquals(listOf(remote), source.remoteNotes.value)
    }

    @Test
    fun `the authenticated HTTP adapter loads a stock Notes API snapshot`() = runBlocking {
        val certificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate)
            .build()
        val server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }
        try {
            server.enqueue(
                MockResponse().setBody(
                    """
                    {"ocs":{"data":{"capabilities":{"notes":{"api_version":["0.2","1.4"],"version":"4.11.0"}}}}}
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setBody(
                    """
                    [{
                      "id":42,
                      "etag":"etag-42",
                      "readonly":false,
                      "modified":1787385600,
                      "title":"Field notes",
                      "category":"Trips/Forest",
                      "content":"# Field notes",
                      "favorite":true
                    }]
                    """.trimIndent(),
                ),
            )
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                .build()
            val credentials = NextcloudCredentials(
                serverUrl = server.url("/cloud/").toString(),
                loginName = "river",
                appPassword = "app-secret",
            )
            val source = NextcloudNotesSource(
                sourceName = "Home cloud",
                api = HttpNextcloudNotesApi(credentials, client),
            )

            source.refresh()

            assertEquals(42, source.remoteNotes.value.single().id)
            assertEquals("etag-42", source.remoteNotes.value.single().etag)
            val capabilitiesRequest = server.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("/cloud/ocs/v2.php/cloud/capabilities?format=json", capabilitiesRequest?.path)
            assertEquals("true", capabilitiesRequest?.getHeader("OCS-APIRequest"))
            assertEquals(
                Credentials.basic("river", "app-secret"),
                capabilitiesRequest?.getHeader("Authorization"),
            )
            assertEquals(
                "/cloud/index.php/apps/notes/api/v1/notes?chunkSize=100",
                server.takeRequest(1, TimeUnit.SECONDS)?.path,
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `publishing a Note adopts the identity and title confirmed by its Source`() = runBlocking {
        val api = FakeNotesApi(apiVersion = "1.4")
        val source = NextcloudNotesSource(sourceName = "Home cloud", api = api)

        val published = source.createNote(
            SourceNoteDraft(
                title = "Field: notes",
                markdown = "# Field notes",
                category = "Trips",
                favorite = false,
                modifiedAt = Instant.parse("2026-08-24T08:00:00Z"),
            ),
        )

        assertEquals("71", published.remoteId)
        assertEquals("Field notes", published.title)
        assertEquals("etag-created", published.revision)
    }

    @Test
    fun `updating a Note protects the known revision with If-Match`() = runBlocking {
        val certificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate)
            .build()
        val server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }
        try {
            server.enqueue(
                MockResponse().setBody(
                    """
                    {"id":42,"etag":"etag-new","readonly":false,"modified":1787558400,
                     "title":"Field notes","category":"Trips","content":"# Updated","favorite":true}
                    """.trimIndent(),
                ),
            )
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                .build()
            val source = NextcloudNotesSource(
                sourceName = "Home cloud",
                api = HttpNextcloudNotesApi(
                    NextcloudCredentials(server.url("/cloud/").toString(), "river", "app-secret"),
                    client,
                ),
            )

            val updated = source.updateNote(
                remoteId = "42",
                expectedRevision = "etag-old",
                note = SourceNoteDraft(
                    title = "Field notes",
                    markdown = "# Updated",
                    category = "Trips",
                    favorite = true,
                    modifiedAt = Instant.parse("2026-08-24T08:00:00Z"),
                ),
            )

            assertEquals("etag-new", updated.revision)
            val request = server.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("PUT", request?.method)
            assertEquals("/cloud/index.php/apps/notes/api/v1/notes/42", request?.path)
            assertEquals("\"etag-old\"", request?.getHeader("If-Match"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `deleting first verifies the latest revision before using the stock API`() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate)
            .build()
        val server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }
        try {
            server.enqueue(
                MockResponse().setBody(
                    """{"id":42,"etag":"known","readonly":false,"modified":1787558400,
                    "title":"Field notes","category":"","content":"# Saved in Trash","favorite":false}""",
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200))
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                .build()
            val source = NextcloudNotesSource(
                sourceName = "Home cloud",
                api = HttpNextcloudNotesApi(
                    NextcloudCredentials(server.url("/cloud/").toString(), "river", "app-secret"),
                    client,
                ),
            )

            source.deleteNote("42", "known")

            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)?.method)
            assertEquals("DELETE", server.takeRequest(1, TimeUnit.SECONDS)?.method)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `Markdown preference updates the stock Notes setting for new files`() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate)
            .build()
        val server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            enqueue(MockResponse().setBody("""{"notesPath":"Notes","fileSuffix":".md"}"""))
            start()
        }
        try {
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                .build()
            val source = NextcloudNotesSource(
                sourceName = "Home cloud",
                api = HttpNextcloudNotesApi(
                    NextcloudCredentials(server.url("/cloud/").toString(), "river", "app-secret"),
                    client,
                ),
            )

            assertEquals(".md", source.setFileSuffix(".md"))

            val request = server.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("PUT", request?.method)
            assertEquals("/cloud/index.php/apps/notes/api/v1/settings", request?.path)
            assertEquals(".md", request?.body?.readUtf8()?.let { body ->
                kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject["fileSuffix"]?.jsonPrimitive?.content
            })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh caches verified capabilities and uses ETag for 304 Not Modified`() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            server.enqueue(MockResponse().setBody("""{"ocs":{"data":{"capabilities":{"notes":{"api_version":["1.3"]}}}}}"""))
            server.enqueue(
                MockResponse()
                    .setHeader("ETag", "\"listing-v1\"")
                    .setBody("""[{"id":1,"etag":"e1","title":"One","content":"Body","category":"","modified":1787558400}]"""),
            )
            server.enqueue(MockResponse().setResponseCode(304))
            val client = OkHttpClient.Builder().sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager).build()
            val source = NextcloudNotesSource(
                "Cached Source",
                HttpNextcloudNotesApi(NextcloudCredentials(server.url("/").toString(), "river", "app-secret"), client),
            )

            source.refresh()
            assertEquals(listOf("1"), source.notes.value.map { it.remoteId })

            source.refresh()
            assertEquals(listOf("1"), source.notes.value.map { it.remoteId })
            assertEquals(3, server.requestCount)
            assertEquals("/ocs/v2.php/cloud/capabilities?format=json", server.takeRequest(1, TimeUnit.SECONDS)?.path)
            val firstNotes = server.takeRequest(1, TimeUnit.SECONDS)
            assertNull(firstNotes?.getHeader("If-None-Match"))
            val secondNotes = server.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("\"listing-v1\"", secondNotes?.getHeader("If-None-Match"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `capabilities cache expires after TTL and never caches errors or unsupported versions`() = runBlocking {
        // TTL = 0 re-checks capabilities every refresh.
        val expiringCalls = AtomicInteger(0)
        val expiringApi = object : NextcloudNotesApi by FakeNotesApi("1.3") {
            override suspend fun capabilities(): NotesCapabilities {
                expiringCalls.incrementAndGet()
                return NotesCapabilities("1.3")
            }
        }
        val expiringSource = NextcloudNotesSource("Expiring", expiringApi, capabilitiesCacheNanos = 0L)
        expiringSource.refresh()
        expiringSource.refresh()
        assertEquals(2, expiringCalls.get())

        // UnsupportedNotesApi and IOException are never cached; once supported, subsequent refreshes reuse cache.
        val attempts = AtomicInteger(0)
        val flakyApi = object : NextcloudNotesApi by FakeNotesApi("1.3") {
            override suspend fun capabilities(): NotesCapabilities = when (attempts.incrementAndGet()) {
                1 -> NotesCapabilities("1.1")
                2 -> throw IOException("temporary outage")
                else -> NotesCapabilities("1.3")
            }
        }
        val source = NextcloudNotesSource("Flaky", flakyApi)
        assertFailsWith<UnsupportedNotesApi> { source.refresh() }
        assertFailsWith<IOException> { source.refresh() }
        source.refresh()
        source.refresh()
        assertEquals(3, attempts.get())
    }

    @Test
    fun `every write invalidates the cached listing ETag`() = runBlocking {
        val now = Instant.parse("2026-08-24T08:00:00Z")
        val initial = RemoteNote(42, "etag-42", "Title", "Body", "", false, now, false)
        val draft = SourceNoteDraft("Title", "Updated", "", false, now)

        suspend fun assertWriteInvalidatesEtag(write: suspend (NextcloudNotesSource) -> Unit) {
            val receivedEtags = mutableListOf<String?>()
            val api = object : NextcloudNotesApi {
                override suspend fun capabilities() = NotesCapabilities("1.3")
                override suspend fun notes(): List<RemoteNote> = listOf(initial)
                override suspend fun notes(ifNoneMatch: String?): NotesListing {
                    receivedEtags += ifNoneMatch
                    return NotesListing.Snapshot(listOf(initial), etag = "\"cached-etag\"")
                }
                override suspend fun note(id: Long) = initial
                override suspend fun create(note: RemoteNoteDraft) = initial.copy(id = 71, etag = "e71")
                override suspend fun update(id: Long, expectedEtag: String, note: RemoteNoteDraft) = initial.copy(etag = "e43")
                override suspend fun delete(id: Long) = Unit
                override suspend fun updateFavorite(id: Long, favorite: Boolean) = initial.copy(favorite = favorite, etag = "e44")
                override suspend fun updateSettings(fileSuffix: String) = NotesSettings(fileSuffix)
            }
            val source = NextcloudNotesSource("Write Source", api)
            source.refresh()
            source.refresh()
            write(source)
            source.refresh()
            assertEquals(listOf(null, "\"cached-etag\"", null), receivedEtags)
        }

        assertWriteInvalidatesEtag { it.createNote(draft) }
        assertWriteInvalidatesEtag { it.updateNote("42", "etag-42", draft) }
        assertWriteInvalidatesEtag { it.deleteNote("42", "etag-42") }
        assertWriteInvalidatesEtag { it.updateFavorite("42", true) }
    }

    @Test
    fun `concurrent mutation during an in-flight refresh prevents caching a stale ETag`() = runBlocking {
        val now = Instant.parse("2026-08-24T08:00:00Z")
        val firstNote = RemoteNote(1, "e1", "First", "Body", "", false, now, false)
        val listingStarted = CompletableDeferred<Unit>()
        val releaseListing = CompletableDeferred<Unit>()
        val receivedEtags = mutableListOf<String?>()
        val listingCalls = AtomicInteger(0)

        val api = object : NextcloudNotesApi {
            override suspend fun capabilities() = NotesCapabilities("1.3")
            override suspend fun notes(): List<RemoteNote> = listOf(firstNote)
            override suspend fun notes(ifNoneMatch: String?): NotesListing {
                receivedEtags += ifNoneMatch
                if (listingCalls.incrementAndGet() == 1) {
                    listingStarted.complete(Unit)
                    releaseListing.await()
                }
                return NotesListing.Snapshot(listOf(firstNote), etag = "\"stale-etag\"")
            }
            override suspend fun note(id: Long) = firstNote
            override suspend fun create(note: RemoteNoteDraft) = firstNote.copy(id = 2, etag = "e2")
            override suspend fun update(id: Long, expectedEtag: String, note: RemoteNoteDraft) = firstNote
            override suspend fun delete(id: Long) = Unit
            override suspend fun updateSettings(fileSuffix: String) = NotesSettings(fileSuffix)
        }

        val source = NextcloudNotesSource("Race Source", api)
        val refreshJob = async(Dispatchers.Default) { source.refresh() }
        listingStarted.await()
        source.createNote(SourceNoteDraft("Second", "Body", "", false, now))
        releaseListing.complete(Unit)
        refreshJob.await()

        source.refresh()
        assertEquals(listOf<String?>(null, null), receivedEtags)
    }

    @Test
    fun `non-positive remote IDs are rejected, padded IDs delete cleanly, and createNote deduplicates`() = runBlocking {
        val now = Instant.parse("2026-08-24T08:00:00Z")
        val existing = RemoteNote(42, "etag-42", "Existing", "Body", "", false, now, false)
        val draft = SourceNoteDraft("Title", "Body", "", false, now)
        val api = object : NextcloudNotesApi by FakeNotesApi("1.3", listOf(existing)) {
            override suspend fun create(note: RemoteNoteDraft) = existing.copy(title = note.title, etag = "etag-new")
            override suspend fun updateFavorite(id: Long, favorite: Boolean) = existing.copy(favorite = favorite)
        }
        val source = NextcloudNotesSource("Validation Source", api)
        source.refresh()

        for (badId in listOf("", "abc", "0", "-1", "-42")) {
            assertFailsWith<IllegalArgumentException> { source.updateNote(badId, "etag-42", draft) }
            assertFailsWith<IllegalArgumentException> { source.deleteNote(badId, "etag-42") }
            assertFailsWith<IllegalArgumentException> { source.updateFavorite(badId, true) }
        }

        // createNote deduplicates if the returned Note ID already exists.
        source.createNote(draft)
        assertEquals(listOf(42L), source.remoteNotes.value.map { it.id })
        assertEquals(listOf("42"), source.notes.value.map { it.remoteId })

        // Padded numeric remoteId deletes consistently from both remoteNotes and notes.
        source.deleteNote("042", "etag-42")
        assertEquals(emptyList(), source.remoteNotes.value)
        assertEquals(emptyList(), source.notes.value)
    }

    @Test
    fun `concurrent mutations and refreshes keep remoteNotes and notes atomically aligned`() = runBlocking {
        val now = Instant.parse("2026-08-24T08:00:00Z")
        val nextId = AtomicLong(1L)
        val lock = Any()
        val store = linkedMapOf<Long, RemoteNote>()
        val api = object : NextcloudNotesApi {
            override suspend fun capabilities() = NotesCapabilities("1.3")
            override suspend fun notes(): List<RemoteNote> = synchronized(lock) { store.values.toList() }
            override suspend fun notes(ifNoneMatch: String?): NotesListing =
                NotesListing.Snapshot(synchronized(lock) { store.values.toList() }, etag = null)
            override suspend fun note(id: Long): RemoteNote =
                synchronized(lock) { store[id] } ?: throw NextcloudApiException(404)
            override suspend fun create(note: RemoteNoteDraft): RemoteNote {
                val id = nextId.getAndIncrement()
                val created = RemoteNote(id, "e-$id", note.title, note.markdown, note.category, note.favorite, note.modifiedAt, false)
                synchronized(lock) { store[id] = created }
                return created
            }
            override suspend fun update(id: Long, expectedEtag: String, note: RemoteNoteDraft): RemoteNote {
                val updated = RemoteNote(id, "$expectedEtag-u", note.title, note.markdown, note.category, note.favorite, note.modifiedAt, false)
                synchronized(lock) { store[id] = updated }
                return updated
            }
            override suspend fun delete(id: Long) {
                synchronized(lock) { store.remove(id) }
            }
            override suspend fun updateFavorite(id: Long, favorite: Boolean): RemoteNote {
                return synchronized(lock) {
                    val current = store[id] ?: RemoteNote(id, "e-$id", "T", "B", "", favorite, now, false)
                    val updated = current.copy(favorite = favorite)
                    store[id] = updated
                    updated
                }
            }
            override suspend fun updateSettings(fileSuffix: String) = NotesSettings(fileSuffix)
        }

        val source = NextcloudNotesSource("Concurrent Source", api)
        source.refresh()

        val jobs = (1..24).map { index ->
            async(Dispatchers.Default) {
                val created = source.createNote(SourceNoteDraft("N$index", "Body $index", "", false, now))
                source.updateFavorite(created.remoteId, true)
                source.updateNote(created.remoteId, created.revision, SourceNoteDraft("N$index", "Updated $index", "", true, now))
                if (index % 4 == 0) source.refresh()
            }
        }
        jobs.awaitAll()
        source.refresh()

        val remote = source.remoteNotes.value
        val mapped = source.notes.value
        assertEquals(24, remote.size)
        assertEquals(remote.map { it.id.toString() }, mapped.map { it.remoteId })
        assertEquals(remote.map { it.etag }, mapped.map { it.revision })
        assertEquals(remote.map { it.favorite }, mapped.map { it.favorite })
    }

    private class FakeNotesApi(
        private val apiVersion: String,
        private val remoteNotes: List<RemoteNote> = emptyList(),
    ) : NextcloudNotesApi {
        override suspend fun capabilities(): NotesCapabilities = NotesCapabilities(apiVersion)

        override suspend fun notes(): List<RemoteNote> = remoteNotes

        override suspend fun note(id: Long): RemoteNote = remoteNotes.single { it.id == id }

        override suspend fun create(note: RemoteNoteDraft): RemoteNote = RemoteNote(
            id = 71,
            etag = "etag-created",
            title = "Field notes",
            markdown = note.markdown,
            category = note.category,
            favorite = note.favorite,
            modifiedAt = note.modifiedAt,
            readOnly = false,
        )

        override suspend fun update(
            id: Long,
            expectedEtag: String,
            note: RemoteNoteDraft,
        ): RemoteNote = RemoteNote(
            id = id,
            etag = expectedEtag,
            title = note.title,
            markdown = note.markdown,
            category = note.category,
            favorite = note.favorite,
            modifiedAt = note.modifiedAt,
            readOnly = false,
        )

        override suspend fun delete(id: Long) = Unit

        override suspend fun updateSettings(fileSuffix: String) = NotesSettings(fileSuffix)
    }
}
