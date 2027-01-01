package com.kgs.notes.nextcloud

import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.buffer
import okio.Source
import okio.Timeout

/** A malicious or broken server cannot make the app buffer unbounded responses (#15). */
class ResponseLimitsTest {
    private val json = "application/json".toMediaType()

    /** Endless bytes produced on demand, so the test itself never allocates the payload. */
    private class Endless : Source {
        var produced = 0L
        override fun read(sink: Buffer, byteCount: Long): Long {
            val step = minOf(byteCount, 8192L)
            repeat(step.toInt()) { sink.writeByte(' '.code) }
            produced += step
            return step
        }
        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    @Test
    fun `a body within the limit is read completely`() {
        val body = Buffer().writeUtf8("[]").asResponseBody(json, -1)
        assertEquals("[]", body.boundedString(16))
    }

    @Test
    fun `a stream without a length stops one step past the limit instead of exhausting memory`() {
        val endless = Endless()
        val body = endless.buffer().asResponseBody(json, -1)
        val failure = assertFailsWith<NextcloudConnectionException> { body.boundedString(64 * 1024) }
        assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
        assert(endless.produced <= 64 * 1024 + 2 * 8192) { "read ${endless.produced} bytes" }
    }

    @Test
    fun `an announced oversized body is rejected before reading`() {
        val endless = Endless()
        val body = endless.buffer().asResponseBody(json, ResponseLimits.NOTES_RESPONSE_BYTES + 1)
        assertFailsWith<NextcloudConnectionException> { body.boundedString(ResponseLimits.NOTES_RESPONSE_BYTES) }
        assertEquals(0L, endless.produced)
    }

    @Test
    fun `a small gzip response expanding past the limit fails the listing as an invalid response`() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            val expanded = Buffer()
            GZIPOutputStream(expanded.outputStream()).use { zip ->
                zip.write('['.code)
                val chunk = ByteArray(1 shl 20) { ' '.code.toByte() }
                repeat((ResponseLimits.NOTES_RESPONSE_BYTES shr 20).toInt() + 1) { zip.write(chunk) }
                zip.write(']'.code)
            }
            assert(expanded.size < 1L shl 20) { "compressed payload is ${expanded.size} bytes" }
            server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setBody(expanded))
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            val api = HttpNextcloudNotesApi(NextcloudCredentials(server.url("/").toString(), "test-user", "test-password"), client)

            val failure = assertFailsWith<NextcloudConnectionException> { api.notes() }

            assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `boundedBody rejects a negative limit before reading`() {
        val endless = Endless()
        val body = endless.buffer().asResponseBody(json, -1)
        val failure = assertFailsWith<NextcloudConnectionException> { body.boundedBody(-1L) }
        assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
        assertEquals(0L, endless.produced)
    }

    @Test
    fun `boundedBody reports exact UTF-8 byte counts for multi-byte characters`() {
        val accented = "é".repeat(10) // 10 chars, 20 UTF-8 bytes
        assertEquals(
            BoundedBody(text = accented, byteCount = 20L),
            Buffer().writeUtf8(accented).asResponseBody(json, -1).boundedBody(20L),
        )
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> {
                Buffer().writeUtf8(accented).asResponseBody(json, -1).boundedBody(19L)
            }.failure,
        )

        val emoji = "\uD83D\uDE00".repeat(4) // 8 UTF-16 code units, 16 UTF-8 bytes
        assertEquals(
            BoundedBody(text = emoji, byteCount = 16L),
            Buffer().writeUtf8(emoji).asResponseBody(json, -1).boundedBody(16L),
        )
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> {
                Buffer().writeUtf8(emoji).asResponseBody(json, -1).boundedBody(15L)
            }.failure,
        )
    }

    @Test
    fun `capabilities and updateSettings enforce SMALL_DOCUMENT_BYTES`() = withHttpsApi { server, api ->
        val oversizedSmall = gzipPayload { zip ->
            zip.write("""{"ocs":""".toByteArray(Charsets.UTF_8))
            val pad = ByteArray(64 * 1024) { ' '.code.toByte() }
            repeat(((ResponseLimits.SMALL_DOCUMENT_BYTES / pad.size) + 2).toInt()) { zip.write(pad) }
            zip.write("{}".toByteArray(Charsets.UTF_8))
            zip.write('}'.code)
        }
        server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setBody(Buffer().write(oversizedSmall)))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { api.capabilities() }.failure,
        )

        server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setBody(Buffer().write(oversizedSmall)))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { api.updateSettings(".md") }.failure,
        )
    }

    @Test
    fun `multi-byte UTF-8 chunks count exact bytes against NOTES_LISTING_BYTES`() = withHttpsApi { server, api ->
        // Each chunk holds 9,000,000 3-byte UTF-8 characters (27,000,000 bytes, < 32 MiB).
        // Across 5 chunks that is ~135,000,000 bytes (> 128 MiB) even though String.length would be ~45,000,000.
        val block = "\u4E2D".repeat(10_000).toByteArray(Charsets.UTF_8) // 30,000 bytes
        val chunkPayload = gzipPayload { zip ->
            zip.write("""[{"id":1,"etag":"e1","title":"T","content":"""".toByteArray(Charsets.UTF_8))
            repeat(900) { zip.write(block) }
            zip.write("""","category":"","modified":1787558400}]""".toByteArray(Charsets.UTF_8))
        }
        repeat(4) { index ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Encoding", "gzip")
                    .setHeader("X-Notes-Chunk-Cursor", "cursor-$index")
                    .setBody(Buffer().write(chunkPayload)),
            )
        }
        server.enqueue(
            MockResponse()
                .setHeader("Content-Encoding", "gzip")
                .setBody(Buffer().write(chunkPayload)),
        )

        val failure = assertFailsWith<NextcloudConnectionException> { api.notes() }

        assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
    }

    @Test
    fun `fallback note fetches count against NOTES_LISTING_BYTES`() = withHttpsApi { server, api ->
        val spaces1MiB = ByteArray(1 shl 20) { ' '.code.toByte() }
        val fullChunk = gzipPayload { zip ->
            zip.write("""[{"id":1,"etag":"e1","title":"T","content":"C","category":"","modified":1787558400}""".toByteArray(Charsets.UTF_8))
            repeat(31) { zip.write(spaces1MiB) }
            zip.write(']'.code)
        }
        val finalChunkWithMissing = gzipPayload { zip ->
            zip.write("""[{"id":1,"etag":"e1","title":"T","content":"C","category":"","modified":1787558400},{"id":999}""".toByteArray(Charsets.UTF_8))
            repeat(31) { zip.write(spaces1MiB) }
            zip.write(']'.code)
        }
        val fallbackNote = gzipPayload { zip ->
            zip.write("""{"id":999,"etag":"e9","title":"Missing","content":"C","category":"","modified":1787558400""".toByteArray(Charsets.UTF_8))
            repeat(5) { zip.write(spaces1MiB) }
            zip.write('}'.code)
        }

        // 4 chunks * ~31 MiB = ~124 MiB (< 128 MiB); fallback note is ~5 MiB (< 32 MiB, > ~4 MiB remaining).
        repeat(3) { index ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Encoding", "gzip")
                    .setHeader("X-Notes-Chunk-Cursor", "page-${index + 2}")
                    .setBody(Buffer().write(fullChunk)),
            )
        }
        server.enqueue(
            MockResponse()
                .setHeader("Content-Encoding", "gzip")
                .setBody(Buffer().write(finalChunkWithMissing)),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Encoding", "gzip")
                .setBody(Buffer().write(fallbackNote)),
        )

        val failure = assertFailsWith<NextcloudConnectionException> { api.notes() }

        assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
        assertEquals(5, server.requestCount)
    }

    private fun gzipPayload(writer: (GZIPOutputStream) -> Unit): ByteArray {
        val out = Buffer()
        GZIPOutputStream(out.outputStream()).use(writer)
        return out.readByteArray()
    }

    private fun <T> withHttpsApi(block: suspend (MockWebServer, HttpNextcloudNotesApi) -> T): T = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTrust = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val server = MockWebServer().apply { useHttps(serverTrust.sslSocketFactory(), false); start() }
        try {
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            block(server, HttpNextcloudNotesApi(NextcloudCredentials(server.url("/").toString(), "test-user", "test-password"), client))
        } finally {
            server.shutdown()
        }
    }
}
