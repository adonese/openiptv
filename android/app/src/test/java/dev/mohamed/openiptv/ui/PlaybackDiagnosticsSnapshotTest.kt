package dev.mohamed.openiptv.ui

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackDiagnosticsSnapshotTest {
    @Test
    fun firstBufferingPeriodIsRecordedAsStartup() {
        val snapshot = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 1_000)
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 2_250)

        assertEquals(1_250L, snapshot.startupMs)
        assertEquals(0, snapshot.rebufferCount)
        assertNull(snapshot.lastRebufferMs)
        assertNull(snapshot.bufferingStartedAtMs)
    }

    @Test
    fun readyWithoutBufferingRecordsZeroStartup() {
        val snapshot = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 5_000)

        assertEquals(0L, snapshot.startupMs)
        assertEquals(0, snapshot.rebufferCount)
    }

    @Test
    fun bufferingAfterFirstReadyIsRecordedAsRebuffer() {
        val snapshot = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 1_000)
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 2_000)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 8_000)
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 8_750)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 12_000)
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 13_500)

        assertEquals(1_000L, snapshot.startupMs)
        assertEquals(2, snapshot.rebufferCount)
        assertEquals(1_500L, snapshot.lastRebufferMs)
        assertEquals(2_250L, snapshot.totalRebufferMs)
    }

    @Test
    fun idleClearsOnlyActiveBufferWait() {
        val snapshot = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 1_000)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 2_000)
            .onPlaybackStateChanged(Player.STATE_IDLE, nowMs = 2_500)

        assertEquals(0L, snapshot.startupMs)
        assertNull(snapshot.bufferingStartedAtMs)
        assertNull(snapshot.activeBufferingMs(nowMs = 3_000))
    }

    @Test
    fun activeBufferingDurationNeverGoesNegative() {
        val snapshot = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 2_000)

        assertEquals(0L, snapshot.activeBufferingMs(nowMs = 1_500))
    }

    @Test
    fun stalledBufferingStartsAtThreshold() {
        val snapshot = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 1_000)

        assertEquals(false, snapshot.isStalledBuffering(nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS - 1))
        assertEquals(true, snapshot.isStalledBuffering(nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS))
    }

    @Test
    fun startupIsVisibleImmediatelyButBriefRebufferDoesNotFlash() {
        val startup = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 1_000)
        assertEquals(true, shouldShowBufferingOverlay(startup, nowMs = 1_000))

        val rebuffer = startup
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 2_000)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 3_000)
        assertEquals(false, shouldShowBufferingOverlay(rebuffer, nowMs = 3_070))
        assertEquals(true, shouldShowBufferingOverlay(rebuffer, nowMs = 3_350))
    }

    @Test
    fun renderedFrameClearsConnectingBeforeReadyButDoesNotHideAStall() {
        val firstFrame = PlaybackDiagnosticsSnapshot()
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 1_000)
            .copy(renderedFirstFrame = true)
        assertEquals(false, shouldShowBufferingOverlay(firstFrame, nowMs = 2_000))
        assertNull(firstFrame.startupMs)
        assertEquals(true, shouldShowBufferingOverlay(firstFrame, nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS))
        assertEquals("Still buffering…", bufferingOverlayLabel(firstFrame, nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS))
        val rebuffer = firstFrame
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 2_400)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 3_000)
        assertEquals(1_400L, rebuffer.startupMs)
        assertEquals(false, shouldShowBufferingOverlay(rebuffer, nowMs = 3_070))
        assertEquals(true, shouldShowBufferingOverlay(rebuffer, nowMs = 3_350))
    }

    @Test
    fun separateBriefStallsDoNotAccumulateIntoAnOverlay() {
        val firstStall = PlaybackDiagnosticsSnapshot(sawReady = true)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 1_000)
        val secondStall = firstStall
            .onPlaybackStateChanged(Player.STATE_READY, nowMs = 1_070)
            .onPlaybackStateChanged(Player.STATE_BUFFERING, nowMs = 4_000)

        assertEquals(false, shouldShowBufferingOverlay(secondStall, nowMs = 4_070))
        assertEquals(true, shouldShowBufferingOverlay(secondStall, nowMs = 4_350))
    }

    @Test
    fun bufferingOverlayLabelEscalatesAfterLongWait() {
        val startup = PlaybackDiagnosticsSnapshot(bufferingStartedAtMs = 1_000)
        val rebuffer = PlaybackDiagnosticsSnapshot(bufferingStartedAtMs = 1_000, sawReady = true)

        assertEquals("Connecting…", bufferingOverlayLabel(startup, nowMs = 2_000))
        assertEquals("Still connecting…", bufferingOverlayLabel(startup, nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS))
        assertEquals("Buffering…", bufferingOverlayLabel(rebuffer, nowMs = 2_000))
        assertEquals("Still buffering…", bufferingOverlayLabel(rebuffer, nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS))
    }
}
