package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RowScreenLoadStateTest {
    @Test
    fun rowScreenLoadClearsPreviousRowsBeforeFetching() {
        val old = HomeRow("Old home row", listOf(media("old")))
        val program = program("old")
        val state = AppUiState(
            route = AppRoute.Favorites,
            selectedProviderId = 7L,
            homeRows = listOf(old),
            homePrograms = mapOf(old.items.first().id to listOf(program)),
        )

        val prepared = state.prepareRowScreenLoad(RowScreenLoadRequest(AppRoute.Favorites, providerId = 7L))

        assertTrue(prepared.busy)
        assertEquals(emptyList<HomeRow>(), prepared.homeRows)
        assertEquals(emptyMap<String, List<Program>>(), prepared.homePrograms)
    }

    @Test
    fun staleRowScreenLoadDoesNotClearCurrentRows() {
        val old = HomeRow("Old home row", listOf(media("old")))
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, homeRows = listOf(old))

        val prepared = state.prepareRowScreenLoad(RowScreenLoadRequest(AppRoute.Favorites, providerId = 7L))

        assertFalse(prepared.busy)
        assertEquals(listOf(old), prepared.homeRows)
    }

    @Test
    fun returningToTheSameLoadedRowScreenRetainsContentWhileRefreshing() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val row = HomeRow("Live now", listOf(media("bbc")))
        val programme = program("bbc")
        val state = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            homeRows = listOf(row),
            homePrograms = mapOf(row.items.first().id to listOf(programme)),
            loadedRowScreenRequest = request,
        )

        val prepared = state.prepareRowScreenLoad(request)

        assertTrue(prepared.busy)
        assertEquals(listOf(row), prepared.homeRows)
        assertEquals(listOf(programme), prepared.homePrograms[row.items.first().id])
    }

    @Test
    fun cachedHomeRowsPublishWithoutCompletingTheRefresh() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val cachedRow = HomeRow("Live now", listOf(media("cached")))
        val loading = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            busy = true,
        )

        val bootstrapped = loading.applyRowScreenCachedBootstrap(request, listOf(cachedRow))

        requireNotNull(bootstrapped)
        assertTrue(bootstrapped.busy)
        assertNull(bootstrapped.loadedRowScreenRequest)
        assertEquals(listOf(cachedRow), bootstrapped.homeRows)

        val freshRow = HomeRow("Live now", listOf(media("fresh")))
        val published = bootstrapped.applyRowScreenResult(request, listOf(freshRow))
        requireNotNull(published)
        assertFalse(published.busy)
        assertEquals(request, published.loadedRowScreenRequest)
        assertEquals(listOf(freshRow), published.homeRows)
    }

    @Test
    fun cachedHomeRowsCannotReplaceVisibleOrMismatchedContent() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val cachedRows = listOf(HomeRow("Live now", listOf(media("cached"))))
        val visible = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            homeRows = listOf(HomeRow("Live now", listOf(media("visible")))),
            busy = true,
        )

        assertNull(visible.applyRowScreenCachedBootstrap(request, cachedRows))
        assertNull(
            visible.copy(route = AppRoute.Favorites, homeRows = emptyList())
                .applyRowScreenCachedBootstrap(request, cachedRows),
        )
    }

    @Test
    fun rowScreenResultAppliesOnlyToMatchingRouteAndProvider() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val row = HomeRow("Live now", listOf(media("bbc")))
        val program = program("bbc")
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, busy = true)

        val loaded = state.applyRowScreenResult(request, rows = listOf(row), programs = mapOf(row.items.first().id to listOf(program)))

        requireNotNull(loaded)
        assertFalse(loaded.busy)
        assertEquals(listOf(row), loaded.homeRows)
        assertEquals(listOf(program), loaded.homePrograms[row.items.first().id])
    }

    @Test
    fun staleRowScreenResultIsIgnoredAfterRouteChanges() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val state = AppUiState(route = AppRoute.Favorites, selectedProviderId = 7L, busy = true)

        assertNull(state.applyRowScreenResult(request, rows = listOf(HomeRow("Live now", listOf(media("bbc"))))))
    }

    @Test
    fun staleRowScreenResultIsIgnoredAfterProviderChanges() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 8L, busy = true)

        assertNull(state.applyRowScreenResult(request, rows = listOf(HomeRow("Live now", listOf(media("bbc"))))))
    }

    @Test
    fun rowScreenFailureStopsSpinnerAndCanBePreparedForRetry() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val loading = AppUiState(route = AppRoute.Home, selectedProviderId = 7L).prepareRowScreenLoad(request)

        val failed = loading.applyRowScreenFailure(request, "Network unavailable")

        requireNotNull(failed)
        assertFalse(failed.busy)
        assertEquals("Network unavailable", failed.rowScreenError)
        assertEquals("Network unavailable", failed.message?.text)

        val retrying = failed.prepareRowScreenLoad(request)
        assertTrue(retrying.busy)
        assertNull(retrying.rowScreenError)
    }

    @Test
    fun refreshFailureKeepsMatchingPublishedRowsVisible() {
        val request = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val row = HomeRow("Live now", listOf(media("bbc")))
        val programme = program("bbc")
        val loading = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            homeRows = listOf(row),
            homePrograms = mapOf(row.items.single().id to listOf(programme)),
            loadedRowScreenRequest = request,
        ).prepareRowScreenLoad(request)

        val failed = requireNotNull(loading.applyRowScreenFailure(request, "Network unavailable"))

        assertEquals(listOf(row), failed.homeRows)
        assertEquals(listOf(programme), failed.homePrograms[row.items.single().id])
        assertEquals("Network unavailable", failed.rowScreenError)
        assertFalse(failed.busy)
    }

    @Test
    fun liveProgramChannelsCollectsDistinctLiveItemsAcrossRows() {
        val recent = media("recent", ContentType.LIVE)
        val favorite = media("favorite", ContentType.LIVE)
        val movie = media("movie", ContentType.MOVIE)

        assertEquals(
            listOf(recent, favorite),
            liveProgramChannels(
                listOf(
                    HomeRow("Recently watched channels", listOf(recent, movie)),
                    HomeRow("Favorite channels", listOf(favorite, recent)),
                ),
            ),
        )
        assertEquals(listOf(recent), liveProgramChannels(listOf(HomeRow("Live now", listOf(recent, favorite))), limit = 1))
    }

    @Test
    fun programmeEnrichmentAppliesOnlyToThePublishedRows() {
        val load = RowScreenLoadRequest(AppRoute.Home, providerId = 7L)
        val channel = media("bbc")
        val row = HomeRow("Live now", listOf(channel))
        val published = requireNotNull(
            AppUiState(route = AppRoute.Home, selectedProviderId = 7L)
                .applyRowScreenResult(load, listOf(row)),
        )
        val request = RowProgramEnrichmentRequest(load, listOf(channel.id))

        val enriched = published.applyRowProgramEnrichment(
            request,
            mapOf(channel.id to listOf(program("bbc"))),
        )

        requireNotNull(enriched)
        assertFalse(enriched.busy)
        assertEquals("Now", enriched.homePrograms[channel.id]?.single()?.title)
        assertNull(
            published.copy(homeRows = listOf(HomeRow("Live now", listOf(media("cnn")))))
                .applyRowProgramEnrichment(request, emptyMap()),
        )
    }

    @Test
    fun liveProgramContextChannelsFiltersDeduplicatesAndCapsLargeLists() {
        val channels = (1..(LIVE_PROGRAM_CONTEXT_LIMIT + 5)).map { index -> media("channel-$index", ContentType.LIVE) }
        val duplicate = channels.first().copy(name = "Duplicate channel")
        val movie = media("movie", ContentType.MOVIE)

        val context = liveProgramContextChannels(listOf(movie) + channels + duplicate)

        assertEquals(LIVE_PROGRAM_CONTEXT_LIMIT, context.size)
        assertEquals(channels.first(), context.first())
        assertEquals(channels[LIVE_PROGRAM_CONTEXT_LIMIT - 1], context.last())
    }

    @Test
    fun continueWatchingIncludesUnfinishedMoviesAndEpisodesByLastPlayed() {
        val movie = media("movie", ContentType.MOVIE, resumePositionMs = 20_000L, lastPlayedAt = 10_000L)
        val episode = media("episode", ContentType.EPISODE, resumePositionMs = 40_000L, lastPlayedAt = 12_000L)
        val completedMovie = media("completed", ContentType.MOVIE, resumePositionMs = 0L, lastPlayedAt = 20_000L)
        val untouchedEpisode = media("untouched", ContentType.EPISODE, resumePositionMs = 0L, lastPlayedAt = null)

        assertEquals(
            listOf(episode, movie),
            continueWatchingItems(
                movies = listOf(movie, completedMovie),
                episodes = listOf(untouchedEpisode, episode),
            ),
        )
    }

    @Test
    fun continueWatchingKeepsProviderResumeItemsWithoutLocalLastPlayed() {
        val importedResume = media("provider-resume", ContentType.MOVIE, resumePositionMs = 90_000L, lastPlayedAt = null)

        assertEquals(listOf(importedResume), continueWatchingItems(movies = listOf(importedResume), episodes = emptyList()))
    }

    @Test
    fun continueWatchingIncludesLiveTypedRowsWithPersistedResume() {
        val resumableLive = media(
            "seekable-live",
            ContentType.LIVE,
            resumePositionMs = 30_000L,
            durationMs = 120_000L,
            lastPlayedAt = 15_000L,
        )

        assertEquals(
            listOf(resumableLive),
            continueWatchingItems(
                movies = emptyList(),
                episodes = emptyList(),
                live = listOf(resumableLive),
            ),
        )
    }

    @Test
    fun continueWatchingExcludesHistoryOnlyLiveRowsWithoutResume() {
        val historyOnlyLive = media(
            "true-live",
            ContentType.LIVE,
            resumePositionMs = 0L,
            lastPlayedAt = 20_000L,
        )

        assertEquals(
            emptyList<MediaEntry>(),
            continueWatchingItems(
                movies = emptyList(),
                episodes = emptyList(),
                live = listOf(historyOnlyLive),
            ),
        )
    }

    @Test
    fun continueWatchingDropsKnownNearCompleteResumeItems() {
        val nearComplete = media(
            "near-complete",
            ContentType.MOVIE,
            resumePositionMs = 92_000L,
            durationMs = 100_000L,
            lastPlayedAt = 20_000L,
        )
        val unfinished = media(
            "unfinished",
            ContentType.MOVIE,
            resumePositionMs = 91_000L,
            durationMs = 100_000L,
            lastPlayedAt = 10_000L,
        )

        assertEquals(listOf(unfinished), continueWatchingItems(movies = listOf(nearComplete, unfinished), episodes = emptyList()))
    }

    @Test
    fun continueWatchingDeduplicatesAndRespectsLimit() {
        val first = media("first", ContentType.MOVIE, resumePositionMs = 10_000L, lastPlayedAt = 3_000L)
        val second = media("second", ContentType.EPISODE, resumePositionMs = 10_000L, lastPlayedAt = 2_000L)
        val duplicateFirst = first.copy(name = "duplicate")

        assertEquals(
            listOf(first, second),
            continueWatchingItems(
                movies = listOf(first, duplicateFirst),
                episodes = listOf(second),
                limit = 2,
            ),
        )
    }

    @Test
    fun continueWatchingRowsOpenPlayerWhileRegularVodRowsOpenDetails() {
        val movie = media("movie", ContentType.MOVIE)
        val live = media("live", ContentType.LIVE)

        assertTrue(rowOpensPlayer(HomeRow("Continue watching", listOf(movie), directPlay = true), movie))
        assertFalse(rowOpensPlayer(HomeRow("Movies", listOf(movie), type = ContentType.MOVIE), movie))
        assertTrue(rowOpensPlayer(HomeRow("Live now", listOf(live), type = ContentType.LIVE), live))
    }

    private fun media(
        remoteId: String,
        type: ContentType = ContentType.LIVE,
        resumePositionMs: Long = 0L,
        durationMs: Long? = null,
        lastPlayedAt: Long? = null,
    ): MediaEntry =
        MediaEntry(
            id = "7:${type.name.lowercase()}:$remoteId",
            providerId = 7,
            remoteId = remoteId,
            type = type,
            name = remoteId,
            resumePositionMs = resumePositionMs,
            durationMs = durationMs,
            lastPlayedAt = lastPlayedAt,
        )

    private fun program(channelId: String): Program =
        Program(
            id = "7:$channelId:now",
            providerId = 7,
            channelId = channelId,
            title = "Now",
            startAt = 1_000L,
            endAt = 2_000L,
        )
}
