package com.kgs.notes.engine

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal const val DEFAULT_NOTE_TITLE = "New note"
internal const val MAX_TITLE_CODE_POINTS = 80
internal const val MAX_FILENAME_STEM_BYTES = 200
private const val MAX_PREVIEW_LINES = 32
private const val MAX_PREVIEW_CHARS = 4096

/** Rich Mode's underline; it is formatting, so derived titles and snippets leave it out. */
internal val UnderlineTag = Regex("</?u>", RegexOption.IGNORE_CASE)
internal val LeadingHeading = Regex("^#{1,6}\\s+")
internal val SnippetMarkup = Regex("[*_~`#>\\[\\]]")
internal val LinePrefix = Regex("^\\s{0,3}(#{1,6}|>|[-+*]|\\d+[.)])\\s+")
internal val TaskPrefix = Regex("^\\[[ xX]]\\s+")
internal val ImageMarkup = Regex("!\\[([^]]*)]\\([^)]*\\)")
internal val LinkMarkup = Regex("\\[([^]]+)]\\([^)]*\\)")
internal val InlineMarkup = Regex("[*_~`]+")
internal val InvalidFilenameChars = Regex("[\\p{Cc}\\\\/:*?\"<>|]")
internal val WhitespaceRun = Regex("\\s+")
internal val ControlAndFormatChars = Regex("[\\p{Cc}\\p{Cf}]")
internal val MediaTypePattern = Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")
internal val SafeExtensionPattern = Regex("[a-z0-9]{1,10}")
internal val SafeStorageIdPattern = Regex("^[A-Za-z0-9_-]{1,128}$")

private val HEX_DIGITS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

internal fun isSafeStorageId(value: String): Boolean = SafeStorageIdPattern.matches(value)

internal fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
    val chars = CharArray(digest.size * 2)
    for (i in digest.indices) {
        val b = digest[i].toInt() and 0xFF
        chars[i * 2] = HEX_DIGITS[b ushr 4]
        chars[i * 2 + 1] = HEX_DIGITS[b and 0x0F]
    }
    return String(chars)
}

internal fun titleMatches(sent: String, remote: String): Boolean {
    if (remote == sent) return true
    val prefixEnd = sent.length
    if (remote.length < prefixEnd + 4) return false
    if (!remote.startsWith(sent) || !remote.startsWith(" (", prefixEnd) || remote[remote.length - 1] != ')') {
        return false
    }
    for (i in (prefixEnd + 2) until (remote.length - 1)) {
        val c = remote[i]
        if (c < '0' || c > '9') return false
    }
    return true
}

internal fun deriveAutomaticTitle(markdown: String, defaultTitle: String = DEFAULT_NOTE_TITLE): String {
    val len = markdown.length
    var pos = 0
    while (pos < len) {
        val lineEnd = findLineEnd(markdown, pos)
        var trimStart = pos
        while (trimStart < lineEnd && markdown[trimStart].isWhitespace()) trimStart++
        if (trimStart < lineEnd) {
            // Bound regex work even if a Note starts with a multi-megabyte single line.
            val leadingSpaces = trimStart - pos
            val withoutBlockMarkup = if (leadingSpaces <= 3) {
                markdown.substring(pos, minOf(lineEnd, pos + MAX_PREVIEW_CHARS))
                    .replace(LinePrefix, "")
                    .replace(TaskPrefix, "")
            } else {
                // Four or more leading spaces never match LinePrefix (^\s{0,3}...) or TaskPrefix (^...).
                markdown.substring(trimStart, minOf(lineEnd, trimStart + MAX_PREVIEW_CHARS))
            }
            val clean = withoutBlockMarkup
                .replace(ImageMarkup, "$1")
                .replace(LinkMarkup, "$1")
                .replace(UnderlineTag, "")
                .replace(InlineMarkup, "")
                .trim()
            return normalizeNoteTitle(clean.ifBlank { defaultTitle }, defaultTitle)
        }
        pos = advancePastLineBreak(markdown, lineEnd)
    }
    return defaultTitle
}

internal fun normalizeNoteTitle(value: String, defaultTitle: String = DEFAULT_NOTE_TITLE): String {
    val lineEnd = findLineEnd(value, 0)
    val singleLine = value.substring(0, lineEnd).trim().ifBlank { defaultTitle }
    val count = singleLine.codePointCount(0, singleLine.length)
    return if (count <= MAX_TITLE_CODE_POINTS) {
        singleLine
    } else {
        singleLine.substring(0, singleLine.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS))
    }
}

internal fun sanitizeFilename(value: String, defaultTitle: String = DEFAULT_NOTE_TITLE): String {
    val sanitized = value
        .replace(InvalidFilenameChars, " ")
        .replace(WhitespaceRun, " ")
        .trim(' ', '.')
    val bounded = truncateUtf8Bytes(sanitized, MAX_FILENAME_STEM_BYTES).trim(' ', '.')
    return bounded.ifBlank { defaultTitle }
}

internal fun truncateUtf8Bytes(value: String, maxBytes: Int): String {
    var bytes = 0
    var index = 0
    val length = value.length
    while (index < length) {
        val cp = value.codePointAt(index)
        val cpBytes = when {
            cp <= 0x7F -> 1
            cp <= 0x7FF -> 2
            cp <= 0xFFFF -> 3
            else -> 4
        }
        if (bytes + cpBytes > maxBytes) {
            return value.substring(0, index)
        }
        bytes += cpBytes
        index += Character.charCount(cp)
    }
    return value
}

/** Keep library previews small; the full Note remains authoritative in its Source. */
internal fun notePreviewMarkdown(markdown: String, title: String): String =
    notePreviewAndSnippet(markdown, title).first

/**
 * Computes `(previewMarkdown, snippet)` in a single bounded pass without copying megabyte lines.
 */
internal fun notePreviewAndSnippet(markdown: String, title: String): Pair<String, String> {
    val len = markdown.length
    if (len == 0) return "" to ""
    val trimmedTitle = title.trim()

    var pos = 0
    var seenFirstNonBlank = false
    var previewStarted = false
    var previewLines = 0
    var previewDone = false
    var snippet: String? = null
    val preview = StringBuilder()

    while (pos < len && (!previewDone || snippet == null)) {
        val lineEnd = findLineEnd(markdown, pos)
        val nextPos = advancePastLineBreak(markdown, lineEnd)

        var trimStart = pos
        while (trimStart < lineEnd && markdown[trimStart].isWhitespace()) trimStart++
        val isBlank = trimStart == lineEnd

        if (!seenFirstNonBlank) {
            if (isBlank) {
                pos = nextPos
                continue
            }
            seenFirstNonBlank = true

            var trimEnd = lineEnd
            while (trimEnd > trimStart && markdown[trimEnd - 1].isWhitespace()) trimEnd--
            val matchesTitle = if (trimEnd - trimStart <= trimmedTitle.length + 64) {
                val stripped = markdown.substring(trimStart, trimEnd).replace(LeadingHeading, "")
                stripped == trimmedTitle
            } else {
                // Fast zero-alloc check for huge first lines (also handles >64 whitespace after #).
                var headingStart = trimStart
                var hashes = 0
                while (headingStart < trimEnd && hashes < 6 && markdown[headingStart] == '#') {
                    headingStart++
                    hashes++
                }
                if (hashes in 1..6 && headingStart < trimEnd && markdown[headingStart].isWhitespace()) {
                    while (headingStart < trimEnd && markdown[headingStart].isWhitespace()) headingStart++
                } else {
                    headingStart = trimStart
                }
                (trimEnd - headingStart) == trimmedTitle.length &&
                    markdown.regionMatches(headingStart, trimmedTitle, 0, trimmedTitle.length)
            }

            if (!matchesTitle) {
                previewStarted = true
                val toAppend = minOf(lineEnd - pos, MAX_PREVIEW_CHARS)
                preview.append(markdown, pos, pos + toAppend)
                previewLines = 1
                if (preview.length >= MAX_PREVIEW_CHARS || previewLines >= MAX_PREVIEW_LINES) {
                    previewDone = true
                }
            }
            pos = nextPos
            continue
        }

        if (snippet == null && !isBlank) {
            val sliceEnd = minOf(lineEnd, trimStart + MAX_PREVIEW_CHARS)
            snippet = markdown.substring(trimStart, sliceEnd)
                .replace(UnderlineTag, "")
                .replace(SnippetMarkup, "")
                .trim()
        }

        if (!previewDone) {
            if (!previewStarted) {
                if (!isBlank) {
                    previewStarted = true
                    val toAppend = minOf(lineEnd - pos, MAX_PREVIEW_CHARS)
                    preview.append(markdown, pos, pos + toAppend)
                    previewLines = 1
                    if (preview.length >= MAX_PREVIEW_CHARS || previewLines >= MAX_PREVIEW_LINES) {
                        previewDone = true
                    }
                }
            } else {
                val remaining = MAX_PREVIEW_CHARS - preview.length
                if (remaining <= 0) {
                    previewDone = true
                } else {
                    preview.append('\n')
                    val afterNewline = remaining - 1
                    if (afterNewline > 0) {
                        val toAppend = minOf(lineEnd - pos, afterNewline)
                        preview.append(markdown, pos, pos + toAppend)
                    }
                    previewLines++
                    if (preview.length >= MAX_PREVIEW_CHARS || previewLines >= MAX_PREVIEW_LINES) {
                        previewDone = true
                    }
                }
            }
        }

        pos = nextPos
    }

    return preview.toString() to snippet.orEmpty()
}

private fun findLineEnd(text: String, start: Int): Int {
    val len = text.length
    var i = start
    while (i < len) {
        val c = text[i]
        if (c == '\n' || c == '\r') return i
        i++
    }
    return len
}

private fun advancePastLineBreak(text: String, lineEnd: Int): Int {
    val len = text.length
    if (lineEnd >= len) return len
    return if (text[lineEnd] == '\r' && lineEnd + 1 < len && text[lineEnd + 1] == '\n') {
        lineEnd + 2
    } else {
        lineEnd + 1
    }
}
