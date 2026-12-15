package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceBehaviorPolicyTest {
    @Test
    fun resumeReceivesFocusWhileTheRestOfTheCatalogLoads() {
        assertTrue(shouldRequestDetailsInitialActionFocus(true, false, false, true, playableEpisodeAvailable = true))
        assertFalse(shouldRequestDetailsInitialActionFocus(true, false, false, true))
        assertFalse(shouldRequestDetailsInitialActionFocus(true, true, false, true, playableEpisodeAvailable = true))
    }

    @Test
    fun freshBackSnapshotIsReusedWithoutRepositoryWork() {
        assertEquals(
            RestoredRouteLoadDecision.USE_FRESH_SNAPSHOT,
            restoredRouteLoadDecision(
                hasSnapshot = true,
                refreshedAtElapsedRealtime = 1_000L,
                nowElapsedRealtime = 30_000L,
            ),
        )
    }

    @Test
    fun staleAndMissingBackSnapshotsChooseDifferentWork() {
        assertEquals(
            RestoredRouteLoadDecision.REFRESH_STALE_SNAPSHOT,
            restoredRouteLoadDecision(
                hasSnapshot = true,
                refreshedAtElapsedRealtime = 1_000L,
                nowElapsedRealtime = 70_000L,
            ),
        )
        assertEquals(
            RestoredRouteLoadDecision.LOAD_MISSING_SNAPSHOT,
            restoredRouteLoadDecision(
                hasSnapshot = false,
                refreshedAtElapsedRealtime = 1_000L,
                nowElapsedRealtime = 2_000L,
            ),
        )
    }

    @Test
    fun cachedHomeCardAllowsMaintenanceOnlyAfterUsefulContentIsPublished() {
        val empty = AppUiState(initialized = true, route = AppRoute.Home)
        val cached = empty.copy(
            homeRows = listOf(
                HomeRow(
                    title = "Continue watching",
                    items = listOf(media("cached")),
                    type = ContentType.MOVIE,
                ),
            ),
        )

        assertFalse(empty.hasFirstUsefulRouteContent())
        assertTrue(cached.hasFirstUsefulRouteContent())
    }

    @Test
    fun emptyGuideCompletionUnblocksMaintenanceWhileAnUnattemptedGuideDoesNot() = runBlocking {
        val initial = AppUiState(
            initialized = true,
            route = AppRoute.Guide,
            selectedProviderId = 7L,
            guide = GuideState(windowStartAt = 1_000L, loading = true),
        )
        val request = initial.guide.loadRequest(initial.selectedProviderId)
        val states = MutableStateFlow(initial)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            states.first { it.startup == StartupState.Ready && it.hasFirstUsefulRouteContent() }
        }
        assertFalse(waiting.isCompleted)

        states.value = requireNotNull(initial.applyGuideLoadResult(request, emptyList(), emptyMap()))

        val published = withTimeout(1_000L) { waiting.await() }
        assertTrue(published.guide.channels.isEmpty())
        assertTrue(published.guide.channelLoadCompleted)
        assertFalse(published.guide.loading)
        assertNull(published.guide.error)
    }

    @Test
    fun guideFailureIsUsefulButStaleProviderCompletionCannotOpenTheGate() {
        val initial = AppUiState(
            initialized = true,
            route = AppRoute.Guide,
            selectedProviderId = 7L,
            guide = GuideState(windowStartAt = 1_000L, loading = true),
        )
        val request = initial.guide.loadRequest(7L)
        val failed = requireNotNull(initial.applyGuideLoadFailure(request, "Guide is unavailable"))
        assertTrue(failed.hasFirstUsefulRouteContent())

        val nextProvider = failed.withSelectedProvider(8L)
        assertFalse(nextProvider.hasFirstUsefulRouteContent())
        assertNull(nextProvider.applyGuideLoadResult(request, emptyList(), emptyMap()))
        assertNull(nextProvider.applyGuideLoadFailure(request, "Old failure"))
    }

    @Test
    fun emptyLocalScreensBecomeUsefulOnlyAfterTheirOwnLoadAndResetWithTheAccount() {
        val empty = AppUiState(initialized = true, route = AppRoute.Providers)
        assertFalse(empty.hasFirstUsefulRouteContent())

        // Providers are already loaded by initialize, even for the first guest account.
        val providersLoaded = empty.withAvailableProviders(emptyList()).state
        assertTrue(providersLoaded.hasFirstUsefulRouteContent())
        assertFalse(providersLoaded.copy(route = AppRoute.Recordings).hasFirstUsefulRouteContent())
        assertFalse(providersLoaded.copy(route = AppRoute.Settings).hasFirstUsefulRouteContent())

        for (route in listOf(AppRoute.Recordings, AppRoute.Settings)) {
            val completed = providersLoaded.copy(
                route = route,
                completedLocalRouteLoads = providersLoaded.completedLocalRouteLoads + route,
            )
            assertTrue(completed.hasFirstUsefulRouteContent())
            assertFalse(completed.resetForPersonalizationBoundary().hasFirstUsefulRouteContent())
        }
        assertFalse(providersLoaded.resetForPersonalizationBoundary().hasFirstUsefulRouteContent())
    }

    @Test
    fun completedJourneyRestorePermanentlySuppressesInitialDetailsFocus() {
        assertTrue(
            shouldRequestDetailsInitialActionFocus(
                requested = true,
                restoringJourneyFocus = false,
                journeyRestoreObserved = false,
                seriesStillLoading = false,
            ),
        )
        assertFalse(
            shouldRequestDetailsInitialActionFocus(
                requested = true,
                restoringJourneyFocus = false,
                journeyRestoreObserved = true,
                seriesStillLoading = false,
            ),
        )
    }

    private fun media(remoteId: String): MediaEntry = MediaEntry(
        id = "7:movie:$remoteId",
        providerId = 7L,
        remoteId = remoteId,
        type = ContentType.MOVIE,
        name = remoteId,
    )
}
