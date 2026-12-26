package com.kgs.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.kgs.notes.editor.EditorMode
import org.junit.Assert.assertEquals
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
}
