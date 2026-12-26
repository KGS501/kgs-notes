package com.kgs.notes.nextcloud

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class NextcloudApiException(
    val statusCode: Int,
) : IOException("NEXTCLOUD_HTTP_$statusCode")

class HttpNextcloudNotesApi(
    credentials: NextcloudCredentials,
    private val client: OkHttpClient = nextcloudHttpClient(),
) : NextcloudNotesApi {
    private val serverUrl: HttpUrl = canonicalNextcloudServerAddress(credentials.serverUrl).toHttpUrlOrNull()
        ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_SERVER_URL)
    private val authorization = Credentials.basic(credentials.loginName, credentials.appPassword)
    // OkHttp silently resends a request whose pooled connection drops. A resent
    // create publishes a second Note, so writes fail instead and the engine retries
    // them knowing the first attempt may have reached the server.
    private val writeClient: OkHttpClient = client.newBuilder().retryOnConnectionFailure(false).build()

    override suspend fun capabilities(): NotesCapabilities = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("ocs/v2.php/cloud/capabilities"))
            .newBuilder()
            .addQueryParameter("format", "json")
            .build()
        val request = authenticatedRequest(endpoint)
            .header("OCS-APIRequest", "true")
            .get()
            .build()
        val root = executeObject(request)
        val versions = try {
            root.getValue("ocs").jsonObject
                .getValue("data").jsonObject
                .getValue("capabilities").jsonObject
                .getValue("notes").jsonObject
                .getValue("api_version").jsonArray
                .map { it.jsonPrimitive.content }
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        NotesCapabilities(
            apiVersion = versions
                .filter { it.substringBefore('.') == "1" }
                .maxWithOrNull(::compareApiVersions)
                ?: "0",
        )
    }

    override suspend fun notes(): List<RemoteNote> = withContext(Dispatchers.IO) {
        val result = linkedMapOf<Long, RemoteNote>()
        val referencedIds = linkedSetOf<Long>()
        val cursors = hashSetOf<String>()
        var cursor: String? = null
        var chunks = 0
        var listedBytes = 0L
        do {
            val endpointBuilder = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes"))
                .newBuilder()
                .addQueryParameter("chunkSize", CHUNK_SIZE.toString())
            cursor?.let { endpointBuilder.addQueryParameter("chunkCursor", it) }
            val request = authenticatedRequest(endpointBuilder.build()).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw NextcloudApiException(response.code)
                val page = response.body.boundedString(ResponseLimits.NOTES_RESPONSE_BYTES)
                listedBytes += page.length
                if (listedBytes > ResponseLimits.NOTES_LISTING_BYTES) {
                    throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
                }
                parseNotes(page).forEach { element ->
                    val id = element.requiredLong("id")
                    referencedIds += id
                    // The terminal chunk also includes id-only references to
                    // Notes returned by preceding chunks. Keep their full data.
                    if (element.keys != setOf("id")) result[id] = parseNote(element)
                }
                cursor = response.header("X-Notes-Chunk-Cursor")?.takeIf(String::isNotBlank)
                if (cursor != null && !cursors.add(requireNotNull(cursor))) {
                    throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
                }
            }
            chunks += 1
            if (chunks > MAX_CHUNKS) {
                throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
            }
        } while (cursor != null)
        // An id-only record must never silently remove a Note from a snapshot.
        // If the server did not include its full data, obtain it explicitly.
        referencedIds.filterNot(result::containsKey).forEach { id -> result[id] = note(id) }
        result.values.toList()
    }

    override suspend fun note(id: Long): RemoteNote = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes/$id"))
        parseNote(executeObject(authenticatedRequest(endpoint).get().build()))
    }

    override suspend fun create(note: RemoteNoteDraft): RemoteNote = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes"))
        val body = note.requestBody()
        val request = authenticatedRequest(endpoint).post(body).build()
        parseNote(executeObject(request, writeClient))
    }

    override suspend fun update(
        id: Long,
        expectedEtag: String,
        note: RemoteNoteDraft,
    ): RemoteNote = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes/$id"))
        val request = authenticatedRequest(endpoint)
            // Notes returns an unquoted JSON token, but HTTP conditional writes
            // compare quoted entity tags. Sending the token raw yields HTTP 412.
            .header("If-Match", if (expectedEtag.startsWith('"') && expectedEtag.endsWith('"')) {
                expectedEtag
            } else {
                "\"$expectedEtag\""
            })
            .put(note.requestBody())
            .build()
        parseNote(executeObject(request, writeClient))
    }

    override suspend fun delete(id: Long): Unit = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes/$id"))
        val request = authenticatedRequest(endpoint).delete().build()
        writeClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw NextcloudApiException(response.code)
        }
    }

    override suspend fun updateFavorite(id: Long, favorite: Boolean): RemoteNote = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes/$id"))
        // Notes allows changing only `favorite` on read-only Notes; any other attribute would be rejected.
        val body = buildJsonObject { put("favorite", favorite) }.toString().toRequestBody(JSON_MEDIA_TYPE)
        parseNote(executeObject(authenticatedRequest(endpoint).put(body).build(), writeClient))
    }

    override suspend fun updateSettings(fileSuffix: String): NotesSettings = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/settings"))
        val body = buildJsonObject { put("fileSuffix", fileSuffix) }
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val root = executeObject(authenticatedRequest(endpoint).put(body).build(), writeClient)
        NotesSettings(root.requiredString("fileSuffix"))
    }

    private fun RemoteNoteDraft.requestBody() = buildJsonObject {
        put("title", title)
        put("content", markdown)
        put("category", category)
        put("favorite", favorite)
        put("modified", modifiedAt.epochSecond)
    }.toString().toRequestBody(JSON_MEDIA_TYPE)

    private fun authenticatedRequest(url: HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .header("Accept", "application/json")
        .header("Authorization", authorization)
        .header("User-Agent", USER_AGENT)

    private fun executeObject(request: Request, via: OkHttpClient = client): JsonObject = via.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw NextcloudApiException(response.code)
        parseElement(response.body.boundedString(ResponseLimits.NOTES_RESPONSE_BYTES)).jsonObject
    }

    private fun parseNotes(value: String): List<JsonObject> {
        val notes = try {
            parseElement(value).jsonArray
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        return try {
            notes.map { it.jsonObject }
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
    }

    private fun parseNote(element: kotlinx.serialization.json.JsonElement): RemoteNote {
        val note = try {
            element.jsonObject
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        return try {
            // error=true: the server could not read the file. Its `content` is an error message and its
            // `readonly` describes the failure, not permissions; neither may become Note data.
            val readError = (note["error"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull == true
            RemoteNote(
                id = note.requiredLong("id"),
                etag = note.requiredString("etag"),
                title = note.requiredString("title"),
                markdown = if (readError) "" else note.requiredString("content"),
                category = note.optionalString("category"),
                favorite = note["favorite"]?.jsonPrimitive?.booleanOrNull ?: false,
                modifiedAt = Instant.ofEpochSecond(note.requiredLong("modified")),
                readOnly = if (readError) false else note["readonly"]?.jsonPrimitive?.booleanOrNull ?: false,
                contentUnavailable = readError,
            )
        } catch (failure: NextcloudConnectionException) {
            throw failure
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
    }

    private fun parseElement(value: String) = try {
        JSON.parseToJsonElement(value)
    } catch (failure: Exception) {
        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
    }

    private fun JsonObject.requiredString(name: String): String = getValue(name).jsonPrimitive.content

    private fun JsonObject.optionalString(name: String): String = get(name)?.jsonPrimitive?.content.orEmpty()

    private fun JsonObject.requiredLong(name: String): Long = get(name)?.jsonPrimitive?.longOrNull
        ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)

    private companion object {
        const val USER_AGENT = "KGS Notes Android"
        const val CHUNK_SIZE = 100
        const val MAX_CHUNKS = 10_000
        val JSON = Json { ignoreUnknownKeys = true }
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun compareApiVersions(left: String, right: String): Int {
            val leftParts = left.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val rightParts = right.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val length = maxOf(leftParts.size, rightParts.size)
            repeat(length) { index ->
                val comparison = (leftParts.getOrNull(index) ?: 0).compareTo(rightParts.getOrNull(index) ?: 0)
                if (comparison != 0) return comparison
            }
            return 0
        }
    }
}
