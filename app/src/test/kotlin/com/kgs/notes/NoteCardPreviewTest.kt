package com.kgs.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.kgs.notes.editor.EditorMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteCardPreviewTest {
    @Test
    fun richPreviewDisplaysEmptyParagraphEntitiesAsWhitespace() {
        val markdown = "Note body\n\n&nbsp;\n\n&#160;\n\n&#xA0;"
        assertEquals("Note body", noteCardPreview(markdown, EditorMode.RICH, Color.Blue).text.trim())
        assertEquals(markdown, noteCardPreview(markdown, EditorMode.SOURCE, Color.Blue).text)
        assertEquals("`&nbsp;`", noteCardPreview("`&nbsp;`", EditorMode.SOURCE, Color.Blue).text)
    }

    @Test
    fun richPreviewFormatsMarkdownWhileSourcePreviewKeepsItLiteral() {
        val source = "**bold** and [link](target.md)"

        val rich = noteCardPreview(source, EditorMode.RICH, Color.Blue)
        val raw = noteCardPreview(source, EditorMode.SOURCE, Color.Blue)

        assertEquals("bold and link", rich.text)
        assertEquals(FontWeight.Bold, rich.spanStyles.first().item.fontWeight)
        assertEquals(source, raw.text)
    }

    @Test
    fun richPreviewShowsUnderlineAndStrikethroughWithoutTheirMarkup() {
        val source = "<u>Pack **maps**</u> and ~~tents~~, not <u>"

        val rich = noteCardPreview(source, EditorMode.RICH, Color.Blue)

        assertEquals("Pack maps and tents, not <u>", rich.text)
        fun decorated(decoration: TextDecoration) = rich.spanStyles
            .filter { it.item.textDecoration == decoration }.map { rich.text.substring(it.start, it.end) }
        assertEquals(listOf("Pack maps"), decorated(TextDecoration.Underline))
        assertEquals(listOf("tents"), decorated(TextDecoration.LineThrough))
        assertEquals(source, noteCardPreview(source, EditorMode.SOURCE, Color.Blue).text)
    }

    @Test
    fun richPreviewHandlesAllInlineConstructsAndBlocks() {
        val source = listOf(
            "# Heading **bold**",
            "- [ ] Open item",
            "- [x] Done __strong__ and _em_ and *italic*",
            "- Bullet with `**raw**` code",
            "> Quote with ![Pine](a.png) and ![](b.png) and <U>caps</U>",
        ).joinToString("\n")

        val rich = noteCardPreview(source, EditorMode.RICH, Color.Blue, imageLabel = "Photo")
        val lines = rich.text.lines()
        assertEquals("Heading bold", lines[0])
        assertEquals("☐ Open item", lines[1])
        assertEquals("☑ Done strong and em and italic", lines[2])
        assertEquals("• Bullet with **raw** code", lines[3])
        assertEquals("Quote with ▧ Pine and ▧ Photo and caps", lines[4])
        assertTrue(rich.spanStyles.any { it.item.fontFamily == FontFamily.Monospace && rich.text.substring(it.start, it.end) == "**raw**" })
        assertTrue(rich.spanStyles.any { it.item.fontStyle == FontStyle.Italic && rich.text.substring(it.start, it.end) == "em" })
        assertTrue(rich.spanStyles.any { it.item.fontStyle == FontStyle.Italic && rich.text.substring(it.start, it.end) == "italic" })
        assertTrue(rich.spanStyles.any { it.item.textDecoration == TextDecoration.Underline && rich.text.substring(it.start, it.end) == "caps" })
    }

    @Test
    fun pathologicalUnclosedDelimitersStayLinearTime() {
        val cases = listOf(
            "[".repeat(8192),
            "[".repeat(8192) + "]x",
            "[a](".repeat(4096),
            "![".repeat(8192),
            "<u>".repeat(8192),
            "**".repeat(8192),
            "__".repeat(8192),
            "~~".repeat(8192),
            "*".repeat(8192),
            "_".repeat(8192),
            "`".repeat(8192),
        )
        val startNanos = System.nanoTime()
        for (input in cases) {
            val preview = noteCardPreview(input, EditorMode.RICH, Color.Blue)
            if (input.startsWith("[") || input.startsWith("![") || input.startsWith("<u>")) {
                assertEquals(input, preview.text)
            }
        }
        val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Expected linear-time inline preview, took ${elapsedMillis}ms", elapsedMillis < 2_000L)
    }

    @Test
    fun deeplyNestedInlineMarkupFormatsCleanlyWithoutStackOverflow() {
        val sevenLevels = "[<u>**__*~~_core_~~*__**</u>](https://example.invalid)"
        val sevenPreview = noteCardPreview(sevenLevels, EditorMode.RICH, Color.Blue)
        assertEquals("core", sevenPreview.text)
        assertTrue(sevenPreview.spanStyles.any { it.item.color == Color.Blue })
        assertTrue(sevenPreview.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(sevenPreview.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(sevenPreview.spanStyles.any { it.item.textDecoration == TextDecoration.Underline })
        assertTrue(sevenPreview.spanStyles.any { it.item.textDecoration == TextDecoration.LineThrough })

        val depth = 64
        val nested = buildString {
            repeat(depth) { append("[") }
            append("**core**")
            repeat(depth) { append("](u)") }
        }
        val preview = noteCardPreview(nested, EditorMode.RICH, Color.Blue)
        assertTrue(preview.text.contains("core"))

        val nestedStyles = buildString {
            repeat(24) { append("<u>") }
            append("center")
            repeat(24) { append("</u>") }
        }
        assertTrue(noteCardPreview(nestedStyles, EditorMode.RICH, Color.Blue).text.contains("center"))

        val alternating = buildString {
            repeat(20) { append("**<u>*~~") }
            append("leaf")
            repeat(20) { append("~~*</u>**") }
        }
        assertTrue(noteCardPreview(alternating, EditorMode.RICH, Color.Blue).text.contains("leaf"))
    }
}
