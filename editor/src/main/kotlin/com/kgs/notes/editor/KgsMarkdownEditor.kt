package com.kgs.notes.editor

import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import com.kgs.notes.design.R.string as UiR
import java.util.Collections
import java.util.WeakHashMap

import com.kgs.notes.design.LocalKgsSheetDock
import com.kgs.notes.design.kgsSheetDock
import com.kgs.notes.design.rememberKgsDismissSheets
import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Message
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import com.kgs.notes.design.LocalKgsDarkTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.kgs.notes.design.KgsBottomSheet
import com.kgs.notes.design.KgsTooltip
import com.kgs.notes.design.KgsCornerRadii
import com.kgs.notes.design.KgsDropdownMenuItem
import com.kgs.notes.design.KgsExpressiveSurface
import com.kgs.notes.design.LocalKgsMotion
import com.kgs.notes.design.defaultEffectsSpec
import com.kgs.notes.design.defaultSpatialSpec
import com.kgs.notes.design.fastEffectsSpec
import com.kgs.notes.design.fastSpatialSpec
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject
import org.json.JSONTokener
import java.io.InputStream
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt

enum class EditorMode {
    RICH,
    SOURCE,
}

/**
 * Where a Note was being read: the content at the top of the editor and the selection.
 * Hosts keep it across recreated editors (folds, rotation) and pass it back as
 * `initialPosition`; a different window size re-anchors on the same content.
 */
class EditorPosition internal constructor(
    internal val mode: EditorMode,
    internal val viewport: EditorViewport,
) {
    /** Exact pixels only apply to the same editor at the same size; otherwise anchor on content. */
    internal fun viewportFor(target: EditorMode) = if (target == mode) viewport else viewport.copy(scrollY = null)
}

internal data class EditorViewport(
    val sourceOffset: Int,
    val top: Float,
    val selectionStart: Int,
    val selectionEnd: Int,
    val scrollY: Float? = null,
    val width: Float = 0f,
    val height: Float = 0f,
) {
    fun json(): JSONObject = JSONObject()
        .put("sourceOffset", sourceOffset.coerceAtLeast(0))
        .put("top", top.finiteOrZero().toDouble())
        .put("selectionStart", selectionStart.coerceAtLeast(0))
        .put("selectionEnd", selectionEnd.coerceAtLeast(0))
        .apply {
            val finiteScrollY = scrollY?.takeIf { it.isFinite() }
            if (finiteScrollY != null) put("scrollY", finiteScrollY.toDouble()) else put("scrollY", JSONObject.NULL)
        }
        .put("width", width.finiteOrZero().toDouble())
        .put("height", height.finiteOrZero().toDouble())

    fun sameScroll(other: EditorViewport) = scrollY != null && other.scrollY != null &&
        kotlin.math.abs(scrollY - other.scrollY) < .5f && width == other.width && height == other.height

    companion object {
        private fun Float.finiteOrZero(): Float = if (isFinite()) this else 0f

        fun from(json: JSONObject): EditorViewport {
            val sourceOffset = json.getInt("sourceOffset")
            val selectionStart = json.getInt("selectionStart")
            val selectionEnd = json.getInt("selectionEnd")
            val top = json.getDouble("top").toFloat()
            val scrollY = if (json.has("scrollY") && !json.isNull("scrollY")) {
                json.getDouble("scrollY").toFloat()
            } else {
                null
            }
            val width = json.optDouble("width", 0.0).toFloat()
            val height = json.optDouble("height", 0.0).toFloat()
            require(sourceOffset >= 0 && selectionStart >= 0 && selectionEnd >= 0) {
                "Negative viewport offset"
            }
            require(
                top.isFinite() &&
                    (scrollY == null || scrollY.isFinite()) &&
                    width.isFinite() && width >= 0f &&
                    height.isFinite() && height >= 0f,
            ) {
                "Invalid viewport metric"
            }
            return EditorViewport(sourceOffset, top, selectionStart, selectionEnd, scrollY, width, height)
        }
    }
}

private class ValueRef<T>(var value: T)

private const val MAX_UNDO_STEPS = 100
private const val MAX_UNDO_CHARS = 5_000_000

private class BoundedUndoStack {
    private val entries = ArrayDeque<TextFieldValue>()
    private var totalChars = 0

    fun push(value: TextFieldValue) {
        entries.addLast(value)
        totalChars += value.text.length
        while (entries.size > 1 && (entries.size > MAX_UNDO_STEPS || totalChars > MAX_UNDO_CHARS)) {
            totalChars -= entries.removeFirst().text.length
        }
    }

    fun pop(): TextFieldValue? = entries.removeLastOrNull()?.also {
        totalChars -= it.text.length
    }

    fun clear() {
        entries.clear()
        totalChars = 0
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
@Suppress("UNUSED_PARAMETER")
fun KgsMarkdownEditor(
    markdown: String,
    requestedMode: EditorMode,
    onMarkdownChange: (String) -> Unit,
    onModeChange: (EditorMode) -> Unit,
    onAddImage: () -> Unit = {},
    canAddImage: Boolean = true,
    openManagedAttachment: (String) -> InputStream? = { null },
    managedAttachmentType: (String) -> String? = { null },
    modifier: Modifier = Modifier,
    bodyModifier: Modifier = Modifier,
    richLoadingContent: @Composable () -> Unit = {},
    editor: MarkdownEditor = remember { DefaultMarkdownEditor() },
    readOnly: Boolean = false,
    allowRemoteResources: Boolean = true,
    onSnapshotReaderReady: (suspend () -> String?) -> Unit = {},
    initialPosition: EditorPosition? = null,
    onPositionChange: (EditorPosition) -> Unit = {},
    /** A tapped link's raw destination; the editor itself never navigates. */
    onOpenLink: (String) -> Unit = {},
    /** Lets an opening transition finish before the WebView and toolbar are built; [richLoadingContent] shows until then. */
    openingTransitionMillis: Long = 0,
    /** When provided, only Managed Attachments belonging to this Note ID are served by the WebView. */
    expectedNoteId: String? = null,
) {
    val strings = androidx.compose.ui.platform.LocalResources.current

    val safety = remember(markdown, editor) { editor.safetyFor(markdown) }
    var rendererFailure by remember(editor) { mutableStateOf<String?>(null) }
    val richModeBlocker = when {
        rendererFailure != null -> rendererFailure
        !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ->
            strings.getString(UiR.ui_this_android_webview_requires_source_mode)
        safety is EditorSafety.SourceMode -> safety.reason
        else -> null
    }
    val effectiveMode = when {
        requestedMode == EditorMode.SOURCE -> EditorMode.SOURCE
        richModeBlocker != null -> EditorMode.SOURCE
        else -> EditorMode.RICH
    }

    val commands = remember { EditorCommandDispatcher() }
    val modeSwitchScope = rememberCoroutineScope()
    var viewport by remember { mutableStateOf(initialPosition?.viewportFor(effectiveMode)) }
    val latestOnPositionChange by rememberUpdatedState(onPositionChange)
    var switchingMode by remember { mutableStateOf(false) }
    val modeSnapshots = remember { mutableMapOf<EditorMode, Pair<String, EditorViewport>>() }
    var readingBaseline by remember { mutableStateOf<Pair<String, EditorViewport>?>(null) }
    var activeCommands by remember { mutableStateOf(emptySet<MarkdownCommand>()) }
    var richEditorReady by remember { mutableStateOf(false) }
    val richOpacity by animateFloatAsState(if (richEditorReady) 1f else 0f, tween(180), label = "Rich editor ready")
    var restoreKeyboardMode by remember { mutableStateOf<EditorMode?>(null) }
    val keyboardWasOpen = WindowInsets.isImeVisible
    val currentMarkdown by rememberUpdatedState(markdown)
    SideEffect {
        onSnapshotReaderReady {
            if (commands.hasReader) commands.readCurrentMarkdown() else if (!richEditorReady) currentMarkdown else null
        }
    }

    var openingFinished by remember { mutableStateOf(openingTransitionMillis <= 0) }
    LaunchedEffect(Unit) {
        // Building the WebView and every toolbar button blocks the main thread, which would stall the transition.
        delay(openingTransitionMillis)
        openingFinished = true
    }
    val toolbarOpacity by animateFloatAsState(if (openingFinished) 1f else 0f, tween(120), label = "Editor toolbar arrival")

    LaunchedEffect(effectiveMode) {
        if (effectiveMode == EditorMode.SOURCE) activeCommands = emptySet()
        richEditorReady = false
    }

    Column(
        modifier.bottomBarsOverlapPadding(),
    ) {
        if (requestedMode == EditorMode.RICH && richModeBlocker != null) {
            SourceFallbackNotice(richModeBlocker)
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .then(bodyModifier)
                .clipToBounds(),
        ) {
            when (effectiveMode) {
                EditorMode.RICH -> {
                    // The real editor measures at the final body size from the
                    // first transition frame; a different text layout never replaces it.
                    if (openingFinished) RichMarkdownEditor(
                        markdown = markdown,
                        onMarkdownChange = onMarkdownChange,
                        onActiveCommandsChange = { activeCommands = it },
                        onReady = { richEditorReady = true },
                        onFallback = { rendererFailure = strings.getString(UiR.ui_this_note_couldn_t_be_rendered_reliably_source_mode_keeps_its_contents_intact) },
                        restoreFocus = restoreKeyboardMode == EditorMode.RICH,
                        onFocusRestored = { restoreKeyboardMode = null },
                        commands = commands,
                        initialViewport = viewport,
                        onViewportRestored = { readingBaseline = currentMarkdown to it },
                        onViewportChange = { latestOnPositionChange(EditorPosition(EditorMode.RICH, it)) },
                        onOpenLink = onOpenLink,
                        openManagedAttachment = openManagedAttachment,
                        managedAttachmentType = managedAttachmentType,
                        modifier = Modifier.fillMaxSize().graphicsLayer { alpha = richOpacity },
                        readOnly = readOnly,
                        expectedNoteId = expectedNoteId,
                    )
                    androidx.compose.animation.AnimatedVisibility(!richEditorReady, enter = fadeIn(tween(120)), exit = fadeOut(tween(180))) {
                        Box(Modifier.fillMaxSize().testTag("rich-editor-loading-preview")) {
                            richLoadingContent()
                        }
                    }
                }

                EditorMode.SOURCE -> SourceMarkdownEditor(
                    markdown = markdown,
                    onMarkdownChange = onMarkdownChange,
                    commands = commands,
                    editor = editor,
                    initialViewport = viewport,
                    onViewportRestored = { readingBaseline = currentMarkdown to it },
                    onViewportChange = { latestOnPositionChange(EditorPosition(EditorMode.SOURCE, it)) },
                    restoreFocus = restoreKeyboardMode == EditorMode.SOURCE,
                    onFocusRestored = { restoreKeyboardMode = null },
                    modifier = Modifier.fillMaxSize(),
                    readOnly = readOnly,
                )
            }
            if (richEditorReady) {
                Spacer(
                    Modifier
                        .size(1.dp)
                        .testTag("rich-editor-ready"),
                )
            }
        }
        if (readOnly) {
            // Read-only previews still provide a safe edge for their Source chooser sheet.
            Spacer(Modifier.fillMaxWidth().height(1.dp).kgsSheetDock(LocalKgsSheetDock.current))
        } else if (!openingFinished) {
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .height(EditorToolbarHeight)
                    .kgsSheetDock(LocalKgsSheetDock.current)
                    .testTag("editor-toolbar-space"),
            )
        } else EditorToolbar(
            mode = effectiveMode,
            activeCommands = activeCommands,
            onModeChange = { nextMode ->
                if (!switchingMode) modeSwitchScope.launch {
                    switchingMode = true
                    try {
                        // Capture before disposing the outgoing editor, including
                        // changes whose debounced bridge notification hasn't arrived.
                        withTimeoutOrNull(1_500) {
                            val text = commands.readCurrentMarkdown() ?: currentMarkdown
                            val captured = commands.readViewport()
                            if (captured != null) {
                                val previous = modeSnapshots[nextMode]?.takeIf { it.first == text }?.second
                                val sameLocation = readingBaseline?.let { it.first == text && it.second.sameScroll(captured) } == true
                                modeSnapshots[effectiveMode] = text to captured
                                viewport = if (sameLocation && previous != null) captured.copy(
                                    scrollY = previous.scrollY, width = previous.width, height = previous.height,
                                ) else captured.copy(scrollY = null)
                            }
                            if (text != currentMarkdown) onMarkdownChange(text)
                        }
                        rendererFailure = null
                        restoreKeyboardMode = if (keyboardWasOpen) nextMode else null
                        onModeChange(nextMode)
                    } finally { switchingMode = false }
                }
            },
            onCommand = commands::dispatch,
            onAddImage = onAddImage,
            canAddImage = canAddImage,
            modifier = Modifier.graphicsLayer { alpha = toolbarOpacity },
        )
    }
}

@Composable
private fun SourceFallbackNotice(reason: String) {
    val strings = androidx.compose.ui.platform.LocalResources.current

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(strings.getString(UiR.ui_source_mode), style = MaterialTheme.typography.labelLarge)
            val explanation = when (reason) {
                "This Note is large. Source Mode keeps editing responsive." -> strings.getString(UiR.ui_this_note_is_large_source_mode_keeps_editing_responsive)
                "This Note contains characters that need Source Mode to stay intact." -> strings.getString(UiR.ui_this_note_contains_characters_that_need_source_mode_to_stay_intact)
                else -> reason
            }
            Text(explanation, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SourceMarkdownEditor(
    markdown: String,
    onMarkdownChange: (String) -> Unit,
    commands: EditorCommandDispatcher,
    editor: MarkdownEditor,
    initialViewport: EditorViewport?,
    onViewportRestored: (EditorViewport) -> Unit,
    onViewportChange: (EditorViewport) -> Unit,
    restoreFocus: Boolean,
    onFocusRestored: () -> Unit,
    modifier: Modifier,
    readOnly: Boolean = false,
) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val field = rememberTextFieldState(markdown, initialSelection = initialViewport?.let {
        TextRange(it.selectionStart.coerceIn(0, markdown.length), it.selectionEnd.coerceIn(0, markdown.length))
    } ?: TextRange.Zero)
    val scroll = rememberScrollState()
    val density = LocalDensity.current.density
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var reportedViewport by remember { mutableStateOf(false) }
    var restoringViewport by remember { mutableStateOf(initialViewport != null) }
    val opacity by animateFloatAsState(if (restoringViewport) 0f else 1f, tween(120), label = "Source editor ready")
    fun captureViewport(): EditorViewport? = textLayout?.let { layout ->
        val line = layout.getLineForVerticalPosition(scroll.value.toFloat())
        EditorViewport(layout.getLineStart(line), 16f + (layout.getLineTop(line) - scroll.value) / density,
            field.selection.start, field.selection.end, scroll.value / density,
            viewportSize.width / density, viewportSize.height / density)
    }
    LaunchedEffect(restoreFocus, textLayout, viewportSize) {
        val layout = textLayout ?: return@LaunchedEffect
        if (restoreFocus && !readOnly) {
            focusRequester.requestFocus()
            keyboard?.show()
            onFocusRestored()
        }
        if (restoringViewport && initialViewport != null) {
            withFrameNanos { }
            withFrameNanos { }
            val line = layout.getLineForOffset(initialViewport.sourceOffset.coerceIn(0, field.text.length))
            val target = if (initialViewport.scrollY != null && initialViewport.width == viewportSize.width / density &&
                initialViewport.height == viewportSize.height / density) initialViewport.scrollY * density
                else layout.getLineTop(line) + (16f - initialViewport.top) * density
            scroll.scrollTo(target.roundToInt().coerceAtLeast(0))
            restoringViewport = false
        }
        if (!reportedViewport && viewportSize != IntSize.Zero) {
            withFrameNanos { }
            captureViewport()?.let(onViewportRestored)
            reportedViewport = true
        }
    }
    val latestOnViewportChange by rememberUpdatedState(onViewportChange)
    LaunchedEffect(Unit) {
        snapshotFlow { listOf(scroll.value, field.selection, viewportSize, restoringViewport) }.collectLatest {
            if (restoringViewport) return@collectLatest
            delay(150)
            captureViewport()?.let(latestOnViewportChange)
        }
    }
    val latestOnMarkdownChange by rememberUpdatedState(onMarkdownChange)
    val commandOwner = remember { Any() }
    val undo = remember { BoundedUndoStack() }
    val redo = remember { BoundedUndoStack() }
    val lastObserved = remember {
        ValueRef(TextFieldValue(markdown, selection = field.selection))
    }
    val lastObservedCharSeq = remember { ValueRef<CharSequence?>(null) }
    val ignoredHistoryText = remember { ValueRef<String?>(null) }

    LaunchedEffect(markdown) {
        if (!field.text.contentEquals(markdown)) {
            ignoredHistoryText.value = markdown
            field.edit {
                val preservedSelection = TextRange(
                    selection.start.coerceAtMost(markdown.length),
                    selection.end.coerceAtMost(markdown.length),
                )
                replace(0, length, markdown)
                selection = preservedSelection
            }
        }
    }
    LaunchedEffect(field) {
        snapshotFlow { field.text to field.selection }
            .collect { (text, selection) ->
                val textUnchanged = text === lastObservedCharSeq.value || text.contentEquals(lastObserved.value.text)
                lastObservedCharSeq.value = text
                if (!textUnchanged) {
                    val updatedText = text.toString()
                    if (updatedText == ignoredHistoryText.value) {
                        ignoredHistoryText.value = null
                    } else {
                        undo.push(lastObserved.value)
                        redo.clear()
                    }
                    lastObserved.value = TextFieldValue(updatedText, selection = selection)
                    latestOnMarkdownChange(updatedText)
                } else {
                    lastObserved.value = lastObserved.value.copy(selection = selection)
                }
            }
    }
    SideEffect {
        commands.connect(commandOwner, reader = { field.text.toString() }, viewportReader = { captureViewport() }) { command ->
            when (command) {
                MarkdownCommand.UNDO -> undo.pop()?.let { previous ->
                    redo.push(lastObserved.value)
                    ignoredHistoryText.value = previous.text
                    field.edit {
                        replace(0, length, previous.text)
                        selection = previous.selection
                    }
                }
                MarkdownCommand.REDO -> redo.pop()?.let { next ->
                    undo.push(lastObserved.value)
                    ignoredHistoryText.value = next.text
                    field.edit {
                        replace(0, length, next.text)
                        selection = next.selection
                    }
                }
                else -> {
                    val edit = editor.applyCommand(
                        markdown = field.text.toString(),
                        selection = MarkdownSelection(field.selection.start, field.selection.end),
                        command = command,
                    )
                    if (!field.text.contentEquals(edit.markdown)) {
                        field.edit {
                            replace(0, length, edit.markdown)
                            selection = TextRange(edit.selection.start, edit.selection.end)
                        }
                    }
                }
            }
        }
    }
    DisposableEffect(commands, commandOwner) {
        onDispose { commands.disconnect(commandOwner) }
    }

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface)
            .pointerInput(readOnly) {
                // The text field handles its own line/word hit testing. Unconsumed
                // taps in the surrounding paper margins place the caret at the end.
                detectTapGestures {
                    if (!readOnly) {
                        field.edit { selection = TextRange(length) }
                        focusRequester.requestFocus()
                        keyboard?.show()
                    }
                }
            }
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        BasicTextField(
            state = field,
            scrollState = scroll,
            onTextLayout = { textLayout = it() },
            readOnly = readOnly,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = opacity }
                .onSizeChanged { viewportSize = it }
                .focusRequester(focusRequester)
                // BasicTextField offers ScrollBy for its internal scroll but reports no
                // position. Publish it, like the library list does, so accessibility
                // services (and tests) can tell where in a long Note the reader is.
                .semantics {
                    verticalScrollAxisRange = ScrollAxisRange(
                        value = { scroll.value.toFloat() },
                        maxValue = { scroll.maxValue.toFloat() },
                    )
                }
                .testTag("source-editor"),
        )
    }
}

@SuppressLint("SetJavaScriptEnabled", "MissingOnRenderProcessGone")
@Suppress("DEPRECATION") // Explicitly disable legacy file-URL access on older WebView implementations.
@Composable
private fun RichMarkdownEditor(
    markdown: String,
    onMarkdownChange: (String) -> Unit,
    onActiveCommandsChange: (Set<MarkdownCommand>) -> Unit,
    onReady: () -> Unit,
    onFallback: () -> Unit,
    restoreFocus: Boolean,
    onFocusRestored: () -> Unit,
    commands: EditorCommandDispatcher,
    initialViewport: EditorViewport?,
    onViewportRestored: (EditorViewport) -> Unit,
    onViewportChange: (EditorViewport) -> Unit,
    onOpenLink: (String) -> Unit,
    openManagedAttachment: (String) -> InputStream?,
    managedAttachmentType: (String) -> String?,
    modifier: Modifier,
    readOnly: Boolean = false,
    expectedNoteId: String? = null,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val assetLoader = remember(appContext) {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(appContext))
            .build()
    }
    val resources = LocalResources.current
    val language = resources.configuration.locales[0].toLanguageTag()
    val labels = remember(resources, language) {
        mapOf(
            "content" to resources.getString(UiR.ui_rich_note_content),
            "empty" to resources.getString(UiR.ui_start_writing),
            "sourceTitle" to resources.getString(UiR.ui_preserved_source_edit_in_source_mode),
            "sourceHint" to resources.getString(UiR.ui_edit_this_fragment_in_source_mode),
            "NOTE" to resources.getString(UiR.ui_note),
            "TIP" to resources.getString(UiR.ui_tip),
            "IMPORTANT" to resources.getString(UiR.ui_important),
            "WARNING" to resources.getString(UiR.ui_warning),
            "CAUTION" to resources.getString(UiR.ui_caution),
            "Comment" to resources.getString(UiR.ui_comment),
            "Metadata" to resources.getString(UiR.ui_metadata),
            "Footnote" to resources.getString(UiR.ui_footnote),
            "Math" to resources.getString(UiR.ui_math),
            "Directive" to resources.getString(UiR.ui_directive),
            "Footnote reference" to resources.getString(UiR.ui_footnote_reference),
        )
    }
    val latestLabels by rememberUpdatedState(labels)
    val latestLanguage by rememberUpdatedState(language)
    val keyboard = LocalSoftwareKeyboardController.current
    // Follows the app's chosen dark mode, which may differ from the system's.
    val darkMode = LocalKgsDarkTheme.current
    val colors = MaterialTheme.colorScheme
    val themeColors = remember(
        colors.primary,
        colors.onPrimary,
        colors.primaryContainer,
        colors.surface,
        colors.onSurface,
        colors.surfaceVariant,
        colors.onSurfaceVariant,
        colors.outline,
    ) {
        mapOf(
            "primary" to colors.primary,
            "on-primary" to colors.onPrimary,
            "primary-container" to colors.primaryContainer,
            "surface" to colors.surface,
            "on-surface" to colors.onSurface,
            "surface-variant" to colors.surfaceVariant,
            "on-surface-variant" to colors.onSurfaceVariant,
            "outline" to colors.outline,
        ).mapValues { (_, color) -> "#%06X".format(color.toArgb() and 0xFFFFFF) }
    }
    val latestThemeColors by rememberUpdatedState(themeColors)
    val latestMarkdown by rememberUpdatedState(markdown)
    val latestDarkMode by rememberUpdatedState(darkMode)
    val latestOnMarkdownChange by rememberUpdatedState(onMarkdownChange)
    val latestOnActiveCommandsChange by rememberUpdatedState(onActiveCommandsChange)
    val latestOnReady by rememberUpdatedState(onReady)
    val latestOnViewportRestored by rememberUpdatedState(onViewportRestored)
    val latestOnViewportChange by rememberUpdatedState(onViewportChange)
    val latestOnOpenLink by rememberUpdatedState(onOpenLink)
    val latestOnFallback by rememberUpdatedState(onFallback)
    val latestRestoreFocus by rememberUpdatedState(restoreFocus)
    val latestOnFocusRestored by rememberUpdatedState(onFocusRestored)
    val latestOpenManagedAttachment by rememberUpdatedState(openManagedAttachment)
    val latestManagedAttachmentType by rememberUpdatedState(managedAttachmentType)
    val latestReadOnly by rememberUpdatedState(readOnly)
    val latestExpectedNoteId by rememberUpdatedState(expectedNoteId)
    var rendererGeneration by remember { mutableIntStateOf(0) }
    val editorMarkdown = remember { ValueRef(markdown) }
    var connectedWebView by remember(rendererGeneration) { mutableStateOf<WebView?>(null) }

    LaunchedEffect(markdown, connectedWebView) {
        val webView = connectedWebView ?: return@LaunchedEffect
        if (markdown != editorMarkdown.value) {
            editorMarkdown.value = markdown
            webView.loadMarkdown(markdown)
        }
    }
    LaunchedEffect(labels, language, connectedWebView) {
        connectedWebView?.setEditorLabels(labels, language)
    }
    LaunchedEffect(themeColors, connectedWebView) {
        connectedWebView?.setThemeColors(themeColors)
    }
    LaunchedEffect(darkMode, connectedWebView) {
        connectedWebView?.setDarkMode(darkMode)
    }
    LaunchedEffect(readOnly, connectedWebView) {
        connectedWebView?.setReadOnly(readOnly)
    }

    key(rendererGeneration) {
        AndroidView(
            factory = {
                WebView(context).apply {
                    // AndroidView gives its view WRAP_CONTENT layout params. A WebView whose
                    // height wraps its content resolves CSS vh units to 0, so the page would
                    // only be as tall as the text and taps on the blank area below it would
                    // land outside the editor's page and dismiss the keyboard. The view is
                    // always sized by its Compose modifier, so declare it as filling.
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    setBackgroundColor(AndroidColor.TRANSPARENT)
                    // The page never scrolls sideways; wide tables scroll inside their own box.
                    isHorizontalScrollBarEnabled = false
                    // Positions arrive only once the Note's own position was restored, so
                    // the blank first frame can't overwrite where the person was reading.
                    var reportsViewport = false
                    importantForAccessibility = WebView.IMPORTANT_FOR_ACCESSIBILITY_YES
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = false
                        databaseEnabled = false
                        setGeolocationEnabled(false)
                        mediaPlaybackRequiresUserGesture = true
                        allowFileAccess = false
                        allowContentAccess = false
                        allowFileAccessFromFileURLs = false
                        allowUniversalAccessFromFileURLs = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        cacheMode = WebSettings.LOAD_DEFAULT
                        setSupportMultipleWindows(false)
                        javaScriptCanOpenWindowsAutomatically = false
                    }
                    val webView = this
                    CookieManager.getInstance().apply {
                        setAcceptCookie(false)
                        setAcceptThirdPartyCookies(webView, false)
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true

                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsPrompt(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            defaultValue: String?,
                            result: JsPromptResult?,
                        ): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onGeolocationPermissionsShowPrompt(
                            origin: String?,
                            callback: GeolocationPermissions.Callback?,
                        ) {
                            callback?.invoke(origin, false, false)
                        }

                        override fun onPermissionRequest(request: PermissionRequest?) {
                            request?.deny()
                        }

                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message?,
                        ): Boolean = false
                    }
                    fun retireAndRecover(view: WebView) {
                        commands.disconnect(view)
                        if (connectedWebView === view) connectedWebView = null
                        view.destroyEditor()
                        if (rendererGeneration < 2) rendererGeneration += 1 else latestOnFallback()
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse {
                            val url = request.url.toString()
                            // Only the fixed editor document may become a page on the bridge origin.
                            if (request.isForMainFrame) {
                                if (!EditorWebPolicy.allowsMainFrameRequest(url)) return deniedResponse()
                                val document = assetLoader.shouldInterceptRequest(request.url) ?: return deniedResponse()
                                document.responseHeaders = (document.responseHeaders.orEmpty()) + EditorWebPolicy.editorDocumentHeaders()
                                return document
                            }
                            EditorWebPolicy.attachmentRequest(url)?.let { attachmentRequest ->
                                val expected = latestExpectedNoteId
                                if (expected != null && attachmentRequest.noteId != expected) {
                                    return deniedResponse()
                                }
                                val content = latestOpenManagedAttachment(attachmentRequest.id)
                                    ?: return deniedResponse(404, "Not Found")
                                val storedType = runCatching { latestManagedAttachmentType(attachmentRequest.id) }.getOrNull()
                                val typed = EditorWebPolicy.typedAttachment(attachmentRequest, storedType, content)
                                    ?: return deniedResponse()
                                return WebResourceResponse(typed.mediaType, null, 200, "OK",
                                    EditorWebPolicy.attachmentHeaders(), typed.data)
                            }
                            if (EditorWebPolicy.allowsSubresourceAsset(url)) {
                                val asset = assetLoader.shouldInterceptRequest(request.url) ?: return deniedResponse(404, "Not Found")
                                asset.responseHeaders = (asset.responseHeaders.orEmpty()) + EditorWebPolicy.subresourceAssetHeaders(url)
                                return asset
                            }
                            if (request.url.host == EditorWebPolicy.ASSET_HOST) {
                                return deniedResponse(404, "Not Found")
                            }
                            return deniedResponse(403, "Forbidden")
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean {
                            val url = request.url.toString()
                            if (EditorWebPolicy.allowsTopLevelNavigation(url)) return false
                            // The page's own link handler normally reports taps; this catches the rest.
                            EditorWebPolicy.externalLink(url)?.let { link -> if (connectedWebView === view) latestOnOpenLink(link) }
                            return true
                        }

                        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                            // Never leave the editor on another page without a way back:
                            // rebuild it from the Note instead.
                            if (!EditorWebPolicy.allowsTopLevelNavigation(url)) {
                                view.stopLoading()
                                retireAndRecover(view)
                            }
                        }

                        override fun onReceivedSslError(
                            view: WebView,
                            handler: SslErrorHandler,
                            error: android.net.http.SslError,
                        ) = handler.cancel()

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            retireAndRecover(view)
                            return true
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) = Unit
                    }

                    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                        WebViewCompat.addWebMessageListener(
                            this,
                            BRIDGE_NAME,
                            setOf(ASSET_ORIGIN),
                        ) { view, message, sourceOrigin, isMainFrame, _ ->
                            if (!isMainFrame || sourceOrigin != Uri.parse(ASSET_ORIGIN) ||
                                !EditorWebPolicy.isEditorDocument(view.url) ||
                                message.type != WebMessageCompat.TYPE_STRING
                            ) {
                                return@addWebMessageListener
                            }
                            val payload = runCatching {
                                JSONObject(message.data ?: return@addWebMessageListener)
                            }.getOrNull() ?: return@addWebMessageListener
                            when (payload.optString("type")) {
                                "requestKeyboard" -> if (connectedWebView === view && !latestReadOnly) {
                                    view.requestFocus()
                                    val input = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                                        as android.view.inputmethod.InputMethodManager
                                    view.post { input.showSoftInput(view, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
                                }
                                "fallback" -> if (connectedWebView === view) latestOnFallback()
                                "viewport" -> if (connectedWebView === view && reportsViewport) {
                                    runCatching { EditorViewport.from(payload.getJSONObject("viewport")) }.getOrNull()
                                        ?.let(latestOnViewportChange)
                                }
                                "openLink" -> if (connectedWebView === view) {
                                    EditorWebPolicy.allowedBridgeLink(payload.opt("href") as? String)?.let(latestOnOpenLink)
                                }
                                "viewportRestored" -> if (connectedWebView === view) {
                                    val restored = runCatching { EditorViewport.from(payload.getJSONObject("viewport")) }.getOrNull()
                                    view.postVisualStateCallbackIfAlive(0L, object : WebView.VisualStateCallback() {
                                        override fun onComplete(requestId: Long) {
                                            if (connectedWebView === view) {
                                                restored?.let(latestOnViewportRestored)
                                                reportsViewport = true
                                                latestOnReady()
                                            }
                                        }
                                    })
                                }
                                "ready" -> {
                                    view.setEditorLabels(latestLabels, latestLanguage)
                                    view.setThemeColors(latestThemeColors)
                                    view.setDarkMode(latestDarkMode)
                                    view.setReadOnly(latestReadOnly)
                                    editorMarkdown.value = latestMarkdown
                                    view.loadMarkdown(latestMarkdown) {
                                        // JavaScript readiness precedes the rendered Note.
                                        // Reveal only a frame containing the loaded Markdown.
                                        view.setReadOnly(latestReadOnly, force = latestReadOnly) {
                                            view.postVisualStateCallbackIfAlive(0L, object : WebView.VisualStateCallback() {
                                                override fun onComplete(requestId: Long) {
                                                    if (connectedWebView === view) {
                                                        if (initialViewport == null) {
                                                            reportsViewport = true
                                                            latestOnReady()
                                                        }
                                                        else {
                                                            val notify = "window.$BRIDGE_NAME.postMessage(JSON.stringify({type:'viewportRestored',viewport:window.kgsEditor.viewport()}))"
                                                            view.evaluateJavascript(
                                                                "window.kgsEditor.restoreViewport(${initialViewport.json()}).then(() => {$notify}).catch(() => window.$BRIDGE_NAME.postMessage(JSON.stringify({type:'fallback'})))", null,
                                                            )
                                                        }
                                                    }
                                                }
                                            })
                                        }
                                    }
                                    commands.connect(view, reader = {
                                        suspendCancellableCoroutine<String?> { continuation ->
                                            try {
                                                view.evaluateJavascript("window.kgsEditor?.markdown()") { encoded ->
                                                    if (continuation.isActive) {
                                                        val text = runCatching { JSONTokener(encoded).nextValue() as? String }.getOrNull()
                                                        if (text != null) editorMarkdown.value = text
                                                        continuation.resume(text)
                                                    }
                                                }
                                            } catch (_: Exception) {
                                                if (continuation.isActive) continuation.resume(null)
                                            }
                                        }
                                    }, viewportReader = {
                                        suspendCancellableCoroutine<EditorViewport?> { continuation ->
                                            try {
                                                view.evaluateJavascript("JSON.stringify(window.kgsEditor?.viewport())") { encoded ->
                                                    if (continuation.isActive) continuation.resume(runCatching {
                                                        val json = JSONObject(JSONTokener(encoded).nextValue() as String)
                                                        EditorViewport.from(json)
                                                    }.getOrNull())
                                                }
                                            } catch (_: Exception) {
                                                if (continuation.isActive) continuation.resume(null)
                                            }
                                        }
                                    }) { command ->
                                        if (!latestReadOnly) view.runCommand(command)
                                    }
                                    connectedWebView = view
                                    if (latestRestoreFocus && !latestReadOnly) {
                                        view.requestFocus()
                                        view.evaluateJavascript("window.kgsEditor?.focus()") { keyboard?.show() }
                                        latestOnFocusRestored()
                                    }
                                }
                                "changed" -> {
                                    if (connectedWebView !== view) return@addWebMessageListener
                                    val changed = payload.opt("markdown") as? String ?: return@addWebMessageListener
                                    editorMarkdown.value = changed
                                    if (!latestReadOnly) latestOnMarkdownChange(changed)
                                }
                                "formatting" -> if (connectedWebView === view) latestOnActiveCommandsChange(
                                    buildSet {
                                        val active = payload.optJSONArray("commands") ?: return@buildSet
                                        for (index in 0 until active.length()) {
                                            markdownCommandForBridgeName(active.optString(index))?.let(::add)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    loadUrl(EditorWebPolicy.EDITOR_URL)
                }
            },
            update = {},
            onRelease = { webView ->
                commands.disconnect(webView)
                if (connectedWebView === webView) connectedWebView = null
                webView.destroyEditor()
            },
            modifier = modifier,
        )
    }
}

private fun deniedResponse(status: Int = 403, reason: String = "Forbidden") = WebResourceResponse(
    "text/plain", "UTF-8", status, reason, EditorWebPolicy.deniedHeaders(), java.io.ByteArrayInputStream(byteArrayOf()),
)

private class EditorCommandDispatcher {
    private var owner: Any? = null
    private var action: ((MarkdownCommand) -> Unit)? = null
    private var reader: (suspend () -> String?)? = null
    private var viewportReader: (suspend () -> EditorViewport?)? = null
    private val pending = ArrayDeque<MarkdownCommand>()
    val hasReader: Boolean get() = reader != null

    fun connect(owner: Any, reader: (suspend () -> String?)? = null,
        viewportReader: (suspend () -> EditorViewport?)? = null, action: (MarkdownCommand) -> Unit) {
        this.owner = owner
        this.action = action
        this.reader = reader
        this.viewportReader = viewportReader
        while (pending.isNotEmpty()) action(pending.removeFirst())
    }

    fun disconnect(owner: Any) {
        if (this.owner === owner) {
            this.owner = null
            action = null
            reader = null
            viewportReader = null
        }
    }

    suspend fun readCurrentMarkdown(): String? = reader?.invoke()
    suspend fun readViewport(): EditorViewport? = viewportReader?.invoke()

    fun dispatch(command: MarkdownCommand) {
        action?.invoke(command) ?: pending.addLast(command)
    }
}

private val EditorToolbarHeight = 46.dp

@Composable
private fun EditorToolbar(
    mode: EditorMode,
    activeCommands: Set<MarkdownCommand>,
    onModeChange: (EditorMode) -> Unit,
    onCommand: (MarkdownCommand) -> Unit,
    onAddImage: () -> Unit,
    canAddImage: Boolean,
    modifier: Modifier = Modifier,
) {
    val strings = androidx.compose.ui.platform.LocalResources.current

    val motion = LocalKgsMotion.current
    var listMenuOpen by remember { mutableStateOf(false) }
    val dismissSheets = rememberKgsDismissSheets()
    val toolsScroll = rememberScrollState()
    val leftFade by animateFloatAsState(
        targetValue = if (toolsScroll.canScrollBackward) 1f else 0f,
        animationSpec = motion.fastEffectsSpec(),
        label = "toolbar left edge fade",
    )
    val rightFade by animateFloatAsState(
        targetValue = if (toolsScroll.canScrollForward) 1f else 0f,
        animationSpec = motion.fastEffectsSpec(),
        label = "toolbar right edge fade",
    )
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .kgsSheetDock(LocalKgsSheetDock.current)
            .testTag("editor-toolbar"),
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.height(EditorToolbarHeight),
            ) {
                Spacer(Modifier.width(9.dp))
                ToolbarButton(
                    description = if (mode == EditorMode.RICH) strings.getString(UiR.ui_switch_to_source_mode) else strings.getString(UiR.ui_switch_to_rich_mode),
                    selected = true,
                    onClick = {
                        onModeChange(if (mode == EditorMode.RICH) EditorMode.SOURCE else EditorMode.RICH)
                    },
                ) {
                    AnimatedContent(
                        targetState = mode,
                        transitionSpec = {
                            (fadeIn(motion.defaultEffectsSpec()) +
                                scaleIn(motion.defaultSpatialSpec(), initialScale = .72f)) togetherWith
                                (fadeOut(motion.fastEffectsSpec()) +
                                    scaleOut(motion.fastSpatialSpec(), targetScale = .72f))
                        },
                        label = "mode icon",
                    ) { current ->
                        ToolbarGlyph(
                            type = if (current == EditorMode.RICH) ToolbarGlyphType.RICH else ToolbarGlyphType.SOURCE,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Spacer(Modifier.width(7.dp))
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val fadeWidth = 15.dp.toPx().coerceAtMost(size.width / 2f)
                            if (leftFade > .001f) {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 1f - leftFade),
                                            Color.White,
                                        ),
                                        startX = 0f,
                                        endX = fadeWidth,
                                    ),
                                    size = Size(fadeWidth, size.height),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                            if (rightFade > .001f) {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(
                                            Color.White,
                                            Color.White.copy(alpha = 1f - rightFade),
                                        ),
                                        startX = size.width - fadeWidth,
                                        endX = size.width,
                                    ),
                                    topLeft = Offset(size.width - fadeWidth, 0f),
                                    size = Size(fadeWidth, size.height),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                        modifier = Modifier
                            .fillMaxHeight()
                            .horizontalScroll(toolsScroll),
                    ) {
                        ToolbarIconButton(ToolbarGlyphType.BOLD, strings.getString(UiR.ui_bold), MarkdownCommand.BOLD in activeCommands) { onCommand(MarkdownCommand.BOLD) }
                        ToolbarIconButton(ToolbarGlyphType.ITALIC, strings.getString(UiR.ui_italic), MarkdownCommand.ITALIC in activeCommands) { onCommand(MarkdownCommand.ITALIC) }
                        ToolbarIconButton(ToolbarGlyphType.UNDERLINE, strings.getString(UiR.ui_underline), MarkdownCommand.UNDERLINE in activeCommands) { onCommand(MarkdownCommand.UNDERLINE) }
                        ToolbarIconButton(ToolbarGlyphType.STRIKETHROUGH, strings.getString(UiR.ui_strikethrough), MarkdownCommand.STRIKETHROUGH in activeCommands) { onCommand(MarkdownCommand.STRIKETHROUGH) }
                        ToolbarIconButton(ToolbarGlyphType.HEADING, strings.getString(UiR.ui_heading_level_2), MarkdownCommand.HEADING_2 in activeCommands) { onCommand(MarkdownCommand.HEADING_2) }
                        Box {
                        val activeList = when {
                            MarkdownCommand.BULLET_LIST in activeCommands -> MarkdownCommand.BULLET_LIST
                            MarkdownCommand.TASK_LIST in activeCommands -> MarkdownCommand.TASK_LIST
                            MarkdownCommand.NUMBERED_LIST in activeCommands -> MarkdownCommand.NUMBERED_LIST
                            else -> null
                        }
                        ToolbarButton(
                            description = strings.getString(UiR.ui_lists),
                            selected = listMenuOpen || activeList != null,
                            onClick = {
                                val wasOpen = listMenuOpen
                                dismissSheets()
                                listMenuOpen = !wasOpen
                            },
                        ) {
                            ToolbarGlyph(
                                type = when (activeList) {
                                    MarkdownCommand.TASK_LIST -> ToolbarGlyphType.CHECKLIST
                                    MarkdownCommand.NUMBERED_LIST -> ToolbarGlyphType.NUMBERED_LIST
                                    else -> ToolbarGlyphType.LIST
                                },
                                color = if (listMenuOpen || activeList != null) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        KgsBottomSheet(
                            expanded = listMenuOpen,
                            onDismissRequest = { listMenuOpen = false },
                            focusable = false,
                            modifier = Modifier.testTag("list-style-menu"),
                            title = strings.getString(UiR.ui_lists),
                        ) {
                            ListMenuItem(strings.getString(UiR.ui_bulleted_list), ToolbarGlyphType.LIST,
                                selected = MarkdownCommand.BULLET_LIST in activeCommands) {
                                onCommand(MarkdownCommand.BULLET_LIST)
                                listMenuOpen = false
                            }
                            ListMenuItem(strings.getString(UiR.ui_checklist), ToolbarGlyphType.CHECKLIST,
                                selected = MarkdownCommand.TASK_LIST in activeCommands) {
                                onCommand(MarkdownCommand.TASK_LIST)
                                listMenuOpen = false
                            }
                            ListMenuItem(strings.getString(UiR.ui_numbered_list), ToolbarGlyphType.NUMBERED_LIST,
                                selected = MarkdownCommand.NUMBERED_LIST in activeCommands) {
                                onCommand(MarkdownCommand.NUMBERED_LIST)
                                listMenuOpen = false
                            }
                        }
                        }
                        if (canAddImage) {
                            ToolbarIconButton(ToolbarGlyphType.IMAGE, strings.getString(UiR.ui_add_image)) { onAddImage() }
                        }
                        ToolbarIconButton(ToolbarGlyphType.QUOTE, strings.getString(UiR.ui_quote), MarkdownCommand.BLOCKQUOTE in activeCommands) { onCommand(MarkdownCommand.BLOCKQUOTE) }
                        ToolbarIconButton(ToolbarGlyphType.CODE, strings.getString(UiR.ui_code_block), MarkdownCommand.CODE_BLOCK in activeCommands) { onCommand(MarkdownCommand.CODE_BLOCK) }
                        ToolbarIconButton(ToolbarGlyphType.TABLE, strings.getString(UiR.ui_insert_table), MarkdownCommand.TABLE in activeCommands) { onCommand(MarkdownCommand.TABLE) }
                    }
                }
                Spacer(Modifier.width(4.dp))
                ToolbarIconButton(ToolbarGlyphType.UNDO, strings.getString(UiR.ui_undo)) { onCommand(MarkdownCommand.UNDO) }
                ToolbarIconButton(ToolbarGlyphType.REDO, strings.getString(UiR.ui_redo)) { onCommand(MarkdownCommand.REDO) }
                Spacer(Modifier.width(2.dp))
            }
        }
    }
}

@Composable
private fun ListMenuItem(
    label: String,
    glyph: ToolbarGlyphType,
    selected: Boolean,
    onClick: () -> Unit,
) {
    KgsTooltip(label) {
        KgsDropdownMenuItem(
            text = label,
            selected = selected,
            icon = { ToolbarGlyph(glyph, MaterialTheme.colorScheme.onSurfaceVariant) },
            onClick = onClick,
        )
    }
}

@Composable
private fun ToolbarIconButton(
    glyph: ToolbarGlyphType,
    description: String,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    ToolbarButton(description, onClick, selected) {
        ToolbarGlyph(
            glyph,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToolbarButton(
    description: String,
    onClick: () -> Unit,
    selected: Boolean = false,
    content: @Composable () -> Unit,
) {
    val corner by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (selected) 19.dp else 10.dp,
        animationSpec = LocalKgsMotion.current.fastSpatialSpec(),
        label = "$description shape",
    )
    KgsTooltip(description) {
        KgsExpressiveSurface(
            onClick = onClick,
            color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            restingCorners = KgsCornerRadii(corner),
            showIndication = false,
            modifier = Modifier
                .size(38.dp)
                .semantics {
                    contentDescription = description
                    this.selected = selected
                },
        ) { content() }
    }
}

private enum class ToolbarGlyphType {
    RICH, SOURCE, BOLD, ITALIC, UNDERLINE, STRIKETHROUGH, HEADING, LIST, CHECKLIST, NUMBERED_LIST, QUOTE, CODE, TABLE, IMAGE, UNDO, REDO,
}

@Composable
private fun ToolbarGlyph(type: ToolbarGlyphType, color: Color) {
    if (type == ToolbarGlyphType.RICH ||
        type == ToolbarGlyphType.SOURCE ||
        type == ToolbarGlyphType.LIST ||
        type == ToolbarGlyphType.CODE
    ) {
        Canvas(Modifier.size(22.dp)) {
            val stroke = size.minDimension * .09f
            fun roundedLine(start: Offset, end: Offset) {
                drawLine(color, start, end, stroke, StrokeCap.Round)
            }
            when (type) {
                ToolbarGlyphType.RICH -> {
                    roundedLine(Offset(size.width * .22f, size.height * .29f), Offset(size.width * .78f, size.height * .29f))
                    roundedLine(Offset(size.width * .22f, size.height * .50f), Offset(size.width * .66f, size.height * .50f))
                    roundedLine(Offset(size.width * .22f, size.height * .71f), Offset(size.width * .73f, size.height * .71f))
                }
                ToolbarGlyphType.SOURCE -> {
                    roundedLine(Offset(size.width * .39f, size.height * .28f), Offset(size.width * .20f, size.height * .50f))
                    roundedLine(Offset(size.width * .20f, size.height * .50f), Offset(size.width * .39f, size.height * .72f))
                    roundedLine(Offset(size.width * .61f, size.height * .28f), Offset(size.width * .80f, size.height * .50f))
                    roundedLine(Offset(size.width * .80f, size.height * .50f), Offset(size.width * .61f, size.height * .72f))
                }
                ToolbarGlyphType.LIST -> {
                    drawCircle(color, stroke * .62f, Offset(size.width * .22f, size.height * .35f))
                    drawCircle(color, stroke * .62f, Offset(size.width * .22f, size.height * .65f))
                    roundedLine(Offset(size.width * .39f, size.height * .35f), Offset(size.width * .80f, size.height * .35f))
                    roundedLine(Offset(size.width * .39f, size.height * .65f), Offset(size.width * .80f, size.height * .65f))
                }
                ToolbarGlyphType.CODE -> {
                    roundedLine(Offset(size.width * .40f, size.height * .27f), Offset(size.width * .18f, size.height * .50f))
                    roundedLine(Offset(size.width * .18f, size.height * .50f), Offset(size.width * .40f, size.height * .73f))
                    roundedLine(Offset(size.width * .60f, size.height * .27f), Offset(size.width * .82f, size.height * .50f))
                    roundedLine(Offset(size.width * .82f, size.height * .50f), Offset(size.width * .60f, size.height * .73f))
                }
            }
        }
        return
    }
    val drawable = when (type) {
        ToolbarGlyphType.RICH -> R.drawable.ic_toolbar_rich
        ToolbarGlyphType.SOURCE -> R.drawable.ic_toolbar_source
        ToolbarGlyphType.BOLD -> R.drawable.ic_toolbar_bold
        ToolbarGlyphType.ITALIC -> R.drawable.ic_toolbar_italic
        ToolbarGlyphType.UNDERLINE -> R.drawable.ic_toolbar_underline
        ToolbarGlyphType.STRIKETHROUGH -> R.drawable.ic_toolbar_strikethrough
        ToolbarGlyphType.HEADING -> R.drawable.ic_toolbar_heading
        ToolbarGlyphType.LIST -> R.drawable.ic_toolbar_bulleted_list
        ToolbarGlyphType.CHECKLIST -> R.drawable.ic_toolbar_checklist
        ToolbarGlyphType.NUMBERED_LIST -> R.drawable.ic_toolbar_numbered_list
        ToolbarGlyphType.QUOTE -> R.drawable.ic_toolbar_quote
        ToolbarGlyphType.CODE -> R.drawable.ic_toolbar_code
        ToolbarGlyphType.TABLE -> R.drawable.ic_toolbar_table
        ToolbarGlyphType.IMAGE -> R.drawable.ic_toolbar_image
        ToolbarGlyphType.UNDO -> R.drawable.ic_toolbar_undo
        ToolbarGlyphType.REDO -> R.drawable.ic_toolbar_redo
    }
    Icon(
        painter = painterResource(drawable),
        contentDescription = null,
        tint = color,
        modifier = Modifier.size(21.dp),
    )
}


private fun jsQuote(value: String): String = JSONObject.quote(value)
    .replace("\u2028", "\\u2028")
    .replace("\u2029", "\\u2029")

private fun jsJson(json: JSONObject): String = json.toString()
    .replace("\u2028", "\\u2028")
    .replace("\u2029", "\\u2029")

private fun WebView.loadMarkdown(markdown: String, onLoaded: (() -> Unit)? = null) {
    evaluateJavascript(
        "window.kgsEditor?.load(${jsQuote(markdown)})",
    ) { onLoaded?.invoke() }
}

private fun WebView.setEditorLabels(labels: Map<String, String>, language: String) {
    evaluateJavascript("window.kgsEditor?.setLabels(${jsJson(JSONObject(labels))}, ${jsQuote(language)})", null)
}

private fun WebView.setThemeColors(colors: Map<String, String>) {
    evaluateJavascript("window.kgsEditor?.setThemeColors(${jsJson(JSONObject(colors))})", null)
}

// Asynchronous JavaScript callbacks can arrive after the editor left composition or its renderer died.
// WebView.postVisualStateCallback throws on a destroyed WebView, so such late callbacks are dropped.
private val destroyedEditorWebViews: MutableSet<WebView> = Collections.newSetFromMap(WeakHashMap())

private val disposedWebViewClient = object : WebViewClient() {
    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean = true
}

private fun WebView.destroyEditor() {
    if (!destroyedEditorWebViews.add(this)) return
    runCatching { stopLoading() }
    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
        runCatching { WebViewCompat.removeWebMessageListener(this, BRIDGE_NAME) }
    }
    webChromeClient = null
    webViewClient = disposedWebViewClient
    destroy()
}

private fun WebView.postVisualStateCallbackIfAlive(requestId: Long, callback: WebView.VisualStateCallback) {
    if (this !in destroyedEditorWebViews) postVisualStateCallback(requestId, callback)
}

private fun WebView.setDarkMode(enabled: Boolean) {
    evaluateJavascript("window.kgsEditor?.setDarkMode($enabled)", null)
}

private fun WebView.setReadOnly(readOnly: Boolean, force: Boolean = false, onApplied: (() -> Unit)? = null) {
    // Ordinary writable editors need no extra bridge round-trip during startup.
    if (!force && (tag == readOnly || (tag == null && !readOnly))) {
        tag = readOnly
        onApplied?.invoke()
        return
    }
    tag = readOnly
    evaluateJavascript("window.kgsEditor?.setReadOnly($readOnly)") { onApplied?.invoke() }
}

private fun markdownCommandForBridgeName(name: String): MarkdownCommand? = when (name) {
    "bold" -> MarkdownCommand.BOLD
    "italic" -> MarkdownCommand.ITALIC
    "underline" -> MarkdownCommand.UNDERLINE
    "strikethrough" -> MarkdownCommand.STRIKETHROUGH
    "heading" -> MarkdownCommand.HEADING_2
    "bullet" -> MarkdownCommand.BULLET_LIST
    "numbered" -> MarkdownCommand.NUMBERED_LIST
    "task" -> MarkdownCommand.TASK_LIST
    "quote" -> MarkdownCommand.BLOCKQUOTE
    "code" -> MarkdownCommand.CODE_BLOCK
    "table" -> MarkdownCommand.TABLE
    else -> null
}

private fun WebView.runCommand(
    command: MarkdownCommand,
) {
    val name = when (command) {
        MarkdownCommand.BOLD -> "bold"
        MarkdownCommand.ITALIC -> "italic"
        MarkdownCommand.UNDERLINE -> "underline"
        MarkdownCommand.STRIKETHROUGH -> "strikethrough"
        MarkdownCommand.HEADING_2 -> "heading"
        MarkdownCommand.BULLET_LIST -> "bullet"
        MarkdownCommand.NUMBERED_LIST -> "numbered"
        MarkdownCommand.TASK_LIST -> "task"
        MarkdownCommand.BLOCKQUOTE -> "quote"
        MarkdownCommand.CODE_BLOCK -> "code"
        MarkdownCommand.TABLE -> "table"
        MarkdownCommand.UNDO -> "undo"
        MarkdownCommand.REDO -> "redo"
    }
    evaluateJavascript("window.kgsEditor?.run(${jsQuote(name)})", null)
}

private const val ASSET_ORIGIN = EditorWebPolicy.ASSET_ORIGIN
private const val BRIDGE_NAME = "KgsNotesEditor"

/**
 * Keeps content above the keyboard and navigation bar only where they actually cover it.
 * An editor above a tabletop fold stays whole while the keyboard covers the lower half.
 */
@Composable
private fun Modifier.bottomBarsOverlapPadding(): Modifier {
    val bars = WindowInsets.ime.union(WindowInsets.navigationBars)
    val view = LocalView.current
    var top by remember { mutableIntStateOf(0) }
    return onPlaced { top = it.positionInWindow().y.roundToInt() }
        .layout { measurable, constraints ->
            val height = constraints.maxHeight
            val coveredFrom = view.rootView.height - bars.getBottom(this)
            val overlap = if (constraints.hasBoundedHeight) (top + height - coveredFrom).coerceIn(0, height) else 0
            val placeable = measurable.measure(constraints.copy(
                minHeight = (constraints.minHeight - overlap).coerceAtLeast(0),
                maxHeight = if (constraints.hasBoundedHeight) height - overlap else constraints.maxHeight,
            ))
            layout(placeable.width, placeable.height + overlap) { placeable.place(0, 0) }
        }
}
