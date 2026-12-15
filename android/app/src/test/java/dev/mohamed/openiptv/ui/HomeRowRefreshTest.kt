package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRowRefreshTest {
    @Test
    fun failedShelfKeepsItsCachedCardsWhileSuccessfulShelvesRefreshOrBecomeEmpty() = runTest {
        val savedLive = row("Live now", media("saved-live", ContentType.LIVE))
        val oldMovie = row("Recently added movies", media("old-movie", ContentType.MOVIE))
        val removedSeries = row("Recently added series", media("removed-series", ContentType.SERIES))
        val newMovie = media("new-movie", ContentType.MOVIE)
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        val loading = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, busy = true)
        // A cold start has published cached cards, but no successful remote snapshot yet.
        val cached = requireNotNull(loading.applyRowScreenCachedBootstrap(
            request, listOf(savedLive, oldMovie, removedSeries),
        ))
        val results = loadHomeRowsIndependently(listOf(
            HomeRowSource("Live now", ContentType.LIVE) { throw IOException("Provider unavailable") },
            HomeRowSource("Recently added movies", ContentType.MOVIE) { listOf(newMovie) },
            HomeRowSource("Recently added series", ContentType.SERIES) { emptyList() },
        ))

        val refreshed = requireNotNull(cached.applyHomeRowsRefresh(request, results))

        assertEquals(listOf(savedLive, row("Recently added movies", newMovie)), refreshed.homeRows)
        assertFalse(refreshed.busy)
        assertNotNull("A partial outage must retain the existing Retry affordance", refreshed.rowScreenError)
    }

    @Test
    fun failedRefreshCannotRetainLockedCardsAfterTheParentalLeaseExpires() = runTest {
        val visible = media("public-movie", ContentType.MOVIE)
        val locked = media("locked-movie", ContentType.MOVIE).copy(locked = true)
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        // These cards were loaded during the lease; the refresh now runs after relocking.
        val relocked = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            settings = AppSettings(adultContentHidden = true),
            parentalUnlocked = false,
            homeRows = listOf(HomeRow("Recently added movies", listOf(visible, locked), ContentType.MOVIE)),
            loadedRowScreenRequest = request,
        ).prepareRowScreenLoad(request)
        val failedRows = loadHomeRowsIndependently(listOf(
            HomeRowSource("Recently added movies", ContentType.MOVIE) { throw IOException("Offline") },
        ))

        val refreshed = requireNotNull(relocked.applyHomeRowsRefresh(request, failedRows))

        assertEquals(listOf(row("Recently added movies", visible)), refreshed.homeRows)
        assertFalse(refreshed.busy)
        assertNotNull(refreshed.rowScreenError)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun relockingPrunesCardsAndProgrammesBeforeAHeldRefreshCanFinish() = runTest {
        val visible = media("public-live", ContentType.LIVE)
        val locked = media("locked-live", ContentType.LIVE).copy(locked = true)
        val lockedMovie = media("locked-movie", ContentType.MOVIE).copy(locked = true)
        val visibleProgram = Program("public-program", 7L, visible.id, "Public programme", startAt = 0L, endAt = 1_000L)
        val lockedProgram = visibleProgram.copy(id = "locked-program", channelId = locked.id, title = "Locked programme")
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        val unlocked = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            settings = AppSettings(adultContentHidden = true),
            parentalUnlocked = true,
            homeRows = listOf(
                HomeRow("Live now", listOf(visible, locked), ContentType.LIVE),
                row("Recently added movies", lockedMovie),
            ),
            homePrograms = mapOf(visible.id to listOf(visibleProgram), locked.id to listOf(lockedProgram)),
            loadedRowScreenRequest = request,
        ).prepareRowScreenLoad(request)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = async {
            loadHomeRowsIndependently(listOf(HomeRowSource("Live now", ContentType.LIVE) {
                entered.complete(Unit)
                release.await()
                listOf(visible, locked)
            }))
        }
        runCurrent()
        assertTrue(entered.isCompleted)

        val relocked = unlocked.copy(parentalUnlocked = false).filterHomeRowsForVisibility()

        assertFalse(pending.isCompleted)
        assertFalse(release.isCompleted)
        assertEquals(listOf(row("Live now", visible)), relocked.homeRows)
        assertEquals(mapOf(visible.id to listOf(visibleProgram)), relocked.homePrograms)
        assertTrue("Filtering must not falsely complete the pending refresh", relocked.busy)
        release.complete(Unit)
        val refreshed = requireNotNull(relocked.applyHomeRowsRefresh(request, pending.await()))
        assertEquals("Late successful rows must also obey the current visibility policy",
            listOf(row("Live now", visible)), refreshed.homeRows)
    }

    @Test
    fun explicitAdultVisibilityKeepsLockedCardsWhenARefreshFails() = runTest {
        val locked = media("locked-movie", ContentType.MOVIE).copy(locked = true)
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        val visible = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            settings = AppSettings(adultContentHidden = false),
            parentalUnlocked = false,
            homeRows = listOf(row("Recently added movies", locked)),
            loadedRowScreenRequest = request,
        ).filterHomeRowsForVisibility()
        val failedRows = loadHomeRowsIndependently(listOf(
            HomeRowSource("Recently added movies", ContentType.MOVIE) { throw IOException("Offline") },
        ))

        val refreshed = requireNotNull(visible.applyHomeRowsRefresh(request, failedRows))

        assertEquals(listOf(row("Recently added movies", locked)), refreshed.homeRows)
    }

    @Test
    fun offlineColdHomeIsAFailureAndSuccessfulRetryClearsIt() = runTest {
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        val empty = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, busy = true)
        val unavailable = HomeRowSource("Live now", ContentType.LIVE) { throw IOException("Offline") }

        val failed = requireNotNull(empty.applyHomeRowsRefresh(
            request, loadHomeRowsIndependently(listOf(unavailable)),
        ))
        assertTrue(failed.homeRows.isEmpty())
        assertFalse(failed.busy)
        assertNotNull("Offline is not an empty catalog", failed.rowScreenError)

        val available = media("online-live", ContentType.LIVE)
        val retried = requireNotNull(failed.prepareRowScreenLoad(request).applyHomeRowsRefresh(
            request, loadHomeRowsIndependently(listOf(HomeRowSource("Live now", ContentType.LIVE) {
                listOf(available)
            })),
        ))
        assertEquals(listOf(row("Live now", available)), retried.homeRows)
        assertNull(retried.rowScreenError)
        assertFalse(retried.busy)
    }

    @Test
    fun failedOldProviderResponseCannotRestoreItsCachedCardsOnAnotherProvider() = runTest {
        val old = row("Live now", media("old-live", ContentType.LIVE))
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L,
            homeRows = listOf(old), loadedRowScreenRequest = RowScreenLoadRequest(AppRoute.Home, 7L))
        val results = loadHomeRowsIndependently(listOf(HomeRowSource("Live now", ContentType.LIVE) {
            throw IOException("Old provider failed")
        }))

        val switched = state.withSelectedProvider(8L)

        assertTrue(switched.homeRows.isEmpty())
        assertNull(switched.applyHomeRowsRefresh(RowScreenLoadRequest(AppRoute.Home, 7L), results))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun navigationCancellationDoesNotBecomeAnOfflineShelfResult() = runTest {
        val requestEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var published = false
        val load = async {
            loadHomeRowsIndependently(listOf(HomeRowSource("Live now", ContentType.LIVE) {
                requestEntered.complete(Unit)
                release.await()
                listOf(media("live", ContentType.LIVE))
            })).also { published = true }
        }
        runCurrent()
        assertTrue(requestEntered.isCompleted)

        load.cancelAndJoin()

        assertFalse(release.isCompleted)
        assertFalse(published)
    }

    private fun row(title: String, entry: MediaEntry) = HomeRow(title, listOf(entry), entry.type)

    private fun media(remoteId: String, type: ContentType) = MediaEntry(
        id = "7:${type.name.lowercase()}:$remoteId", providerId = 7L, remoteId = remoteId,
        type = type, name = remoteId,
    )
}
