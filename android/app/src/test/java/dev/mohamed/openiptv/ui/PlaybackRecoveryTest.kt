package dev.mohamed.openiptv.ui

import androidx.media3.common.PlaybackException
import dev.mohamed.openiptv.domain.CatchupContext
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.playback.PlaybackCapabilities
import dev.mohamed.openiptv.playback.PlaybackTimelineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryTest {
    @Test
    fun onlyMissingEpisodePlaybackResourcesWarrantCacheRepair() {
        val episode = playbackSpec(isLive = false).copy(parentSeriesMediaId = "1:series:42")
        for (status in listOf(404, 410)) assertTrue(episode.shouldRepairEpisodeCache(status))
        for (status in listOf(null, 401, 403, 408, 429, 458, 500, 502, 503, 504)) {
            assertFalse(episode.shouldRepairEpisodeCache(status))
        }
        assertFalse(playbackSpec(isLive = true).shouldRepairEpisodeCache(404))
        assertFalse(playbackSpec(isLive = false).shouldRepairEpisodeCache(404))
    }

    @Test
    fun livePlaybackRecoversBehindLiveWindowErrors() {
        val spec = playbackSpec(isLive = true)

        assertTrue(spec.shouldRecoverBehindLiveWindow(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
    }

    @Test
    fun vodPlaybackDoesNotRecoverBehindLiveWindowErrors() {
        val spec = playbackSpec(isLive = false)

        assertFalse(spec.shouldRecoverBehindLiveWindow(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
    }

    @Test
    fun livePlaybackDoesNotRecoverUnrelatedErrors() {
        val spec = playbackSpec(isLive = true)

        assertFalse(spec.shouldRecoverBehindLiveWindow(PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
    }

    @Test
    fun adaptiveLiveSourceSyncSeeksToTheCurrentLiveEdge() {
        val action = playbackSpec(isLive = true).liveSourceSyncAction(
            capabilities = playbackCapabilities(
                timelineKind = PlaybackTimelineKind.LIVE,
                canSeekWithinSession = true,
            ),
            canSeekToDefaultPosition = true,
        )

        assertEquals(LiveSourceSyncAction.SeekToLiveEdge, action)
    }

    @Test
    fun progressiveOrUnavailableLiveWindowSyncReconnectsToTheProvider() {
        listOf(PlaybackTimelineKind.UNKNOWN, PlaybackTimelineKind.STATIC).forEach { timelineKind ->
            assertEquals(
                LiveSourceSyncAction.Reconnect,
                playbackSpec(isLive = true).liveSourceSyncAction(
                    capabilities = playbackCapabilities(timelineKind),
                    canSeekToDefaultPosition = false,
                ),
            )
        }
        assertEquals(
            LiveSourceSyncAction.Reconnect,
            playbackSpec(isLive = true).liveSourceSyncAction(
                capabilities = playbackCapabilities(
                    timelineKind = PlaybackTimelineKind.LIVE,
                    canSeekWithinSession = true,
                ),
                canSeekToDefaultPosition = false,
            ),
        )
        assertEquals(
            LiveSourceSyncAction.Reconnect,
            playbackSpec(isLive = true).liveSourceSyncAction(
                capabilities = playbackCapabilities(
                    timelineKind = PlaybackTimelineKind.LIVE,
                    canSeekWithinSession = false,
                ),
                canSeekToDefaultPosition = true,
            ),
        )
    }

    @Test
    fun sourceSyncIsUnavailableForVodAndRuntimeCorrectedCatalogItems() {
        assertNull(
            playbackSpec(isLive = false).liveSourceSyncAction(
                capabilities = playbackCapabilities(PlaybackTimelineKind.STATIC),
                canSeekToDefaultPosition = true,
            ),
        )
        assertNull(
            playbackSpec(isLive = true).liveSourceSyncAction(
                capabilities = playbackCapabilities(
                    timelineKind = PlaybackTimelineKind.STATIC,
                    correctedLiveCatalogHint = true,
                ),
                canSeekToDefaultPosition = true,
            ),
        )
    }

    @Test
    fun onDemandRetriesCurrentMediaItemWhileTrueLivePlaybackReconnects() {
        val movie = playbackSpec(isLive = false)
        val episode = movie.copy(mediaId = "1:episode:42")
        val live = playbackSpec(isLive = true)

        assertTrue(movie.shouldRetryCurrentMediaItemInPlace(playbackCapabilities(PlaybackTimelineKind.UNKNOWN)))
        assertTrue(episode.shouldRetryCurrentMediaItemInPlace(playbackCapabilities(PlaybackTimelineKind.STATIC)))
        assertFalse(live.shouldRetryCurrentMediaItemInPlace(playbackCapabilities(PlaybackTimelineKind.LIVE)))
        assertTrue(
            live.shouldRetryCurrentMediaItemInPlace(
                playbackCapabilities(
                    timelineKind = PlaybackTimelineKind.STATIC,
                    correctedLiveCatalogHint = true,
                ),
            ),
        )
    }

    @Test
    fun catchupRetryKeepsCurrentTimeshiftSpec() {
        val catchup = PlaybackSpec(
            mediaId = "1:live:bbc",
            title = "BBC Catch-up",
            uri = "https://example.invalid/timeshift/bbc/1700000000.ts",
            isLive = false,
            playbackAttempt = 7L,
        )
        val liveRefresh = catchup.copy(uri = "https://example.invalid/live/bbc.ts", isLive = true)

        val retry = catchup.withRetryAttempt(
            attempt = 99L,
            refreshed = liveRefresh,
            sessionStartPositionMs = 1_234_000L,
        )

        assertFalse(catchup.shouldRefreshOnRetry())
        assertEquals("https://example.invalid/timeshift/bbc/1700000000.ts", retry.uri)
        assertFalse(retry.isLive)
        assertEquals(1_234_000L, retry.startPositionMs)
        assertEquals(99L, retry.playbackAttempt)
    }

    @Test
    fun catchupRetryPlaysTheReopenedArchiveNeverTheLiveStream() {
        val bbc = channel("bbc")
        val program = Program(
            id = "graham-norton",
            providerId = 1L,
            channelId = "bbc1.uk",
            title = "The Graham Norton Show",
            startAt = 1_795_325_400_000L,
            endAt = 1_795_325_400_000L + 50 * 60_000L,
        )
        val current = PlaybackSpec(
            mediaId = bbc.id,
            title = bbc.name,
            subtitle = program.title,
            uri = "https://example.invalid/timeshift/50/2026-11-22:05-30/bbc.ts",
            isLive = false,
            durableProgressAllowed = false,
            channelList = listOf(bbc),
            selectedChannelIndex = 0,
            playbackAttempt = 7L,
            catchup = CatchupContext(channelId = bbc.id, channelName = bbc.name, program = program),
        )
        // The archive reopened where the viewer was, 20 minutes in.
        val reopened = current.copy(
            uri = "https://example.invalid/timeshift/30/2026-11-22:05-50/bbc.ts",
            channelList = emptyList(),
            selectedChannelIndex = -1,
            playbackAttempt = 0L,
            catchup = current.catchup?.copy(streamStartAt = program.startAt + 20 * 60_000L),
        )

        val retry = current.withRetryAttempt(attempt = 99L, refreshed = reopened, sessionStartPositionMs = null)

        assertTrue(current.shouldRefreshOnRetry())
        assertEquals("https://example.invalid/timeshift/30/2026-11-22:05-50/bbc.ts", retry.uri)
        assertFalse(retry.isLive)
        assertFalse(retry.durableProgressAllowed)
        assertEquals(program, retry.catchup?.program)
        assertEquals(program.startAt + 20 * 60_000L, retry.catchup?.streamStartAt)
        assertEquals(listOf(bbc), retry.channelList)
        assertEquals(0, retry.selectedChannelIndex)
        assertEquals(0L, retry.startPositionMs)
        assertEquals(99L, retry.playbackAttempt)
    }

    @Test
    fun liveRetryUsesRefreshedSpecButKeepsCurrentLineup() {
        val lineup = listOf(channel("one"), channel("two"))
        val current = PlaybackSpec(
            mediaId = channel("two").id,
            title = "Two",
            uri = "https://edge-a.example.invalid/two.ts",
            isLive = true,
            channelList = lineup,
            selectedChannelIndex = 1,
            playbackAttempt = 7L,
        )
        val refreshed = current.copy(
            uri = "https://edge-b.example.invalid/two.ts",
            channelList = emptyList(),
            selectedChannelIndex = 0,
        )

        val retry = current.withRetryAttempt(attempt = 99L, refreshed = refreshed)

        assertTrue(current.shouldRefreshOnRetry())
        assertEquals("https://edge-b.example.invalid/two.ts", retry.uri)
        assertEquals(lineup, retry.channelList)
        assertEquals(1, retry.selectedChannelIndex)
        assertEquals(99L, retry.playbackAttempt)
    }

    @Test
    fun liveRetryKeepsOneOffPersonalizationPolicy() {
        val current = playbackSpec(isLive = true).asOneOff()
        val refreshed = playbackSpec(isLive = true).copy(
            favoriteSupported = true,
            durableProgressAllowed = true,
        )

        val retry = current.withRetryAttempt(attempt = 99L, refreshed = refreshed)

        assertTrue(retry.isOneOff)
        assertFalse(retry.favoriteSupported)
        assertFalse(retry.durableProgressAllowed)
    }

    @Test
    fun refreshedPlaybackKeepsResolvedStartWhenNoSessionPositionIsAvailable() {
        val current = playbackSpec(isLive = true).copy(startPositionMs = 12_000L)
        val refreshed = current.copy(startPositionMs = 34_000L)

        val retry = current.withRetryAttempt(attempt = 99L, refreshed = refreshed)

        assertEquals(34_000L, retry.startPositionMs)
    }

    @Test
    fun playbackRetryRequestMatchesOnlySamePlaybackAttempt() {
        val current = playbackSpec(isLive = true).copy(playbackAttempt = 7L)
        val request = PlaybackRetryRequest(id = 3L, mediaId = current.mediaId, playbackAttempt = current.playbackAttempt)

        assertTrue(AppUiState(currentPlayback = current).matchesPlaybackRetry(request))
        assertFalse(AppUiState(currentPlayback = null).matchesPlaybackRetry(request))
        assertFalse(AppUiState(currentPlayback = current.copy(mediaId = "live:other")).matchesPlaybackRetry(request))
        assertFalse(AppUiState(currentPlayback = current.copy(playbackAttempt = 8L)).matchesPlaybackRetry(request))
    }

    @Test
    fun activeRetryInputIsIgnoredOnlyForSamePlaybackAttempt() {
        val current = playbackSpec(isLive = true).copy(playbackAttempt = 7L)
        val request = PlaybackRetryRequest(id = 3L, mediaId = current.mediaId, playbackAttempt = current.playbackAttempt)

        assertTrue(AppUiState(currentPlayback = current).shouldIgnorePlaybackRetryInput(request, retryActive = true))
        assertFalse(AppUiState(currentPlayback = current).shouldIgnorePlaybackRetryInput(request, retryActive = false))
        assertFalse(AppUiState(currentPlayback = current.copy(playbackAttempt = 8L)).shouldIgnorePlaybackRetryInput(request, retryActive = true))
        assertFalse(AppUiState(currentPlayback = null).shouldIgnorePlaybackRetryInput(request, retryActive = true))
    }

    private fun playbackSpec(isLive: Boolean): PlaybackSpec =
        PlaybackSpec(
            mediaId = if (isLive) "live:1" else "movie:1",
            title = if (isLive) "Live" else "Movie",
            uri = "https://example.invalid/stream",
            isLive = isLive,
        )

    private fun playbackCapabilities(
        timelineKind: PlaybackTimelineKind,
        canSeekWithinSession: Boolean = false,
        correctedLiveCatalogHint: Boolean = false,
    ): PlaybackCapabilities = PlaybackCapabilities(
        timelineKind = timelineKind,
        canSeekWithinSession = canSeekWithinSession,
        supportsDurableProgress = correctedLiveCatalogHint,
        correctedLiveCatalogHint = correctedLiveCatalogHint,
    )

    private fun channel(remoteId: String): MediaEntry =
        MediaEntry(
            id = "1:live:$remoteId",
            providerId = 1L,
            remoteId = remoteId,
            type = ContentType.LIVE,
            name = "Channel $remoteId",
        )
}
