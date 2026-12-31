package com.kgs.notes

import com.kgs.notes.design.R.string as UiR

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.layout.LazyLayout
import androidx.compose.foundation.lazy.layout.LazyLayoutItemProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.scrollToIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kgs.notes.editor.EditorMode
import com.kgs.notes.engine.NoteId
import com.kgs.notes.engine.NoteSummary
import com.kgs.notes.engine.NoteSyncState
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal val NoteCardFooterHeight = 42.dp
internal val NoteCardTitleGap = 8.dp

/** One keyed, virtualized collection for both layouts; content never enters a fullscreen overlay. */
@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun NoteCollection(
    notes: List<NoteSummary>,
    view: LibraryView,
    previewModes: Map<NoteId, EditorMode>,
    scrollOffset: MutableFloatState,
    bottomPadding: Dp,
    modifier: Modifier = Modifier,
    groupByDate: Boolean = false,
    alphabetical: Boolean = false,
    ascending: Boolean = false,
    dateByCreated: Boolean = false,
    onScroll: () -> Unit = {},
    item: @Composable (
        note: NoteSummary,
        preview: AnnotatedString,
        today: LocalDate,
        zone: ZoneId,
        timeFormat: java.text.DateFormat,
        dateFormat: java.text.DateFormat,
        modifier: Modifier,
    ) -> Unit,
) {
    val strings = androidx.compose.ui.platform.LocalResources.current
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]

    var today by remember { mutableStateOf(LocalDate.now()) }
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    var formatGeneration by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                zone = ZoneId.systemDefault()
                today = LocalDate.now(zone)
                formatGeneration++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(zone) {
        while (isActive) {
            val now = ZonedDateTime.now(zone)
            today = now.toLocalDate()
            delay(Duration.between(now, today.plusDays(1).atStartOfDay(zone)).toMillis().coerceAtLeast(1L))
        }
    }
    val timeFormat = remember(context, locale, zone, formatGeneration) {
        android.text.format.DateFormat.getTimeFormat(context)
    }
    val dateFormat = remember(context, locale, zone, formatGeneration) {
        android.text.format.DateFormat.getDateFormat(context)
    }
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val typography = MaterialTheme.typography
    val linkColor = MaterialTheme.colorScheme.primary
    val imageLabel = strings.getString(UiR.ui_image)
    val singleLineTitleHeight = remember(density, typography) {
        textMeasurer.measure("Ag", typography.titleMedium, maxLines = 1, softWrap = false).size.height
    }
    // Parse Markdown once per content change, independently of pane width.
    val previewCache = remember { mutableMapOf<NoteId, Pair<PreviewKey, AnnotatedString>>() }
    val previews = remember(notes, previewModes, linkColor, imageLabel) {
        previewCache.keys.retainAll(notes.mapTo(hashSetOf()) { it.id })
        notes.associate { note ->
            val markdown = note.previewMarkdown.ifBlank { note.snippet }
            val mode = previewModes[note.id] ?: EditorMode.RICH
            val key = PreviewKey(markdown, mode, linkColor, imageLabel)
            val preview = previewCache[note.id]?.takeIf { it.first == key }?.second
                ?: noteCardPreview(markdown, mode, linkColor, imageLabel).also { previewCache[note.id] = key to it }
            note.id to preview
        }
    }
    val scope = rememberCoroutineScope()
    val progress = animateFloatAsState(
        if (view == LibraryView.CARDS) 1f else 0f,
        // Card bounds settle without overshoot; text stays at its actual font size.
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "Note layout bounds",
    )
    BoxWithConstraints(modifier.fillMaxSize()) {
        val width = with(density) { maxWidth.roundToPx() }
        val viewportHeight = with(density) { maxHeight.roundToPx() }
        val gap = with(density) { 10.dp.roundToPx() }
        // Two columns at least; wide libraries add columns while cards stay comfortably readable.
        val columns = maxOf(2, (width + gap) / (with(density) { MinCardWidth.roundToPx() } + gap))
        val cardWidth = ((width - gap * (columns - 1)) / columns).coerceAtLeast(1)
        val padding = with(density) { 34.dp.roundToPx() }
        val chrome = with(density) {
            13.dp.roundToPx() + NoteCardTitleGap.roundToPx() + singleLineTitleHeight + NoteCardFooterHeight.roundToPx()
        }
        val listContentWidth = (width - padding).coerceAtLeast(1)
        val cardContentWidth = (cardWidth - padding).coerceAtLeast(1)
        val cardHeightCap = max((cardWidth * 1.85f).roundToInt(), chrome)
        val heightCache = remember(density, typography, linkColor) {
            mutableMapOf<NoteId, CachedNoteHeights>()
        }
        val heights = remember(notes, previewModes, previews, width, cardWidth, density, typography, linkColor, imageLabel) {
            heightCache.keys.retainAll(notes.mapTo(hashSetOf()) { it.id })
            fun measureBody(preview: AnnotatedString, contentWidth: Int, maxLines: Int): MeasuredBody {
                if (preview.isEmpty()) return MeasuredBody(contentWidth, 0, 0, 0f, false)
                val result = textMeasurer.measure(
                    preview,
                    typography.bodyMedium,
                    maxLines = maxLines,
                    constraints = Constraints(maxWidth = contentWidth),
                )
                return MeasuredBody(
                    measuredWidth = contentWidth,
                    height = result.size.height,
                    lineCount = result.lineCount,
                    maxLineWidth = result.maxLineWidth(),
                    hasVisualOverflow = result.hasVisualOverflow,
                )
            }
            notes.map { note ->
                val markdown = note.previewMarkdown.ifBlank { note.snippet }
                val mode = previewModes[note.id] ?: EditorMode.RICH
                val key = HeightKey(markdown, mode, imageLabel)
                val existing = heightCache[note.id]?.takeIf { it.key == key }
                val preview = previews.getValue(note.id)
                val listBody = existing?.listBody?.takeIf { it.validFor(listContentWidth, 2) }
                    ?: measureBody(preview, listContentWidth, 2)
                val cardBody = existing?.cardBody?.takeIf { it.validFor(cardContentWidth, 14) }
                    ?: measureBody(preview, cardContentWidth, 14)
                if (existing == null || listBody !== existing.listBody || cardBody !== existing.cardBody) {
                    heightCache[note.id] = CachedNoteHeights(key, listBody, cardBody)
                }
                val listHeight = chrome + listBody.height
                val cardHeight = min(chrome + cardBody.height, cardHeightCap)
                listHeight to cardHeight
            }
        }
        val targets = remember(notes, previews, heights, width, cardWidth, columns, gap, groupByDate, alphabetical, ascending, dateByCreated, today, zone, density, typography, locale) {
            val result = mutableListOf<CollectionTarget>()
            val topInset = with(density) { 14.dp.toPx() }
            var listTop = topInset
            var cardTop = topInset
            val groups = buildList {
                if (!groupByDate) add(notes to null)
                else if (alphabetical) {
                    val groups = notes.groupBy { noteInitial(it.title, locale) }
                    val order = java.text.Collator.getInstance(locale)
                    val entries = groups.entries.sortedWith { a, b -> order.compare(a.key, b.key) }
                    (if (ascending) entries else entries.reversed()).forEach { (initial, group) -> add(group to initial) }
                } else {
                    // Disjoint local calendar ranges, never elapsed 24-hour periods.
                    // Keep the caller's chosen sort within each section.
                    val buckets = notes.groupBy { note ->
                        val date = (if (dateByCreated) note.createdAt else note.updatedAt).atZone(zone).toLocalDate()
                        when {
                            date >= today -> 0 to today
                            date == today.minusDays(1) -> 1 to today.minusDays(1)
                            date >= today.minusDays(6) -> 2 to today.minusDays(6)
                            date >= today.minusDays(29) -> 3 to today.minusDays(29)
                            else -> 4 to date.withDayOfMonth(1)
                        }
                    }
                    val sections = buckets.entries.sortedWith(compareBy<Map.Entry<Pair<Int, LocalDate>, List<NoteSummary>>> { it.key.first }
                        .thenByDescending { it.key.second })
                    (if (ascending) sections.reversed() else sections).forEach { (bucket, group) ->
                        val date = bucket.second
                        val label = when (bucket.first) {
                            0 -> strings.getString(UiR.ui_today)
                            1 -> strings.getString(UiR.ui_yesterday)
                            2 -> strings.getString(UiR.ui_last_7_days)
                            3 -> strings.getString(UiR.ui_last_30_days)
                            else -> date.format(DateTimeFormatter.ofPattern(
                                if (date.year == today.year) "MMMM" else "MMMM yyyy", locale))
                        }
                        add(group to label)
                    }
                }
            }
            val heightsById = notes.mapIndexed { index, note -> note.id to heights[index] }.toMap()
            groups.forEach { (group, heading) ->
                if (group.isEmpty()) return@forEach
                if (heading != null) {
                    val headingTextHeight = textMeasurer.measure(heading, typography.titleLarge,
                        constraints = Constraints(maxWidth = width.coerceAtLeast(1))).size.height
                    val headingHeight = headingTextHeight + with(density) { 4.dp.toPx() }
                    result += CollectionTarget("heading:$heading", null, EmptyPreview, heading,
                        CardBounds(0f, listTop, width.toFloat(), headingHeight),
                        CardBounds(0f, cardTop, width.toFloat(), headingHeight))
                    listTop += headingHeight + with(density) { 4.dp.toPx() }
                    cardTop += headingHeight + with(density) { 4.dp.toPx() }
                }
                val lanes = FloatArray(columns) { cardTop }
                group.forEachIndexed { index, note ->
                    val (listHeight, cardHeight) = heightsById.getValue(note.id)
                    val lane = index % columns
                    result += CollectionTarget(note.id.value, note, previews.getValue(note.id), null,
                        CardBounds(0f, listTop, width.toFloat(), listHeight.toFloat()),
                        CardBounds((lane * (cardWidth + gap)).toFloat(), lanes[lane], cardWidth.toFloat(), cardHeight.toFloat()))
                    listTop += listHeight + gap
                    lanes[lane] += cardHeight + gap
                }
                cardTop = lanes.max()
            }
            result
        }
        val items = remember { mutableStateMapOf<String, CollectionCardMotion>() }
        // One position clock and one opacity clock for the entire reflow, rather
        // than hundreds of per-card animation coroutines and snapshot writes.
        val reflowProgress = remember { mutableFloatStateOf(1f) }
        val opacityProgress = remember { mutableFloatStateOf(1f) }
        val initialized = remember { booleanArrayOf(false) }
        // Keep departing items in the provider immediately, before the animation
        // effect runs. Re-entering items must never appear twice under one key.
        val targetKeys = targets.mapTo(hashSetOf()) { it.key }
        val entries = targets.mapNotNull { items[it.key] } + items.values.filter { it.target.key !in targetKeys }
        val listBounds = targets.map { it.list }
        val cardBounds = targets.map { it.cards }
        val targetBounds = if (view == LibraryView.LIST) listBounds else cardBounds
        val maximum = ((targetBounds.maxOfOrNull { it.bottom } ?: 0f) +
            with(density) { bottomPadding.toPx() } - viewportHeight).coerceAtLeast(0f)
        val motion = remember { CollectionMotion(view, scrollOffset.floatValue) }
        if (motion.view != view) {
            val fraction = progress.value.coerceIn(0f, 1f)
            val currentOffset = motion.offset(fraction, scrollOffset.floatValue)
            val anchor = targets.indices.firstOrNull {
                val bounds = listBounds[it].interpolate(cardBounds[it], fraction)
                bounds.bottom > currentOffset && bounds.top < currentOffset + viewportHeight
            }
            val destinationOffset = if (scrollOffset.floatValue <= .5f) 0f else
                (anchor?.let { targetBounds[it].top } ?: 0f).coerceIn(0f, maximum)
            motion.retarget(view, fraction, currentOffset, destinationOffset)
            // Resolve the anchor before the first new frame, rather than moving a
            // second scroll container after its shared transition has started.
            scrollOffset.floatValue = destinationOffset
        }
        if (motion.maximum != maximum) {
            motion.maximum = maximum
        }
        val previousWidth = remember { intArrayOf(width) }
        LaunchedEffect(targets, maximum) {
            val resizing = previousWidth[0] != width
            previousWidth[0] = width
            val previousOffset = scrollOffset.floatValue
            val nextOffset = previousOffset.coerceIn(0f, maximum)
            if (nextOffset != previousOffset) {
                // Apply the scroll clamp and coordinate correction together, so
                // visible cards never disappear between a query and its reflow.
                items.values.forEach { it.shiftBy(nextOffset - previousOffset) }
                scrollOffset.floatValue = nextOffset
            }
            val wanted = targets.mapTo(hashSetOf()) { it.key }
            val previousProgress = reflowProgress.floatValue
            val previousOpacity = opacityProgress.floatValue
            targets.forEach { target ->
                val current = items[target.key]
                if (current == null) items[target.key] = CollectionCardMotion(target, if (initialized[0]) 0f else 1f)
                else current.retarget(target, previousProgress, previousOpacity)
            }
            items.values.filter { it.target.key !in wanted }.forEach { card ->
                card.depart(previousProgress, previousOpacity)
            }
            initialized[0] = true
            // A pane resize already supplies continuous geometry. Restarting a
            // 220 ms reflow for every pointer sample makes cards chase the divider.
            if (resizing) items.values.filterNot { it.removing }.forEach { it.settle() }
            val moving = !resizing && items.values.any { it.fromList != it.target.list || it.fromCards != it.target.cards }
            val fading = items.values.any { it.fromAlpha != it.targetAlpha }
            reflowProgress.floatValue = if (moving) 0f else 1f
            opacityProgress.floatValue = if (fading) 0f else 1f
            coroutineScope {
                listOf(
                    launch { if (moving) animate(0f, 1f, animationSpec = tween(220, easing = FastOutSlowInEasing)) { value, _ -> reflowProgress.floatValue = value } },
                    launch { if (fading) animate(0f, 1f, animationSpec = tween(180)) { value, _ -> opacityProgress.floatValue = value } },
                ).joinAll()
            }
            items.values.filterNot { it.removing }.forEach { it.settle() }
            items.values.filter { it.removing }.forEach { items.remove(it.target.key) }
        }
        val maximumNow = rememberUpdatedState(maximum)
        val notifyScroll = rememberUpdatedState(onScroll)
        val scrolling = rememberScrollableState { delta ->
            val previous = scrollOffset.floatValue
            scrollOffset.floatValue = (previous + delta).coerceIn(0f, maximumNow.value)
            (scrollOffset.floatValue - previous).also { consumed ->
                if (consumed != 0f) notifyScroll.value()
            }
        }
        val indices = remember(entries) {
            entries.mapIndexed { index, card -> card.target.key to index }.toMap()
        }
        val entriesState = rememberUpdatedState(entries)
        val indicesState = rememberUpdatedState(indices)
        val todayState = rememberUpdatedState(today)
        val zoneState = rememberUpdatedState(zone)
        val timeFormatState = rememberUpdatedState(timeFormat)
        val dateFormatState = rememberUpdatedState(dateFormat)
        val latestItem = rememberUpdatedState(item)
        val provider = remember {
            object : LazyLayoutItemProvider {
                override val itemCount: Int get() = entriesState.value.size
                override fun getKey(index: Int): Any = entriesState.value[index].target.key
                override fun getIndex(key: Any): Int = indicesState.value[key] ?: -1
                @Composable
                override fun Item(index: Int, key: Any) {
                    val card = entriesState.value.getOrNull(index) ?: return
                    val itemModifier = Modifier.graphicsLayer { alpha = card.opacity(opacityProgress.floatValue) }
                        .semantics { traversalIndex = index.toFloat() }
                    val note = card.target.note
                    if (note != null) {
                        latestItem.value(
                            note,
                            card.target.preview,
                            todayState.value,
                            zoneState.value,
                            timeFormatState.value,
                            dateFormatState.value,
                            itemModifier,
                        )
                    } else {
                        Text(card.target.heading.orEmpty(), style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = itemModifier.semantics { heading() }.testTag("notes-section-${card.target.heading}"))
                    }
                }
            }
        }
        LazyLayout(
            itemProvider = { provider },
            modifier = Modifier.fillMaxSize().clipToBounds()
                .testTag(if (view == LibraryView.LIST) "notes-list" else "notes-cards")
                .scrollable(scrolling, Orientation.Vertical, reverseDirection = true)
                .semantics {
                    isTraversalGroup = true
                    collectionInfo = if (view == LibraryView.CARDS) {
                        CollectionInfo((notes.size + columns - 1) / columns, columns)
                    } else {
                        CollectionInfo(notes.size, 1)
                    }
                    verticalScrollAxisRange = ScrollAxisRange({ scrollOffset.floatValue }, { maximum })
                    scrollBy { _, y -> scope.launch { scrolling.scroll { scrollBy(y) } }; true }
                    scrollToIndex { index ->
                        val note = notes.getOrNull(index) ?: return@scrollToIndex false
                        val target = targets.firstOrNull { it.note?.id == note.id } ?: return@scrollToIndex false
                        notifyScroll.value()
                        scrollOffset.floatValue = (if (view == LibraryView.LIST) target.list else target.cards)
                            .top
                            .coerceIn(0f, maximum)
                        true
                    }
                },
        ) { constraints ->
            // Width/height changes need measurement. Position-only reflows (such
            // as deletion) read their clock in placement and move cached layers.
            val fraction = progress.value.coerceIn(0f, 1f)
            val offset = motion.offset(fraction, scrollOffset.floatValue)
            val overscan = 64.dp.toPx()
            val visible = entries.indices.mapNotNull { index ->
                val card = entries[index]
                val start = card.fromList.interpolate(card.fromCards, fraction)
                val end = card.target.list.interpolate(card.target.cards, fraction)
                // Keep both ends of a moving card composed until the reflow
                // finishes, without forcing a new measurement on every frame.
                if (max(start.bottom, end.bottom) < offset - overscan || min(start.top, end.top) > offset + constraints.maxHeight + overscan) null
                else {
                    val bounds = if (start.width == end.width && start.height == end.height) end
                        else start.interpolate(end, reflowProgress.floatValue)
                    val itemConstraints = Constraints.fixed(
                        bounds.width.roundToInt().coerceAtLeast(1),
                        bounds.height.roundToInt().coerceAtLeast(1),
                    )
                    index to compose(index).map { it.measure(itemConstraints) }
                }
            }
            layout(constraints.maxWidth, constraints.maxHeight) {
                val placementProgress = reflowProgress.floatValue
                visible.forEach { (index, placeables) ->
                    val card = entries[index]
                    val bounds = card.listBounds(placementProgress).interpolate(card.cardBounds(placementProgress), fraction)
                    placeables.forEach { it.placeRelativeWithLayer(bounds.left.roundToInt(), (bounds.top - offset).roundToInt()) }
                }
            }
        }
    }
}

private val EmptyPreview = AnnotatedString("")

private data class PreviewKey(
    val markdown: String,
    val mode: EditorMode,
    val linkColor: Color,
    val imageLabel: String,
)

private data class HeightKey(
    val markdown: String,
    val mode: EditorMode,
    val imageLabel: String,
)

internal data class MeasuredBody(
    val measuredWidth: Int,
    val height: Int,
    val lineCount: Int,
    val maxLineWidth: Float,
    val hasVisualOverflow: Boolean,
) {
    /**
     * Returns true when [height] is mathematically guaranteed to be unchanged at [contentWidth]
     * under greedy line wrapping with at most [maxLines] lines.
     */
    fun validFor(contentWidth: Int, maxLines: Int): Boolean {
        if (contentWidth == measuredWidth || lineCount == 0) return true
        val minWidth = ceil(maxLineWidth).toInt() + 1
        if (lineCount == 1 && !hasVisualOverflow) return contentWidth >= minWidth
        if (contentWidth < measuredWidth) {
            if (contentWidth >= minWidth) return true
            if (lineCount >= maxLines && hasVisualOverflow) return true
        }
        return false
    }
}

private data class CachedNoteHeights(
    val key: HeightKey,
    val listBody: MeasuredBody,
    val cardBody: MeasuredBody,
)

private fun TextLayoutResult.maxLineWidth(): Float {
    var widest = 0f
    for (line in 0 until lineCount) {
        val lineWidth = getLineRight(line) - getLineLeft(line)
        if (lineWidth > widest) widest = lineWidth
    }
    return widest
}

private data class CollectionTarget(
    val key: String, val note: NoteSummary?, val preview: AnnotatedString, val heading: String?, val list: CardBounds, val cards: CardBounds,
)

/** Retains departing items until they fade, and retargets from their current bounds on fast searches. */
private class CollectionCardMotion(initialTarget: CollectionTarget, initialAlpha: Float) {
    var target by mutableStateOf(initialTarget)
    var fromList by mutableStateOf(initialTarget.list)
    var fromCards by mutableStateOf(initialTarget.cards)
    var removing by mutableStateOf(false)
    var fromAlpha = initialAlpha
    val targetAlpha: Float get() = if (removing) 0f else 1f
    fun listBounds(progress: Float) = fromList.interpolate(target.list, progress)
    fun cardBounds(progress: Float) = fromCards.interpolate(target.cards, progress)
    fun opacity(progress: Float) = mix(fromAlpha, targetAlpha, progress)
    fun shiftBy(delta: Float) {
        fromList = fromList.copy(top = fromList.top + delta)
        fromCards = fromCards.copy(top = fromCards.top + delta)
        target = target.copy(list = target.list.copy(top = target.list.top + delta),
            cards = target.cards.copy(top = target.cards.top + delta))
    }
    fun retarget(next: CollectionTarget, progress: Float, opacityProgress: Float) {
        fromList = listBounds(progress)
        fromCards = cardBounds(progress)
        fromAlpha = opacity(opacityProgress)
        target = next
        removing = false
    }
    fun depart(progress: Float, opacityProgress: Float) {
        fromList = listBounds(progress)
        fromCards = cardBounds(progress)
        fromAlpha = opacity(opacityProgress)
        // Departing cards fade in place; only the survivors fill the gap.
        target = target.copy(list = fromList, cards = fromCards)
        removing = true
    }
    fun settle() {
        fromList = target.list
        fromCards = target.cards
        fromAlpha = targetAlpha
    }
}

private val MinCardWidth = 220.dp

private data class CardBounds(val left: Float, val top: Float, val width: Float, val height: Float) {
    val bottom: Float get() = top + height
    fun interpolate(other: CardBounds, progress: Float) = CardBounds(
        mix(left, other.left, progress), mix(top, other.top, progress),
        mix(width, other.width, progress), mix(height, other.height, progress),
    )
}

private fun mix(from: Float, to: Float, progress: Float) = from + (to - from) * progress

private class CollectionMotion(var view: LibraryView, initialOffset: Float) {
    var maximum: Float = Float.NaN
    private var listOffset = initialOffset
    private var cardOffset = initialOffset
    private var targetOffset = initialOffset
    fun offset(progress: Float, scrollOffset: Float) = mix(listOffset, cardOffset, progress) + scrollOffset - targetOffset
    fun retarget(next: LibraryView, progress: Float, current: Float, destination: Float) {
        if (next == LibraryView.CARDS) {
            cardOffset = destination
            listOffset = if (progress < .999f) (current - destination * progress) / (1f - progress) else current
        } else {
            listOffset = destination
            cardOffset = if (progress > .001f) (current - destination * (1f - progress)) / progress else current
        }
        targetOffset = destination
        view = next
    }
}
