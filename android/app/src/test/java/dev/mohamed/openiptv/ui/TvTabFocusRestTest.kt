package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TvTabFocusRestTest {
    private val live = AppRoute.Library(ContentType.LIVE)
    private val movies = AppRoute.Library(ContentType.MOVIE)
    private val series = AppRoute.Library(ContentType.SERIES)

    @Test
    fun crossingTabsOpensOnlyTheOneFocusRestsOn() = runTest {
        val opened = mutableListOf<AppRoute>()
        val rest = TvTabFocusRest(backgroundScope) { opened += it }

        // Home → Series with the remote: Live TV, Sports and Movies each hold focus briefly.
        listOf(live, AppRoute.Sports, movies).forEach { passed ->
            rest.onFocused(passed, alreadyOpen = false)
            advanceTimeBy(TV_TAB_FOCUS_REST_MS / 2)
            rest.onFocusLost(passed)
        }
        rest.onFocused(series, alreadyOpen = false)
        runCurrent()
        assertEquals(emptyList<AppRoute>(), opened)

        advanceTimeBy(TV_TAB_FOCUS_REST_MS - 1); runCurrent()
        assertEquals(emptyList<AppRoute>(), opened)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf<AppRoute>(series), opened)
        assertNull(rest.restingRoute)
    }

    @Test
    fun focusThatMovesOnBeforeTheDelayOpensNothing() = runTest {
        val opened = mutableListOf<AppRoute>()
        val rest = TvTabFocusRest(backgroundScope) { opened += it }

        rest.onFocused(live, alreadyOpen = false)
        assertEquals(live, rest.restingRoute)
        advanceTimeBy(TV_TAB_FOCUS_REST_MS - 50)
        // Down into content, or onto Search or More, leaves the tab.
        rest.onFocusLost(live)
        advanceTimeBy(TV_TAB_FOCUS_REST_MS * 4); runCurrent()
        assertEquals(emptyList<AppRoute>(), opened)
        assertNull(rest.restingRoute)
    }

    @Test
    fun theOpenTabAndAnExplicitOpenNeverWait() = runTest {
        val opened = mutableListOf<AppRoute>()
        val rest = TvTabFocusRest(backgroundScope) { opened += it }

        // Back to the tab bar lands on the open tab: nothing to load.
        rest.onFocused(movies, alreadyOpen = true)
        assertNull(rest.restingRoute)

        // OK on a waiting tab opens it through the caller; the timer must not open it again.
        rest.onFocused(series, alreadyOpen = false)
        rest.cancel()
        advanceTimeBy(TV_TAB_FOCUS_REST_MS * 2); runCurrent()
        assertEquals(emptyList<AppRoute>(), opened)

        // A late focus-lost from the previous tab never cancels the newly focused one.
        rest.onFocused(live, alreadyOpen = false)
        rest.onFocusLost(series)
        advanceTimeBy(TV_TAB_FOCUS_REST_MS); runCurrent()
        assertEquals(listOf<AppRoute>(live), opened)
    }
}
