package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackServiceStateTest {
    @Test
    fun restoredMediaItemIndexKeepsValidIndexes() {
        assertEquals(1, restoredMediaItemIndex(currentIndex = 1, itemCount = 3))
    }

    @Test
    fun restoredMediaItemIndexFallsBackToFirstItemWhenUnsetOrBelowRange() {
        assertEquals(0, restoredMediaItemIndex(currentIndex = -1, itemCount = 3))
        assertEquals(0, restoredMediaItemIndex(currentIndex = -99, itemCount = 3))
    }

    @Test
    fun restoredMediaItemIndexClampsToLastItemWhenQueueShrank() {
        assertEquals(2, restoredMediaItemIndex(currentIndex = 9, itemCount = 3))
    }

    @Test
    fun restoredMediaItemIndexHandlesEmptyQueues() {
        assertEquals(0, restoredMediaItemIndex(currentIndex = 5, itemCount = 0))
    }

    @Test
    fun restoredPlaybackPositionNeverRestoresNegativePositions() {
        assertEquals(0L, restoredPlaybackPositionMs(-1L))
        assertEquals(12_345L, restoredPlaybackPositionMs(12_345L))
    }

    @Test
    fun playerReplacementKeepsPositionForStaticAndLiveDvrTimelines() {
        val static = PlaybackCapabilities(
            timelineKind = PlaybackTimelineKind.STATIC,
            canSeekWithinSession = true,
            supportsDurableProgress = true,
            correctedLiveCatalogHint = false,
        )
        val liveDvr = static.copy(
            timelineKind = PlaybackTimelineKind.LIVE,
            supportsDurableProgress = false,
        )
        val trueLive = liveDvr.copy(canSeekWithinSession = false)

        assertEquals(true, shouldRestorePositionOnPlayerReplacement(static))
        assertEquals(true, shouldRestorePositionOnPlayerReplacement(liveDvr))
        assertEquals(false, shouldRestorePositionOnPlayerReplacement(trueLive))
        assertEquals(false, shouldRestorePositionOnPlayerReplacement(null))
    }

    @Test
    fun checkpointBoundaryIsCapturedByThePlaybackAttempt() {
        val oldAccountPlayback = PlaybackSpec(
            mediaId = "movie:one",
            title = "One",
            uri = "https://media.example.test/one.mp4",
            progressAccountNamespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            progressAccountEpoch = 7L,
        )

        val captured = requireNotNull(oldAccountPlayback.capturedProgressBoundary())

        assertEquals("acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", captured.namespace)
        assertEquals(7L, captured.epoch)
        assertNull(oldAccountPlayback.copy(progressAccountNamespace = "").capturedProgressBoundary())
        assertEquals(
            false,
            oldAccountPlayback.checkpointSessionKey() ==
                oldAccountPlayback.copy(progressAccountNamespace = "acct-other", progressAccountEpoch = 9L)
                    .checkpointSessionKey(),
        )
    }

    @Test
    fun endedStateCannotBeRegressedByPauseOrPeriodicCheckpoint() {
        assertEquals(true, effectiveCheckpointEnded(requestedEnded = false, Player.STATE_ENDED))
        assertEquals(true, effectiveCheckpointEnded(requestedEnded = true, Player.STATE_READY))
        assertEquals(false, effectiveCheckpointEnded(requestedEnded = false, Player.STATE_READY))
    }
}
