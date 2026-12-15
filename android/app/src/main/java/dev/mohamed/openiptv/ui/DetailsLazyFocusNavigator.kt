package dev.mohamed.openiptv.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Follows the TV series Details focus links between the actions, the season list and the
 * episode list. A FocusRequester does not compose a lazy item, so a link to a season or episode
 * that is scrolled away first brings that item into the viewport, then requests its focus.
 *
 * Rows and season items register their requesters while composed; nothing here is snapshot
 * state, so registering and moving focus never recompose the screen.
 */
internal class DetailsLazyFocusNavigator(
    private val scope: CoroutineScope,
    private val railState: LazyListState,
    private val listState: LazyListState,
) {
    private val railRequesters = HashMap<String, FocusRequester>()
    private val rowRequesters = HashMap<String, FocusRequester>()
    private var moveJob: Job? = null

    fun registerRail(key: String, requester: FocusRequester) { railRequesters[key] = requester }
    fun unregisterRail(key: String, requester: FocusRequester) {
        if (railRequesters[key] === requester) railRequesters.remove(key)
    }
    fun registerRow(id: String, requester: FocusRequester) { rowRequesters[id] = requester }
    fun unregisterRow(id: String, requester: FocusRequester) {
        if (rowRequesters[id] === requester) rowRequesters.remove(id)
    }

    /** Focuses the season or range item at [index] of the season list. */
    fun focusRail(key: String, index: Int) = move(railState, index, leadingContext = 1) { railRequesters[key] }

    /** Focuses the episode row at [index] of the displayed season or range. */
    fun focusRow(id: String, index: Int) = move(listState, index, leadingContext = 1) { rowRequesters[id] }

    /** Focuses a control that is always composed, such as an action beside the viewer. */
    fun focus(requester: FocusRequester) {
        moveJob?.cancel()
        moveJob = scope.launch { requestWithinFrames { requester } }
    }

    fun cancel() {
        moveJob?.cancel()
        moveJob = null
    }

    private fun move(state: LazyListState, index: Int, leadingContext: Int, requester: () -> FocusRequester?) {
        moveJob?.cancel()
        moveJob = scope.launch {
            val visible = state.layoutInfo.visibleItemsInfo
            val viewportEnd = state.layoutInfo.viewportEndOffset
            val target = visible.firstOrNull { it.index == index }
            if (index >= 0 && (target == null || target.offset < 0 || target.offset + target.size > viewportEnd)) {
                // Keep the previous row visible above the landing row as reading context.
                state.scrollToItem((index - leadingContext).coerceAtLeast(0))
            }
            requestWithinFrames(requester)
        }
    }

    private suspend fun requestWithinFrames(requester: () -> FocusRequester?) {
        repeat(4) {
            withFrameNanos { }
            val target = requester() ?: return@repeat
            if (runCatching { target.requestFocus() }.getOrDefault(false)) return
        }
    }
}
