@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.BufferProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TelevisionPlaybackBufferTest {
    @Test
    fun highBitrateStreamingStopsLoadingAtTheHeapBudgetBeforeReachingTheTimeTarget() {
        val timeline = SinglePeriodTimeline(
            60_000_000L, true, false, false, null,
            MediaItem.fromUri("https://example.test/episode.mkv"),
        )
        val playerId = PlayerId.UNSET
        val parameters = LoadControl.Parameters(
            playerId, timeline, MediaPeriodId(timeline.getUidOfPeriod(0)),
            0L, 600_000L, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET,
        )

        for (profile in BufferProfile.entries) {
            val policy = loadControlPolicy(
                profile, constrainedStreaming = true, maxHeapBytes = 192L * 1024 * 1024,
            )
            assertEquals(48 * 1024 * 1024, policy.targetBufferBytes)
            val control = PlayerFactory.loadControl(policy)
            control.onPrepared(playerId)
            val allocator = control.getAllocator(playerId)
            try {
                assertTrue(control.shouldContinueLoading(parameters))
                assertFalse(control.shouldStartPlayback(parameters))
                val allocations = List(requireNotNull(policy.targetBufferBytes) / allocator.individualAllocationLength) {
                    allocator.allocate()
                }
                try {
                    // Keep the buffered duration unchanged: the byte budget must stop
                    // the loader and allow playback even below the profile's time floor.
                    assertFalse(control.shouldContinueLoading(parameters))
                    assertTrue(control.shouldStartPlayback(parameters))
                } finally {
                    allocations.forEach { allocator.release(it) }
                }
            } finally {
                control.onReleased(playerId)
            }
        }
    }
}
