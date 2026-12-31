package com.kgs.notes.nextcloud

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

class NextcloudLoginFlowTest {
    private fun <T> withHttpsServer(block: suspend (MockWebServer, OkHttpClient) -> T): T = runBlocking {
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
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                .build()
            block(server, client)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a stock HTTPS server starts Login Flow v2 without credentials`() = runBlocking {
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
            val loginUrl = server.url("/login/v2/flow/browser-token")
            val pollUrl = server.url("/login/v2/poll")
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "poll": {"token": "one-time-token", "endpoint": "$pollUrl"},
                      "login": "$loginUrl"
                    }
                    """.trimIndent(),
                ),
            )
            val flow = HttpNextcloudLoginFlow(
                client = OkHttpClient.Builder()
                    .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
                    .build(),
            )

            val challenge = flow.begin(server.url("/cloud/").toString())

            assertEquals(loginUrl.toString(), challenge.loginUrl)
            assertEquals(pollUrl.toString(), challenge.pollUrl)
            assertEquals("one-time-token", challenge.token)
            assertEquals("/cloud/index.php/login/v2", server.takeRequest(1, TimeUnit.SECONDS)?.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `login challenge toString redacts token and URLs`() {
        val challenge = NextcloudLoginChallenge(
            serverUrl = "https://cloud.invalid/",
            loginUrl = "https://cloud.invalid/login/v2/flow/secret-flow",
            pollUrl = "https://cloud.invalid/login/v2/poll",
            token = "super-secret-poll-token",
        )

        val rendered = challenge.toString()

        assertEquals("NextcloudLoginChallenge(<redacted>)", rendered)
        assertFalse(rendered.contains("super-secret-poll-token"))
        assertFalse(rendered.contains("cloud.invalid"))
        assertFalse(rendered.contains("secret-flow"))
    }

    @Test
    fun `canonical server address rejects leading slashes, control chars, and insecure URLs`() {
        for (invalid in listOf("", "   ", "//evil.invalid", "/cloud", "\\\\evil.invalid", "cloud.invalid\r\nX: 1", "cloud.invalid\u0000")) {
            val failure = assertFailsWith<NextcloudConnectionException> {
                canonicalNextcloudServerAddress(invalid)
            }
            assertEquals(NextcloudConnectionFailure.INVALID_SERVER_URL, failure.failure, "for input '$invalid'")
        }
        val insecure = assertFailsWith<NextcloudConnectionException> {
            canonicalNextcloudServerAddress("http://cloud.invalid/nextcloud")
        }
        assertEquals(NextcloudConnectionFailure.INSECURE_SERVER, insecure.failure)
        assertEquals("https://cloud.invalid/nextcloud/", canonicalNextcloudServerAddress("cloud.invalid/nextcloud"))
    }

    @Test
    fun `begin enforces same-origin HTTPS on loginUrl and pollUrl and allows fragments only on loginUrl`() = withHttpsServer { server, client ->
        val flow = HttpNextcloudLoginFlow(client)
        val serverUrl = server.url("/cloud/").toString()
        val sameOriginLogin = server.url("/login/v2/flow/tok#step=1").toString()
        val sameOriginPoll = server.url("/login/v2/poll").toString()

        // Fragment allowed on loginUrl.
        server.enqueue(MockResponse().setBody("""{"poll":{"token":"t1","endpoint":"$sameOriginPoll"},"login":"$sameOriginLogin"}"""))
        val ok = flow.begin(serverUrl)
        assertEquals(sameOriginLogin, ok.loginUrl)

        // Cross-origin loginUrl rejected.
        server.enqueue(MockResponse().setBody("""{"poll":{"token":"t1","endpoint":"$sameOriginPoll"},"login":"https://evil.invalid/login"}"""))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { flow.begin(serverUrl) }.failure,
        )

        // Cross-origin pollUrl rejected.
        server.enqueue(MockResponse().setBody("""{"poll":{"token":"t1","endpoint":"https://evil.invalid/poll"},"login":"$sameOriginLogin"}"""))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { flow.begin(serverUrl) }.failure,
        )

        // Different port pollUrl rejected.
        val otherPortPoll = "https://localhost:${server.port + 1}/login/v2/poll"
        server.enqueue(MockResponse().setBody("""{"poll":{"token":"t1","endpoint":"$otherPortPoll"},"login":"$sameOriginLogin"}"""))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { flow.begin(serverUrl) }.failure,
        )

        // Fragment on pollUrl rejected.
        server.enqueue(MockResponse().setBody("""{"poll":{"token":"t1","endpoint":"$sameOriginPoll#frag"},"login":"$sameOriginLogin"}"""))
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> { flow.begin(serverUrl) }.failure,
        )
    }

    @Test
    fun `poll form-encodes token and validates same-origin canonical server URL`() = withHttpsServer { server, client ->
        val flow = HttpNextcloudLoginFlow(client)
        val serverUrl = server.url("/cloud/").toString()
        val pollUrl = server.url("/login/v2/poll").toString()
        val returnedServer = server.url("/cloud").toString()
        server.enqueue(
            MockResponse().setBody(
                """{"server":"$returnedServer","loginName":"river","appPassword":"app-secret"}""",
            ),
        )
        val challenge = NextcloudLoginChallenge(
            serverUrl = serverUrl,
            loginUrl = server.url("/login/v2/flow/abc").toString(),
            pollUrl = pollUrl,
            token = "tok&a=b+c/d",
        )

        val credentials = assertNotNull(flow.poll(challenge))

        assertEquals(serverUrl, credentials.serverUrl)
        assertEquals("river", credentials.loginName)
        assertEquals("app-secret", credentials.appPassword)
        val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals("token=tok%26a%3Db%2Bc%2Fd", request.body.readUtf8())
    }

    @Test
    fun `poll rejects blank token, cross-origin pollUrl, cross-origin server, and query-bearing or insecure server`() = withHttpsServer { server, client ->
        val flow = HttpNextcloudLoginFlow(client)
        val serverUrl = server.url("/cloud/").toString()
        val pollUrl = server.url("/login/v2/poll").toString()
        val loginUrl = server.url("/login/v2/flow/abc").toString()

        // Blank token rejected before making a request.
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> {
                flow.poll(NextcloudLoginChallenge(serverUrl, loginUrl, pollUrl, "   "))
            }.failure,
        )
        // Cross-origin pollUrl rejected before making a request.
        assertEquals(
            NextcloudConnectionFailure.INVALID_RESPONSE,
            assertFailsWith<NextcloudConnectionException> {
                flow.poll(NextcloudLoginChallenge(serverUrl, loginUrl, "https://evil.invalid/poll", "tok"))
            }.failure,
        )
        assertEquals(0, server.requestCount)

        val challenge = NextcloudLoginChallenge(serverUrl, loginUrl, pollUrl, "tok")
        val badServers = listOf(
            "https://evil.invalid/cloud",
            "https://localhost:${server.port}/cloud?injected=1",
            "https://localhost:${server.port}/cloud#frag",
            "http://localhost:${server.port}/cloud",
            "localhost:${server.port}/cloud",
        )
        for (badServer in badServers) {
            server.enqueue(
                MockResponse().setBody(
                    """{"server":"$badServer","loginName":"river","appPassword":"secret"}""",
                ),
            )
            val failure = assertFailsWith<NextcloudConnectionException> { flow.poll(challenge) }
            assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure, "for server '$badServer'")
        }
    }

    @Test
    fun `begin and poll reject JsonNull and non-string fields`() = withHttpsServer { server, client ->
        val flow = HttpNextcloudLoginFlow(client)
        val serverUrl = server.url("/cloud/").toString()
        val pollUrl = server.url("/login/v2/poll").toString()
        val loginUrl = server.url("/login/v2/flow/abc").toString()

        val badBeginBodies = listOf(
            """{"poll":null,"login":"$loginUrl"}""",
            """{"poll":{"token":null,"endpoint":"$pollUrl"},"login":"$loginUrl"}""",
            """{"poll":{"token":123,"endpoint":"$pollUrl"},"login":"$loginUrl"}""",
            """{"poll":{"token":"tok","endpoint":"$pollUrl"},"login":null}""",
        )
        for (body in badBeginBodies) {
            server.enqueue(MockResponse().setBody(body))
            val failure = assertFailsWith<NextcloudConnectionException> { flow.begin(serverUrl) }
            assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
        }

        val challenge = NextcloudLoginChallenge(serverUrl, loginUrl, pollUrl, "tok")
        val badPollBodies = listOf(
            """{"server":"$serverUrl","loginName":null,"appPassword":"secret"}""",
            """{"server":"$serverUrl","loginName":"river","appPassword":null}""",
            """{"server":"$serverUrl","loginName":42,"appPassword":"secret"}""",
            """{"server":"$serverUrl","loginName":"river\r\n","appPassword":"secret"}""",
        )
        for (body in badPollBodies) {
            server.enqueue(MockResponse().setBody(body))
            val failure = assertFailsWith<NextcloudConnectionException> { flow.poll(challenge) }
            assertEquals(NextcloudConnectionFailure.INVALID_RESPONSE, failure.failure)
        }
    }

    @Test
    fun `begin and poll never follow redirects even with a custom redirect-following client`() = withHttpsServer { server, baseClient ->
        val redirectingClient = baseClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val flow = HttpNextcloudLoginFlow(redirectingClient)
        val serverUrl = server.url("/cloud/").toString()
        val redirectTarget = server.url("/redirected").toString()

        var expectedRequests = 0
        for (code in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", redirectTarget))
            val failure = assertFailsWith<NextcloudConnectionException> { flow.begin(serverUrl) }
            assertEquals(NextcloudConnectionFailure.SERVER_REJECTED_REQUEST, failure.failure)
            expectedRequests += 1
            assertEquals(expectedRequests, server.requestCount)
        }

        val challenge = NextcloudLoginChallenge(
            serverUrl = serverUrl,
            loginUrl = server.url("/login/v2/flow/abc").toString(),
            pollUrl = server.url("/login/v2/poll").toString(),
            token = "tok",
        )
        for (code in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", redirectTarget))
            val failure = assertFailsWith<NextcloudConnectionException> { flow.poll(challenge) }
            assertEquals(NextcloudConnectionFailure.SERVER_REJECTED_REQUEST, failure.failure)
            expectedRequests += 1
            assertEquals(expectedRequests, server.requestCount)
        }
    }
}
