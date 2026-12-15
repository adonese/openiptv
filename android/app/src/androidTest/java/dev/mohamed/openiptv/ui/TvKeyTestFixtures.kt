package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.ui.input.key.KeyEvent

internal val tvModalEscapingKeyCodes = listOf(
    NativeKeyEvent.KEYCODE_CHANNEL_UP,
    NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
    NativeKeyEvent.KEYCODE_LAST_CHANNEL,
    NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    NativeKeyEvent.KEYCODE_MEDIA_PLAY,
    NativeKeyEvent.KEYCODE_MEDIA_PAUSE,
    NativeKeyEvent.KEYCODE_MEDIA_REWIND,
    NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    NativeKeyEvent.KEYCODE_MEDIA_PREVIOUS,
    NativeKeyEvent.KEYCODE_MEDIA_NEXT,
    NativeKeyEvent.KEYCODE_MEDIA_STOP,
    NativeKeyEvent.KEYCODE_MEDIA_RECORD,
    NativeKeyEvent.KEYCODE_SEARCH,
    NativeKeyEvent.KEYCODE_GUIDE,
    NativeKeyEvent.KEYCODE_TV,
    NativeKeyEvent.KEYCODE_MENU,
)

internal val tvModalDeviceRemoteKeyCodes = listOf(
    NativeKeyEvent.KEYCODE_CHANNEL_UP,
    NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
    NativeKeyEvent.KEYCODE_LAST_CHANNEL,
    NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    NativeKeyEvent.KEYCODE_MEDIA_REWIND,
    NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    NativeKeyEvent.KEYCODE_MENU,
)

internal val tvModalDirectionalDeviceRemoteKeyCodes = listOf(
    NativeKeyEvent.KEYCODE_DPAD_UP,
    NativeKeyEvent.KEYCODE_DPAD_DOWN,
    NativeKeyEvent.KEYCODE_DPAD_LEFT,
    NativeKeyEvent.KEYCODE_DPAD_RIGHT,
)

internal fun nativeKeyEvent(keyCode: Int, action: Int = NativeKeyEvent.ACTION_DOWN): KeyEvent =
    KeyEvent(NativeKeyEvent(action, keyCode))
