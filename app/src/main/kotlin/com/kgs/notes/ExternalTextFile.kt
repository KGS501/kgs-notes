package com.kgs.notes

import com.kgs.notes.design.R.string as UiR

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

internal fun isExternalFileIntentAllowed(action: String?, scheme: String?, flags: Int): Boolean {
    if (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return false
    if (action != Intent.ACTION_VIEW && action != Intent.ACTION_EDIT) return false
    // Never let an exported Activity read its own private files through a file:// intent.
    return scheme == "content"
}

/** Android's file grant is the authority; a filename is never resolved to a filesystem path. */
internal data class ExternalFileRequest(val uri: Uri, val mimeType: String?, val flags: Int) {
    companion object {
        fun from(intent: Intent): ExternalFileRequest? {
            val uri = intent.data ?: return null
            if (!isExternalFileIntentAllowed(intent.action, uri.scheme, intent.flags)) return null
            return ExternalFileRequest(uri, intent.type, intent.flags)
        }
    }
}

internal open class ExternalFileProblem(val explanationRes: Int, cause: Throwable? = null) : Exception(cause)

/** The provider may now hold the original, nothing, or any prefix of [attempted]. */
internal class UncertainExternalWrite(val attempted: ByteArray, cause: Throwable) :
    ExternalFileProblem(UiR.ui_the_file_app_may_have_kept_only_part_of_this_file_your_full_text_is_kept_here, cause)

/** Contents a failed write of ours can leave behind: the expected bytes or a prefix of an interrupted attempt. */
internal fun providerHoldsOwnContents(actual: ByteArray, expected: ByteArray, interrupted: List<ByteArray>): Boolean =
    actual.contentEquals(expected) || interrupted.any { attempt ->
        actual.size <= attempt.size && actual.indices.all { actual[it] == attempt[it] }
    }

/** Compares a stream against [expected] in bounded chunks without copying the full stream to heap. */
internal fun streamMatchesBytes(input: InputStream, expected: ByteArray): Boolean {
    val buffer = ByteArray(8192)
    var offset = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return offset == expected.size
        if (count == 0) continue
        if (offset + count > expected.size) return false
        for (i in 0 until count) {
            if (buffer[i] != expected[offset + i]) return false
        }
        offset += count
    }
}

/** Encoding and line endings belong to the original file, not the Markdown renderer. */
internal data class ExternalTextFormat(
    val charsetName: String,
    val bom: ByteArray,
    val lineEnding: String,
) {
    fun encode(text: String): ByteArray {
        val encoder = Charset.forName(charsetName).newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val formatted = if (lineEnding == "\n" && '\r' !in text) {
            text
        } else {
            val normalized = if ('\r' in text) text.replace("\r\n", "\n").replace('\r', '\n') else text
            if (lineEnding == "\n") normalized else normalized.replace("\n", lineEnding)
        }
        val buffer = encoder.encode(java.nio.CharBuffer.wrap(formatted))
        val encoded = ByteArray(bom.size + buffer.remaining())
        bom.copyInto(encoded)
        buffer.get(encoded, bom.size, buffer.remaining())
        return encoded
    }

    companion object {
        fun decode(bytes: ByteArray): Pair<String, ExternalTextFormat> {
            val (charset, prefix) = when {
                bytes.startsWithBytes(0xef, 0xbb, 0xbf) -> "UTF-8" to 3
                bytes.startsWithBytes(0xff, 0xfe) -> "UTF-16LE" to 2
                bytes.startsWithBytes(0xfe, 0xff) -> "UTF-16BE" to 2
                else -> "UTF-8" to 0
            }
            val text = try {
                Charset.forName(charset).newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, prefix, bytes.size - prefix)).toString()
            } catch (_: Exception) {
                throw ExternalFileProblem(UiR.ui_this_file_isn_t_utf_8_or_unicode_text_its_contents_were_left_unchanged)
            }
            if ('\u0000' in text) throw ExternalFileProblem(UiR.ui_this_file_doesn_t_contain_supported_text)
            val hasCr = '\r' in text
            val lineEnding = when {
                !hasCr -> "\n"
                "\r\n" in text -> "\r\n"
                '\n' !in text -> "\r"
                else -> "\n"
            }
            val normalized = if (hasCr) text.replace("\r\n", "\n").replace('\r', '\n') else text
            return normalized to ExternalTextFormat(charset, bytes.copyOfRange(0, prefix), lineEnding)
        }

        private fun ByteArray.startsWithBytes(vararg values: Int): Boolean =
            size >= values.size && values.indices.all { this[it].toInt() and 0xff == values[it] }
    }
}

internal data class OpenedExternalTextFile(
    val name: String,
    val bytes: ByteArray,
    val text: String,
    val format: ExternalTextFormat,
    val writable: Boolean,
    val plainText: Boolean,
)

internal class ExternalTextFiles(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val ownedGrants = java.util.concurrent.ConcurrentHashMap<Uri, Int>()

    fun open(request: ExternalFileRequest): OpenedExternalTextFile {
        if (request.uri.scheme != "content") throw ExternalFileProblem(UiR.ui_open_a_markdown_or_text_file_from_a_file_app)
        if (request.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
            val grants = request.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val existing = runCatching { persistedFlags(request.uri) }.getOrNull()
            // Only acquire ownership when the previous permission state is known.
            if (grants != 0 && existing != null) runCatching {
                resolver.takePersistableUriPermission(request.uri, grants)
                ownedGrants[request.uri] = (ownedGrants[request.uri] ?: 0) or (grants and existing.inv())
            }
        }
        val name = (runCatching {
            resolver.query(request.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        }.getOrNull() ?: request.uri.lastPathSegment?.takeIf {
            it.endsWith(".md", true) || it.endsWith(".txt", true)
        })?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
        val mime = (request.mimeType ?: runCatching { resolver.getType(request.uri) }.getOrNull())
            ?.substringBefore(';')?.lowercase(Locale.ROOT)
        val extension = name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        val namedText = extension == "md" || extension == "txt"
        val knownText = mime in setOf("text/plain", "text/markdown", "text/x-markdown", "application/markdown", "application/x-markdown")
        if (!namedText && !knownText) {
            throw ExternalFileProblem(UiR.ui_kgs_notes_can_open_md_and_txt_files)
        }
        val bytes = read(request.uri)
        val (text, format) = ExternalTextFormat.decode(bytes)
        val writeGranted = context.checkUriPermission(
            request.uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
        val providerWritable = if (DocumentsContract.isDocumentUri(context, request.uri)) runCatching {
            resolver.query(request.uri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (column >= 0 && cursor.moveToFirst()) cursor.getInt(column) and DocumentsContract.Document.FLAG_SUPPORTS_WRITE != 0 else true
            } ?: true
        }.getOrDefault(false) else true
        val displayName = name?.let {
            val points = it.codePoints().toArray()
            if (points.size <= 160) it else String(points, 0, 150) + "…." + extension
        }
            ?: if (mime == "text/plain") "Note.txt" else "Note.md"
        return OpenedExternalTextFile(displayName, bytes, text, format, writeGranted && providerWritable,
            plainText = extension == "txt" || (extension != "md" && mime == "text/plain"))
    }

    fun ownedGrantFlags(uri: Uri): Int = ownedGrants[uri] ?: 0

    fun restoreOwnedGrants(uri: Uri, flags: Int) {
        ownedGrants[uri] = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    fun release(uri: Uri) {
        val flags = ownedGrants.remove(uri) ?: 0
        if (flags != 0) runCatching { resolver.releasePersistableUriPermission(uri, flags) }
    }

    private fun persistedFlags(uri: Uri): Int {
        val permission = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return 0
        return (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
    }

    fun read(uri: Uri): ByteArray = resolver.openInputStream(uri)?.use { input ->
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (result.size() + count > MAX_EXTERNAL_FILE_BYTES) {
                throw ExternalFileProblem(UiR.ui_this_file_is_too_large_to_edit_safely_on_this_device_it_was_left_unchanged)
            }
            result.write(buffer, 0, count)
        }
        result.toByteArray()
    } ?: throw ExternalFileProblem(UiR.ui_the_file_app_couldn_t_open_this_file_try_opening_it_again)

    private fun matchesContent(uri: Uri, expected: ByteArray): Boolean =
        resolver.openInputStream(uri)?.use { streamMatchesBytes(it, expected) }
            ?: throw ExternalFileProblem(UiR.ui_the_file_app_couldn_t_open_this_file_try_opening_it_again)

    /**
     * Replaces the provider's contents only while they are still the ones this session left
     * there. A failure after the provider may have truncated is reported as uncertain, so the
     * caller keeps recovery even if the editor text later equals the original again.
     */
    fun write(uri: Uri, expected: ByteArray, bytes: ByteArray, interrupted: List<ByteArray> = emptyList()) {
        val current = read(uri)
        if (!providerHoldsOwnContents(current, expected, interrupted)) {
            throw ExternalFileProblem(UiR.ui_the_original_file_changed_elsewhere_your_edits_are_kept_here_save_a_copy_to_kgs_notes)
        }
        try {
            // 'w' is provider-dependent; 'wt' explicitly truncates when replacing a longer file.
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: throw ExternalFileProblem(UiR.ui_the_file_app_couldn_t_save_this_file_your_edits_are_kept_here)
            if (!matchesContent(uri, bytes)) {
                throw ExternalFileProblem(UiR.ui_the_file_app_didn_t_confirm_the_saved_contents_your_edits_are_kept_here_save_a_copy_t)
            }
        } catch (failure: Exception) {
            val unchanged = runCatching { matchesContent(uri, current) }.getOrDefault(false)
            // Only an unchanged readback proves the provider still holds what it held before.
            if (!unchanged) throw UncertainExternalWrite(bytes, failure)
            throw failure
        }
    }
}

internal const val MAX_EXTERNAL_FILE_BYTES = 4 * 1024 * 1024
