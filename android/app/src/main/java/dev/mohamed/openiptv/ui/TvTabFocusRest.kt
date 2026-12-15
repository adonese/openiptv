package dev.mohamed.openiptv.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long remote focus stays on a TV tab before the tab opens. */
internal const val TV_TAB_FOCUS_REST_MS = 350L

/**
 * Opens a TV top-bar tab once remote focus rests on it, not as focus passes through. Moving
 * Home → Series loads Series alone instead of Live TV, Sports and Movies on the way. OK opens
 * the focused tab at once; Down into its page does too, through the shell.
 */
internal class TvTabFocusRest(
    private val scope: CoroutineScope,
    private val restMillis: Long = TV_TAB_FOCUS_REST_MS,
    private val open: (AppRoute) -> Unit,
) {
    private var pending: Job? = null

    /** The tab waiting for focus to rest on it, if any. */
    var restingRoute: AppRoute? = null
        private set

    /** Focus reached the tab for [route]; [alreadyOpen] when its page is the one showing. */
    fun onFocused(route: AppRoute, alreadyOpen: Boolean) {
        cancel()
        if (alreadyOpen) return
        restingRoute = route
        pending = scope.launch {
            delay(restMillis)
            pending = null
            restingRoute = null
            open(route)
        }
    }

    /** Focus left the tab for [route]; a tab it only passed through never opens. */
    fun onFocusLost(route: AppRoute) {
        if (restingRoute == route) cancel()
    }

    /** OK on a tab, or Down into its page: whatever was waiting is no longer needed. */
    fun cancel() {
        pending?.cancel()
        pending = null
        restingRoute = null
    }
}
