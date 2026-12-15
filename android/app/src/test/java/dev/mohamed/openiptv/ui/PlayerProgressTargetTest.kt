package dev.mohamed.openiptv.ui

import androidx.media3.common.Player
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PlaybackCapabilities
import dev.mohamed.openiptv.playback.PlaybackTimelineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerProgressTargetTest {
    @Test
    fun vodPlaybackPersistsProgressAgainstMediaId() {
        val spec = PlaybackSpec(
            mediaId = "1:movie:42",
            title = "Movie",
            uri = "https://example.invalid/movie.mp4",
            isLive = false,
        )

        assertEquals("1:movie:42", spec.progressMediaId(STATIC_RESUMABLE))
    }

    @Test
    fun episodePlaybackPersistsProgressAgainstEpisodeId() {
        val spec = PlaybackSpec(
            mediaId = "1:episode:42",
            title = "Episode",
            uri = "https://example.invalid/episode.mp4",
            isLive = false,
        )

        assertEquals("1:episode:42", spec.progressMediaId(STATIC_RESUMABLE))
    }

    @Test
    fun livePlaybackDoesNotPersistSeekProgress() {
        val spec = PlaybackSpec(
            mediaId = "1:live:42",
            title = "Live",
            uri = "https://example.invalid/live.ts",
            isLive = true,
        )

        assertNull(spec.progressMediaId(LIVE_DVR))
    }

    @Test
    fun runtimeConfirmedStaticLiveCatalogItemPersistsProgress() {
        val spec = PlaybackSpec(
            mediaId = "1:live:42",
            title = "Catalog mislabeled VOD",
            uri = "https://example.invalid/finite.mp4",
            isLive = true,
        )

        assertEquals("1:live:42", spec.progressMediaId(STATIC_RESUMABLE.copy(correctedLiveCatalogHint = true)))
    }

    @Test
    fun catchupWithoutAnIndependentHistoryIdentityDoesNotCorruptTheChannelRow() {
        val spec = PlaybackSpec(
            mediaId = "1:live:42",
            title = "Catch-up programme",
            uri = "https://example.invalid/archive/programme.mp4",
            isLive = false,
            durableProgressAllowed = false,
        )

        assertNull(spec.progressMediaId(STATIC_RESUMABLE))
    }

    @Test
    fun liveHistoryRecordsOnlyAfterPlaybackIsPlaying() {
        val spec = PlaybackSpec(
            mediaId = "1:live:42",
            title = "Live",
            uri = "https://example.invalid/live.ts",
            isLive = true,
            playbackAttempt = 7L,
        )

        assertNull(liveHistoryAttemptToRecord(spec, recordedAttempt = null, currentlyPlaying = false))
        assertEquals(7L, liveHistoryAttemptToRecord(spec, recordedAttempt = null, currentlyPlaying = true))
    }

    @Test
    fun oneOffPlaybackCannotCreateFavoriteOrWatchHistoryState() {
        val spec = PlaybackSpec(
            mediaId = "1:live:event",
            title = "One-off event",
            uri = "https://example.invalid/event.ts",
            isLive = true,
            favorite = true,
            favoriteSupported = true,
            playbackAttempt = 7L,
        ).asOneOff()

        assertTrue(spec.isOneOff)
        assertTrue(spec.favorite)
        assertFalse(spec.favoriteSupported)
        assertFalse(spec.durableProgressAllowed)
        assertNull(spec.progressMediaId(STATIC_RESUMABLE.copy(correctedLiveCatalogHint = true)))
        assertNull(liveHistoryAttemptToRecord(spec, recordedAttempt = null, currentlyPlaying = true))
    }

    @Test
    fun liveHistoryRecordsEachLivePlaybackAttemptOnce() {
        val first = PlaybackSpec(
            mediaId = "1:live:42",
            title = "Live",
            uri = "https://example.invalid/live.ts",
            isLive = true,
            playbackAttempt = 7L,
        )
        val retry = first.copy(playbackAttempt = 8L)
        val movie = first.copy(mediaId = "1:movie:42", isLive = false)

        assertNull(liveHistoryAttemptToRecord(first, recordedAttempt = 7L, currentlyPlaying = true))
        assertEquals(8L, liveHistoryAttemptToRecord(retry, recordedAttempt = 7L, currentlyPlaying = true))
        assertNull(liveHistoryAttemptToRecord(movie, recordedAttempt = null, currentlyPlaying = true))
    }

    @Test
    fun retryAttemptsKeepTheSameProgressTarget() {
        val first = PlaybackSpec(
            mediaId = "1:movie:42",
            title = "Movie",
            uri = "https://edge-a.example.invalid/movie.mp4",
            isLive = false,
            playbackAttempt = 1L,
        )
        val retry = first.copy(uri = "https://edge-b.example.invalid/movie.mp4", playbackAttempt = 2L)

        assertEquals(first.progressMediaId(STATIC_RESUMABLE), retry.progressMediaId(STATIC_RESUMABLE))
    }

    @Test
    fun retryPositionLooksBackFromStaticPlayheadButNeverPinsRollingLiveWindows() {
        val progress = PlaybackProgressSnapshot(positionMs = 45_000L, durationMs = 120_000L)

        assertEquals(43_000L, progress.retryStartPositionMs(STATIC_RESUMABLE))
        assertNull(progress.retryStartPositionMs(LIVE_DVR))
        assertNull(progress.retryStartPositionMs(LIVE_ONLY))
    }

    @Test
    fun retryLookbackClampsToTheStartOfStaticPlayback() {
        val progress = PlaybackProgressSnapshot(positionMs = 1_500L, durationMs = 120_000L)

        assertEquals(0L, progress.retryStartPositionMs(STATIC_RESUMABLE))
    }

    @Test
    fun retryPositionRequiresUsableProgressAndStaysInsideTheStaticTimeline() {
        assertNull(
            PlaybackProgressSnapshot(positionMs = 0L, durationMs = 120_000L)
                .retryStartPositionMs(STATIC_RESUMABLE),
        )
        assertNull(
            PlaybackProgressSnapshot(positionMs = 45_000L, durationMs = 0L)
                .retryStartPositionMs(STATIC_RESUMABLE),
        )
        assertEquals(
            117_999L,
            PlaybackProgressSnapshot(positionMs = 125_000L, durationMs = 120_000L)
                .retryStartPositionMs(STATIC_RESUMABLE),
        )
    }

    @Test
    fun transientPlayerResetKeepsLastKnownVodProgressForRetry() {
        val lastKnown = PlaybackProgressSnapshot(positionMs = 45_000L, durationMs = 120_000L)

        assertEquals(
            lastKnown,
            PlaybackProgressSnapshot(positionMs = 0L, durationMs = 120_000L)
                .preferUsable(lastKnown),
        )
        assertEquals(
            lastKnown,
            PlaybackProgressSnapshot(positionMs = 0L, durationMs = 0L)
                .preferUsable(lastKnown),
        )
        assertEquals(
            PlaybackProgressSnapshot(positionMs = 30_000L, durationMs = 120_000L),
            PlaybackProgressSnapshot(positionMs = 30_000L, durationMs = 120_000L)
                .preferUsable(lastKnown),
        )
    }

    @Test
    fun transientUnknownTimelineKeepsLastKnownVodCapabilitiesForRetry() {
        val unknown = STATIC_RESUMABLE.copy(
            timelineKind = PlaybackTimelineKind.UNKNOWN,
            canSeekWithinSession = false,
            supportsDurableProgress = false,
        )

        assertEquals(STATIC_RESUMABLE, unknown.preferKnown(STATIC_RESUMABLE))
        assertEquals(LIVE_DVR, LIVE_DVR.preferKnown(STATIC_RESUMABLE))
    }

    @Test
    fun disposeProgressIsSkippedAfterCompletionWasAlreadyPersisted() {
        assertEquals(false, shouldPersistDisposeProgress("1:movie:42", completedProgressMediaId = "1:movie:42"))
        assertEquals(true, shouldPersistDisposeProgress("1:movie:42", completedProgressMediaId = null))
        assertEquals(true, shouldPersistDisposeProgress("1:movie:42", completedProgressMediaId = "1:movie:43"))
        assertEquals(false, shouldPersistDisposeProgress(null, completedProgressMediaId = null))
    }

    @Test
    fun finalProgressRequiresAUsableNonzeroSnapshot() {
        assertEquals(
            true,
            shouldPersistFinalProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                snapshot = PlaybackProgressSnapshot(positionMs = 30_000L, durationMs = 120_000L),
            ),
        )
        assertEquals(
            false,
            shouldPersistFinalProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                snapshot = PlaybackProgressSnapshot(positionMs = 0L, durationMs = 120_000L),
            ),
        )
        assertEquals(
            false,
            shouldPersistFinalProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                snapshot = PlaybackProgressSnapshot(positionMs = 30_000L, durationMs = 0L),
            ),
        )
    }

    @Test
    fun playbackModeExplainsLiveDvrAndCorrectedOnDemandStreams() {
        assertEquals("LIVE", playbackModeLabel(catalogSaysLive = true, LIVE_ONLY))
        assertEquals(
            "LIVE",
            playbackModeLabel(
                catalogSaysLive = true,
                STATIC_RESUMABLE.copy(
                    canSeekWithinSession = false,
                    supportsDurableProgress = false,
                ),
            ),
        )
        assertEquals("LIVE · DVR", playbackModeLabel(catalogSaysLive = true, LIVE_DVR))
        assertEquals(
            "ON DEMAND",
            playbackModeLabel(
                catalogSaysLive = true,
                STATIC_RESUMABLE.copy(correctedLiveCatalogHint = true),
            ),
        )
        assertNull(playbackModeLabel(catalogSaysLive = false, STATIC_RESUMABLE))
    }

    @Test
    fun catchupIsLabelledAsSuchWhateverItsStreamLooksLike() {
        assertEquals(CATCHUP_MODE_LABEL, playbackModeLabel(catalogSaysLive = false, STATIC_RESUMABLE, catchup = true))
        assertEquals(CATCHUP_MODE_LABEL, playbackModeLabel(catalogSaysLive = false, LIVE_ONLY, catchup = true))
        assertEquals(CATCHUP_MODE_LABEL, playbackModeLabel(catalogSaysLive = false, LIVE_DVR, catchup = true))
    }

    @Test
    fun periodicProgressPersistsOnlyActiveUnfinishedVodPositions() {
        assertEquals(
            true,
            shouldPersistPeriodicProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                playbackState = Player.STATE_READY,
                positionMs = 30_000L,
            ),
        )
        assertEquals(
            true,
            shouldPersistPeriodicProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                playbackState = Player.STATE_BUFFERING,
                positionMs = 30_000L,
            ),
        )
    }

    @Test
    fun periodicProgressSkipsLiveIdleEndedZeroAndCompletedItems() {
        assertEquals(
            false,
            shouldPersistPeriodicProgress(
                progressMediaId = null,
                completedProgressMediaId = null,
                playbackState = Player.STATE_READY,
                positionMs = 30_000L,
            ),
        )
        assertEquals(
            false,
            shouldPersistPeriodicProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                playbackState = Player.STATE_IDLE,
                positionMs = 30_000L,
            ),
        )
        assertEquals(
            false,
            shouldPersistPeriodicProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                playbackState = Player.STATE_ENDED,
                positionMs = 30_000L,
            ),
        )
        assertEquals(
            false,
            shouldPersistPeriodicProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = null,
                playbackState = Player.STATE_READY,
                positionMs = 0L,
            ),
        )
        assertEquals(
            false,
            shouldPersistPeriodicProgress(
                progressMediaId = "1:movie:42",
                completedProgressMediaId = "1:movie:42",
                playbackState = Player.STATE_READY,
                positionMs = 30_000L,
            ),
        )
    }


    private companion object {
        val STATIC_RESUMABLE = PlaybackCapabilities(
            timelineKind = PlaybackTimelineKind.STATIC,
            canSeekWithinSession = true,
            supportsDurableProgress = true,
            correctedLiveCatalogHint = false,
        )
        val LIVE_DVR = PlaybackCapabilities(
            timelineKind = PlaybackTimelineKind.LIVE,
            canSeekWithinSession = true,
            supportsDurableProgress = false,
            correctedLiveCatalogHint = false,
        )
        val LIVE_ONLY = LIVE_DVR.copy(canSeekWithinSession = false)
    }
}
