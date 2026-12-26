package com.kgs.notes

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.kgs.notes.design.KgsNotesTheme
import com.kgs.notes.editor.EditorMode
import com.kgs.notes.engine.LocalSourceId
import com.kgs.notes.engine.Note
import com.kgs.notes.engine.NoteId
import com.kgs.notes.engine.NoteState
import com.kgs.notes.engine.NoteSummary
import com.kgs.notes.engine.NoteSyncState
import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Notes and the New note button must travel continuously between the library and the editor. */
class NoteMorphRegressionTest {
    @get:Rule
    val compose = createComposeRule()

    private val selected = mutableStateOf<Note?>(null)
    private val notes = (1..14).map { summary("morph-$it") }

    @Test
    fun aNotePartlyBehindTheHeaderReturnsThereWithoutJumpingAtTheEnd() = assertContinuousReturn("morph-3")

    @Test
    fun aFullyVisibleNoteKeepsItsWholeShapeWhileReturning() {
        showNotes()
        val card = "note-card-morph-3"
        val resting = bounds(card)
        openAndClose(card)
        val column = resting.left + resting.width * .8f
        repeat(8) {
            compose.mainClock.advanceTimeBy(32)
            val moving = compose.onAllNodesWithTag(card).fetchSemanticsNodes().firstOrNull()?.boundsInRoot
            if (moving != null && moving.height > resting.height + 60f && moving.top > 40f) {
                assertTrue("The top edge must not be cut off while the card moves",
                    !screen().isBackground(column.toInt(), moving.top.toInt() + 24))
            }
        }
    }

    @Test
    fun newNoteMorphsFromTheButtonWhileTheLibraryIsStillGliding() {
        showNotes()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("notes-list").performTouchInput {
            swipe(Offset(width / 2f, height * .7f), Offset(width / 2f, height * .3f), durationMillis = 60)
        }
        compose.mainClock.advanceTimeBy(48)
        tapNewNoteAndAssertItGrows()
    }

    @Test
    fun newNoteMorphsFromTheButtonAtRest() {
        showNotes()
        compose.mainClock.autoAdvance = false
        tapNewNoteAndAssertItGrows()
    }

    @Test
    fun newNoteMorphsFromTheButtonWhileAnotherNoteIsStillClosing() {
        showNotes()
        openAndClose("note-card-morph-2")
        compose.mainClock.advanceTimeBy(160)
        tapNewNoteAndAssertItGrows("while a Note is closing")
    }

    @Test
    fun newNoteMorphsFromTheButtonWhileThePreviousNewNoteIsStillClosing() {
        showNotes()
        openAndClose("new-note-button")
        compose.mainClock.advanceTimeBy(160)
        tapNewNoteAndAssertItGrows("while a new Note is closing")
    }

    private fun assertContinuousReturn(id: String) {
        showNotes()
        val card = "note-card-$id"
        val viewport = bounds("notes-list")
        // Leave a strip of the card below the header and the rest behind it.
        val start = bounds(card)
        compose.onNodeWithTag("notes-list").performSemanticsAction(SemanticsActions.ScrollBy) {
            it(0f, start.top - viewport.top + start.height * .6f)
        }
        compose.waitForIdle()
        val column = clearHeaderColumn(viewport)
        val below = bounds("notes-search").bottom.toInt() + 2
        val restingEdge = cardEdge(column, below)
        assertTrue("The fixture must start partly behind the header", restingEdge >= viewport.top.toInt() - 1)

        openAndClose(card)
        // Screenshots are slow, so sample every third frame and stop once the card rests.
        val edges = mutableListOf<Int>()
        compose.mainClock.advanceTimeBy(96)
        while (edges.size < 24 && (edges.size < 4 || edges.takeLast(4).any { abs(it - restingEdge) > 1 })) {
            compose.mainClock.advanceTimeBy(48)
            edges += cardEdge(column, below)
        }
        val settled = edges.last()
        assertTrue("The card must return to its place, was $settled instead of $restingEdge", abs(settled - restingEdge) <= 3)
        val arrival = edges.indexOfLast { abs(it - settled) > 6 }
        assertTrue("The return must be sampled while it moves: $edges", arrival >= 0)
        val lastStep = abs(edges[arrival] - edges[arrival + 1])
        assertTrue("The card jumped $lastStep px behind the header at the end: $edges", lastStep <= start.height * .25f)
    }

    private fun tapNewNoteAndAssertItGrows(moment: String = "at rest") {
        val button = bounds("new-note-button")
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("new-note-button").performTouchInput { down(center); up() }
        // The editor's shape follows the shared bounds, so it must start near the button.
        val widths = buildList {
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithTag("editor-morph-shadow").fetchSemanticsNodes().firstOrNull()?.let { add(it.boundsInRoot.width) }
            }
        }
        assertTrue("New Note must open $moment", widths.isNotEmpty())
        assertTrue("New Note must grow out of the ${button.width} px button $moment: $widths", widths.first() < window.width * .6f)
        assertTrue("New Note must pass through intermediate sizes $moment: $widths",
            widths.count { it > window.width * .2f && it < window.width * .95f } >= 3)
    }

    /** A column between the filters and the sort controls, where only the background sits above the viewport. */
    private fun clearHeaderColumn(viewport: Rect): Int {
        val pixels = screen()
        val from = bounds("notes-search").bottom.toInt() + 2
        val clear = (viewport.left.toInt() until viewport.right.toInt()).filter { x ->
            (from until viewport.top.toInt() - 2).all { y -> pixels.isBackground(x, y) }
        }
        return clear[clear.size / 2]
    }

    private fun cardEdge(column: Int, from: Int): Int = screen().let { pixels ->
        (from until pixels.height).firstOrNull { !pixels.isBackground(column, it) } ?: pixels.height
    }

    private fun screen() = compose.onRoot().captureToImage().asAndroidBitmap()

    /** Only untouched background counts: a crossfading card is already visible. */
    private fun Bitmap.isBackground(x: Int, y: Int) = getPixel(x, y).let {
        android.graphics.Color.red(it) > 245 && android.graphics.Color.green(it) < 10 && android.graphics.Color.blue(it) < 10
    }

    private fun openAndClose(card: String) {
        compose.onNodeWithTag(card).performClick()
        compose.onNodeWithTag("note-editor").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { selected.value = null }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun showNotes() {
        compose.setContent {
            KgsNotesTheme(darkTheme = false) {
                MaterialTheme(MaterialTheme.colorScheme.copy(background = Color.Red)) {
                    KgsNotesScreen(
                        NotesUiState(notes = notes, selectedNote = selected.value, editorMode = EditorMode.SOURCE),
                        NotesActions(
                            onSelect = { id -> selected.value = note(id) },
                            onCreate = { selected.value = note(NoteId("draft-${System.nanoTime()}")).copy(title = "", markdown = "") },
                            onCloseEditor = { selected.value = null },
                        ),
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun note(id: NoteId) = Note(id = id, sourceId = LocalSourceId, syncState = NoteSyncState.LOCAL_SOURCE,
        title = "Field notes", markdown = "Clouds over the ridge", category = "", favorite = false, state = NoteState.ACTIVE,
        createdAt = Instant.parse("2026-08-22T08:00:00Z"), updatedAt = Instant.parse("2026-08-22T09:00:00Z"))

    private fun summary(id: String) = NoteSummary(id = NoteId(id), sourceId = LocalSourceId, syncState = NoteSyncState.LOCAL_SOURCE,
        title = "Field notes", snippet = "Clouds over the ridge", category = "", favorite = false,
        createdAt = Instant.parse("2026-08-22T08:00:00Z"), updatedAt = Instant.parse("2026-08-22T09:00:00Z"))
}
