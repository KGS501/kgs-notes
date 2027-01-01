package com.kgs.notes.nextcloud

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class NextcloudLoginChallenge(
    val serverUrl: String,
    val loginUrl: String,
    val pollUrl: String,
    val token: String,
) {
    override fun toString(): String = "NextcloudLoginChallenge(<redacted>)"
}

class NextcloudCredentials(
    val serverUrl: String,
    val loginName: String,
    val appPassword: String,
) {
    override fun toString(): String = "NextcloudCredentials(<redacted>)"
}

enum class NextcloudConnectionFailure {
    INVALID_SERVER_URL,
    INSECURE_SERVER,
    INVALID_RESPONSE,
    SERVER_REJECTED_REQUEST,
}

class NextcloudConnectionException(
    val failure: NextcloudConnectionFailure,
    cause: Throwable? = null,
) : IOException(failure.name, cause)

interface NextcloudLoginFlow {
    suspend fun begin(serverUrl: String): NextcloudLoginChallenge

    /** Returns null while authorization is still pending. */
    suspend fun poll(challenge: NextcloudLoginChallenge): NextcloudCredentials?
}

fun canonicalNextcloudServerAddress(value: String): String = canonicalServerUrl(value).toString()

class HttpNextcloudLoginFlow(
    client: OkHttpClient = nextcloudHttpClient(),
) : NextcloudLoginFlow {
    private val httpClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    override suspend fun begin(serverUrl: String): NextcloudLoginChallenge = withContext(Dispatchers.IO) {
        val canonicalServer = canonicalServerUrl(serverUrl)
        val endpoint = canonicalServer.resolve("index.php/login/v2")
            ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_SERVER_URL)
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(ByteArray(0).toRequestBody())
            .build()
        httpClient.executeCancellable(request) { response ->
            if (!response.isSuccessful) {
                throw NextcloudConnectionException(NextcloudConnectionFailure.SERVER_REJECTED_REQUEST)
            }
            val root = parseObject(response.body.boundedString(ResponseLimits.SMALL_DOCUMENT_BYTES))
            val poll = root["poll"] as? JsonObject
                ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
            val token = poll.string("token")
            val pollUrl = requireSameOriginHttpsUrl(poll.string("endpoint"), canonicalServer, allowFragment = false)
            val loginUrl = requireSameOriginHttpsUrl(root.string("login"), canonicalServer, allowFragment = true)
            NextcloudLoginChallenge(
                serverUrl = canonicalServer.toString(),
                loginUrl = loginUrl.toString(),
                pollUrl = pollUrl.toString(),
                token = token,
            )
        }
    }

    override suspend fun poll(challenge: NextcloudLoginChallenge): NextcloudCredentials? = withContext(Dispatchers.IO) {
        if (challenge.token.isBlank()) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        val canonicalServer = canonicalServerUrl(challenge.serverUrl)
        val pollUrl = requireSameOriginHttpsUrl(challenge.pollUrl, canonicalServer, allowFragment = false)
        val body = FormBody.Builder(Charsets.UTF_8)
            .add("token", challenge.token)
            .build()
        val request = Request.Builder()
            .url(pollUrl)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(body)
            .build()
        httpClient.executeCancellable(request) { response ->
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) {
                throw NextcloudConnectionException(NextcloudConnectionFailure.SERVER_REJECTED_REQUEST)
            }
            val root = parseObject(response.body.boundedString(ResponseLimits.SMALL_DOCUMENT_BYTES))
            val returnedServer = parseReturnedServerUrl(root.string("server"), canonicalServer)
            val loginName = root.string("loginName")
            val appPassword = root.string("appPassword")
            if (loginName.hasInvalidCredentialChars() || appPassword.hasInvalidCredentialChars()) {
                throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
            }
            NextcloudCredentials(
                serverUrl = returnedServer.toString(),
                loginName = loginName,
                appPassword = appPassword,
            )
        }
    }

    private fun parseReturnedServerUrl(value: String, expectedOrigin: HttpUrl): HttpUrl {
        val trimmed = value.trim()
        if (!trimmed.contains("://")) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        val parsed = try {
            canonicalServerUrl(trimmed)
        } catch (failure: NextcloudConnectionException) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        if (parsed.scheme != "https" || parsed.host != expectedOrigin.host || parsed.port != expectedOrigin.port) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        return parsed
    }

    private fun requireSameOriginHttpsUrl(
        value: String,
        expectedOrigin: HttpUrl,
        allowFragment: Boolean,
    ): HttpUrl {
        if (value.any(Char::isISOControl)) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        val parsed = value.toHttpUrlOrNull()
            ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        if (
            parsed.scheme != "https" ||
            parsed.host != expectedOrigin.host ||
            parsed.port != expectedOrigin.port ||
            parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() ||
            (!allowFragment && parsed.fragment != null)
        ) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        return parsed
    }

    private fun parseObject(value: String): JsonObject = try {
        JSON.parseToJsonElement(value).jsonObject
    } catch (failure: Exception) {
        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
    }

    private fun JsonObject.string(name: String): String {
        val primitive = get(name) as? JsonPrimitive
            ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        if (!primitive.isString || primitive.content.isBlank()) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        return primitive.content
    }

    private fun String.hasInvalidCredentialChars(): Boolean =
        any { it == '\r' || it == '\n' || it == '\u0000' }

    private companion object {
        const val USER_AGENT = "KGS Notes Android"
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

private fun canonicalServerUrl(value: String): HttpUrl {
    val trimmed = value.trim()
    if (trimmed.isEmpty() || trimmed.any(Char::isISOControl) || trimmed.startsWith("/") || trimmed.startsWith("\\")) {
        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_SERVER_URL)
    }
    val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    val parsed = candidate.toHttpUrlOrNull()
        ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_SERVER_URL)
    if (parsed.scheme != "https") {
        throw NextcloudConnectionException(NextcloudConnectionFailure.INSECURE_SERVER)
    }
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null) {
        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_SERVER_URL)
    }
    val path = parsed.encodedPath.trimEnd('/') + "/"
    return parsed.newBuilder().encodedPath(path).build()
}
