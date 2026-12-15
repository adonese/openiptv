package dev.mohamed.openiptv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import dev.mohamed.openiptv.BuildConfig
import dev.mohamed.openiptv.domain.ContentType
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

internal inline fun navTrace(message: () -> String) {
    if (!BuildConfig.DEBUG) return
    runCatching { android.util.Log.d("NavTrace", message()) }
}

internal data class BrowseFocusShelf(
    val key: String,
    val itemKeys: List<String>,
)

@Stable
internal class BrowseJourneyState {
    private val focusedTargets = mutableStateMapOf<String, String>()
    private val pendingFocusRestores = mutableStateMapOf<String, String>()
    private val shelfLayouts = mutableMapOf<String, List<BrowseFocusShelf>>()
    private val activeFocusTargets = mutableMapOf<String, String>()
    private val departingFocusTargets = mutableMapOf<String, String>()

    fun rememberFocusedTarget(routeKey: String, focusKey: String) {
        navTrace { "rememberFocused route=$routeKey key=$focusKey" }
        focusedTargets[routeKey] = focusKey
        activeFocusTargets[routeKey] = focusKey
    }

    fun releaseFocusedTarget(routeKey: String, focusKey: String) {
        if (activeFocusTargets[routeKey] == focusKey) activeFocusTargets.remove(routeKey)
    }

    fun hasActiveFocus(routeKey: String): Boolean = activeFocusTargets[routeKey] != null

    fun rememberedFocusTarget(routeKey: String): String? = focusedTargets[routeKey]

    /** A clicked version owns Back even if removing its page briefly focuses an episode. */
    fun retainFocusForDeparture(routeKey: String, focusKey: String) {
        navTrace { "retainDeparture route=$routeKey key=$focusKey" }
        departingFocusTargets[routeKey] = focusKey
    }

    fun requestFocusRestore(routeKey: String): Boolean {
        val focusKey = departingFocusTargets[routeKey] ?: focusedTargets[routeKey] ?: return false
        navTrace { "requestRestore route=$routeKey focused=$focusKey" }
        pendingFocusRestores[routeKey] = focusKey
        return true
    }

    fun pendingFocusRestore(routeKey: String): String? = pendingFocusRestores[routeKey]

    fun consumeFocusRestore(routeKey: String, focusKey: String) {
        if (pendingFocusRestores[routeKey] == focusKey) {
            pendingFocusRestores.remove(routeKey)
            if (departingFocusTargets[routeKey] == focusKey) departingFocusTargets.remove(routeKey)
        }
    }

    /**
     * Explicit navigation wins over a deferred Back restore. Without this escape hatch, Down from
     * the top bar can be consumed forever while the remembered Lazy item is not yet composed.
     */
    fun cancelFocusRestore(routeKey: String) {
        navTrace { "cancelRestore route=$routeKey pending=${pendingFocusRestores[routeKey]}" }
        pendingFocusRestores.remove(routeKey)
        departingFocusTargets.remove(routeKey)
    }

    /** A departed details route has no remaining Back owner and can release all its focus state. */
    fun forgetRoute(routeKey: String) {
        focusedTargets.remove(routeKey)
        pendingFocusRestores.remove(routeKey)
        shelfLayouts.remove(routeKey)
        activeFocusTargets.remove(routeKey)
        departingFocusTargets.remove(routeKey)
    }

    /** A new root choice abandons pending Back work without forgetting either route's selection. */
    fun cancelFocusRestoresForRootNavigation(currentRoute: AppRoute, targetRoute: AppRoute) {
        val routeKeys = listOfNotNull(currentRoute.savedJourneyKey(), targetRoute.savedJourneyKey()).distinct()
        routeKeys.forEach { routeKey ->
            if (pendingFocusRestores.containsKey(routeKey) || departingFocusTargets.containsKey(routeKey)) {
                cancelFocusRestore(routeKey)
            }
        }
    }

    fun fallbackFocusRestore(routeKey: String, focusKey: String?) {
        navTrace { "fallbackRestore route=$routeKey key=$focusKey" }
        departingFocusTargets.remove(routeKey)
        if (focusKey == null) pendingFocusRestores.remove(routeKey)
        else pendingFocusRestores[routeKey] = focusKey
    }

    /**
     * Re-targets a restore when a refresh or optimistic mutation removed the focused card. The
     * previous shelf geometry is retained outside Compose so Back can choose the card occupying the
     * same position, then the nearest surviving shelf, instead of jumping to an arbitrary first row.
     */
    fun reconcileFocusShelves(
        routeKey: String,
        shelves: List<BrowseFocusShelf>,
        resolveMissingTarget: Boolean = true,
        restoreMissingFocusedTarget: Boolean = hasActiveFocus(routeKey),
    ) {
        val normalized = shelves.mapNotNull { shelf ->
            shelf.copy(itemKeys = shelf.itemKeys.distinct()).takeIf { it.itemKeys.isNotEmpty() }
        }
        val previous = shelfLayouts[routeKey].orEmpty()
        val pending = pendingFocusRestores[routeKey]
        val focused = focusedTargets[routeKey]
        navTrace {
            "reconcile route=$routeKey resolve=$resolveMissingTarget pending=$pending focused=$focused " +
                "prevShelves=${previous.size} newShelves=${normalized.size} " +
                "focusedInNew=${focused != null && normalized.any { focused in it.itemKeys }}"
        }
        if (!resolveMissingTarget) {
            val activeTarget = pending ?: focused
            // While content loads, a partial projection can briefly omit a whole shelf, so a missing
            // target normally waits. A focused card that left a shelf which is still shown was really
            // removed (for example, a show that moved to Continue watching after playback). Waiting
            // would leave the window's focus on the top navigation until loading finishes.
            val focusedCardRemovedFromShownShelf = restoreMissingFocusedTarget && activeTarget != null &&
                normalized.none { activeTarget in it.itemKeys } &&
                previous.firstOrNull { activeTarget in it.itemKeys }
                    ?.let { shelf -> normalized.any { it.key == shelf.key } } == true
            if (!focusedCardRemovedFromShownShelf) {
                if (activeTarget == null || normalized.any { activeTarget in it.itemKeys }) {
                    shelfLayouts[routeKey] = normalized
                }
                return
            }
        }
        val missingTarget = when {
            pending != null && normalized.none { pending in it.itemKeys } -> pending
            pending == null && focused != null &&
                previous.any { focused in it.itemKeys } &&
                normalized.none { focused in it.itemKeys } -> focused
            else -> null
        }
        if (missingTarget != null) {
            val replacement = nearestBrowseFocusKey(missingTarget, previous, normalized)
            if (replacement == null) focusedTargets.remove(routeKey)
            else focusedTargets[routeKey] = replacement
            // A background refresh can remove the last remembered card while navigation owns
            // focus. Remember the nearest replacement for Back without pulling focus off the tab.
            if (pending != null || restoreMissingFocusedTarget) {
                fallbackFocusRestore(routeKey, replacement)
            }
        }
        shelfLayouts[routeKey] = normalized
    }
}

internal fun nearestBrowseFocusKey(
    missingKey: String,
    previous: List<BrowseFocusShelf>,
    current: List<BrowseFocusShelf>,
): String? {
    current.firstNotNullOfOrNull { shelf -> missingKey.takeIf { it in shelf.itemKeys } }?.let { return it }
    val currentShelves = current.filter { it.itemKeys.isNotEmpty() }
    if (currentShelves.isEmpty()) return null
    val previousShelfIndex = previous.indexOfFirst { missingKey in it.itemKeys }
    if (previousShelfIndex < 0) return currentShelves.first().itemKeys.first()
    val previousShelf = previous[previousShelfIndex]
    val previousItemIndex = previousShelf.itemKeys.indexOf(missingKey).coerceAtLeast(0)
    currentShelves.firstOrNull { it.key == previousShelf.key }?.let { sameShelf ->
        return sameShelf.itemKeys[previousItemIndex.coerceIn(sameShelf.itemKeys.indices)]
    }
    val nearestSurvivingShelf = previous.indices
        .asSequence()
        .filter { index -> currentShelves.any { it.key == previous[index].key } }
        .sortedWith(
            compareBy<Int> { index -> abs(index - previousShelfIndex) }
                .thenBy { index -> if (index >= previousShelfIndex) 0 else 1 }
                .thenBy { it },
        )
        .mapNotNull { index -> currentShelves.firstOrNull { it.key == previous[index].key } }
        .firstOrNull()
        ?: currentShelves[previousShelfIndex.coerceIn(currentShelves.indices)]
    return nearestSurvivingShelf.itemKeys[
        previousItemIndex.coerceIn(nearestSurvivingShelf.itemKeys.indices)
    ]
}

internal val LocalBrowseJourneyState = staticCompositionLocalOf<BrowseJourneyState?> { null }
internal val LocalBrowseJourneyRouteKey = staticCompositionLocalOf<String?> { null }
internal val LocalBrowseJourneyFocusRestoreSettled = staticCompositionLocalOf { true }

internal fun AppRoute.browseJourneyKey(): String? = when (this) {
    AppRoute.Home -> "home"
    is AppRoute.Library -> when (type) {
        ContentType.LIVE -> "library-live"
        ContentType.MOVIE -> "library-movie"
        ContentType.SERIES -> "library-series"
        ContentType.EPISODE -> "library-episode"
    }
    AppRoute.Search -> "search"
    is AppRoute.SearchEditions -> "search-editions:$mediaId"
    AppRoute.Favorites -> "favorites"
    AppRoute.Guide -> "guide"
    else -> null
}

internal fun AppRoute.detailsJourneyKey(): String? =
    (this as? AppRoute.Details)?.let { route -> "details:${route.mediaId}" }

internal fun AppRoute.savedJourneyKey(): String? = when (this) {
    AppRoute.Sports -> "sports"
    else -> browseJourneyKey() ?: detailsJourneyKey()
}

internal fun AppRoute.isBrowseJourneyChild(): Boolean =
    this is AppRoute.Details || this is AppRoute.SearchEditions || this == AppRoute.Player

@Composable
internal fun Modifier.browseJourneyFocusTarget(focusKey: String): Modifier {
    val journeyState = LocalBrowseJourneyState.current ?: return this
    val routeKey = LocalBrowseJourneyRouteKey.current
    if (routeKey == null) return this
    val focusRequester = remember(routeKey, focusKey) { FocusRequester() }
    var focused by remember(routeKey, focusKey) { mutableStateOf(false) }
    val pendingFocusKey = journeyState.pendingFocusRestore(routeKey)
    val restoreSettled = LocalBrowseJourneyFocusRestoreSettled.current
    LaunchedEffect(routeKey, focusKey, pendingFocusKey, restoreSettled) {
        if (pendingFocusKey != focusKey) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            val requested = focused || runCatching { focusRequester.requestFocus() }.getOrDefault(false)
            if (!requested) return@repeat
            // Removing the currently focused Lazy item can run a deferred focus cleanup after the
            // request succeeds. Keep the restore pending until the replacement remains focused for
            // two frames, then consume it exactly once.
            withFrameNanos { }
            if (!focused) return@repeat
            withFrameNanos { }
            if (focused) {
                // The focus request has completed even if the feed is still refreshing.
                // Leaving it pending replays this old selection when that load finishes.
                journeyState.consumeFocusRestore(routeKey, focusKey)
                return@LaunchedEffect
            }
        }
    }
    DisposableEffect(journeyState, routeKey, focusKey) {
        onDispose { journeyState.releaseFocusedTarget(routeKey, focusKey) }
    }
    return focusRequester(focusRequester).onFocusChanged { focusState ->
        focused = focusState.isFocused
        navTrace { "journeyFocus route=$routeKey key=$focusKey focused=${focusState.isFocused}" }
        if (focused) journeyState.rememberFocusedTarget(routeKey, focusKey)
        else journeyState.releaseFocusedTarget(routeKey, focusKey)
    }
}

@Composable
internal fun ReconcileBrowseFocusShelvesEffect(
    shelves: List<BrowseFocusShelf>,
    resolveMissingTarget: Boolean = true,
) {
    val journeyState = LocalBrowseJourneyState.current ?: return
    val routeKey = LocalBrowseJourneyRouteKey.current ?: return
    // Capture before applying the new Lazy content: removing a focused card detaches its focus
    // node before this effect runs. That removal still needs a replacement; a prior tab blur does not.
    val hadActiveFocus = journeyState.hasActiveFocus(routeKey)
    LaunchedEffect(routeKey, shelves, resolveMissingTarget) {
        journeyState.reconcileFocusShelves(routeKey, shelves, resolveMissingTarget, hadActiveFocus)
    }
}

/** Ensures an off-screen saved card is composed before its focus requester restores focus. */
@Composable
internal fun RestoreBrowseShelfFocusEffect(
    rowState: LazyListState,
    itemKeys: List<String>,
) {
    val journeyState = LocalBrowseJourneyState.current ?: return
    val routeKey = LocalBrowseJourneyRouteKey.current ?: return
    val pendingFocusKey = journeyState.pendingFocusRestore(routeKey)
    LaunchedEffect(routeKey, pendingFocusKey, itemKeys) {
        val index = pendingFocusKey?.let(itemKeys::indexOf)?.takeIf { it >= 0 } ?: return@LaunchedEffect
        if (rowState.layoutInfo.visibleItemsInfo.none { item -> item.index == index }) {
            rowState.scrollToItem(index)
        }
    }
}

private class BrowseListAnchorSnapshot(var itemKeys: List<String>) {
    var resumeScrollJob: Job? = null
}

/**
 * Lazy lists normally retain the first visible key during refresh. On TV the selected card may be
 * farther along, so inserts/reorders between it and that first key must retain the selected offset.
 * Read the old measured layout during composition, before the changed content is applied; an
 * asynchronous layout collector can otherwise replace that anchor with the already shifted offset.
 */
@Composable
internal fun PreserveBrowseListFocusAnchorEffect(
    listState: LazyListState,
    itemKeys: List<String>,
    focusedItemKey: () -> String?,
    resetKey: String,
    resumeFocusScroll: suspend () -> Unit,
) {
    val snapshot = remember(listState, resetKey) { BrowseListAnchorSnapshot(itemKeys) }
    val scope = rememberCoroutineScope()
    DisposableEffect(snapshot) {
        onDispose { snapshot.resumeScrollJob?.cancel() }
    }
    // The key list is remembered by each caller. Focus alone needs no work and must not
    // subscribe the renderer or a carousel to every D-pad step through a large catalog.
    val anchorRequest = if (snapshot.itemKeys != itemKeys) {
        val focusedKey = focusedItemKey()
        val previousIndex = focusedKey?.let(snapshot.itemKeys::indexOf) ?: -1
        val currentIndex = focusedKey?.let(itemKeys::indexOf) ?: -1
        val precedingItemsChanged = previousIndex >= 0 && currentIndex >= 0 &&
            snapshot.itemKeys.subList(0, previousIndex) != itemKeys.subList(0, currentIndex)
        if (precedingItemsChanged) {
            listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == focusedKey }
                ?.let { currentIndex to it.offset }
        } else null
    } else null
    SideEffect {
        anchorRequest?.let { (index, previousOffset) ->
            val interruptedFocusScroll = listState.isScrollInProgress || snapshot.resumeScrollJob?.isActive == true
            snapshot.resumeScrollJob?.cancel()
            // Scroll offset is the negative of the item's viewport-relative layout offset.
            listState.requestScrollToItem(index, -previousOffset)
            if (interruptedFocusScroll) {
                snapshot.resumeScrollJob = scope.launch {
                    // requestScrollToItem cancels the active bring-into-view animation. Once the
                    // anchor is applied, let the still-focused card finish its native navigation
                    // scroll. A settled refresh must retain its exact anchor without recentering.
                    withFrameNanos { }
                    resumeFocusScroll()
                }
            }
        }
        snapshot.itemKeys = itemKeys
    }
}
