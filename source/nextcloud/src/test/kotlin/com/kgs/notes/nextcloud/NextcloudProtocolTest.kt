package com.kgs.notes.nextcloud

import com.kgs.notes.engine.ConnectedNotesEngine
import com.kgs.notes.engine.NoteAttention
import com.kgs.notes.engine.NoteSyncState
import com.kgs.notes.engine.ReadOnlyNoteException
import com.kgs.notes.engine.SourceConflictException
import com.kgs.notes.engine.SourceId
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.io.TempDir

/** Notes API protocol details: read errors (#29), absent deletions (#30) and favorite-only updates on read-only Notes (#31). */
class NextcloudProtocolTest {
    @TempDir
    lateinit var root: Path

    private val capabilities = """{"ocs":{"data":{"capabilities":{"notes":{"api_version":["1.3"]}}}}}"""

    private fun <T> withServer(block: suspend (MockWebServer, HttpNextcloudNotesApi) -> T): T = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            val client = nextcloudHttpClient().newBuilder().sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager).build()
            block(server, HttpNextcloudNotesApi(NextcloudCredentials(server.url("/").toString(), "test-user", "test-password"), client))
        } finally {
            server.shutdown()
        }
    }

    private fun <T> withHttpsClient(block: suspend (MockWebServer, OkHttpClient) -> T): T = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            val client = OkHttpClient.Builder().sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager).build()
            block(server, client)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a listing the server needs more than ten seconds to prepare still arrives`() = withServer { server, api ->
        server.enqueue(MockResponse().setBody("""[{"id":1,"etag":"e1","title":"Slow","content":"Text","modified":1787558400}]""")
            .setHeadersDelay(11, TimeUnit.SECONDS))

        assertEquals(listOf("Slow"), api.notes().map { it.title })
    }

    @Test
    fun `a content read error is reported as unavailable content, never as Markdown or permissions`() = withServer { server, api ->
        server.enqueue(MockResponse().setBody(capabilities))
        server.enqueue(MockResponse().setBody(
            """[{"id":1,"etag":"e2","title":"Locked","content":"Error: could not read file","category":"","modified":1787558400,""" +
                """"readonly":true,"error":true,"errorType":"File"},""" +
                """{"id":2,"etag":"e1","title":"Fine","content":"Readable","category":"","modified":1787558400,"readonly":false,"error":false}]""",
        ))
        val source = NextcloudNotesSource("Home cloud", api)

        source.refresh()

        val locked = source.notes.value.single { it.remoteId == "1" }
        assertTrue(locked.contentUnavailable)
        assertEquals("", locked.markdown)
        assertFalse(locked.readOnly)
        val fine = source.notes.value.single { it.remoteId == "2" }
        assertFalse(fine.contentUnavailable)
        assertEquals("Readable", fine.markdown)
    }

    @Test
    fun `deleting an already absent Note succeeds while other failures stay unconfirmed`() = withServer { server, api ->
        val source = NextcloudNotesSource("Home cloud", api)
        // GET before DELETE finds nothing: an earlier accepted DELETE whose response was lost.
        server.enqueue(MockResponse().setResponseCode(404))
        source.deleteNote("7", "e1")
        // DELETE itself finds nothing: another client deleted it in between.
        server.enqueue(MockResponse().setBody("""{"id":7,"etag":"e1","title":"T","content":"C","category":"","modified":1787558400}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        source.deleteNote("7", "e1")
        // Authentication and server failures are not confirmations.
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(401, assertFailsWith<NextcloudApiException> { source.deleteNote("7", "e1") }.statusCode)
        server.enqueue(MockResponse().setBody("""{"id":7,"etag":"e1","title":"T","content":"C","category":"","modified":1787558400}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(503, assertFailsWith<NextcloudApiException> { source.deleteNote("7", "e1") }.statusCode)
        // A Note that still exists keeps its revision protection.
        server.enqueue(MockResponse().setBody("""{"id":7,"etag":"newer","title":"T","content":"C","category":"","modified":1787558400}"""))
        assertFailsWith<SourceConflictException> { source.deleteNote("7", "e1") }
        val methods = (1..server.requestCount).map { server.takeRequest(1, TimeUnit.SECONDS)!!.method }
        assertEquals(listOf("GET", "GET", "DELETE", "GET", "GET", "DELETE", "GET"), methods)
    }

    @Test
    fun `a favorite-only update sends nothing but the favorite flag`() = withServer { server, api ->
        server.enqueue(MockResponse().setBody(
            """{"id":3,"etag":"e9","title":"Shared","content":"Their text","category":"Team","favorite":true,"modified":1787558400,"readonly":true}""",
        ))
        val source = NextcloudNotesSource("Home cloud", api)

        val updated = source.updateFavorite("3", true)

        assertTrue(updated.favorite)
        assertTrue(updated.readOnly)
        val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("PUT", request.method)
        assertEquals("/index.php/apps/notes/api/v1/notes/3", request.path)
        assertNull(request.getHeader("If-Match"))
        assertEquals(setOf("favorite"), Json.parseToJsonElement(request.body.readUtf8()).jsonObject.keys)
    }

    @Test
    fun `through the engine a read-only Nextcloud Note only ever receives a favorite-only request`() {
        val notes = mutableMapOf(
            3L to """{"id":3,"etag":"e1","title":"Shared","content":"Their text","category":"Team","favorite":false,"modified":1787558400,"readonly":true}""",
        )
        val requests = mutableListOf<String>()
        withServer { server, api ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readUtf8()
                    requests += "${request.method} ${request.path} $body"
                    return when {
                        request.path!!.startsWith("/ocs/") -> MockResponse().setBody(capabilities)
                        request.method == "GET" && request.path!!.startsWith("/index.php/apps/notes/api/v1/notes?") ->
                            MockResponse().setBody("[" + notes.values.joinToString(",") + "]")
                        request.method == "PUT" -> {
                            val favorite = Json.parseToJsonElement(body).jsonObject.getValue("favorite").toString().toBoolean()
                            notes[3] = notes.getValue(3).replace("\"favorite\":false", "\"favorite\":$favorite").replace("\"etag\":\"e1\"", "\"etag\":\"e2\"")
                            MockResponse().setBody(notes.getValue(3))
                        }
                        else -> MockResponse().setResponseCode(405)
                    }
                }
            }
            val engine = ConnectedNotesEngine.open(root.resolve("local"), root.resolve("working"))
            engine.attachSource(NextcloudNotesSource("Home cloud", api, SourceId("nextcloud")))
            engine.refreshSources()
            val id = engine.library.value.active.single().id
            assertTrue(engine.library.value.active.single().readOnly)
            assertFailsWith<ReadOnlyNoteException> { engine.updateContent(id, "mine") }

            engine.toggleFavorite(id)
            engine.synchronize(id)

            val note = assertNotNull(engine.note(id))
            assertTrue(note.favorite)
            assertEquals(NoteSyncState.SYNCED, note.syncState)
            assertNull(note.attention)
            assertEquals("Team", note.category)
            val writes = requests.filter { it.startsWith("PUT") || it.startsWith("POST") || it.startsWith("DELETE") }
            assertEquals(listOf("PUT /index.php/apps/notes/api/v1/notes/3 {\"favorite\":true}"), writes)
            // The read error case keeps the last good body through the real adapter, too.
            notes[3] = notes.getValue(3).replace("\"content\":\"Their text\"", "\"content\":\"Error\"").replace("\"readonly\":true", "\"readonly\":true,\"error\":true")
                .replace("\"etag\":\"e2\"", "\"etag\":\"e3\"")
            engine.refreshSources()
            assertEquals("Their text", assertNotNull(engine.note(id)).markdown)
            assertEquals(NoteAttention.REMOTE_CONTENT_UNAVAILABLE, assertNotNull(engine.note(id)).attention)
        }
    }

    @Test
    fun `shared nextcloudHttpClient is reused and hardened`() {
        val first = nextcloudHttpClient()
        val second = nextcloudHttpClient()
        assertSame(first, second)
        assertFalse(first.followRedirects)
        assertFalse(first.followSslRedirects)
        assertEquals(listOf(ConnectionSpec.MODERN_TLS), first.connectionSpecs)
        assertEquals(15_000, first.connectTimeoutMillis)
        assertEquals(30_000, first.writeTimeoutMillis)
        assertEquals(60_000, first.readTimeoutMillis)
        assertEquals(120_000, first.callTimeoutMillis)
    }

    @Test
    fun `HTTP adapter never follows redirects even when given a redirect-following client`() = withHttpsClient { server, baseClient ->
        val redirecting = baseClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val api = HttpNextcloudNotesApi(
            NextcloudCredentials(server.url("/").toString(), "test-user", "test-password"),
            redirecting,
        )
        val target = server.url("/steal-auth").toString()
        var expectedRequests = 0
        for (code in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", target))
            val error = assertFailsWith<NextcloudApiException> { api.notes() }
            assertEquals(code, error.statusCode)
            expectedRequests += 1
            assertEquals(expectedRequests, server.requestCount)
        }
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", target))
        val writeError = assertFailsWith<NextcloudApiException> {
            api.create(RemoteNoteDraft("T", "C", "", false, Instant.parse("2026-08-24T08:00:00Z")))
        }
        assertEquals(307, writeError.statusCode)
        assertEquals(expectedRequests + 1, server.requestCount)
    }

    @Test
    fun `credentials reject control characters and encode UTF-8`() = withHttpsClient { server, client ->
        val url = server.url("/").toString()
        for (bad in listOf("user\r\n", "user\n", "user\u0000")) {
            assertFailsWith<IllegalArgumentException> {
                HttpNextcloudNotesApi(NextcloudCredentials(url, bad, "secret"), client)
            }
            assertFailsWith<IllegalArgumentException> {
                HttpNextcloudNotesApi(NextcloudCredentials(url, "user", bad), client)
            }
        }
        server.enqueue(MockResponse().setBody(capabilities))
        val api = HttpNextcloudNotesApi(NextcloudCredentials(url, "über", "päss"), client)
        api.capabilities()
        val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals(Credentials.basic("über", "päss", Charsets.UTF_8), request.getHeader("Authorization"))
    }

    @Test
    fun `JsonNull, non-string fields, and non-object JSON are validated strictly`() = withServer { server, api ->
        // category: null is allowed and normalized to empty string.
        server.enqueue(MockResponse().setBody(
            """{"id":1,"etag":"e1","title":"Title","content":"Body","category":null,"modified":1787558400}""",
        ))
        assertEquals("", api.note(1).category)

        // title: null, etag: null, content: null, and non-string category fail with INVALID_RESPONSE.
        val badNotes = listOf(
            """{"id":1,"etag":"e1","title":null,"content":"Body","category":"","modified":1787558400}""",
            """{"id":1,"etag":null,"title":"Title","content":"Body","category":"","modified":1787558400}""",
            """{"id":1,"etag":"e1","title":"Title","content":null,"category":"","modified":1787558400}""",
            """{"id":1,"etag":"e1","title":"Title","content":"Body","category":123,"modified":1787558400}""",
            """{"id":1,"etag":"e1","title":"Title","content":"Body","category":[],"modified":1787558400}""",
        )
        for (body in badNotes) {
            server.enqueue(MockResponse().setBody(body))
            assertEquals(
                NextcloudConnectionFailure.INVALID_RESPONSE,
                assertFailsWith<NextcloudConnectionException> { api.note(1) }.failure,
            )
        }

        // Capabilities reject null or numeric api_version entries and non-object roots.
        for (badCaps in listOf(
            """{"ocs":{"data":{"capabilities":{"notes":{"api_version":[null]}}}}}""",
            """{"ocs":{"data":{"capabilities":{"notes":{"api_version":[1.3]}}}}}""",
            "[]",
            "\"not-an-object\"",
            "null",
        )) {
            server.enqueue(MockResponse().setBody(badCaps))
            assertEquals(
                NextcloudConnectionFailure.INVALID_RESPONSE,
                assertFailsWith<NextcloudConnectionException> { api.capabilities() }.failure,
            )
        }

        // updateSettings rejects missing, null, non-string fileSuffix and non-object roots.
        for (badSettings in listOf("""{}""", """{"fileSuffix":null}""", """{"fileSuffix":123}""", "[]")) {
            server.enqueue(MockResponse().setBody(badSettings))
            assertEquals(
                NextcloudConnectionFailure.INVALID_RESPONSE,
                assertFailsWith<NextcloudConnectionException> { api.updateSettings(".md") }.failure,
            )
        }

        // Non-object root on note(id) and create(...) fails with INVALID_RESPONSE.
        server.enqueue(MockResponse().setBody("[]"))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { api.note(1) }.failure,
        )
        server.enqueue(MockResponse().setBody("123"))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> {
                api.create(RemoteNoteDraft("T", "C", "", false, Instant.parse("2026-08-24T08:00:00Z")))
            }.failure,
        )
    }

    @Test
    fun `If-Match rejects malformed ETags and preserves valid quoted and unquoted ETags`() = withServer { server, api ->
        val draft = RemoteNoteDraft("T", "C", "", false, Instant.parse("2026-08-24T08:00:00Z"))
        for (badEtag in listOf("", "   ", "\"", "\"\"", "a\"b", "\"a\", \"b\"", "\"a", "a\"", "etag\r\nX: 1", "etag\u0000")) {
            assertFailsWith<IllegalArgumentException>("for ETag '$badEtag'") {
                api.update(1, badEtag, draft)
            }
        }
        assertEquals(0, server.requestCount)

        val responseBody = """{"id":1,"etag":"e2","title":"T","content":"C","category":"","modified":1787558400}"""
        server.enqueue(MockResponse().setBody(responseBody))
        api.update(1, "etag-raw", draft)
        assertEquals("\"etag-raw\"", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("If-Match"))

        server.enqueue(MockResponse().setBody(responseBody))
        api.update(1, "\"etag-quoted\"", draft)
        assertEquals("\"etag-quoted\"", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("If-Match"))
    }

    @Test
    fun `ETag is returned only for complete single-chunk listings with fewer than 100 Notes and no fallbacks`() = withServer { server, api ->
        // Fewer than 100 notes in one chunk -> ETag returned and usable for 304.
        server.enqueue(
            MockResponse()
                .setHeader("ETag", "\"etag-small\"")
                .setBody("""[{"id":1,"etag":"e1","title":"One","content":"C","category":"","modified":1787558400}]"""),
        )
        val small = assertIs<NotesListing.Snapshot>(api.notes(null))
        assertEquals("\"etag-small\"", small.etag)
        server.takeRequest(1, TimeUnit.SECONDS)

        server.enqueue(MockResponse().setResponseCode(304))
        assertEquals(NotesListing.NotModified, api.notes("\"etag-small\""))
        assertEquals("\"etag-small\"", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("If-None-Match"))

        // Exact boundary count == 100 -> ETag must NOT be cached.
        val hundredNotes = (1..100).joinToString(prefix = "[", postfix = "]") { id ->
            """{"id":$id,"etag":"e$id","title":"N$id","content":"C","category":"","modified":1787558400}"""
        }
        server.enqueue(MockResponse().setHeader("ETag", "\"etag-100\"").setBody(hundredNotes))
        val boundary = assertIs<NotesListing.Snapshot>(api.notes(null))
        assertEquals(100, boundary.notes.size)
        assertNull(boundary.etag)
        server.takeRequest(1, TimeUnit.SECONDS)

        // Multi-chunk listing -> ETag must NOT be cached.
        server.enqueue(
            MockResponse()
                .setHeader("ETag", "\"etag-multi\"")
                .setHeader("X-Notes-Chunk-Cursor", "p2")
                .setBody("""[{"id":1,"etag":"e1","title":"One","content":"C","category":"","modified":1787558400}]"""),
        )
        server.enqueue(
            MockResponse()
                .setBody("""[{"id":2,"etag":"e2","title":"Two","content":"C","category":"","modified":1787558400},{"id":1}]"""),
        )
        val multi = assertIs<NotesListing.Snapshot>(api.notes(null))
        assertEquals(2, multi.notes.size)
        assertNull(multi.etag)
        server.takeRequest(1, TimeUnit.SECONDS)
        server.takeRequest(1, TimeUnit.SECONDS)

        // Fallback note(id) fetch occurred -> ETag must NOT be cached.
        server.enqueue(
            MockResponse()
                .setHeader("ETag", "\"etag-fallback\"")
                .setBody("""[{"id":9}]"""),
        )
        server.enqueue(
            MockResponse()
                .setBody("""{"id":9,"etag":"e9","title":"Fetched","content":"C","category":"","modified":1787558400}"""),
        )
        val fallback = assertIs<NotesListing.Snapshot>(api.notes(null))
        assertEquals(listOf(9L), fallback.notes.map { it.id })
        assertNull(fallback.etag)
    }

    @Test
    fun `304 with chunk cursor falls back unconditionally and unexpected 304 fails`() = withServer { server, api ->
        // 304 with X-Notes-Chunk-Cursor falls back to an unconditional listing.
        server.enqueue(MockResponse().setResponseCode(304).setHeader("X-Notes-Chunk-Cursor", "page-2"))
        server.enqueue(
            MockResponse()
                .setHeader("ETag", "\"etag-fresh\"")
                .setBody("""[{"id":1,"etag":"e1","title":"Fresh","content":"C","category":"","modified":1787558400}]"""),
        )
        val recovered = assertIs<NotesListing.Snapshot>(api.notes("\"etag-old\""))
        assertEquals(listOf(1L), recovered.notes.map { it.id })
        assertEquals("\"etag-old\"", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("If-None-Match"))
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("If-None-Match"))

        // 304 when no If-None-Match was sent fails with NextcloudApiException(304).
        server.enqueue(MockResponse().setResponseCode(304))
        assertEquals(304, assertFailsWith<NextcloudApiException> { api.notes(null) }.statusCode)
        server.takeRequest(1, TimeUnit.SECONDS)

        // 304 on chunk > 0 fails with NextcloudApiException(304).
        server.enqueue(
            MockResponse()
                .setHeader("X-Notes-Chunk-Cursor", "page-2")
                .setBody("""[{"id":1,"etag":"e1","title":"One","content":"C","category":"","modified":1787558400}]"""),
        )
        server.enqueue(MockResponse().setResponseCode(304))
        assertEquals(304, assertFailsWith<NextcloudApiException> { api.notes("\"etag-old\"") }.statusCode)
    }

    @Test
    fun `oversized cursor, control-char cursor, and excessive fallback note fetches are rejected`() = withServer { server, api ->
        // Oversized cursor (> 512 chars).
        server.enqueue(
            MockResponse()
                .setHeader("X-Notes-Chunk-Cursor", "a".repeat(513))
                .setBody("""[]"""),
        )
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { api.notes() }.failure,
        )
        assertEquals(1, server.requestCount)

        // Control character in cursor (\t is accepted by OkHttp MockResponse headers and is an ISO control char).
        server.enqueue(
            MockResponse()
                .setHeader("X-Notes-Chunk-Cursor", "page\t2")
                .setBody("""[]"""),
        )
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { api.notes() }.failure,
        )
        assertEquals(2, server.requestCount)

        // More than 200 id-only fallback references rejected without making fallback requests.
        val tooManyMissing = (1..201).joinToString(prefix = "[", postfix = "]") { """{"id":$it}""" }
        server.enqueue(MockResponse().setBody(tooManyMissing))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { api.notes() }.failure,
        )
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `coroutine cancellation aborts in-flight HTTP call while NonCancellable write finishes`() = withServer { server, api ->
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "GET" -> {
                    readStarted.countDown()
                    releaseRead.await(30, TimeUnit.SECONDS)
                    MockResponse().setBody("[]")
                }
                "POST" -> {
                    writeStarted.countDown()
                    releaseWrite.await(10, TimeUnit.SECONDS)
                    MockResponse().setBody(
                        """{"id":99,"etag":"e99","title":"Saved","content":"Body","category":"","modified":1787558400}""",
                    )
                }
                else -> MockResponse().setResponseCode(405)
            }
        }
        try {
            coroutineScope {
                val readJob = launch(Dispatchers.Default) { api.notes() }
                assertTrue(readStarted.await(5, TimeUnit.SECONDS))
                readJob.cancel()
                withTimeout(5_000) { readJob.join() }
                assertTrue(readJob.isCancelled)
                releaseRead.countDown()

                val created = CompletableDeferred<RemoteNote>()
                val writeJob = launch(Dispatchers.Default) {
                    withContext(NonCancellable) {
                        created.complete(
                            api.create(RemoteNoteDraft("Saved", "Body", "", false, Instant.parse("2026-08-24T08:00:00Z"))),
                        )
                    }
                }
                assertTrue(writeStarted.await(5, TimeUnit.SECONDS))
                writeJob.cancel()
                delay(100)
                releaseWrite.countDown()
                assertEquals(99L, withTimeout(5_000) { created.await() }.id)
                withTimeout(5_000) { writeJob.join() }
            }
        } finally {
            releaseRead.countDown()
            releaseWrite.countDown()
        }
    }
}
