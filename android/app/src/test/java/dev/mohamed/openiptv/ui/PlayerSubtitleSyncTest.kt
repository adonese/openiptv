package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import dev.mohamed.openiptv.subtitle.MAX_SUBTITLE_DELAY_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerSubtitleSyncTest {
    @Test
    fun aPressMovesOneFineStepEachWay() {
        val nudger = SubtitleSyncNudger()
        assertEquals(100L, nudger.nudge(0L, 1, 0, 1_000L))
        assertEquals(300L, nudger.nudge(400L, -1, 0, 2_000L))
    }

    @Test
    fun aHoldStepsAtASteadyRateWhateverTheRemoteRepeatRate() {
        val nudger = SubtitleSyncNudger()
        assertEquals(100L, nudger.nudge(0L, 1, 0, 0L))
        // Repeats 40 ms apart: only every third lands.
        assertEquals(200L, nudger.nudge(100L, 1, 1, 500L))
        assertNull(nudger.nudge(200L, 1, 2, 540L))
        assertNull(nudger.nudge(200L, 1, 3, 580L))
        assertEquals(300L, nudger.nudge(200L, 1, 4, 620L))
    }

    @Test
    fun aLongHoldSpeedsUp() {
        val nudger = SubtitleSyncNudger()
        nudger.nudge(0L, 1, 0, 0L)
        assertEquals(1_100L, nudger.nudge(1_000L, 1, 10, 1_400L))
        assertEquals(1_600L, nudger.nudge(1_100L, 1, 11, 1_500L))
        assertEquals(2_100L, nudger.nudge(1_600L, 1, 12, 1_600L))
    }

    @Test
    fun aHoldStopsAtTheOriginalTimingUntilReleased() {
        val nudger = SubtitleSyncNudger()
        assertEquals(100L, nudger.nudge(200L, -1, 0, 0L))
        assertEquals(0L, nudger.nudge(100L, -1, 1, 500L))
        assertNull(nudger.nudge(0L, -1, 2, 600L))
        assertNull(nudger.nudge(0L, -1, 3, 700L))
        // A new press carries on past zero.
        assertEquals(-100L, nudger.nudge(0L, -1, 0, 900L))
    }

    @Test
    fun crossingZeroLandsOnZeroEvenFromAnOddOffset() {
        val nudger = SubtitleSyncNudger()
        assertEquals(0L, nudger.nudge(50L, -1, 0, 0L))
        assertEquals(0L, nudger.nudge(-50L, 1, 0, 100L))
        nudger.nudge(0L, 1, 0, 0L)
        assertEquals(0L, nudger.nudge(-300L, 1, 20, 2_000L))
    }

    @Test
    fun turningAroundMidHoldStartsAFreshFineStep() {
        val nudger = SubtitleSyncNudger()
        nudger.nudge(0L, 1, 0, 0L)
        nudger.nudge(5_000L, 1, 30, 3_000L)
        assertEquals(4_900L, nudger.nudge(5_000L, -1, 1, 3_050L))
    }

    @Test
    fun offsetsStayWithinTheSavedRange() {
        val nudger = SubtitleSyncNudger()
        assertEquals(MAX_SUBTITLE_DELAY_MS, nudger.nudge(MAX_SUBTITLE_DELAY_MS, 1, 0, 0L))
        assertEquals(-MAX_SUBTITLE_DELAY_MS, nudger.nudge(-MAX_SUBTITLE_DELAY_MS, -1, 0, 0L))
    }

    @Test
    fun offsetsReadAsSignedSeconds() {
        assertEquals("0.0 s", formatSubtitleSyncOffset(0L))
        assertEquals("+0.4 s", formatSubtitleSyncOffset(400L))
        assertEquals("−1.25 s", formatSubtitleSyncOffset(-1_250L))
        assertEquals("+12.0 s", formatSubtitleSyncOffset(12_000L))
        assertEquals("Subtitles later", subtitleSyncCaption(1L))
        assertEquals("Subtitles earlier", subtitleSyncCaption(-1L))
        assertEquals("Original timing", subtitleSyncCaption(0L))
        assertEquals("Original timing", subtitleTimingMenuSummary(0L))
        assertEquals("+0.4 s · later", subtitleTimingMenuSummary(400L))
        assertEquals("−2.0 s · earlier", subtitleTimingMenuSummary(-2_000L))
    }

    @Test
    fun theRemoteAdjustsWhileVolumeStaysWithTheSystem() {
        assertEquals(SubtitleSyncKeyAction.Earlier, subtitleSyncKeyAction(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(SubtitleSyncKeyAction.Later, subtitleSyncKeyAction(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(SubtitleSyncKeyAction.Replay, subtitleSyncKeyAction(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(SubtitleSyncKeyAction.Reset, subtitleSyncKeyAction(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(SubtitleSyncKeyAction.Done, subtitleSyncKeyAction(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(SubtitleSyncKeyAction.Done, subtitleSyncKeyAction(KeyEvent.KEYCODE_BACK))
        assertEquals(SubtitleSyncKeyAction.TogglePlayback, subtitleSyncKeyAction(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(SubtitleSyncKeyAction.Consume, subtitleSyncKeyAction(KeyEvent.KEYCODE_CHANNEL_UP))
        assertNull(subtitleSyncKeyAction(KeyEvent.KEYCODE_VOLUME_UP))
    }
}
