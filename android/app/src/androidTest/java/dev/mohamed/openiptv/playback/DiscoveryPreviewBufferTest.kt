@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiscoveryPreviewBufferTest {
    @Test
    fun previewKeepsLoadingPastTheByteTargetUntilPlayableTimeIsBuffered() {
        val policy = discoveryPreviewLoadControlPolicy()
        val timeline = SinglePeriodTimeline(
            60_000_000L, true, false, false, null,
            MediaItem.fromUri("https://example.test/episode.mkv"),
        )
        val playerId = PlayerId.UNSET
        fun parameters(bufferedUs: Long) = LoadControl.Parameters(
            playerId, timeline, MediaPeriodId(timeline.getUidOfPeriod(0)),
            500_000_000L, bufferedUs, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET,
        )

        // Reproduce the Firestick failure: compressed samples fill the small byte target
        // while the usable audio/video overlap after a seek is still under half a second.
        for (prioritizeTime in listOf(false, true)) {
            val control = PlayerFactory.loadControl(policy.copy(prioritizeTimeOverSizeThresholds = prioritizeTime))
            control.onPrepared(playerId)
            val allocator = control.getAllocator(playerId)
            val allocations = List(requireNotNull(policy.targetBufferBytes) / allocator.individualAllocationLength + 1) {
                allocator.allocate()
            }
            try {
                if (prioritizeTime) {
                    assertTrue(control.shouldContinueLoading(parameters(100_000L)))
                    assertFalse(control.shouldStartPlayback(parameters(100_000L)))
                    assertTrue(control.shouldStartPlayback(parameters(policy.durations.bufferForPlaybackMs * 1_000L)))
                } else {
                    assertFalse(control.shouldContinueLoading(parameters(100_000L)))
                }
                assertFalse(control.shouldContinueLoading(parameters(policy.durations.maxBufferMs * 1_000L)))
            } finally {
                allocations.forEach { allocator.release(it) }
                control.onReleased(playerId)
            }
        }
    }
}
