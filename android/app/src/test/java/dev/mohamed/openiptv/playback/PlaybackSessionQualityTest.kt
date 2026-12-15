package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackSessionQualityTest {
    private fun startedSession(): PlaybackSessionQuality =
        PlaybackSessionQuality(requestedElapsedMs = 1_000L, startKind = "resume", container = "mp4").apply {
            onPlaybackStateChanged(Player.STATE_BUFFERING, 1_500L)
            onPlaybackStateChanged(Player.STATE_READY, 3_200L)
            onFirstFrame(3_400L)
            onPlayingChanged(true, 3_400L)
        }

    @Test
    fun timeToPictureAndPreparationAreMeasuredFromTheRequest() {
        val summary = startedSession().finish(nowElapsedMs = 63_400L, nowWallMs = 1_700_000_000_000L, preparedElapsedMs = 1_420L)!!

        assertEquals("started", summary.outcome)
        assertEquals(2_400L, summary.firstFrameMs)
        assertEquals(420L, summary.prepareMs)
        assertEquals(60_000L, summary.playedMs)
        assertEquals(1_700_000_000_000L - 62_400L, summary.requestedAtMs)
        assertEquals(1_700_000_000_000L, summary.endedAtMs)
        assertEquals(0, summary.stallCount)
        assertEquals("resume", summary.startKind)
        assertEquals("mp4", summary.container)
    }

    @Test
    fun stallsCountBufferingWhilePlayingButNotSeekWaitsBlipsOrPauses() {
        val session = startedSession()
        // A real stall: 2 s of buffering while playing.
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 10_000L)
        session.onPlaybackStateChanged(Player.STATE_READY, 12_000L)
        // A blip too short to see.
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 20_000L)
        session.onPlaybackStateChanged(Player.STATE_READY, 20_100L)
        // The viewer's own seek (Skip Intro): its wait is counted apart.
        session.onSeek(30_000L)
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 30_010L)
        session.onPlaybackStateChanged(Player.STATE_READY, 31_010L)
        // A seek into buffered video never buffers; a stall much later is still a stall.
        session.onSeek(40_000L)
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 50_000L)
        session.onPlaybackStateChanged(Player.STATE_READY, 50_500L)
        // Buffering while paused is invisible.
        session.onPlayWhenReadyChanged(false, 60_000L)
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 60_100L)
        session.onPlaybackStateChanged(Player.STATE_READY, 65_000L)

        val summary = session.finish(70_000L, 2_000_000L, null)!!

        assertEquals(2, summary.stallCount)
        assertEquals(2_500L, summary.stallMs)
        assertEquals(2_000L, summary.longestStallMs)
        assertEquals(1, summary.seekWaitCount)
        assertEquals(1_000L, summary.seekWaitMs)
        assertNull(summary.prepareMs)
    }

    @Test
    fun leavingDuringAStallCountsThatStall() {
        val session = startedSession()
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 10_000L)

        val summary = session.finish(16_000L, 2_000_000L, null)!!

        assertEquals(1, summary.stallCount)
        assertEquals(6_000L, summary.longestStallMs)
    }

    @Test
    fun leavingBeforeThePictureIsAbandonedAndAnErrorFirstIsFailed() {
        val abandoned = PlaybackSessionQuality(5_000L, "beginning", "mkv")
        abandoned.onPlaybackStateChanged(Player.STATE_BUFFERING, 5_100L)
        val left = abandoned.finish(9_000L, 2_000_000L, 5_300L)!!
        assertEquals("abandoned", left.outcome)
        assertNull(left.firstFrameMs)
        assertEquals(300L, left.prepareMs)
        assertEquals(0, left.stallCount)

        val failed = PlaybackSessionQuality(5_000L, "beginning", "mkv")
        failed.onError(SafePlaybackFailure("http", "io_bad_http_status", 404).playbackSessionErrorCode(), 7_000L)
        val error = failed.finish(8_000L, 2_000_000L, null)!!
        assertEquals("failed", error.outcome)
        assertEquals("http:io_bad_http_status:404", error.errorCode)
    }

    @Test
    fun anErrorAfterThePictureKeepsTheSessionStartedAndSummaryIsSentOnce() {
        val session = startedSession()
        session.onError("io:io_network_connection_failed", 20_000L)

        val summary = session.finish(25_000L, 2_000_000L, null)!!

        assertEquals("started", summary.outcome)
        assertEquals("io:io_network_connection_failed", summary.errorCode)
        assertEquals(16_600L, summary.playedMs)
        assertNull(session.finish(26_000L, 2_000_000L, null))
    }

    @Test
    fun startKindContainerAndErrorCodesAreSafeLabels() {
        val base = PlaybackSpec(mediaId = "1", title = "Episode", uri = "http://host.example/series/u/p/447603.MP4?token=x")
        assertEquals("beginning", base.playbackSessionStartKind())
        assertEquals("resume", base.copy(startPositionMs = 60_000L).playbackSessionStartKind())
        assertEquals("next_episode", base.copy(startPositionMs = 60_000L, nextEpisodeHandoff = true).playbackSessionStartKind())
        assertEquals("live", base.copy(isLive = true).playbackSessionStartKind())
        assertEquals("mp4", base.playbackSessionContainer())
        assertEquals("", base.copy(uri = "http://host.example/live/u/p/1").playbackSessionContainer())
        assertEquals("", base.copy(uri = "http://host.example/movie/a.b/file.verylongext").playbackSessionContainer())
        assertEquals("io:bad_status_x_y", "io:bad status/x y".safePlaybackSessionErrorCode())
    }

    @Test
    fun aSnapshotForTheBackgroundLeavesTheAttemptRunning() {
        val session = startedSession()
        session.onPlaybackStateChanged(Player.STATE_BUFFERING, 10_000L)

        // Home mid-stall: the record so far counts the stall and the played time, like a finish would.
        val held = session.snapshot(13_000L, 2_000_000L, 1_420L)!!
        assertEquals("started", held.outcome)
        assertEquals(1, held.stallCount)
        assertEquals(3_000L, held.stallMs)
        assertEquals(9_600L, held.playedMs)

        // Back in the app, the attempt goes on and its final summary covers the whole of it.
        session.onPlaybackStateChanged(Player.STATE_READY, 14_000L)
        val final = session.finish(20_000L, 2_007_000L, 1_420L)!!
        assertEquals(1, final.stallCount)
        assertEquals(4_000L, final.stallMs)
        assertEquals(16_600L, final.playedMs)
        assertNull(session.snapshot(21_000L, 2_008_000L, null))

        // Turned off before the picture: the held record is an abandon.
        val leaving = PlaybackSessionQuality(5_000L, "next_episode", "mkv")
        leaving.onPlaybackStateChanged(Player.STATE_BUFFERING, 5_100L)
        assertEquals("abandoned", leaving.snapshot(6_000L, 2_000_000L, 5_050L)!!.outcome)
    }
}
