package com.kgs.notes.editor

sealed interface EditorSafety {
    data object RichMode : EditorSafety

    data class SourceMode(val reason: String) : EditorSafety
}

enum class MarkdownCommand {
    BOLD,
    ITALIC,
    UNDERLINE,
    STRIKETHROUGH,
    HEADING_2,
    BULLET_LIST,
    NUMBERED_LIST,
    TASK_LIST,
    BLOCKQUOTE,
    CODE_BLOCK,
    TABLE,
    UNDO,
    REDO,
}

data class MarkdownSelection(
    val start: Int,
    val end: Int,
)

data class MarkdownEdit(
    val markdown: String,
    val selection: MarkdownSelection,
)

data class MarkdownAttachment(
    val displayName: String,
    val target: String,
    val inlineImage: Boolean,
)

interface MarkdownEditor {
    fun safetyFor(markdown: String): EditorSafety

    fun applyCommand(
        markdown: String,
        selection: MarkdownSelection,
        command: MarkdownCommand,
    ): MarkdownEdit

    fun insertAttachment(
        markdown: String,
        selection: MarkdownSelection,
        attachment: MarkdownAttachment,
    ): MarkdownEdit
}

class DefaultMarkdownEditor : MarkdownEditor {
    override fun safetyFor(markdown: String): EditorSafety {
        // The bundled Markdown parser understands lexical context. HTML and
        // extension fragments use byte-preserving Source Capsules, so scanning
        // the whole Note with regexes would reject autolinks and code examples.
        return when {
            markdown.length > 200_000 -> EditorSafety.SourceMode("This Note is large. Source Mode keeps editing responsive.")
            '\u0000' in markdown -> EditorSafety.SourceMode("This Note contains characters that need Source Mode to stay intact.")
            else -> EditorSafety.RichMode
        }
    }

    override fun applyCommand(
        markdown: String,
        selection: MarkdownSelection,
        command: MarkdownCommand,
    ): MarkdownEdit {
        val normalized = selection.normalized(markdown.length)
        return when (command) {
            MarkdownCommand.BOLD -> markdown.wrap(normalized, "**", "**")
            MarkdownCommand.ITALIC -> markdown.wrap(normalized, "_", "_")
            // Markdown has no underline of its own; plain <u> tags are its portable form.
            MarkdownCommand.UNDERLINE -> markdown.wrap(normalized, "<u>", "</u>")
            MarkdownCommand.STRIKETHROUGH -> markdown.wrap(normalized, "~~", "~~")
            MarkdownCommand.HEADING_2 -> markdown.replaceLineMarker(normalized, "## ")
            MarkdownCommand.BULLET_LIST -> markdown.replaceLineMarker(normalized, "- ")
            MarkdownCommand.NUMBERED_LIST -> markdown.replaceLineMarker(normalized, "1. ")
            MarkdownCommand.TASK_LIST -> markdown.replaceLineMarker(normalized, "- [ ] ")
            MarkdownCommand.BLOCKQUOTE -> markdown.replaceLineMarker(normalized, "> ")
            MarkdownCommand.CODE_BLOCK -> markdown.wrap(normalized, "```\n", "\n```")
            MarkdownCommand.TABLE -> markdown.insert(
                normalized,
                "| Column | Column |\n| --- | --- |\n| Value | Value |",
            )
            MarkdownCommand.UNDO,
            MarkdownCommand.REDO,
            -> MarkdownEdit(markdown, normalized)
        }
    }

    override fun insertAttachment(
        markdown: String,
        selection: MarkdownSelection,
        attachment: MarkdownAttachment,
    ): MarkdownEdit {
        val normalized = selection.normalized(markdown.length)
        val readableLabel = attachment.displayName
            .replace("\r", "")
            .replace("\n", "")
            .replace("\\", "\\\\")
            .replace("[", "\\[")
            .replace("]", "\\]")
        val destination = formatDestination(attachment.target)
        val marker = if (attachment.inlineImage) "!" else ""
        val before = markdown.substring(0, normalized.start)
        val after = markdown.substring(normalized.end)
        val blockPrefix = when {
            before.isEmpty() || before.endsWith("\n\n") -> ""
            before.endsWith('\n') -> "\n"
            else -> "\n\n"
        }
        val blockSuffix = when {
            after.isEmpty() || after.startsWith("\n\n") -> ""
            after.startsWith('\n') -> "\n"
            else -> "\n\n"
        }
        return markdown.insert(
            normalized,
            "$blockPrefix$marker[$readableLabel]($destination)$blockSuffix",
        )
    }

    private fun hasBalancedParentheses(value: String): Boolean {
        var depth = 0
        for (ch in value) {
            if (ch == '(') depth += 1
            else if (ch == ')' && --depth < 0) return false
        }
        return depth == 0
    }

    private fun formatDestination(target: String): String {
        if (target.isEmpty()) return "<>"
        val needsAngleBrackets = target.any { ch ->
            ch.isWhitespace() || ch.code <= 0x1F || ch.code == 0x7F || ch == '<' || ch == '>'
        } || !hasBalancedParentheses(target)
        if (needsAngleBrackets) {
            val escaped = buildString(target.length) {
                for (ch in target) {
                    when (ch) {
                        '\\' -> append("\\\\")
                        '<' -> append("\\<")
                        '>' -> append("\\>")
                        '\r' -> append("%0D")
                        '\n' -> append("%0A")
                        else -> append(ch)
                    }
                }
            }
            return "<$escaped>"
        }
        return target.replace("\\", "\\\\")
    }

    private fun MarkdownSelection.normalized(length: Int): MarkdownSelection {
        val first = minOf(start, end).coerceIn(0, length)
        val last = maxOf(start, end).coerceIn(first, length)
        return MarkdownSelection(first, last)
    }

    private fun String.wrap(
        selection: MarkdownSelection,
        prefix: String,
        suffix: String,
    ): MarkdownEdit {
        val selected = substring(selection.start, selection.end)
        val updated = replaceRange(selection.start, selection.end, "$prefix$selected$suffix")
        val contentStart = selection.start + prefix.length
        return MarkdownEdit(
            markdown = updated,
            selection = if (selection.start == selection.end) {
                MarkdownSelection(contentStart, contentStart)
            } else {
                MarkdownSelection(contentStart, contentStart + selected.length)
            },
        )
    }

    private fun String.insert(selection: MarkdownSelection, value: String): MarkdownEdit {
        val updated = replaceRange(selection.start, selection.end, value)
        val cursor = selection.start + value.length
        return MarkdownEdit(updated, MarkdownSelection(cursor, cursor))
    }

    private fun String.replaceLineMarker(
        selection: MarkdownSelection,
        marker: String,
    ): MarkdownEdit {
        // Offset zero is the first line start; a newline at that offset ends the
        // first (empty) line and must not be found by the backward search.
        val lineStart = if (selection.start == 0) 0 else lastIndexOf('\n', startIndex = selection.start - 1) + 1
        val lineEnd = indexOf('\n', startIndex = selection.start).let { if (it < 0) length else it }
        val line = substring(lineStart, lineEnd)
        val match = LINE_MARKER.find(line)
        val indentation = match?.groupValues?.get(1).orEmpty()
        val oldMarkerLength = match?.value?.length?.minus(indentation.length) ?: 0
        val content = if (match == null) line.drop(indentation.length) else line.drop(match.value.length)
        val replacement = indentation + marker + content
        val updated = replaceRange(lineStart, lineEnd, replacement)
        val delta = marker.length - oldMarkerLength

        // A caret at the start of the line content continues after the new marker.
        fun shift(position: Int): Int = when {
            position < lineStart + indentation.length -> position
            else -> (position + delta).coerceIn(lineStart + indentation.length + marker.length, updated.length)
        }

        return MarkdownEdit(
            markdown = updated,
            selection = MarkdownSelection(shift(selection.start), shift(selection.end)),
        )
    }

    private companion object {
        val LINE_MARKER = Regex("^(\\s*)(?:-\\s+\\[[ xX]]\\s+|(?:[-+*]|\\d+[.)])\\s+)")
    }
}
