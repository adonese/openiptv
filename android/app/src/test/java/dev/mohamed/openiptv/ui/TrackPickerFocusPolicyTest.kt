package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackPickerFocusPolicyTest {
    @Test
    fun selectedAudioTrackIndexFollowsHeadingAndDefaultRows() {
        val keys = List(30) { "0:$it" }
        // Automatic, then tracks (no heading without online results): the 25th track is item 25.
        assertEquals(25, trackPickerInitialItemIndex(0, emptyList(), null, keys, "0:24"))
        assertEquals(1, trackPickerInitialItemIndex(0, emptyList(), null, keys, "0:0"))
    }

    @Test
    fun defaultRowIsTheTargetWhenNoTrackIsSelected() {
        assertEquals(0, trackPickerInitialItemIndex(0, emptyList(), null, listOf("0:0"), null))
        assertEquals(0, trackPickerInitialItemIndex(0, emptyList(), null, emptyList(), null))
        assertEquals(0, trackPickerInitialItemIndex(0, emptyList(), null, listOf("0:0"), "missing"))
        // Below online results the embedded heading comes first.
        assertEquals(5, trackPickerInitialItemIndex(0, listOf("a", "b", "c"), null, listOf("0:0"), null))
    }

    @Test
    fun onlineResultsAndLeadingRowsPrecedeEmbeddedTracks() {
        val online = listOf("a", "b", "c")
        // Two settings rows and the search controls, then the results heading.
        assertEquals(5, trackPickerInitialItemIndex(3, online, "b", listOf("0:0"), null))
        // Results heading + 3 results + embedded heading + Off precede the first track.
        assertEquals(9, trackPickerInitialItemIndex(3, online, null, listOf("0:0", "0:1"), "0:0"))
    }

    @Test
    fun navigationAndActivationKeysCountAsAnEarlyRemoteMove() {
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_UP,
            NativeKeyEvent.KEYCODE_DPAD_DOWN,
            NativeKeyEvent.KEYCODE_DPAD_LEFT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_DPAD_CENTER,
            NativeKeyEvent.KEYCODE_ENTER,
            NativeKeyEvent.KEYCODE_TAB,
        ).forEach { assertTrue("key $it", isTrackPickerUserFocusKey(it)) }
    }

    @Test
    fun mediaShortcutAndBackKeysDoNotCancelInitialFocus() {
        listOf(
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_BACK,
        ).forEach { assertFalse("key $it", isTrackPickerUserFocusKey(it)) }
    }

    @Test
    fun anEarlyRemoteKeySettlesInitialFocusBeforePlacement() {
        val focus = TrackPickerInitialFocus()
        focus.onKeyDown(NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        assertFalse(focus.settled)
        focus.onKeyDown(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue(focus.settled)
    }
}
