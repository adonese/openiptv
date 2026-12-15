package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowseJourneyStateTest {
    @Test
    fun focusedMediaAndPendingRestoresAreScopedByBrowseRoute() {
        val state = BrowseJourneyState()
        state.rememberFocusedTarget("home", "home-channel")
        state.rememberFocusedTarget("library-live", "library-channel")

        state.requestFocusRestore("library-live")

        assertNull(state.pendingFocusRestore("home"))
        assertEquals("library-channel", state.pendingFocusRestore("library-live"))
        state.consumeFocusRestore("library-live", "different-channel")
        assertEquals("library-channel", state.pendingFocusRestore("library-live"))
        state.consumeFocusRestore("library-live", "library-channel")
        assertNull(state.pendingFocusRestore("library-live"))
    }

    @Test
    fun clickedVersionSurvivesOutgoingEpisodeFocusAcrossTwoBackJourneys() {
        val state = BrowseJourneyState()
        val route = "details:original"
        val version = seriesVersionFocusKey("alternate")
        val episode = "episode:original-s2e2"
        repeat(2) {
            state.rememberFocusedTarget(route, version)
            state.retainFocusForDeparture(route, version)
            // Actual hosted ordering: disposal focuses S2E2 before the shell saves Back.
            state.rememberFocusedTarget(route, episode)
            state.releaseFocusedTarget(route, episode)
            state.requestFocusRestore(route)
            assertEquals(version, state.pendingFocusRestore(route))
            state.requestFocusRestore(route)
            assertEquals(version, state.pendingFocusRestore(route))
            state.rememberFocusedTarget(route, version)
            state.consumeFocusRestore(route, version)
            assertNull(state.pendingFocusRestore(route))
        }
        state.rememberFocusedTarget(route, episode)
        state.requestFocusRestore(route)
        assertEquals(episode, state.pendingFocusRestore(route))
    }

    @Test
    fun clickedVersionDepartureIsScopedAndOnlyItsMatchingRestoreConsumesIt() {
        val state = BrowseJourneyState()
        val original = "details:original"
        val sibling = "details:alternate"
        val version = seriesVersionFocusKey("alternate")
        state.rememberFocusedTarget(original, version)
        state.retainFocusForDeparture(original, version)
        state.rememberFocusedTarget(original, "episode:original-s2e2")
        state.rememberFocusedTarget(sibling, "episode:alternate-s1e1")
        state.requestFocusRestore(original)
        state.requestFocusRestore(sibling)
        state.consumeFocusRestore(original, "episode:original-s2e2")
        assertEquals(version, state.pendingFocusRestore(original))
        assertEquals("episode:alternate-s1e1", state.pendingFocusRestore(sibling))
        state.consumeFocusRestore(original, version)
        state.rememberFocusedTarget(original, "episode:original-s1e1")
        state.requestFocusRestore(original)
        assertEquals("episode:original-s1e1", state.pendingFocusRestore(original))
    }

    @Test
    fun anOlderEpisodeRestoreCannotConsumeTheNewClickedVersionDeparture() {
        val state = BrowseJourneyState()
        val route = "details:original"
        val episode = "episode:original-s2e2"
        val version = seriesVersionFocusKey("alternate")
        state.rememberFocusedTarget(route, episode)
        state.requestFocusRestore(route)
        state.rememberFocusedTarget(route, version)
        state.retainFocusForDeparture(route, version)
        // An older two-frame restore can settle after the click captured the departure.
        state.consumeFocusRestore(route, episode)
        assertNull(state.pendingFocusRestore(route))
        state.rememberFocusedTarget(route, episode)
        state.requestFocusRestore(route)
        assertEquals(version, state.pendingFocusRestore(route))
    }

    @Test
    fun cancellationFallbackAndForgettingClearVersionDepartureBeforeAnotherChild() {
        val clearDeparture = listOf<(BrowseJourneyState) -> Unit>(
            { it.cancelFocusRestore("details:original") },
            { it.fallbackFocusRestore("details:original", null) },
            { it.forgetRoute("details:original") },
            { it.cancelFocusRestoresForRootNavigation(AppRoute.Details("original"), AppRoute.Home) },
        )
        clearDeparture.forEach { clear ->
            val state = BrowseJourneyState()
            state.rememberFocusedTarget("details:original", "episode:original-s1e1")
            state.retainFocusForDeparture("details:original", seriesVersionFocusKey("alternate"))
            // Root navigation can cancel before the route effect has created a pending restore.
            clear(state)
            state.rememberFocusedTarget("details:original", "episode:original-s2e2")
            state.requestFocusRestore("details:original")
            assertEquals("episode:original-s2e2", state.pendingFocusRestore("details:original"))
        }
    }

    @Test
    fun browseJourneyKeysSeparateMediaLibraries() {
        assertEquals("home", AppRoute.Home.browseJourneyKey())
        assertEquals("library-live", AppRoute.Library(ContentType.LIVE).browseJourneyKey())
        assertEquals("library-movie", AppRoute.Library(ContentType.MOVIE).browseJourneyKey())
        assertEquals("search", AppRoute.Search.browseJourneyKey())
        assertEquals("guide", AppRoute.Guide.browseJourneyKey())
        assertNull(AppRoute.Details("movie").browseJourneyKey())
    }

    @Test
    fun detailsJourneyKeyIsStablePerMediaItemAndCanBeSaved() {
        assertEquals("details:7:series:show", AppRoute.Details("7:series:show").detailsJourneyKey())
        assertEquals("details:7:series:show", AppRoute.Details("7:series:show").savedJourneyKey())
        assertEquals("home", AppRoute.Home.savedJourneyKey())
        assertEquals("guide", AppRoute.Guide.savedJourneyKey())
        assertNull(AppRoute.Player.savedJourneyKey())
    }

    @Test
    fun missingRestoreTargetCanFallBackOrBeAbandoned() {
        val state = BrowseJourneyState()
        state.rememberFocusedTarget("library-live", "removed-channel")
        state.requestFocusRestore("library-live")

        state.fallbackFocusRestore("library-live", "first-channel")
        assertEquals("first-channel", state.pendingFocusRestore("library-live"))

        state.fallbackFocusRestore("library-live", null)
        assertNull(state.pendingFocusRestore("library-live"))
    }

    @Test
    fun explicitNavigationCancelsADeferredCardRestore() {
        val state = BrowseJourneyState()
        state.rememberFocusedTarget("library-movie", "remembered-card")
        state.requestFocusRestore("library-movie")

        state.cancelFocusRestore("library-movie")

        assertNull(state.pendingFocusRestore("library-movie"))
    }

    @Test
    fun homeRecommendationFocusKeyRemainsStableAcrossRefresh() {
        val state = BrowseJourneyState()
        val deliveryFocusKey = "continuation:provider:delivery-17-3"
        state.rememberFocusedTarget("home", deliveryFocusKey)

        state.requestFocusRestore("home")

        assertEquals(deliveryFocusKey, state.pendingFocusRestore("home"))
    }

    @Test
    fun missingCardFallsForwardWithinTheSameShelfAndConsumesAfterRestore() {
        val state = BrowseJourneyState()
        val previous = listOf(BrowseFocusShelf("recommendations", listOf("first", "removed", "third")))
        state.reconcileFocusShelves("home", previous)
        state.rememberFocusedTarget("home", "removed")
        state.requestFocusRestore("home")

        state.reconcileFocusShelves(
            "home",
            listOf(BrowseFocusShelf("recommendations", listOf("first", "third"))),
        )

        assertEquals("third", state.pendingFocusRestore("home"))
        state.consumeFocusRestore("home", "third")
        assertNull(state.pendingFocusRestore("home"))
    }

    @Test
    fun optimisticRemovalRestoresNearestCardEvenWithoutExplicitBackRequest() {
        val state = BrowseJourneyState()
        state.reconcileFocusShelves(
            "home",
            listOf(BrowseFocusShelf("recommendations", listOf("first", "removed", "third"))),
        )
        state.rememberFocusedTarget("home", "removed")

        state.reconcileFocusShelves(
            "home",
            listOf(BrowseFocusShelf("recommendations", listOf("first", "third"))),
        )

        assertEquals("third", state.pendingFocusRestore("home"))
    }

    @Test
    fun refreshWhileNavigationOwnsFocusOnlyUpdatesRememberedBackTarget() {
        val state = BrowseJourneyState()
        state.reconcileFocusShelves(
            "home", listOf(BrowseFocusShelf("recommendations", listOf("first", "removed", "third"))),
        )
        state.rememberFocusedTarget("home", "removed")
        state.releaseFocusedTarget("home", "removed")

        state.reconcileFocusShelves(
            "home", listOf(BrowseFocusShelf("recommendations", listOf("first", "third"))),
        )

        assertNull(state.pendingFocusRestore("home"))
        state.requestFocusRestore("home")
        assertEquals("third", state.pendingFocusRestore("home"))
    }

    @Test
    fun oldCardBlurCannotClearNewCardsActiveFocus() {
        val state = BrowseJourneyState()
        state.reconcileFocusShelves("home", listOf(BrowseFocusShelf("row", listOf("old", "new", "next"))))
        state.rememberFocusedTarget("home", "old")
        state.rememberFocusedTarget("home", "new")
        state.releaseFocusedTarget("home", "old")

        state.reconcileFocusShelves("home", listOf(BrowseFocusShelf("row", listOf("old", "next"))))

        assertEquals("next", state.pendingFocusRestore("home"))
    }

    @Test
    fun missingShelfChoosesNearestSurvivingSectionWithForwardTieBreak() {
        val previous = listOf(
            BrowseFocusShelf("continue", listOf("continue-card")),
            BrowseFocusShelf("removed-row", listOf("removed-card")),
            BrowseFocusShelf("explore", listOf("explore-card")),
        )
        val current = listOf(
            BrowseFocusShelf("continue", listOf("continue-card")),
            BrowseFocusShelf("explore", listOf("explore-card")),
        )

        assertEquals("explore-card", nearestBrowseFocusKey("removed-card", previous, current))
    }

    @Test
    fun missingTargetWithNoRemainingShelvesAbandonsPendingRestore() {
        val state = BrowseJourneyState()
        state.reconcileFocusShelves("home", listOf(BrowseFocusShelf("only", listOf("removed"))))
        state.rememberFocusedTarget("home", "removed")
        state.requestFocusRestore("home")

        state.reconcileFocusShelves("home", emptyList())

        assertNull(state.pendingFocusRestore("home"))
    }

    @Test
    fun focusedCardRemovedFromShownShelfWhileLoadingFallsForwardImmediately() {
        val state = BrowseJourneyState()
        state.reconcileFocusShelves(
            "library-series",
            listOf(
                BrowseFocusShelf("continue", listOf("continue-card")),
                BrowseFocusShelf("for-you", listOf("first", "watched", "third")),
            ),
        )
        state.rememberFocusedTarget("library-series", "watched")

        // Playback moved the show to Continue series while the remote feed is still refreshing.
        state.reconcileFocusShelves(
            routeKey = "library-series",
            shelves = listOf(
                BrowseFocusShelf("continue", listOf("watched-progress", "continue-card")),
                BrowseFocusShelf("for-you", listOf("first", "third")),
            ),
            resolveMissingTarget = false,
        )

        assertEquals("third", state.pendingFocusRestore("library-series"))
    }

    @Test
    fun cardRemovedWhileLoadingDoesNotPullFocusBackFromNavigation() {
        val state = BrowseJourneyState()
        state.reconcileFocusShelves("library-series", listOf(BrowseFocusShelf("for-you", listOf("a", "b", "c"))))
        state.rememberFocusedTarget("library-series", "b")
        state.releaseFocusedTarget("library-series", "b")

        state.reconcileFocusShelves(
            routeKey = "library-series",
            shelves = listOf(BrowseFocusShelf("for-you", listOf("a", "c"))),
            resolveMissingTarget = false,
        )

        assertNull(state.pendingFocusRestore("library-series"))
    }

    @Test
    fun transientLocalOnlyFeedDoesNotStealPendingRecommendationFocus() {
        val state = BrowseJourneyState()
        val complete = listOf(
            BrowseFocusShelf("continue", listOf("continue-card")),
            BrowseFocusShelf("recommendations", listOf("recommendation-card")),
        )
        state.reconcileFocusShelves("home", complete)
        state.rememberFocusedTarget("home", "recommendation-card")
        state.requestFocusRestore("home")

        state.reconcileFocusShelves(
            routeKey = "home",
            shelves = listOf(BrowseFocusShelf("continue", listOf("continue-card"))),
            resolveMissingTarget = false,
        )

        assertEquals("recommendation-card", state.pendingFocusRestore("home"))
        state.reconcileFocusShelves("home", complete, resolveMissingTarget = true)
        assertEquals("recommendation-card", state.pendingFocusRestore("home"))
    }
}
