package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerControlsVisibilityPolicyTest {
    @Test
    fun playingVideoNormallySchedulesChromeAutoHide() {
        assertTrue(
            shouldAutoHidePlayerControls(
                controlsVisible = true,
                isPlaying = true,
                inPictureInPicture = false,
                accessibilityServicesEnabled = false,
            ),
        )
    }

    @Test
    fun accessibilityServicesPinPlaybackControls() {
        assertFalse(
            shouldAutoHidePlayerControls(
                controlsVisible = true,
                isPlaying = true,
                inPictureInPicture = false,
                accessibilityServicesEnabled = true,
            ),
        )
    }

    @Test
    fun pausedHiddenAndPictureInPictureChromeNeverSchedulesAutoHide() {
        assertFalse(shouldAutoHidePlayerControls(true, false, false, false))
        assertFalse(shouldAutoHidePlayerControls(false, true, false, false))
        assertFalse(shouldAutoHidePlayerControls(true, true, true, false))
    }

    @Test
    fun openOptionsOrTrackDialogPausesChromeAutoHide() {
        assertFalse(
            shouldAutoHidePlayerControls(
                controlsVisible = true,
                isPlaying = true,
                inPictureInPicture = false,
                accessibilityServicesEnabled = false,
                chromeOverlayOpen = true,
            ),
        )
        assertTrue(
            shouldAutoHidePlayerControls(
                controlsVisible = true,
                isPlaying = true,
                inPictureInPicture = false,
                accessibilityServicesEnabled = false,
                chromeOverlayOpen = false,
            ),
        )
    }

    @Test
    fun backAndEscapeHideVisibleControlsBeforeClosingPlayback() {
        listOf(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.KEYCODE_ESCAPE).forEach { keyCode ->
            assertTrue(isPlayerBackKeyEvent(keyCode, NativeKeyEvent.ACTION_DOWN))
            assertTrue(isPlayerBackKeyEvent(keyCode, NativeKeyEvent.ACTION_UP))
        }
        assertEquals(
            PlayerBackAction.HideControls,
            playerBackAction(
                controlsVisible = true,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = false,
            ),
        )
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = false,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = false,
            ),
        )
    }

    @Test
    fun playerBackPolicyIgnoresOtherKeysAndUnsupportedActions() {
        assertFalse(isPlayerBackKeyEvent(NativeKeyEvent.KEYCODE_MENU, NativeKeyEvent.ACTION_UP))
        assertFalse(isPlayerBackKeyEvent(NativeKeyEvent.KEYCODE_BACK, action = -1))
    }

    @Test
    fun phonePipAndBlockingPlayerLayersCloseWithoutHidingControls() {
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = true,
                isTelevision = false,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = false,
            ),
        )
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = true,
                isTelevision = true,
                inPictureInPicture = true,
                chromeModalVisible = false,
                bufferingRetryVisible = false,
            ),
        )
        assertEquals(
            PlayerBackAction.ClosePlayback,
            playerBackAction(
                controlsVisible = true,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = false,
                bufferingRetryVisible = true,
            ),
        )
        assertEquals(
            PlayerBackAction.DeferToModal,
            playerBackAction(
                controlsVisible = true,
                isTelevision = true,
                inPictureInPicture = false,
                chromeModalVisible = true,
                bufferingRetryVisible = false,
            ),
        )
    }

    @Test
    fun playerControlLongPressOnlyConsumesHeldActivationSequence() {
        assertEquals(
            PlayerControlLongPressKeyAction.StartPress,
            playerControlLongPressKeyAction(
                NativeKeyEvent.KEYCODE_DPAD_CENTER,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 0,
                longPressConsumed = false,
            ),
        )
        assertEquals(
            PlayerControlLongPressKeyAction.ShowHelp,
            playerControlLongPressKeyAction(
                NativeKeyEvent.KEYCODE_DPAD_CENTER,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 1,
                longPressConsumed = false,
            ),
        )
        assertEquals(
            PlayerControlLongPressKeyAction.Consume,
            playerControlLongPressKeyAction(
                NativeKeyEvent.KEYCODE_ENTER,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 2,
                longPressConsumed = true,
            ),
        )
        assertEquals(
            PlayerControlLongPressKeyAction.FinishLongPress,
            playerControlLongPressKeyAction(
                NativeKeyEvent.KEYCODE_DPAD_CENTER,
                NativeKeyEvent.ACTION_UP,
                repeatCount = 0,
                longPressConsumed = true,
            ),
        )
    }

    @Test
    fun playerControlLongPressLeavesShortAndUnrelatedKeysAlone() {
        assertEquals(
            PlayerControlLongPressKeyAction.PassThrough,
            playerControlLongPressKeyAction(
                NativeKeyEvent.KEYCODE_DPAD_CENTER,
                NativeKeyEvent.ACTION_UP,
                repeatCount = 0,
                longPressConsumed = false,
            ),
        )
        assertEquals(
            PlayerControlLongPressKeyAction.PassThrough,
            playerControlLongPressKeyAction(
                NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 4,
                longPressConsumed = false,
            ),
        )
    }

    @Test
    fun contextualPlayerHelpExplainsActionsWithoutRemoteCoaching() {
        assertEquals("Subtitles", playerControlHelpMessage("Subtitles"))
        assertEquals("Choose where playback resumes", playerControlHelpMessage("Playback position"))
        assertEquals("Return to browsing", playerControlHelpMessage("Close player"))
        assertEquals("Catch up with the live broadcast", playerControlHelpMessage("Go live"))
        listOf("OK", "D-pad", "Left", "Right", "Up moves", "Down moves", "Back hides").forEach { coaching ->
            assertFalse(playerControlHelpMessage("Playback position").contains(coaching, ignoreCase = true))
        }
    }

    @Test
    fun focusedTimelineUsesPredictableRemoteSeekSteps() {
        assertEquals(
            PlayerSeekSliderKeyAction.SeekBack,
            playerSeekSliderKeyAction(NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.ACTION_DOWN),
        )
        assertEquals(
            PlayerSeekSliderKeyAction.SeekForward,
            playerSeekSliderKeyAction(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_DOWN),
        )
        assertEquals(
            PlayerSeekSliderKeyAction.Consume,
            playerSeekSliderKeyAction(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.ACTION_UP),
        )
        assertEquals(
            PlayerSeekSliderKeyAction.PassThrough,
            playerSeekSliderKeyAction(NativeKeyEvent.KEYCODE_DPAD_UP, NativeKeyEvent.ACTION_DOWN),
        )
    }

    @Test
    fun playbackSurfaceAndNextEpisodeKeepDirectSeekOutsideExplicitControlNavigation() {
        assertTrue(
            shouldHandlePlayerSeekDirectly(
                controlsNavigationActive = false,
                segmentActionFocused = false,
                pendingSeek = false,
            ),
        )
        assertTrue(
            shouldHandlePlayerSeekDirectly(
                controlsNavigationActive = true,
                segmentActionFocused = true,
                pendingSeek = false,
            ),
        )
        assertTrue(
            shouldHandlePlayerSeekDirectly(
                controlsNavigationActive = true,
                segmentActionFocused = false,
                pendingSeek = true,
            ),
        )
        assertFalse(
            shouldHandlePlayerSeekDirectly(
                controlsNavigationActive = true,
                segmentActionFocused = false,
                pendingSeek = false,
            ),
        )
    }
}
