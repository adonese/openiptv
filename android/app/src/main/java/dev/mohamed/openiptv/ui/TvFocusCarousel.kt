package dev.mohamed.openiptv.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.MediaEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

internal object TvFocusCarouselTestTags {
    const val DominantMetadata = "tv-focus-carousel-dominant-metadata"
    const val DominantTitle = "tv-focus-carousel-dominant-title"
    const val ArtworkBadge = "tv-focus-carousel-artwork-badge"
    const val Synopsis = "tv-focus-carousel-synopsis"
    const val FeaturedArtwork = "tv-focus-carousel-featured-artwork"
    const val PosterArtwork = "tv-focus-carousel-poster-artwork"
    fun shelf(shelfKey: String) = "tv-focus-carousel-${shelfKey.tvTagSegment()}"
    fun titleRow(shelfKey: String) = "tv-focus-carousel-title-row-${shelfKey.tvTagSegment()}"
    fun title(shelfKey: String) = "tv-focus-carousel-title-${shelfKey.tvTagSegment()}"
    fun action(shelfKey: String) = "tv-focus-carousel-action-${shelfKey.tvTagSegment()}"
}

internal val LocalTvBrowseCompactShelves = staticCompositionLocalOf { false }

/**
 * Where Left (Right in a right-to-left layout) goes from a shelf's first card: the genre rail
 * beside the Movies and Series rows. Without one the first card keeps focus.
 */
internal val LocalTvBrowseLeadingFocusRequester = staticCompositionLocalOf<FocusRequester?> { null }

private val TvFocusCarouselSelectionSpec = tween<Dp>(
    durationMillis = TV_FOCUS_CAROUSEL_SELECTION_MILLIS,
    easing = FastOutSlowInEasing,
)

private object TvCarouselBringIntoViewSpec : BringIntoViewSpec {
    // Selection already requests the exact item at the leading edge, in the same remeasure as
    // its width change. A second automatic relocation can still contain the old poster bounds
    // and scroll the expanded card offscreen on a real remote. Keep one horizontal scroll owner;
    // the outer LazyColumn continues to handle vertical bring-into-view with its own policy.
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

private data class TvFocusCarouselResolvedTestTags(
    val shelf: String,
    val titleRow: String,
    val title: String,
    val action: String,
)

private fun resolvedTvFocusCarouselTestTags(shelfKey: String) =
    TvFocusCarouselResolvedTestTags(
        shelf = TvFocusCarouselTestTags.shelf(shelfKey),
        titleRow = TvFocusCarouselTestTags.titleRow(shelfKey),
        title = TvFocusCarouselTestTags.title(shelfKey),
        action = TvFocusCarouselTestTags.action(shelfKey),
    )

internal data class TvFocusCarouselGeometry(
    val horizontalPadding: Dp,
    val itemSpacing: Dp,
    val posterWidth: Dp,
    val featuredWidth: Dp,
    val cardHeight: Dp,
    val titleHeight: Dp,
    val verticalCardPadding: Dp,
    val detailsHeight: Dp,
)

private class TvFocusSettleState {
    var job: Job? = null
    var reportedFocused = false
}

@Composable
private fun AlignFocusedCarouselItemEffect(
    rowState: LazyListState,
    focusedItemKey: State<String?>,
    keys: List<String>,
    featuredWidth: Dp,
) {
    // Keep this per-key subscription out of the row's composition scope. A focus step only
    // changes the two selected/unselected cards and the details, not every visible poster.
    LaunchedEffect(focusedItemKey.value, featuredWidth) {
        val index = focusedItemKey.value?.let(keys::indexOf)?.takeIf { it >= 0 }
            ?: return@LaunchedEffect
        // Follow the selected card to the leading edge while the selected and previous cards
        // change width. Re-reading the item each frame keeps one horizontal owner and converges on
        // the moving target; a distant restore without a laid-out item still jumps immediately.
        followCarouselItemToLeadingEdge(rowState, index)
        rowState.scrollToItem(index)
    }
}

private suspend fun followCarouselItemToLeadingEdge(rowState: LazyListState, index: Int) {
    if (rowState.layoutInfo.visibleItemsInfo.none { it.index == index }) return
    rowState.scroll {
        var previousFrame = withFrameNanos { it }
        var elapsedMillis = 0f
        while (elapsedMillis < TV_FOCUS_CAROUSEL_SELECTION_MILLIS * 3f) {
            val frame = withFrameNanos { it }
            val frameMillis = ((frame - previousFrame) / 1_000_000f).coerceIn(0f, 64f)
            previousFrame = frame
            elapsedMillis += frameMillis
            val item = rowState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return@scroll
            val remaining = item.offset.toFloat()
            if (abs(remaining) < .5f) return@scroll
            val fraction = 1f - exp(-frameMillis / TV_FOCUS_CAROUSEL_ALIGN_TIME_CONSTANT_MILLIS)
            val step = if (abs(remaining) < 2f) remaining else remaining * fraction
            scrollBy(step)
        }
    }
}

/**
 * Physical reference bounds for the primary card and its two successors.
 *
 * This is deliberately derived from the same dp geometry as the composable so a 1920x1080 Fire
 * TV frame can be regression-tested without depending on the test runner's own display size.
 */
internal data class TvFocusCarouselPixelBounds(
    val contentLeft: Int,
    val focusedLeft: Int,
    val focusedRight: Int,
    val firstTrailingLeft: Int,
    val firstTrailingRight: Int,
    val secondTrailingLeft: Int,
    val secondTrailingRight: Int,
    val contentRight: Int,
)

internal fun tvFocusCarouselGeometry(
    viewportWidth: Dp,
    fontScale: Float = 1f,
    compact: Boolean = false,
): TvFocusCarouselGeometry {
    val horizontalPadding = when {
        viewportWidth >= 800.dp -> TvScreenGutter
        viewportWidth >= 640.dp -> 18.dp
        else -> 12.dp
    }
    val itemSpacing = if (viewportWidth >= 640.dp) 12.dp else 8.dp
    // Full portrait neighbors beside the selected landscape title. A further partial poster
    // remains visible as a horizontal continuation cue.
    val posterCount = if (viewportWidth >= 800.dp) 2 else 1
    val continuationCue = TV_FOCUS_CAROUSEL_CONTINUATION_CUE
    val availableWidth = (viewportWidth - horizontalPadding * 2 - itemSpacing * (posterCount + 1))
        .coerceAtLeast(240.dp)
    // The selected title is the shelf's preview surface. At the 960 × 540 dp TV reference size it
    // spans about half of the screen, while the next collection's heading and artwork edge stay
    // visible below the description. Keep each shelf's height fixed while selection changes.
    val maximumCardHeight = when {
        fontScale > 1.3f -> 208.dp
        else -> 264.dp
    }
    val cardHeight = minOf(
        availableWidth / (16f / 9f + (posterCount + continuationCue) * 2f / 3f),
        maximumCardHeight,
    )
    val posterWidth = cardHeight * (2f / 3f)
    val featuredWidth = cardHeight * (16f / 9f)
    val titleHeight = maxOf(
        if (compact) 30.dp else 32.dp,
        6.dp + 24.dp * fontScale,
    )
    val verticalCardPadding = 6.dp
    // A fixed description slot prevents text and delayed artwork from moving shelves.
    // It holds the title, one metadata line, and two synopsis lines at normal text size.
    val detailsHeight = 12.dp + (if (fontScale > 1.3f) 60.dp else 76.dp) * fontScale
    return TvFocusCarouselGeometry(
        horizontalPadding = horizontalPadding,
        itemSpacing = itemSpacing,
        posterWidth = posterWidth,
        featuredWidth = featuredWidth,
        cardHeight = cardHeight,
        titleHeight = titleHeight,
        verticalCardPadding = verticalCardPadding,
        detailsHeight = detailsHeight,
    )
}

internal fun TvFocusCarouselGeometry.focusScaleSafetyInset(
    focusScale: Float = TV_FOCUS_CAROUSEL_FOCUS_SCALE,
): Dp = horizontalPadding - featuredWidth * ((focusScale - 1f) / 2f)

internal val TvFocusCarouselGeometry.totalHeight: Dp
    get() = titleHeight + cardHeight + verticalCardPadding * 2 + detailsHeight

/**
 * Holds a shelf's exact vertical slot while asynchronous content is unresolved.
 *
 * Keeping the same shelf key, content type and geometry means a late prepend cannot move the
 * already-focused shelf below it. The status content remains adapter-owned.
 */
@Composable
internal fun TvFocusCarouselReservedShelf(
    shelfKey: String,
    title: String,
    modifier: Modifier = Modifier,
    showShelfHeader: Boolean = true,
    compact: Boolean = false,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val testTags = remember(shelfKey) { resolvedTvFocusCarouselTestTags(shelfKey) }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .focusGroup()
            .testTag(testTags.shelf),
    ) {
        val geometry = tvFocusCarouselGeometry(
            viewportWidth = maxWidth,
            fontScale = density.fontScale,
            compact = compact,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .height(geometry.totalHeight - if (showShelfHeader) 0.dp else geometry.titleHeight),
        ) {
            if (showShelfHeader) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(geometry.titleHeight)
                        .padding(horizontal = geometry.horizontalPadding)
                        .testTag(testTags.titleRow),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        modifier = Modifier
                            .semantics { heading() }
                            .testTag(testTags.title),
                        style = MaterialTheme.typography.mediaSectionTitle,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(geometry.cardHeight + geometry.verticalCardPadding * 2 + geometry.detailsHeight)
                    .padding(
                        horizontal = geometry.horizontalPadding,
                        vertical = geometry.verticalCardPadding,
                    ),
            ) {
                Surface(
                    modifier = Modifier
                        .width(geometry.featuredWidth)
                        .fillMaxHeight(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = .88f),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        content()
                    }
                }
            }
        }
    }
}

internal fun tvFocusCarouselPixelBounds(
    viewportWidthPx: Int,
    density: Float,
    fontScale: Float = 1f,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
): TvFocusCarouselPixelBounds {
    require(viewportWidthPx > 0)
    require(density > 0f)
    val geometry = tvFocusCarouselGeometry((viewportWidthPx / density).dp, fontScale)
    fun Dp.toPixels(): Int = (value * density).roundToInt()
    val padding = geometry.horizontalPadding.toPixels()
    val focusedLeft = padding
    val focusedRight = (geometry.horizontalPadding + geometry.featuredWidth).toPixels()
    val firstTrailingLeft = (
        geometry.horizontalPadding + geometry.featuredWidth + geometry.itemSpacing
    ).toPixels()
    val firstTrailingRight = (
        geometry.horizontalPadding + geometry.featuredWidth + geometry.posterWidth + geometry.itemSpacing
    ).toPixels()
    val secondTrailingLeft = (
        geometry.horizontalPadding + geometry.featuredWidth + geometry.posterWidth + geometry.itemSpacing * 2
    ).toPixels()
    val secondTrailingRight = (
        geometry.horizontalPadding + geometry.featuredWidth + geometry.posterWidth * 2 + geometry.itemSpacing * 2
    ).toPixels()
    val ltrBounds = TvFocusCarouselPixelBounds(
        contentLeft = padding,
        focusedLeft = focusedLeft,
        focusedRight = focusedRight,
        firstTrailingLeft = firstTrailingLeft,
        firstTrailingRight = firstTrailingRight,
        secondTrailingLeft = secondTrailingLeft,
        secondTrailingRight = secondTrailingRight,
        contentRight = viewportWidthPx - padding,
    )
    if (layoutDirection == LayoutDirection.Ltr) return ltrBounds
    fun mirror(position: Int): Int = viewportWidthPx - position
    return TvFocusCarouselPixelBounds(
        contentLeft = padding,
        focusedLeft = mirror(ltrBounds.focusedRight),
        focusedRight = mirror(ltrBounds.focusedLeft),
        firstTrailingLeft = mirror(ltrBounds.firstTrailingRight),
        firstTrailingRight = mirror(ltrBounds.firstTrailingLeft),
        secondTrailingLeft = mirror(ltrBounds.secondTrailingRight),
        secondTrailingRight = mirror(ltrBounds.secondTrailingLeft),
        contentRight = viewportWidthPx - padding,
    )
}

/**
 * Reusable TV shelf primitive. Every media item remains a real focus target, so the Compose focus
 * engine owns horizontal traversal; the renderer restores the selection when changing shelves.
 * Selection widens only the active title, anchored at
 * the leading edge. A fixed artwork height and description slot keep vertical navigation stable.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun <T> TvFocusCarousel(
    shelfKey: String,
    title: String,
    items: List<T>,
    itemKey: (T) -> String,
    mediaEntry: (T) -> MediaEntry,
    displayTitle: (T) -> String,
    metadata: (T) -> String,
    supportingText: (T) -> String?,
    description: (T) -> String? = { mediaEntry(it).plot },
    badgeLabel: (T) -> String? = { null },
    progress: (T) -> Float? = { item -> mediaEntry(item).discoveryResumeFraction() },
    progressTestTag: (T) -> String? = { null },
    onClick: (T) -> Unit,
    onLongClick: (T) -> Unit = {},
    hasLongClick: (T) -> Boolean = { false },
    customActions: (T) -> List<CustomAccessibilityAction> = { emptyList() },
    itemTestTag: (T) -> String = { "" },
    onFocusedItemChange: (T, Boolean) -> Unit = { _, _ -> },
    onFocusTargetChange: (T, Boolean, BringIntoViewRequester) -> Unit = { _, _, _ -> },
    onVisibleItemsChange: (List<T>) -> Unit = {},
    focusedVisual: (@Composable (T) -> Unit)? = null,
    showFocusedDetails: Boolean = true,
    isSelectedShelf: () -> Boolean = { true },
    showShelfHeader: Boolean = true,
    itemFocusRequester: (T) -> FocusRequester? = { null },
    shelfActionLabel: String? = null,
    onShelfAction: () -> Unit = {},
    requestContentFocus: (T) -> Boolean = { false },
    requestInitialFocus: (T) -> Boolean = { false },
    upFocusRequester: FocusRequester? = null,
    resetKey: String = "",
    browseRowState: TvBrowseRowState? = null,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val testTags = remember(shelfKey) { resolvedTvFocusCarouselTestTags(shelfKey) }
    val carouselCacheWindow = remember {
        // The global TV shelf cache keeps almost five cards ahead, which is useful for flingable
        // touch shelves but makes remote focus eagerly compose image-heavy cards. One neighbor in
        // each direction is sufficient for deterministic D-pad movement and quick reversals.
        LazyLayoutCacheWindow(ahead = 240.dp, behind = 220.dp)
    }
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val leadingFocusRequester = LocalTvBrowseLeadingFocusRequester.current ?: FocusRequester.Cancel
    val currentOnFocusedItemChange by rememberUpdatedState(onFocusedItemChange)
    val currentOnFocusTargetChange by rememberUpdatedState(onFocusTargetChange)
    val currentOnVisibleItemsChange by rememberUpdatedState(onVisibleItemsChange)
    val currentIsSelectedShelf by rememberUpdatedState(isSelectedShelf)

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            // Isolate each shelf's display list from focus drawing in neighboring shelves.
            .graphicsLayer()
            .focusGroup()
            .testTag(testTags.shelf),
    ) {
        val geometry = tvFocusCarouselGeometry(
            viewportWidth = maxWidth,
            fontScale = density.fontScale,
            compact = compact,
        )
        val keys = remember(items) { items.map(itemKey) }
        val rowState = if (browseRowState == null) {
            rememberLazyListState(cacheWindow = carouselCacheWindow)
        } else {
            // Initialize before LazyRow's first measure, preserving both the selected width and
            // the viewport without requesting focus away from the selected root tab.
            browseRowState.listState(keys) { index, offset ->
                LazyListState(
                    cacheWindow = carouselCacheWindow,
                    firstVisibleItemIndex = index,
                    firstVisibleItemScrollOffset = offset,
                )
            }
        }
        var handledResetKey by rememberSaveable(shelfKey) { mutableStateOf(resetKey) }
        LaunchedEffect(resetKey) {
            if (handledResetKey != resetKey) {
                handledResetKey = resetKey
                // Bind the reset to the next remeasure so retained focus and in-flight placement
                // cannot overwrite the requested leading position.
                rowState.requestScrollToItem(0)
            }
        }
        val selectedKey = browseRowState?.selectedItemKey
            ?: rememberSaveable(shelfKey, resetKey) { mutableStateOf<String?>(keys.first()) }
        var settledKey by remember(shelfKey, resetKey) { mutableStateOf<String?>(null) }
        val selectedIndex = remember(keys, selectedKey) {
            derivedStateOf { keys.indexOf(selectedKey.value).coerceAtLeast(0) }
        }
        val focusedItemKey = remember(shelfKey) { mutableStateOf<String?>(null) }
        val featuredShelf = remember(focusedItemKey) {
            derivedStateOf { focusedItemKey.value != null || currentIsSelectedShelf() }
        }
        val focusedScrollRequester = remember(shelfKey) { mutableStateOf<BringIntoViewRequester?>(null) }
        AlignFocusedCarouselItemEffect(rowState, focusedItemKey, keys, geometry.featuredWidth)
        PreserveBrowseListFocusAnchorEffect(
            listState = rowState,
            itemKeys = keys,
            focusedItemKey = { focusedItemKey.value },
            resetKey = resetKey,
            resumeFocusScroll = { focusedScrollRequester.value?.bringIntoView() },
        )
        RestoreBrowseShelfFocusEffect(rowState, keys)
        LaunchedEffect(rowState, items) {
            snapshotFlow { rowState.layoutInfo.visibleItemsInfo.map { item -> item.index } }
                .distinctUntilChanged()
                .collect { visibleIndexes ->
                    currentOnVisibleItemsChange(visibleIndexes.mapNotNull(items::getOrNull))
                }
        }
        val shelfActionMinHeight = maxOf(32.dp, 8.dp + 20.dp * density.fontScale)
        val viewportWidth = maxWidth
        val cardHeight = geometry.cardHeight
        Column(Modifier.fillMaxWidth()) {
            if (showShelfHeader) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(geometry.titleHeight)
                        .padding(horizontal = geometry.horizontalPadding)
                        .testTag(testTags.titleRow),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() }
                            .testTag(testTags.title),
                        style = MaterialTheme.typography.mediaSectionTitle,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    shelfActionLabel?.takeIf(String::isNotBlank)?.let { label ->
                        Spacer(Modifier.width(10.dp))
                        FocusSurface(
                            onClick = onShelfAction,
                            modifier = Modifier
                                .heightIn(min = shelfActionMinHeight)
                                .testTag(testTags.action),
                        ) {
                            // Centred on the shelf title's line; the surface alone stacks it at the top.
                            Box(Modifier.heightIn(min = shelfActionMinHeight), contentAlignment = Alignment.Center) {
                                Text(
                                    label,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
            CompositionLocalProvider(LocalBringIntoViewSpec provides TvCarouselBringIntoViewSpec) {
                LazyRow(
                    state = rowState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(cardHeight + geometry.verticalCardPadding * 2)
                        .focusGroup(),
                    contentPadding = PaddingValues(
                        start = geometry.horizontalPadding,
                        // Even the final title can occupy the same leading feature position.
                        end = maxOf(geometry.horizontalPadding, viewportWidth - geometry.horizontalPadding - geometry.featuredWidth),
                        top = geometry.verticalCardPadding,
                        bottom = geometry.verticalCardPadding,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(geometry.itemSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    itemsIndexed(
                        items = items,
                        key = { _, item -> itemKey(item) },
                        contentType = { _, _ -> "tv-focus-carousel-card" },
                    ) { index, item ->
                        val key = itemKey(item)
                        val featured by remember(index, selectedIndex, featuredShelf) {
                            derivedStateOf { featuredShelf.value && index == selectedIndex.value }
                        }
                        var dominant by remember(key) { mutableStateOf(false) }
                        val settleState = remember(key) { TvFocusSettleState() }
                        val focusScope = rememberCoroutineScope()
                        DisposableEffect(settleState) {
                            onDispose { settleState.job?.cancel() }
                        }
                        val focusRequester = itemFocusRequester(item)
                        val scrollRequester = remember(key) { BringIntoViewRequester() }
                        val targetWidth = if (featured) geometry.featuredWidth else geometry.posterWidth
                        // Width is read only during layout, so an animated expansion re-measures
                        // the two changing cards without recomposing their artwork every frame.
                        val animatedWidth = remember(key) { Animatable(targetWidth, Dp.VectorConverter) }
                        LaunchedEffect(animatedWidth, targetWidth) {
                            if (animatedWidth.targetValue != targetWidth) {
                                animatedWidth.animateTo(targetWidth, TvFocusCarouselSelectionSpec)
                            }
                        }
                        TvFocusCarouselCard(
                            entry = mediaEntry(item),
                            displayTitle = displayTitle(item),
                            metadata = metadata(item),
                            badgeLabel = badgeLabel(item),
                            supportingText = supportingText(item),
                            featured = featured,
                            progress = if (featured) progress(item) else null,
                            progressTestTag = progressTestTag(item),
                            contentWidth = targetWidth,
                            dominant = (dominant || items.size == 1) && showFocusedDetails,
                            compact = compact,
                            onClick = { onClick(item) },
                            onLongClick = if (hasLongClick(item)) ({ onLongClick(item) }) else null,
                            customActions = customActions(item),
                            focusedVisual = if (focusedVisual != null) {
                                { focusedVisual(item) }
                            } else {
                                null
                            },
                            onFocusChanged = { isFocused ->
                                if (isFocused) {
                                    focusedItemKey.value = key
                                    focusedScrollRequester.value = scrollRequester
                                    if (browseRowState == null) selectedKey.value = key
                                    else browseRowState.select(key, index)
                                } else if (focusedItemKey.value == key) {
                                    focusedItemKey.value = null
                                    focusedScrollRequester.value = null
                                }
                                currentOnFocusTargetChange(item, isFocused, scrollRequester)
                                settleState.job?.cancel()
                                settleState.job = null
                                if (isFocused) {
                                    settleState.job = focusScope.launch {
                                        if (items.size > 1) {
                                            // A held D-pad can visit several cards in this interval.
                                            // No Compose state changes until focus actually settles.
                                            delay(TV_FOCUS_CAROUSEL_DOMINANT_DWELL_MILLIS)
                                        }
                                        dominant = true
                                        settledKey = key
                                        if (!settleState.reportedFocused) {
                                            settleState.reportedFocused = true
                                            currentOnFocusedItemChange(item, true)
                                        }
                                        settleState.job = null
                                    }
                                } else {
                                    dominant = false
                                    if (settledKey == key) settledKey = null
                                }
                                if (!isFocused && settleState.reportedFocused) {
                                    settleState.reportedFocused = false
                                    // Blur remains synchronous so media is muted/detached before the
                                    // next focus target can become dominant.
                                    currentOnFocusedItemChange(item, false)
                                }
                            },
                            modifier = Modifier
                                .layout { measurable, _ ->
                                    val width = animatedWidth.value.roundToPx()
                                    val height = cardHeight.roundToPx()
                                    val placeable = measurable.measure(Constraints.fixed(width, height))
                                    layout(width, height) { placeable.place(0, 0) }
                                }
                                .bringIntoViewRequester(scrollRequester)
                                .then(
                                    focusRequester?.let { requester ->
                                        Modifier.focusRequester(requester)
                                    } ?: Modifier,
                                )
                                .focusProperties {
                                    upFocusRequester?.let { up = it }
                                    if (layoutDirection == LayoutDirection.Ltr) {
                                        if (index == 0) left = leadingFocusRequester
                                        if (index == items.lastIndex) right = FocusRequester.Cancel
                                    } else {
                                        if (index == 0) right = leadingFocusRequester
                                        if (index == items.lastIndex) left = FocusRequester.Cancel
                                    }
                                }
                                .browseJourneyFocusTarget(key)
                                .then(
                                    if (requestContentFocus(item)) {
                                        // Reuse the renderer's exact card requester. Attaching a second
                                        // anonymous requester here can consume the top-bar Down signal
                                        // without moving focus to this item on Android TV.
                                        Modifier.contentFocusTarget(targetRequester = focusRequester)
                                    } else {
                                        Modifier
                                    },
                                )
                                .then(
                                    if (requestInitialFocus(item)) {
                                        Modifier.contentFocusTarget(
                                            targetRequester = focusRequester,
                                            requestInitialFocus = true,
                                        )
                                    } else {
                                        Modifier
                                    },
                                )
                                .then(
                                    itemTestTag(item)
                                        .takeIf(String::isNotBlank)
                                        ?.let { Modifier.testTag(it) }
                                        ?: Modifier,
                                ),
                        )
                    }
                }
            }
            Box(Modifier.height(geometry.detailsHeight)) {
                if (showFocusedDetails && featuredShelf.value) {
                    val selectedItem = items[selectedIndex.value]
                    // Fade the replaced description in rather than swapping text abruptly. Alpha is
                    // read while drawing, so a selection change still recomposes only this slot.
                    val detailsAlpha = remember { Animatable(1f) }
                    LaunchedEffect(keys[selectedIndex.value]) {
                        if (detailsAlpha.value >= 1f && detailsAlpha.targetValue >= 1f) {
                            detailsAlpha.snapTo(TV_FOCUS_CAROUSEL_DETAILS_FADE_FROM)
                        }
                        detailsAlpha.animateTo(1f, tween(TV_FOCUS_CAROUSEL_SELECTION_MILLIS))
                    }
                    TvFocusCarouselDetails(
                        displayTitle = displayTitle(selectedItem),
                        metadata = metadata(selectedItem),
                        supportingText = supportingText(selectedItem),
                        description = description(selectedItem),
                        active = settledKey == keys[selectedIndex.value],
                        largeText = density.fontScale > 1.3f,
                        modifier = Modifier
                            .graphicsLayer { alpha = detailsAlpha.value }
                            .padding(horizontal = geometry.horizontalPadding)
                            .width(maxOf(geometry.featuredWidth, (viewportWidth - geometry.horizontalPadding * 2) * .64f))
                            .height(geometry.detailsHeight),
                    )
                }
            }
        }
    }
}

@Composable
private fun TvFocusCarouselCard(
    entry: MediaEntry,
    displayTitle: String,
    metadata: String,
    badgeLabel: String?,
    supportingText: String?,
    featured: Boolean,
    progress: Float?,
    progressTestTag: String?,
    contentWidth: Dp,
    dominant: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    customActions: List<CustomAccessibilityAction>,
    focusedVisual: (@Composable () -> Unit)?,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val semanticLabel = remember(displayTitle, metadata, badgeLabel, supportingText) {
        val compactBadge = badgeLabel?.trim().orEmpty()
        val metadataWithoutRepeatedBadge = when {
            compactBadge.isBlank() -> metadata
            metadata == compactBadge -> ""
            metadata.startsWith("$compactBadge · ") -> metadata.removePrefix("$compactBadge · ")
            else -> metadata
        }
        buildList {
            add(displayTitle)
            compactBadge.takeIf(String::isNotBlank)?.let(::add)
            metadataWithoutRepeatedBadge.takeIf(String::isNotBlank)?.let(::add)
            supportingText?.takeIf(String::isNotBlank)?.let(::add)
        }.joinToString(". ")
    }
    FocusSurface(
        onClick = onClick,
        onLongClick = onLongClick,
        onFocusChanged = onFocusChanged,
        // Geometry already identifies the selected title. A crisp border avoids scaling video
        // outside its frame and keeps the visible card identical to its real D-pad target.
        focusScaleOverride = TV_FOCUS_CAROUSEL_FOCUS_SCALE,
        animateFocus = false,
        focusedElevation = 0.dp,
        lightweight = true,
        focusBorderColorOverride = Color.White,
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = semanticLabel
            this.customActions = customActions
        },
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // Lay artwork out at the destination width while the card frame animates around it.
            // The frame clips a centered reveal, and artwork never re-requests a rendition for
            // intermediate animation widths.
            Box(Modifier.requiredWidth(contentWidth).fillMaxHeight()) {
                val trailingTitle = !featured && (entry.isLive || entry.logoUrl.isBlank())
                TvBrowseArtwork(
                    entry = entry,
                    featured = featured,
                    // Missing-artwork initials use the prepared title rather than parsing on Main.
                    displayTitle = displayTitle,
                    modifier = Modifier.fillMaxSize().testTag(
                        if (featured) TvFocusCarouselTestTags.FeaturedArtwork else TvFocusCarouselTestTags.PosterArtwork,
                    ),
                    // A side poster names its title only on the trailing card; a failed poster needs one.
                    titleOnFailure = !featured && !trailingTitle,
                )
                if (featured && dominant && focusedVisual != null) {
                    // Keep Android video inside this card's bounds, including on Fire OS.
                    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp))) { focusedVisual() }
                }
                if (trailingTitle) {
                    TvFocusCarouselTrailingCard(displayTitle, compact)
                }
                progress?.let { fraction ->
                    // Along the artwork's bottom edge, over any preview video, just inside the focus
                    // ring so focus never covers it.
                    MediaProgressBar(
                        progress = fraction,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .padding(
                                start = TelevisionFocusBorderWidth,
                                end = TelevisionFocusBorderWidth,
                                bottom = TelevisionFocusBorderWidth,
                            )
                            .height(4.dp)
                            .then(if (dominant && progressTestTag != null) Modifier.testTag(progressTestTag) else Modifier),
                    )
                }
            }
            badgeLabel?.takeIf(String::isNotBlank)?.let { label ->
                TvFocusCarouselArtworkBadge(label)
            }
        }
    }
}

@Composable
private fun BoxScope.TvFocusCarouselArtworkBadge(label: String) {
    val modifier = Modifier
        .align(Alignment.TopEnd)
        .padding(8.dp)
        .widthIn(max = 140.dp)
        .testTag(TvFocusCarouselTestTags.ArtworkBadge)
    when {
        label.equals(VIP_BADGE_LABEL, ignoreCase = true) -> Surface(
            modifier = modifier,
            shape = RoundedCornerShape(6.dp),
            color = VipBadgeBackground.copy(alpha = .9f),
            contentColor = VipBadgeAccent,
            border = BorderStroke(1.dp, VipBadgeAccent.copy(alpha = .62f)),
        ) {
            Text(
                label,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // "LIVE" or "LIVE · 31'": the one LIVE pill, with any match clock as its detail.
        label == "LIVE" || label.startsWith("LIVE ") -> LiveBadge(
            modifier = modifier,
            detail = label.removePrefix("LIVE").trim().removePrefix("·").trim().takeIf(String::isNotEmpty),
        )
        else -> StatusPill(label, StatusPillKind.Scrim, modifier)
    }
}

@Composable
private fun TvFocusCarouselDetails(
    displayTitle: String,
    metadata: String,
    supportingText: String?,
    description: String?,
    active: Boolean,
    largeText: Boolean,
    modifier: Modifier = Modifier,
) {
    val detail = listOfNotNull(
        metadata.takeIf(String::isNotBlank),
        supportingText?.takeIf(String::isNotBlank),
    ).distinct().joinToString(" · ")
    Column(
        modifier = modifier
            .then(if (active) Modifier.testTag(TvFocusCarouselTestTags.DominantMetadata) else Modifier)
            .padding(top = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            displayTitle,
            modifier = if (active) Modifier.testTag(TvFocusCarouselTestTags.DominantTitle) else Modifier,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (detail.isNotBlank()) {
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        description?.trim()?.takeIf(String::isNotBlank)?.let { synopsis ->
            Text(
                synopsis,
                modifier = if (active) Modifier.testTag(TvFocusCarouselTestTags.Synopsis) else Modifier,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (largeText) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TvFocusCarouselTrailingCard(
    displayTitle: String,
    compact: Boolean,
) {
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            androidx.compose.ui.graphics.Color.Transparent,
                            MaterialTheme.colorScheme.surface.copy(alpha = .94f),
                        ),
                    ),
                ),
        )
        Surface(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(),
            color = androidx.compose.ui.graphics.Color.Transparent,
            shape = RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp),
        ) {
            Text(
                displayTitle,
                modifier = Modifier.padding(
                    horizontal = if (compact) 10.dp else 12.dp,
                    vertical = if (compact) 6.dp else 10.dp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.mediaCardTitle,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun String.tvTagSegment(): String = buildString(length) {
    var separatorPending = false
    this@tvTagSegment.forEach { character ->
        val normalized = when (character) {
            in 'A'..'Z' -> character.lowercaseChar()
            in 'a'..'z', in '0'..'9' -> character
            else -> null
        }
        if (normalized == null) {
            separatorPending = isNotEmpty()
        } else {
            if (separatorPending) append('-')
            append(normalized)
            separatorPending = false
        }
    }
}.ifBlank { "shelf" }

// Settle after a few frames, so selection details follow a deliberate D-pad step promptly.
// Preview playback has its own longer dwell in DiscoveryPreviewStateMachine.
internal const val TV_FOCUS_CAROUSEL_DOMINANT_DWELL_MILLIS = 96L

/** Starting opacity of a newly selected title's description. */
internal const val TV_FOCUS_CAROUSEL_DETAILS_FADE_FROM = .25f

/** Fraction of an additional poster that remains visible after the full neighbors. */
internal const val TV_FOCUS_CAROUSEL_CONTINUATION_CUE = .3f

/** Duration of the selected-card expansion and the matching horizontal alignment. */
internal const val TV_FOCUS_CAROUSEL_SELECTION_MILLIS = 220

/** Time constant of the exponential horizontal follow; about 95% settles in three constants. */
internal const val TV_FOCUS_CAROUSEL_ALIGN_TIME_CONSTANT_MILLIS = 62f
internal const val TV_FOCUS_CAROUSEL_FOCUS_SCALE = 1f
