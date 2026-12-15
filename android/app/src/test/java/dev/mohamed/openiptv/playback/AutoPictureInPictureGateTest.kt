package dev.mohamed.openiptv.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPictureInPictureGateTest {
    @Test
    fun activePlaybackNormallyEntersPictureInPictureOnUserLeave() {
        val gate = AutoPictureInPictureGate()

        assertTrue(gate.shouldEnterOnUserLeave(hasActivePlayback = true))
    }

    @Test
    fun externalLaunchSuppressesOnlyTheNextUserLeave() {
        val gate = AutoPictureInPictureGate()

        gate.suppressNextUserLeave()

        assertFalse(gate.shouldEnterOnUserLeave(hasActivePlayback = true))
        assertTrue(gate.shouldEnterOnUserLeave(hasActivePlayback = true))
    }

    @Test
    fun failedExternalLaunchCanClearSuppression() {
        val gate = AutoPictureInPictureGate()

        gate.suppressNextUserLeave()
        gate.clearSuppression()

        assertTrue(gate.shouldEnterOnUserLeave(hasActivePlayback = true))
    }

    @Test
    fun inactivePlaybackDoesNotEnterPictureInPicture() {
        val gate = AutoPictureInPictureGate()

        assertFalse(gate.shouldEnterOnUserLeave(hasActivePlayback = false))
    }

    @Test
    fun televisionPlaybackRequiresExplicitPictureInPictureAction() {
        val gate = AutoPictureInPictureGate()

        assertFalse(
            gate.shouldEnterOnUserLeave(
                hasActivePlayback = true,
                automaticEntryAllowed = false,
            ),
        )
    }
}
