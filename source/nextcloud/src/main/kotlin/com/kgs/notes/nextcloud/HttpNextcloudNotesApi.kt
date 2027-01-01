package com.kgs.notes.nextcloud

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class NextcloudApiException(
    val statusCode: Int,
) : IOException("NEXTCLOUD_HTTP_$statusCode")

class HttpNextcloudNotesApi(
    credentials: NextcloudCredentials,
    client: OkHttpClient = nextcloudHttpClient(),
) : NextcloudNotesApi {
    private val serverUrl: HttpUrl = canonicalNextcloudServerAddress(credentials.serverUrl).toHttpUrlOrNull()
        ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_SERVER_URL)
    private val authorization: String = run {
        require(!credentials.loginName.hasInvalidCredentialChars() && !credentials.appPassword.hasInvalidCredentialChars()) {
            "Invalid Nextcloud credentials"
        }
        Credentials.basic(credentials.loginName, credentials.appPassword, Charsets.UTF_8)
    }
    private val readClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    // OkHttp silently resends a request whose pooled connection drops. A resent
    // create publishes a second Note, so writes fail instead and the engine retries
    // them knowing the first attempt may have reached the server.
    private val writeClient: OkHttpClient = readClient.newBuilder()
        .retryOnConnectionFailure(false)
        .build()

    override suspend fun capabilities(): NotesCapabilities = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("ocs/v2.php/cloud/capabilities"))
            .newBuilder()
            .addQueryParameter("format", "json")
            .build()
        val request = authenticatedRequest(endpoint)
            .header("OCS-APIRequest", "true")
            .get()
            .build()
        val root = executeObject(
            request = request,
            via = readClient,
            limit = ResponseLimits.SMALL_DOCUMENT_BYTES,
        )
        val versions = try {
            root.getValue("ocs").jsonObject
                .getValue("data").jsonObject
                .getValue("capabilities").jsonObject
                .getValue("notes").jsonObject
                .getValue("api_version").jsonArray
                .map { element ->
                    val primitive = element as? JsonPrimitive
                        ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
                    if (!primitive.isString) {
                        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
                    }
                    primitive.content
                }
        } catch (failure: NextcloudConnectionException) {
            throw failure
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

    override suspend fun notes(): List<RemoteNote> = when (val listing = notes(null)) {
        is NotesListing.Snapshot -> listing.notes
        NotesListing.NotModified -> throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
    }

    override suspend fun notes(ifNoneMatch: String?): NotesListing = withContext(Dispatchers.IO) {
        val conditionalTag = ifNoneMatch?.trim()?.takeIf { it.isNotBlank() && !it.any(Char::isISOControl) }
        val result = linkedMapOf<Long, RemoteNote>()
        val referencedIds = linkedSetOf<Long>()
        val cursors = hashSetOf<String>()
        var cursor: String? = null
        var chunks = 0
        var listedBytes = 0L
        var firstChunkEtag: String? = null
        do {
            val endpointBuilder = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes"))
                .newBuilder()
                .addQueryParameter("chunkSize", CHUNK_SIZE.toString())
            cursor?.let { endpointBuilder.addQueryParameter("chunkCursor", it) }
            val requestBuilder = authenticatedRequest(endpointBuilder.build()).get()
            if (chunks == 0 && conditionalTag != null) {
                requestBuilder.header("If-None-Match", conditionalTag)
            }
            val request = requestBuilder.build()
            var retryUnconditionally = false
            readClient.executeCancellable(request) { response ->
                if (response.code == 304) {
                    if (conditionalTag != null && chunks == 0) {
                        if (response.header("X-Notes-Chunk-Cursor").isNullOrBlank()) {
                            return@withContext NotesListing.NotModified
                        }
                        retryUnconditionally = true
                        return@executeCancellable
                    }
                    throw NextcloudApiException(response.code)
                }
                if (!response.isSuccessful) throw NextcloudApiException(response.code)
                val remaining = ResponseLimits.NOTES_LISTING_BYTES - listedBytes
                val limit = minOf(ResponseLimits.NOTES_RESPONSE_BYTES, remaining)
                val body = response.body.boundedBody(limit)
                listedBytes += body.byteCount
                parseNotes(body.text).forEach { element ->
                    val id = element.requiredLong("id")
                    referencedIds += id
                    // The terminal chunk also includes id-only references to
                    // Notes returned by preceding chunks. Keep their full data.
                    if (element.size != 1 || "id" !in element) result[id] = parseNote(element)
                }
                if (chunks == 0) {
                    firstChunkEtag = response.header("ETag")
                        ?.trim()
                        ?.takeIf { it.isNotBlank() && !it.any(Char::isISOControl) }
                }
                val rawCursor = response.header("X-Notes-Chunk-Cursor")?.takeIf(String::isNotBlank)
                if (rawCursor != null) {
                    if (rawCursor.length > MAX_CURSOR_LENGTH || rawCursor.any(Char::isISOControl)) {
                        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
                    }
                    if (!cursors.add(rawCursor)) {
                        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
                    }
                }
                cursor = rawCursor
            }
            if (retryUnconditionally) {
                return@withContext notes(ifNoneMatch = null)
            }
            chunks += 1
            if (cursor != null && chunks >= MAX_CHUNKS) {
                throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
            }
        } while (cursor != null)
        // An id-only record must never silently remove a Note from a snapshot.
        // If the server did not include its full data, obtain it explicitly.
        val missingIds = referencedIds.filterNot(result::containsKey)
        if (missingIds.size > MAX_FALLBACK_NOTE_FETCHES) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        for (id in missingIds) {
            val remaining = ResponseLimits.NOTES_LISTING_BYTES - listedBytes
            val limit = minOf(ResponseLimits.NOTES_RESPONSE_BYTES, remaining)
            val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes/$id"))
            val (obj, byteCount) = executeObjectWithBytes(
                request = authenticatedRequest(endpoint).get().build(),
                via = readClient,
                limit = limit,
            )
            listedBytes += byteCount
            result[id] = parseNote(obj)
        }
        val snapshotEtag = if (
            chunks == 1 &&
            result.size < CHUNK_SIZE &&
            missingIds.isEmpty() &&
            firstChunkEtag != null
        ) {
            firstChunkEtag
        } else {
            null
        }
        NotesListing.Snapshot(notes = result.values.toList(), etag = snapshotEtag)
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
            .header("If-Match", formatIfMatchHeader(expectedEtag))
            .put(note.requestBody())
            .build()
        parseNote(executeObject(request, writeClient))
    }

    override suspend fun delete(id: Long): Unit = withContext(Dispatchers.IO) {
        val endpoint = requireNotNull(serverUrl.resolve("index.php/apps/notes/api/v1/notes/$id"))
        val request = authenticatedRequest(endpoint).delete().build()
        writeClient.executeCancellable(request) { response ->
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
        val root = executeObject(
            request = authenticatedRequest(endpoint).put(body).build(),
            via = writeClient,
            limit = ResponseLimits.SMALL_DOCUMENT_BYTES,
        )
        NotesSettings(root.requiredString("fileSuffix"))
    }

    private fun formatIfMatchHeader(expectedEtag: String): String {
        if (expectedEtag.isBlank() || expectedEtag.any(Char::isISOControl)) {
            throw IllegalArgumentException("Invalid Nextcloud Note revision")
        }
        if (expectedEtag.length >= 2 && expectedEtag.startsWith('"') && expectedEtag.endsWith('"')) {
            val inner = expectedEtag.substring(1, expectedEtag.length - 1)
            if (inner.isBlank() || '"' in inner) {
                throw IllegalArgumentException("Invalid Nextcloud Note revision")
            }
            return expectedEtag
        }
        if ('"' in expectedEtag) {
            throw IllegalArgumentException("Invalid Nextcloud Note revision")
        }
        return "\"$expectedEtag\""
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

    private suspend fun executeObject(
        request: Request,
        via: OkHttpClient = readClient,
        limit: Long = ResponseLimits.NOTES_RESPONSE_BYTES,
    ): JsonObject = executeObjectWithBytes(request, via, limit).first

    private suspend fun executeObjectWithBytes(
        request: Request,
        via: OkHttpClient = readClient,
        limit: Long = ResponseLimits.NOTES_RESPONSE_BYTES,
    ): Pair<JsonObject, Long> = via.executeCancellable(request) { response ->
        if (!response.isSuccessful) throw NextcloudApiException(response.code)
        val body = response.body.boundedBody(limit)
        val obj = try {
            parseElement(body.text).jsonObject
        } catch (failure: NextcloudConnectionException) {
            throw failure
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        obj to body.byteCount
    }

    private fun parseNotes(value: String): List<JsonObject> {
        val notes = try {
            parseElement(value).jsonArray
        } catch (failure: NextcloudConnectionException) {
            throw failure
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        return try {
            notes.map { it.jsonObject }
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
    }

    private fun parseNote(element: JsonElement): RemoteNote {
        val note = try {
            element.jsonObject
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
        return try {
            // error=true: the server could not read the file. Its `content` is an error message and its
            // `readonly` describes the failure, not permissions; neither may become Note data.
            val readError = (note["error"] as? JsonPrimitive)?.booleanOrNull == true
            RemoteNote(
                id = note.requiredLong("id"),
                etag = note.requiredString("etag"),
                title = note.requiredString("title"),
                markdown = if (readError) "" else note.requiredString("content"),
                category = note.optionalString("category"),
                favorite = (note["favorite"] as? JsonPrimitive)?.booleanOrNull ?: false,
                modifiedAt = Instant.ofEpochSecond(note.requiredLong("modified")),
                readOnly = if (readError) false else (note["readonly"] as? JsonPrimitive)?.booleanOrNull ?: false,
                contentUnavailable = readError,
            )
        } catch (failure: NextcloudConnectionException) {
            throw failure
        } catch (failure: Exception) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
        }
    }

    private fun parseElement(value: String): JsonElement = try {
        JSON.parseToJsonElement(value)
    } catch (failure: Exception) {
        throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE, failure)
    }

    private fun JsonObject.requiredString(name: String): String {
        val primitive = get(name) as? JsonPrimitive
            ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        if (!primitive.isString) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        return primitive.content
    }

    private fun JsonObject.optionalString(name: String): String {
        val element = get(name) ?: return ""
        if (element is JsonNull) return ""
        val primitive = element as? JsonPrimitive
            ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        if (!primitive.isString) {
            throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)
        }
        return primitive.content
    }

    private fun JsonObject.requiredLong(name: String): Long =
        (get(name) as? JsonPrimitive)?.longOrNull
            ?: throw NextcloudConnectionException(NextcloudConnectionFailure.INVALID_RESPONSE)

    private fun String.hasInvalidCredentialChars(): Boolean =
        any { it == '\r' || it == '\n' || it == '\u0000' }

    private companion object {
        const val USER_AGENT = "KGS Notes Android"
        const val CHUNK_SIZE = 100
        const val MAX_CHUNKS = 10_000
        const val MAX_CURSOR_LENGTH = 512
        const val MAX_FALLBACK_NOTE_FETCHES = 200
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
