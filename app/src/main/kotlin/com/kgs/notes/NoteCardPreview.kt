package com.kgs.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import com.kgs.notes.editor.EditorMode

private val headingPattern = Regex("^#{1,6}\\s+")
private val quotePattern = Regex("^>\\s?")
private val checkboxPattern = Regex("^[-*+] \\[([ xX])] ")
private val bulletPattern = Regex("^[-*+]\\s+")

private val HeadingStyle = SpanStyle(fontWeight = FontWeight.SemiBold)
private val BoldStyle = SpanStyle(fontWeight = FontWeight.Bold)
private val ItalicStyle = SpanStyle(fontStyle = FontStyle.Italic)
private val StrikeStyle = SpanStyle(textDecoration = TextDecoration.LineThrough)
private val UnderlineStyle = SpanStyle(textDecoration = TextDecoration.Underline)
private val CodeStyle = SpanStyle(fontFamily = FontFamily.Monospace)

private const val MAX_INLINE_DEPTH = 16
private const val NOT_SEARCHED = -2

/** A bounded display projection of canonical Markdown; it is never saved as Note content. */
internal fun noteCardPreview(
    markdown: String,
    mode: EditorMode,
    linkColor: Color,
    imageLabel: String = "Image",
): AnnotatedString {
    if (mode == EditorMode.SOURCE) return AnnotatedString(markdown)
    return buildAnnotatedString {
        markdown.lines().forEachIndexed { index, sourceLine ->
            if (index > 0) append('\n')
            val line = sourceLine.trimStart()
            val heading = headingPattern.find(line)
            val checkbox = checkboxPattern.find(line)
            val display = when {
                heading != null -> line.drop(heading.value.length)
                checkbox != null -> (if (checkbox.groupValues[1].isBlank()) "☐ " else "☑ ") +
                    line.drop(checkbox.value.length)
                bulletPattern.containsMatchIn(line) -> "• " + line.replaceFirst(bulletPattern, "")
                quotePattern.containsMatchIn(line) -> line.replaceFirst(quotePattern, "")
                else -> line
            }
            if (heading != null) {
                withStyle(HeadingStyle) {
                    appendMarkdownInline(display, 0, display.length, linkColor, imageLabel, depth = 0)
                }
            } else {
                appendMarkdownInline(display, 0, display.length, linkColor, imageLabel, depth = 0)
            }
        }
    }
}

private fun AnnotatedString.Builder.appendMarkdownInline(
    markdown: String,
    start: Int,
    end: Int,
    linkColor: Color,
    imageLabel: String,
    depth: Int,
) {
    if (start >= end) return
    if (depth >= MAX_INLINE_DEPTH) {
        append(markdown, start, end)
        return
    }
    var nextCloseBracket = NOT_SEARCHED
    var nextCloseParen = NOT_SEARCHED
    var nextCloseUnderline = NOT_SEARCHED
    var nextDoubleStar = NOT_SEARCHED
    var nextDoubleUnderscore = NOT_SEARCHED
    var nextDoubleTilde = NOT_SEARCHED
    var nextBacktick = NOT_SEARCHED
    var nextSingleStar = NOT_SEARCHED
    var nextSingleUnderscore = NOT_SEARCHED

    var index = start
    while (index < end) {
        val ch = markdown[index]
        when (ch) {
            '&' -> {
                // Rich Mode serializes empty paragraphs with a nonbreaking-space entity.
                // Decode display whitespace without changing canonical Markdown or Source Mode.
                val entityLen = matchingNonbreakingSpaceEntityLength(markdown, index, end)
                if (entityLen > 0) {
                    append('\u00a0')
                    index += entityLen
                    continue
                }
            }
            '!' -> {
                if (index + 1 < end && markdown[index + 1] == '[') {
                    val altStart = index + 2
                    if (nextCloseBracket != -1 && nextCloseBracket < altStart) {
                        nextCloseBracket = indexOfChar(markdown, ']', altStart, end)
                    }
                    val closeBracket = nextCloseBracket
                    if (closeBracket >= altStart && closeBracket + 1 < end && markdown[closeBracket + 1] == '(') {
                        val urlStart = closeBracket + 2
                        if (nextCloseParen != -1 && nextCloseParen < urlStart) {
                            nextCloseParen = indexOfChar(markdown, ')', urlStart, end)
                        }
                        val closeParen = nextCloseParen
                        if (closeParen >= urlStart) {
                            append("▧ ")
                            if (isBlankRange(markdown, altStart, closeBracket)) {
                                append(imageLabel)
                            } else {
                                append(markdown, altStart, closeBracket)
                            }
                            index = closeParen + 1
                            continue
                        }
                    }
                }
            }
            '[' -> {
                val textStart = index + 1
                if (nextCloseBracket != -1 && nextCloseBracket < textStart) {
                    nextCloseBracket = indexOfChar(markdown, ']', textStart, end)
                }
                val closeBracket = nextCloseBracket
                if (closeBracket > textStart && closeBracket + 1 < end && markdown[closeBracket + 1] == '(') {
                    val urlStart = closeBracket + 2
                    if (nextCloseParen != -1 && nextCloseParen < urlStart) {
                        nextCloseParen = indexOfChar(markdown, ')', urlStart, end)
                    }
                    val closeParen = nextCloseParen
                    if (closeParen >= urlStart) {
                        withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                            appendMarkdownInline(markdown, textStart, closeBracket, linkColor, imageLabel, depth + 1)
                        }
                        index = closeParen + 1
                        continue
                    }
                }
            }
            '<' -> {
                if (index + 3 <= end && markdown.regionMatches(index, "<u>", 0, 3, ignoreCase = true)) {
                    val innerStart = index + 3
                    val searchFrom = innerStart + 1
                    if (searchFrom <= end) {
                        if (nextCloseUnderline != -1 && nextCloseUnderline < searchFrom) {
                            nextCloseUnderline = indexOfSubstring(markdown, "</u>", searchFrom, end, ignoreCase = true)
                        }
                        val closeTag = nextCloseUnderline
                        if (closeTag > innerStart) {
                            withStyle(UnderlineStyle) {
                                appendMarkdownInline(markdown, innerStart, closeTag, linkColor, imageLabel, depth + 1)
                            }
                            index = closeTag + 4
                            continue
                        }
                    }
                }
            }
            '*' -> {
                if (index + 1 < end && markdown[index + 1] == '*') {
                    val innerStart = index + 2
                    if (nextDoubleStar != -1 && nextDoubleStar < innerStart) {
                        nextDoubleStar = indexOfSubstring(markdown, "**", innerStart, end)
                    }
                    val closing = nextDoubleStar
                    if (closing > innerStart) {
                        withStyle(BoldStyle) {
                            appendMarkdownInline(markdown, innerStart, closing, linkColor, imageLabel, depth + 1)
                        }
                        index = closing + 2
                        continue
                    }
                } else {
                    val innerStart = index + 1
                    if (nextSingleStar != -1 && nextSingleStar < innerStart) {
                        nextSingleStar = indexOfChar(markdown, '*', innerStart, end)
                    }
                    val closing = nextSingleStar
                    if (closing > innerStart) {
                        withStyle(ItalicStyle) {
                            appendMarkdownInline(markdown, innerStart, closing, linkColor, imageLabel, depth + 1)
                        }
                        index = closing + 1
                        continue
                    }
                }
            }
            '_' -> {
                if (index + 1 < end && markdown[index + 1] == '_') {
                    val innerStart = index + 2
                    if (nextDoubleUnderscore != -1 && nextDoubleUnderscore < innerStart) {
                        nextDoubleUnderscore = indexOfSubstring(markdown, "__", innerStart, end)
                    }
                    val closing = nextDoubleUnderscore
                    if (closing > innerStart) {
                        withStyle(BoldStyle) {
                            appendMarkdownInline(markdown, innerStart, closing, linkColor, imageLabel, depth + 1)
                        }
                        index = closing + 2
                        continue
                    }
                } else {
                    val innerStart = index + 1
                    if (nextSingleUnderscore != -1 && nextSingleUnderscore < innerStart) {
                        nextSingleUnderscore = indexOfChar(markdown, '_', innerStart, end)
                    }
                    val closing = nextSingleUnderscore
                    if (closing > innerStart) {
                        withStyle(ItalicStyle) {
                            appendMarkdownInline(markdown, innerStart, closing, linkColor, imageLabel, depth + 1)
                        }
                        index = closing + 1
                        continue
                    }
                }
            }
            '~' -> {
                if (index + 1 < end && markdown[index + 1] == '~') {
                    val innerStart = index + 2
                    if (nextDoubleTilde != -1 && nextDoubleTilde < innerStart) {
                        nextDoubleTilde = indexOfSubstring(markdown, "~~", innerStart, end)
                    }
                    val closing = nextDoubleTilde
                    if (closing > innerStart) {
                        withStyle(StrikeStyle) {
                            appendMarkdownInline(markdown, innerStart, closing, linkColor, imageLabel, depth + 1)
                        }
                        index = closing + 2
                        continue
                    }
                }
            }
            '`' -> {
                val innerStart = index + 1
                if (nextBacktick != -1 && nextBacktick < innerStart) {
                    nextBacktick = indexOfChar(markdown, '`', innerStart, end)
                }
                val closing = nextBacktick
                if (closing > innerStart) {
                    withStyle(CodeStyle) {
                        append(markdown, innerStart, closing)
                    }
                    index = closing + 1
                    continue
                }
            }
        }
        append(ch)
        index++
    }
}

private fun matchingNonbreakingSpaceEntityLength(markdown: String, index: Int, end: Int): Int {
    if (index + 6 > end) return 0
    if (markdown.regionMatches(index, "&nbsp;", 0, 6, ignoreCase = true) ||
        markdown.regionMatches(index, "&#160;", 0, 6, ignoreCase = true) ||
        markdown.regionMatches(index, "&#xA0;", 0, 6, ignoreCase = true)
    ) {
        return 6
    }
    return 0
}

private fun isBlankRange(text: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (!text[i].isWhitespace()) return false
    }
    return true
}

private fun indexOfChar(text: String, target: Char, start: Int, end: Int): Int {
    for (i in start until end) {
        if (text[i] == target) return i
    }
    return -1
}

private fun indexOfSubstring(
    text: String,
    target: String,
    start: Int,
    end: Int,
    ignoreCase: Boolean = false,
): Int {
    val limit = end - target.length
    if (limit < start) return -1
    for (i in start..limit) {
        if (text.regionMatches(i, target, 0, target.length, ignoreCase = ignoreCase)) return i
    }
    return -1
}
