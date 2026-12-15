package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerOverlayFocusPolicyTest {
    @Test
    fun trackPickersReturnToPrimaryPlaybackControl() {
        assertEquals(
            PlayerControlReturnTarget.PRIMARY,
            playerControlReturnTargetAfterOverlay(PlayerOverlayKind.AUDIO_TRACKS),
        )
        assertEquals(
            PlayerControlReturnTarget.PRIMARY,
            playerControlReturnTargetAfterOverlay(PlayerOverlayKind.SUBTITLE_TRACKS),
        )
    }

    @Test
    fun sleepTimerReturnsToItsInvokingAction() {
        assertEquals(
            PlayerControlReturnTarget.SLEEP,
            playerControlReturnTargetAfterOverlay(PlayerOverlayKind.SLEEP_TIMER),
        )
    }
}
