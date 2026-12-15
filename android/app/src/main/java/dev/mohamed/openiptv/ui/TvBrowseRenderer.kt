package dev.mohamed.openiptv.ui

import android.util.Log
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.MediaPresentation

import dev.mohamed.openiptv.domain.isLiveOffAir

private const val TV_BROWSE_PARENT_PIVOT_FRACTION = .08f

@Suppress("OVERRIDE_DEPRECATION")
internal val TvBrowseBringIntoViewSpec = object : BringIntoViewSpec {
    override val scrollAnimationSpec = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = .5f,
    )

    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float = tvBrowsePivotScrollDistance(offset, size, containerSize)
}

internal val TvBrowseShelfSpacing = 6.dp
internal val TvBrowseBottomPadding = 36.dp
// The navigation remains a full 48 dp TV focus target; the extra 4 dp only gives its
// focus border breathing room. Keeping the overlay compact leaves more of the browse rails visible.
internal val TvBrowseNavigationOverlayHeight = 52.dp
internal val TvBrowseReferenceRouteBodyHeight = 540.dp

internal object TvBrowseRendererTestTags {
    const val List = "tv-browse-list"
    const val Chrome = "tv-browse-chrome"
    const val ChromeTitle = "tv-browse-chrome-title"
    const val PreviewSurface = "tv-browse-focused-preview"
    const val StatusOverlay = "tv-browse-status-overlay"
    const val Spotlight = "tv-browse-spotlight"
}

/**
 * Route-independent presentation data for one TV card.
 *
 * [key] is the focus/journey identity and must include route, shelf and source item identity.
 * Route adapters own actions; this model owns only content rendered by the shared TV geometry.
 */
internal data class TvBrowseItem(
    val key: String,
    val entry: MediaEntry,
    val displayTitle: String,
    val metadata: String,
    /** Optional, terse media fact that remains visible on every artwork tile. */
    val artworkBadgeLabel: String? = null,
    val supportingText: String? = null,
    val progress: Float? = null,
    val progressTestTag: String? = null,
    val testTag: String = "",
    val description: String? = null,
)

internal data class TvBrowseShelf(
    val key: String,
    val title: String,
    val items: List<TvBrowseItem>,
    val testTag: String = "",
    val actionLabel: String? = null,
    val showHeader: Boolean = true,
    val compact: Boolean = false,
    /** Shown, not kept off screen, when it arrives above the viewer's first row; see [tvLeadingShelfReveal]. */
    val revealWhenAdded: Boolean = false,
)

internal enum class TvLeadingShelfReveal { NONE, SCROLL, SCROLL_AND_FOCUS }

/**
 * What to do when [current]'s first shelf is new since the shelves were last drawn ([previous], as
 * shelf key to first card key). Rows normally stay where they are when others arrive above them, so
 * a late Continue watching landed off screen: on 2026-11-14 Home opened on Live sports with
 * Continue watching hidden above it, and looked as if it had not picked up the last episode.
 *
 * A shelf marked [TvBrowseShelf.revealWhenAdded] is shown instead, but only while the viewer has
 * not started browsing: focus is still on the first card of the top row (focus moves up with the
 * list, as if the screen had opened with it), or focus is outside the list and the list is at its
 * top. Anywhere else, and while Back is restoring a card, the rows stay put.
 */
internal fun tvLeadingShelfReveal(
    previous: List<Pair<String, String?>>?,
    current: List<TvBrowseShelf>,
    focusedCardKey: String?,
    listAtTop: Boolean,
    restorePending: Boolean,
): TvLeadingShelfReveal {
    val added = current.firstOrNull() ?: return TvLeadingShelfReveal.NONE
    if (previous.isNullOrEmpty() || !added.revealWhenAdded || added.items.isEmpty() || restorePending ||
        previous.any { (shelfKey, _) -> shelfKey == added.key }) return TvLeadingShelfReveal.NONE
    val previousTopCard = previous.first().second
    return when {
        focusedCardKey == null -> if (listAtTop) TvLeadingShelfReveal.SCROLL else TvLeadingShelfReveal.NONE
        focusedCardKey == previousTopCard -> TvLeadingShelfReveal.SCROLL_AND_FOCUS
        else -> TvLeadingShelfReveal.NONE
    }
}

private const val TV_BROWSE_LOG_TAG = "OpenIPTV/Feed"

private class TvDrawnShelves {
    var source: List<TvBrowseShelf>? = null
    var shelves: List<Pair<String, String?>>? = null
}

/** Cached and in-flight sources can outlive a parental relock; filter before deriving any UI. */
internal fun tvBrowseShelvesForVisibility(
    shelves: List<TvBrowseShelf>,
    lockedContentVisible: Boolean,
): List<TvBrowseShelf> = shelves.mapNotNull { shelf ->
    val items = if (lockedContentVisible) shelf.items else shelf.items.filterNot { it.entry.locked }
    when {
        items.isEmpty() -> null
        items.size == shelf.items.size -> shelf
        else -> shelf.copy(items = items)
    }
}

/** Keeps a glanceable technical fact ahead of longer provider/year metadata in focused chrome. */
internal fun TvBrowseItem.focusedSummaryMetadata(): String =
    listOfNotNull(
        artworkBadgeLabel?.trim()?.takeIf(String::isNotBlank),
        metadata.trim().takeIf(String::isNotBlank),
    ).distinct().joinToString(" · ")

internal data class TvBrowseSupplement(
    val key: String,
    val contentType: String,
    val focusKey: String? = null,
    val content: @Composable () -> Unit,
)

internal enum class TvBrowseStatusKind {
    LOADING,
    ERROR,
}

internal data class TvBrowseStatus(
    val kind: TvBrowseStatusKind,
    val message: String,
    val onRetry: (() -> Unit)? = null,
)

internal fun tvBrowseRefreshStatus(
    loading: Boolean,
    error: String?,
    loadingMessage: String,
    onRetry: () -> Unit,
): TvBrowseStatus? = when {
    error != null -> TvBrowseStatus(
        kind = TvBrowseStatusKind.ERROR,
        message = error.ifBlank { "Refresh failed" },
        onRetry = onRetry,
    )
    loading -> TvBrowseStatus(TvBrowseStatusKind.LOADING, loadingMessage)
    else -> null
}

internal fun tvBrowseShelfKey(routeKey: String, sourceShelfKey: String): String =
    tvBrowseStableKey("shelf", routeKey, sourceShelfKey)

internal fun tvBrowseItemKey(
    routeKey: String,
    sourceShelfKey: String,
    sourceItemKey: String,
): String = tvBrowseStableKey("item", routeKey, sourceShelfKey, sourceItemKey)

internal const val TV_LIVE_OFF_AIR_LABEL = "No live event now"

internal fun tvBrowseMediaItem(
    routeKey: String,
    sourceShelfKey: String,
    entry: MediaEntry,
    programs: List<Program>,
    now: Long = System.currentTimeMillis(),
    metadataPrefix: String? = null,
    artworkBadgeLabel: String? = null,
    testTag: String = TvDiscoveryTestTags.card(entry.id),
    presentation: MediaPresentation = entry.mediaPresentation(),
): TvBrowseItem {
    val currentProgram = programs.firstOrNull { program -> program.isNow(now) }
    val nextProgram = programs.firstOrNull { program ->
        program.startAt >= (currentProgram?.endAt ?: now)
    }
    val offAir = entry.isLiveOffAir(now)
    val isCurrentLive = entry.isLive && currentProgram != null && !offAir
    val baseMetadata = if (offAir) {
        TV_LIVE_OFF_AIR_LABEL
    } else if (isCurrentLive) {
        "Now · ${currentProgram.title}"
    } else {
        entry.cardSubtitle(programs.firstOrNull(), presentation).takeUnless { entry.isLive && it == "Live TV" }
            ?: presentation.countryCode.orEmpty()
    }
    return TvBrowseItem(
        key = tvBrowseItemKey(routeKey, sourceShelfKey, entry.id),
        entry = entry,
        displayTitle = presentation.displayTitle,
        metadata = listOfNotNull(metadataPrefix?.takeIf(String::isNotBlank), baseMetadata.takeIf(String::isNotBlank))
            .distinct()
            .joinToString(" · "),
        // A quality measured from the placeholder clip says nothing about the channel.
        artworkBadgeLabel = entry.vipBadgeLabel() ?: artworkBadgeLabel ?: entry.tvCardQualityBadgeLabel().takeUnless { offAir },
        supportingText = if (entry.userHidden) {
            "Hidden channel"
        } else if (entry.isLive) {
            nextProgram?.title?.takeIf { !offAir && it.isNotBlank() }?.let { title -> "Next · $title" }
        } else {
            entry.discoveryResumeLabel()
        },
        progress = if (isCurrentLive) currentProgram.progress(now) else entry.discoveryResumeFraction(),
        progressTestTag = when {
            isCurrentLive -> TvDiscoveryTestTags.ProgramProgress
            entry.discoveryResumeFraction() != null -> TvDiscoveryTestTags.ResumeProgress
            else -> null
        },
        testTag = testTag,
        description = if (entry.isLive) currentProgram?.description else entry.plot,
    )
}

/**
 * Nearly every channel, film and series is SD, HD or FHD, so on a card that badge is noise: show
 * only a tier that stands out (4K and above). The full quality stays in Details › About.
 */
internal fun MediaEntry.tvCardQualityBadgeLabel(): String? = standoutQualityBadgeLabel()

/**
 * Down from navigation enters the first shelf the viewer can see ([visibleShelfKeys], most visible
 * first; other keys are ignored), at that shelf's last selection. Without a visible shelf, the
 * route's first shelf is used.
 */
internal fun tvBrowseNavigationEntryKey(
    shelves: List<TvBrowseShelf>,
    visibleShelfKeys: List<String>,
    selectedItemKey: (String) -> String?,
): String? {
    val shelf = visibleShelfKeys.firstNotNullOfOrNull { key ->
        shelves.firstOrNull { it.key == key && it.items.isNotEmpty() }
    } ?: shelves.firstOrNull { it.items.isNotEmpty() } ?: return null
    val selected = selectedItemKey(shelf.key)
    return shelf.items.firstOrNull { it.key == selected }?.key ?: shelf.items.first().key
}

internal fun tvBrowseVerticalRestoreIndex(
    pendingFocusKey: String?,
    leadingContentCount: Int,
    shelves: List<TvBrowseShelf>,
    hasHeader: Boolean = true,
    leadingContentFocusKeys: List<String?> = emptyList(),
    footerContentFocusKeys: List<String?> = emptyList(),
    hasEmptyContent: Boolean = false,
): Int? {
    if (pendingFocusKey == null) return null
    val headerCount = if (hasHeader) 1 else 0
    val leadingIndex = leadingContentFocusKeys.indexOf(pendingFocusKey)
    if (leadingIndex >= 0) return headerCount + leadingIndex
    val shelfIndex = shelves.indexOfFirst { shelf ->
        shelf.items.any { item -> item.key == pendingFocusKey }
    }
    if (shelfIndex >= 0) return headerCount + leadingContentCount + shelfIndex
    val footerIndex = footerContentFocusKeys.indexOf(pendingFocusKey)
    return footerIndex.takeIf { it >= 0 }?.let {
        headerCount + leadingContentCount + shelves.size +
            (if (hasEmptyContent) 1 else 0) + it
    }
}

internal fun tvBrowseChromeHeight(fontScale: Float = 1f): Dp =
    maxOf(72.dp, 19.dp + 56.dp * fontScale)

/** Leave the shelf heading above the focused artwork and its description comfortably below it. */
internal fun tvBrowsePivotScrollDistance(
    offset: Float,
    size: Float,
    containerSize: Float,
): Float {
    val childSize = kotlin.math.abs(size)
    val childFitsContainer = childSize <= containerSize
    val initialTarget = TV_BROWSE_PARENT_PIVOT_FRACTION * containerSize
    val availableAfterTarget = containerSize - initialTarget
    val target = if (childFitsContainer && availableAfterTarget < childSize) {
        containerSize - childSize
    } else {
        initialTarget
    }
    return offset - target
}

internal fun tvBrowseFirstShelfBottom(
    viewportWidth: Dp,
    fontScale: Float = 1f,
): Dp {
    val geometry = tvFocusCarouselGeometry(viewportWidth, fontScale)
    return TvBrowseNavigationOverlayHeight + geometry.totalHeight
}

internal fun tvBrowseNextShelfCardCueHeight(
    viewportWidth: Dp,
    routeBodyHeight: Dp = TvBrowseReferenceRouteBodyHeight,
    fontScale: Float = 1f,
): Dp {
    val geometry = tvFocusCarouselGeometry(viewportWidth, fontScale)
    return (
        routeBodyHeight -
            tvBrowseFirstShelfBottom(viewportWidth, fontScale) -
            TvBrowseShelfSpacing -
            geometry.titleHeight
    ).coerceAtLeast(0.dp)
}

/**
 * The single geometry/focus/preview owner for catalog-style television routes.
 *
 * Route-specific code may adapt data, controls and actions, but it does not choose card widths,
 * list orientation, focus transforms, scrolling behavior or preview ownership.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvBrowseRenderer(
    routeKey: String,
    resetKey: String,
    shelves: List<TvBrowseShelf>,
    previewCoordinator: DiscoveryPreviewCoordinator?,
    header: (@Composable (TvBrowseItem?, FocusRequester?) -> Unit)? = null,
    status: TvBrowseStatus? = null,
    onItemClick: (TvBrowseItem) -> Unit,
    modifier: Modifier = Modifier,
    leadingContent: List<TvBrowseSupplement> = emptyList(),
    footerContent: List<TvBrowseSupplement> = emptyList(),
    emptyContent: (@Composable () -> Unit)? = null,
    onItemLongClick: (TvBrowseItem) -> Unit = {},
    hasLongClick: (TvBrowseItem) -> Boolean = { false },
    customActions: (TvBrowseItem) -> List<CustomAccessibilityAction> = { emptyList() },
    onShelfAction: (TvBrowseShelf) -> Unit = {},
    onFocusedItemChange: (TvBrowseItem, Boolean) -> Unit = { _, _ -> },
    onVisibleItemsChange: (List<TvBrowseItem>) -> Unit = {},
    requestInitialCardFocus: Boolean = false,
    cardOwnsContentFocus: Boolean = true,
    resolveMissingFocusTarget: Boolean = true,
    // An empty initial projection is not the route's published empty result.
    contentPreparing: Boolean = false,
    // Source loading may outlive preparation of an empty initial projection.
    contentLoading: Boolean = false,
    loadingLabel: String = "Loading library",
    listTestTag: String = TvBrowseRendererTestTags.List,
) {
    val lockedContentVisible = LocalTvBrowsePreparationCache.current?.lockedContentVisible ?: true
    val renderedShelves = remember(shelves, lockedContentVisible) {
        tvBrowseShelvesForVisibility(shelves, lockedContentVisible)
    }
    val awaitingInitialContent = (contentPreparing || contentLoading) && renderedShelves.isEmpty()
    val leadingFocusShelves = leadingContent.mapNotNull { supplement ->
        supplement.focusKey?.let { focusKey -> BrowseFocusShelf(supplement.key, listOf(focusKey)) }
    }
    val footerFocusShelves = footerContent.mapNotNull { supplement ->
        supplement.focusKey?.let { focusKey -> BrowseFocusShelf(supplement.key, listOf(focusKey)) }
    }
    val focusShelves = remember(leadingFocusShelves, renderedShelves, footerFocusShelves) {
        buildList {
            addAll(leadingFocusShelves)
            renderedShelves.forEach { shelf ->
                add(BrowseFocusShelf(shelf.key, shelf.items.map(TvBrowseItem::key)))
            }
            addAll(footerFocusShelves)
        }
    }

    val items = remember(renderedShelves) {
        renderedShelves.flatMap(TvBrowseShelf::items).distinctBy(TvBrowseItem::key)
    }
    val shelfKeyByItemKey = remember(renderedShelves) {
        buildMap {
            renderedShelves.forEach { shelf ->
                shelf.items.forEach { item ->
                    if (item.key !in this) put(item.key, shelf.key)
                }
            }
        }
    }
    val itemKeys = remember(items) { items.map(TvBrowseItem::key) }
    val itemsByKey = remember(items) { items.associateBy(TvBrowseItem::key) }
    val firstItemKey = itemKeys.firstOrNull()
    val firstShelfKey = renderedShelves.firstOrNull()?.key
    val televisionNavigationFocusRequester = LocalTelevisionNavigationFocusRequester.current
    val firstCardFocusRequester = remember(routeKey, firstItemKey) {
        firstItemKey?.let { FocusRequester() }
    }
    // Scope the saved values themselves, rather than only rememberSaveable's inputs. Inputs
    // invalidate a live composition but are not checked against values restored on a route mount.
    val focusState = key(routeKey, resetKey) {
        rememberSaveable(stateSaver = TvDiscoveryFocusState.Saver) {
            mutableStateOf(TvDiscoveryFocusState(presentedEntryId = firstItemKey))
        }
    }
    // A horizontal move changes the title, but not the selected shelf. Subscribe carousel
    // layout only to shelf changes so settling each card does not invalidate its neighbors.
    val selectedShelfKey = remember(focusState, shelfKeyByItemKey) {
        derivedStateOf { focusState.value.presentedEntryId?.let(shelfKeyByItemKey::get) }
    }
    val focusedLayoutItemKey = remember(routeKey) { mutableStateOf<String?>(null) }
    val focusedScrollRequester = remember(routeKey) { mutableStateOf<BringIntoViewRequester?>(null) }
    val activePreviewItemKey = remember(previewCoordinator) { mutableStateOf<String?>(null) }
    // Read selection only in the chrome/preview composition. Settled focus must not
    // recompose every visible shelf, recreate its callbacks and remeasure its cards.
    val presentedItem = {
        focusState.value.presentedEntryId?.let(itemsByKey::get) ?: items.firstOrNull()
    }
    val currentOnFocusedItemChange by rememberUpdatedState(onFocusedItemChange)
    val updateFocus: (TvBrowseItem, Boolean) -> Unit = { item, focused ->
        if (focused) {
            if (activePreviewItemKey.value != item.key) {
                activePreviewItemKey.value = item.key
            }
            // Always re-arm the preview when focus returns to the retained presentation item.
            // Assigning the same key is avoided, so this does not trigger a renderer recompose.
            previewCoordinator?.focus(item.entry)
        } else if (activePreviewItemKey.value == item.key) {
            // Blur must silence and detach before a deferred Compose effect can run.
            previewCoordinator?.focus(null)
        }
        // Retain the last presented item through the short gap between two card focus events.
        // Clearing it on blur forced the entire renderer to recompose before the replacement
        // card had completed its dwell. The incoming focus updates it once, below.
        if (focused) focusState.value = focusState.value.focused(item.key)
        currentOnFocusedItemChange(item, focused)
    }

    LaunchedEffect(itemKeys, awaitingInitialContent) {
        if (awaitingInitialContent) return@LaunchedEffect
        focusState.value = focusState.value.reconcile(itemKeys)
        if (activePreviewItemKey.value != null && activePreviewItemKey.value !in itemKeys) {
            activePreviewItemKey.value = null
            previewCoordinator?.focus(null)
        }
    }
    DisposableEffect(previewCoordinator) {
        onDispose { previewCoordinator?.focus(null) }
    }

    val columnState = key(routeKey, resetKey) { rememberLazyListState() }
    // A fresh header remains the first stable key while its query/filter prepares, so controls
    // can stay attached. A saved scrolled viewport must wait for the real shelf geometry.
    val deferListMeasurement = awaitingInitialContent &&
        (header == null || columnState.firstVisibleItemIndex != 0 || columnState.firstVisibleItemScrollOffset != 0)
    val headerFocusRequester = remember(routeKey) { FocusRequester() }
    val statusRetryFocusRequester = remember(routeKey) { FocusRequester() }
    val statusHasRetry = status != null && status.kind == TvBrowseStatusKind.ERROR && status.onRetry != null
    val contentFocusSignal = LocalContentFocusSignal.current
    val journeyState = LocalBrowseJourneyState.current ?: remember(routeKey) { BrowseJourneyState() }
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current ?: routeKey
    // Isolate this schema from the previous saved per-shelf HashMap.
    val rowStates = key(routeKey, resetKey, "row-state-v1") {
        rememberSaveable(saver = TvBrowseRowStateRegistry.Saver) { TvBrowseRowStateRegistry() }
    }
    LaunchedEffect(renderedShelves, awaitingInitialContent) {
        // Pending empty projections are not a published removal of the saved shelf owners.
        if (!awaitingInitialContent) rowStates.reconcileShelves(renderedShelves.map(TvBrowseShelf::key))
    }
    var handledResetKey by rememberSaveable(routeKey) { mutableStateOf(resetKey) }
    var handledContentFocusSignal by remember { mutableIntStateOf(contentFocusSignal) }
    LaunchedEffect(resetKey, contentFocusSignal, firstItemKey, cardOwnsContentFocus, awaitingInitialContent) {
        if (handledResetKey != resetKey) {
            handledResetKey = resetKey
            journeyState.cancelFocusRestore(journeyRouteKey)
            // Apply before the first measure, even while initial preparation withholds the list.
            columnState.requestScrollToItem(0)
        }
        val requested = contentFocusSignal != handledContentFocusSignal && contentFocusSignal > 0
        if (!requested) return@LaunchedEffect
        if (!cardOwnsContentFocus && header != null) {
            // Header entry can complete while cards prepare. Consume it now so publication
            // cannot replay Down after the viewer moves to another control. A deferred header
            // must first attach without waiting for a LazyColumn that has not measured yet.
            columnState.requestScrollToItem(0)
            repeat(12) {
                withFrameNanos { }
                if (runCatching { headerFocusRequester.requestFocus() }.getOrDefault(false)) {
                    handledContentFocusSignal = contentFocusSignal
                    return@LaunchedEffect
                }
            }
        } else if (cardOwnsContentFocus && firstItemKey != null) {
            if (awaitingInitialContent) return@LaunchedEffect
            // Enter the shelf on screen rather than the route's first card: a scrolled page
            // otherwise jumps back to the top and selects cards the viewer was not looking at.
            val layout = columnState.layoutInfo
            val visibleShelfKeys = layout.visibleItemsInfo
                .sortedBy { item ->
                    val center = item.offset + item.size / 2
                    if (center in layout.viewportStartOffset..layout.viewportEndOffset) 0 else 1
                }
                .mapNotNull { item -> item.key as? String }
            val entryKey = tvBrowseNavigationEntryKey(
                shelves = renderedShelves,
                visibleShelfKeys = visibleShelfKeys,
                selectedItemKey = rowStates::selectedItemKey,
            ) ?: firstItemKey
            // The target card may have left both Lazy viewports. Use the existing two-axis
            // restoration path to compose it before requesting focus; a detached requester
            // otherwise consumes Down from navigation without moving anywhere.
            journeyState.fallbackFocusRestore(journeyRouteKey, entryKey)
            handledContentFocusSignal = contentFocusSignal
        }
    }
    val layoutItemKeys = remember(routeKey, header != null, leadingContent, renderedShelves) {
        buildList {
            if (header != null) add(tvBrowseStableKey("chrome", routeKey))
            addAll(leadingContent.map(TvBrowseSupplement::key))
            addAll(renderedShelves.map(TvBrowseShelf::key))
        }
    }
    if (!awaitingInitialContent) {
        PreserveBrowseListFocusAnchorEffect(
            listState = columnState,
            itemKeys = layoutItemKeys,
            focusedItemKey = { focusedLayoutItemKey.value?.let(shelfKeyByItemKey::get) },
            resetKey = resetKey,
            resumeFocusScroll = { focusedScrollRequester.value?.bringIntoView() },
        )
    }
    val drawnShelves = remember(routeKey, resetKey) { TvDrawnShelves() }
    if (!awaitingInitialContent) {
        // Runs after the anchor above, so a reveal replaces its scroll request.
        SideEffect {
            if (drawnShelves.source === renderedShelves) return@SideEffect
            drawnShelves.source = renderedShelves
            val previous = drawnShelves.shelves
            drawnShelves.shelves = renderedShelves.map { shelf -> shelf.key to shelf.items.firstOrNull()?.key }
            val reveal = tvLeadingShelfReveal(
                previous = previous,
                current = renderedShelves,
                focusedCardKey = focusedLayoutItemKey.value,
                // The list has not measured the new shelf yet: this is the layout the viewer sees.
                listAtTop = columnState.firstVisibleItemIndex <= (if (header != null) 1 else 0) + leadingContent.size,
                restorePending = journeyState.pendingFocusRestore(journeyRouteKey) != null,
            )
            if (reveal == TvLeadingShelfReveal.NONE) return@SideEffect
            Log.i(TV_BROWSE_LOG_TAG, "event=reveal_leading_shelf route=$routeKey focus=${reveal == TvLeadingShelfReveal.SCROLL_AND_FOCUS}")
            columnState.requestScrollToItem(0)
            if (reveal == TvLeadingShelfReveal.SCROLL_AND_FOCUS) {
                journeyState.fallbackFocusRestore(journeyRouteKey, renderedShelves.first().items.first().key)
            }
        }
    }
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides TvBrowseBringIntoViewSpec,
        LocalBrowseJourneyState provides journeyState,
        LocalBrowseJourneyRouteKey provides journeyRouteKey,
    ) {
        if (!awaitingInitialContent) {
            ReconcileBrowseFocusShelvesEffect(focusShelves, resolveMissingFocusTarget)
            RestoreTvBrowseVerticalShelfEffect(
                listState = columnState,
                leadingContentFocusKeys = leadingContent.map(TvBrowseSupplement::focusKey),
                shelves = renderedShelves,
                footerContentFocusKeys = footerContent.map(TvBrowseSupplement::focusKey),
                hasHeader = header != null,
                hasEmptyContent = renderedShelves.isEmpty() && emptyContent != null,
            )
        }
        Box(
            modifier.fillMaxSize().onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    (event.key == Key.DirectionLeft || event.key == Key.DirectionRight ||
                        event.key == Key.DirectionUp || event.key == Key.DirectionDown) &&
                    journeyState.pendingFocusRestore(journeyRouteKey) != null
                ) {
                    // A new remote move supersedes a restore, including its two-frame settle
                    // window. Do this before the vertical shelf handler consumes Up/Down.
                    journeyState.cancelFocusRestore(journeyRouteKey)
                }
                false
            },
        ) {
            Column(
                Modifier.fillMaxSize().padding(top = LocalTvShellContentTopInset.current),
            ) {
                // A failure stays until it is retried, so it gets one slim line above the shelves
                // instead of covering cards. A passing refresh keeps its corner note: rows never move.
                status?.takeIf { it.kind == TvBrowseStatusKind.ERROR }?.let { failure ->
                    TvBrowseErrorLine(failure, statusRetryFocusRequester)
                }
                if (!deferListMeasurement) {
                    // A route remount restores the saved viewport before its async cards exist.
                    // Measuring only stable supplements here clamps that viewport to the footer;
                    // when rows publish, LazyColumn then anchors to Load more instead of the shelf.
                    LazyColumn(
                        state = columnState,
                        modifier = Modifier
                            .fillMaxWidth().weight(1f)
                            .focusGroup()
                            .onPreviewKeyEvent { event ->
                                val direction = when (event.key) {
                                    Key.DirectionUp -> -1
                                    Key.DirectionDown -> 1
                                    else -> return@onPreviewKeyEvent false
                                }
                                val sourceShelf = focusedLayoutItemKey.value?.let(shelfKeyByItemKey::get)
                                    ?: return@onPreviewKeyEvent false
                                val index = renderedShelves.indexOfFirst { it.key == sourceShelf }
                                val target = renderedShelves.getOrNull(index + direction)
                                    ?: return@onPreviewKeyEvent false
                                if (event.type == KeyEventType.KeyDown &&
                                    journeyState.pendingFocusRestore(journeyRouteKey) == null
                                ) {
                                    // Mixed card widths make geometric nearest-neighbor traversal skip
                                    // titles. Restore this shelf's last selection through both Lazy axes.
                                    val key = rowStates.selectedItemKey(target.key)
                                        ?.takeIf { candidate -> target.items.any { it.key == candidate } }
                                        ?: target.items.first().key
                                    journeyState.fallbackFocusRestore(journeyRouteKey, key)
                                }
                                true
                            }
                            .onKeyEvent { event ->
                                // Back from a lower row returns to the top first, as streaming apps
                                // do. Back on the top row is left to the shell (tab bar, then exit).
                                if (event.key != Key.Back && event.key != Key.Escape) return@onKeyEvent false
                                val sourceShelf = focusedLayoutItemKey.value?.let(shelfKeyByItemKey::get)
                                    ?: return@onKeyEvent false
                                val topShelf = renderedShelves.firstOrNull() ?: return@onKeyEvent false
                                if (topShelf.key == sourceShelf) return@onKeyEvent false
                                // One action per press; consuming the down event keeps focus in place.
                                if (event.type == KeyEventType.KeyUp) {
                                    journeyState.cancelFocusRestore(journeyRouteKey)
                                    columnState.requestScrollToItem(0)
                                    journeyState.fallbackFocusRestore(journeyRouteKey, topShelf.items.first().key)
                                }
                                true
                            }
                            .testTag(listTestTag),
                        contentPadding = PaddingValues(
                            bottom = TvBrowseBottomPadding,
                        ),
                        verticalArrangement = Arrangement.spacedBy(TvBrowseShelfSpacing),
                    ) {
                        header?.let { headerContent ->
                            item(
                                key = tvBrowseStableKey("chrome", routeKey),
                                contentType = "tv-browse-chrome",
                            ) {
                                Box(
                                    Modifier
                                        .focusRequester(headerFocusRequester)
                                        .onPreviewKeyEvent { event ->
                                            if (event.key != Key.DirectionDown || firstItemKey == null) {
                                                false
                                            } else {
                                                // The first card's requester is detached after its row
                                                // scrolls sideways. Restore through both Lazy viewports
                                                // before focusing it, just as when entering from the tab.
                                                if (event.type == KeyEventType.KeyDown) {
                                                    journeyState.fallbackFocusRestore(journeyRouteKey, firstItemKey)
                                                }
                                                true
                                            }
                                        },
                                ) {
                                    headerContent(presentedItem(), firstCardFocusRequester)
                                }
                            }
                        }
                        items(
                            items = if (awaitingInitialContent) emptyList() else leadingContent,
                            key = TvBrowseSupplement::key,
                            contentType = TvBrowseSupplement::contentType,
                        ) { content ->
                            CompositionLocalProvider(LocalTvBrowseCompactShelves provides false) {
                                content.content()
                            }
                        }
                        items(
                            items = renderedShelves,
                            key = TvBrowseShelf::key,
                            contentType = { "tv-focus-carousel" },
                        ) { shelf ->
                            // The route owns horizontal state; lazy item saveables can be pruned
                            // while personalized rails change or the route awaits preparation.
                            val rowState = rowStates.row(shelf.key)
                            key(routeKey, resetKey) {
                                TvFocusCarousel(
                                    shelfKey = shelf.key,
                                    title = shelf.title,
                                    items = shelf.items,
                                    itemKey = TvBrowseItem::key,
                                    mediaEntry = TvBrowseItem::entry,
                                    displayTitle = TvBrowseItem::displayTitle,
                                    metadata = TvBrowseItem::metadata,
                                    badgeLabel = TvBrowseItem::artworkBadgeLabel,
                                    supportingText = TvBrowseItem::supportingText,
                                    description = { it.description ?: it.entry.plot },
                                    progress = TvBrowseItem::progress,
                                    progressTestTag = TvBrowseItem::progressTestTag,
                                    onClick = onItemClick,
                                    onLongClick = onItemLongClick,
                                    hasLongClick = hasLongClick,
                                    customActions = customActions,
                                    itemTestTag = TvBrowseItem::testTag,
                                    onFocusedItemChange = updateFocus,
                                    onFocusTargetChange = { item, focused, scrollRequester ->
                                        if (focused) {
                                            rowStates.markSelectedShelf(shelf.key, rowState)
                                            focusedLayoutItemKey.value = item.key
                                            focusedScrollRequester.value = scrollRequester
                                        } else if (focusedLayoutItemKey.value == item.key) {
                                            focusedLayoutItemKey.value = null
                                            focusedScrollRequester.value = null
                                        }
                                    },
                                    onVisibleItemsChange = onVisibleItemsChange,
                                    compact = shelf.compact,
                                    showFocusedDetails = true,
                                    isSelectedShelf = {
                                        selectedShelfKey.value == shelf.key
                                    },
                                    focusedVisual = if (previewCoordinator == null) {
                                        null
                                    } else {
                                        { item ->
                                            if (item.key == activePreviewItemKey.value) {
                                                DiscoveryPreviewSurface(
                                                    coordinator = previewCoordinator,
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .testTag(TvBrowseRendererTestTags.PreviewSurface),
                                                )
                                            }
                                        }
                                    },
                                    showShelfHeader = shelf.showHeader,
                                    itemFocusRequester = { item ->
                                        firstCardFocusRequester.takeIf { item.key == firstItemKey }
                                    },
                                    shelfActionLabel = shelf.actionLabel,
                                    onShelfAction = { onShelfAction(shelf) },
                                    requestContentFocus = { item ->
                                        cardOwnsContentFocus && item.key == firstItemKey
                                    },
                                    requestInitialFocus = { item ->
                                        requestInitialCardFocus && item.key == firstItemKey
                                    },
                                    upFocusRequester = (
                                        statusRetryFocusRequester.takeIf { statusHasRetry }
                                            ?: televisionNavigationFocusRequester
                                        )?.takeIf { header == null && shelf.key == firstShelfKey },
                                    resetKey = resetKey,
                                    browseRowState = rowState,
                                    modifier = shelf.testTag
                                        .takeIf(String::isNotBlank)
                                        ?.let { tag -> Modifier.testTag(tag) }
                                        ?: Modifier,
                                )
                            }
                        }
                        if (!awaitingInitialContent && renderedShelves.isEmpty() && emptyContent != null) {
                            item(
                                key = tvBrowseStableKey("empty", routeKey),
                                contentType = "tv-browse-empty",
                            ) {
                                emptyContent()
                            }
                        }
                        items(
                            items = if (awaitingInitialContent) emptyList() else footerContent,
                            key = TvBrowseSupplement::key,
                            contentType = TvBrowseSupplement::contentType,
                        ) { content -> content.content() }
                    }
                }
            }
            if (awaitingInitialContent && status == null) {
                LoadingPane(loadingLabel, Modifier.fillMaxSize())
            }
            status?.takeIf { it.kind == TvBrowseStatusKind.LOADING }?.let { refresh ->
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = TvScreenGutter, bottom = TvBrowseBottomPadding)
                        .widthIn(max = 320.dp)
                        .testTag(TvBrowseRendererTestTags.StatusOverlay),
                ) {
                    TvBrowseChromeStatus(refresh)
                }
            }
        }
    }
}

/** A failed refresh: its plain message and Retry, which Up from the first shelf reaches. */
@Composable
private fun TvBrowseErrorLine(status: TvBrowseStatus, retryFocusRequester: FocusRequester) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
            .padding(horizontal = TvScreenGutter, vertical = 2.dp)
            .testTag(TvBrowseRendererTestTags.StatusOverlay),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            status.message,
            modifier = Modifier
                .weight(1f, fill = false)
                .semantics {
                    liveRegion = LiveRegionMode.Assertive
                    error(status.message)
                }
                .testTag(RefreshStatusTestTags.Error),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        status.onRetry?.let { retry ->
            FocusSurface(
                onClick = retry,
                modifier = Modifier
                    .focusRequester(retryFocusRequester)
                    .testTag(RefreshStatusTestTags.Retry),
            ) {
                Box(Modifier.heightIn(min = 32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "Retry",
                        modifier = Modifier.padding(horizontal = 12.dp),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
internal fun TvBrowseChrome(
    item: TvBrowseItem?,
    emptyTitle: String,
    emptySubtitle: String,
    modifier: Modifier = Modifier,
    semanticStateDescription: String? = null,
    containerTestTag: String = TvBrowseRendererTestTags.Chrome,
    titleTestTag: String = TvBrowseRendererTestTags.ChromeTitle,
    subtitleTestTag: String? = null,
    status: TvBrowseStatus? = null,
    controls: (@Composable RowScope.() -> Unit)? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = tvBrowseChromeHeight(fontScale))
            .semantics {
                semanticStateDescription?.let { stateDescription = it }
            }
            .testTag(containerTestTag),
        color = MaterialTheme.colorScheme.surface.copy(alpha = .68f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TvScreenGutter, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(if (controls == null && status == null) 1f else .38f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    item?.displayTitle ?: emptyTitle,
                    modifier = Modifier.testTag(titleTestTag),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    item?.focusedSummaryMetadata()?.takeIf(String::isNotBlank) ?: emptySubtitle,
                    modifier = subtitleTestTag
                        ?.let { tag -> Modifier.testTag(tag) }
                        ?: Modifier,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            status?.let { TvBrowseChromeStatus(it) }
            controls?.invoke(this)
        }
    }
}

@Composable
private fun TvBrowseChromeStatus(status: TvBrowseStatus) {
    when (status.kind) {
        TvBrowseStatusKind.LOADING -> Row(
            modifier = Modifier
                .widthIn(max = 220.dp)
                .heightIn(min = 44.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag(RefreshStatusTestTags.Loading),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text(
                status.message,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TvBrowseStatusKind.ERROR -> Box(
            modifier = Modifier
                .widthIn(min = 224.dp, max = 320.dp)
                .testTag(RefreshStatusTestTags.Error),
        ) {
            FocusSurface(
                onClick = status.onRetry ?: {},
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .semantics {
                        liveRegion = LiveRegionMode.Assertive
                        error(status.message)
                    }
                    .testTag(RefreshStatusTestTags.Retry),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        status.message,
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Retry",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun RestoreTvBrowseVerticalShelfEffect(
    listState: androidx.compose.foundation.lazy.LazyListState,
    leadingContentFocusKeys: List<String?>,
    shelves: List<TvBrowseShelf>,
    footerContentFocusKeys: List<String?>,
    hasHeader: Boolean,
    hasEmptyContent: Boolean,
) {
    val journeyState = LocalBrowseJourneyState.current ?: return
    val routeKey = LocalBrowseJourneyRouteKey.current ?: return
    val pendingFocusKey = journeyState.pendingFocusRestore(routeKey)
    LaunchedEffect(
        routeKey,
        pendingFocusKey,
        leadingContentFocusKeys,
        shelves,
        footerContentFocusKeys,
        hasHeader,
        hasEmptyContent,
    ) {
        val targetIndex = tvBrowseVerticalRestoreIndex(
            pendingFocusKey = pendingFocusKey,
            leadingContentCount = leadingContentFocusKeys.size,
            shelves = shelves,
            hasHeader = hasHeader,
            leadingContentFocusKeys = leadingContentFocusKeys,
            footerContentFocusKeys = footerContentFocusKeys,
            hasEmptyContent = hasEmptyContent,
        ) ?: return@LaunchedEffect
        if (listState.layoutInfo.visibleItemsInfo.none { item -> item.index == targetIndex }) {
            listState.scrollToItem(targetIndex)
        }
    }
}
