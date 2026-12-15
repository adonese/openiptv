package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalFocusManager

@Composable
internal fun Modifier.tvSliderVerticalDpadNavigation(): Modifier {
    if (!LocalAppDeviceClass.current.isTelevision) return this
    val focusManager = LocalFocusManager.current
    return onPreviewKeyEvent { event ->
        val nativeEvent = event.nativeKeyEvent
        val direction = tvSliderVerticalFocusDirection(nativeEvent.keyCode) ?: return@onPreviewKeyEvent false
        when (nativeEvent.action) {
            NativeKeyEvent.ACTION_DOWN -> {
                focusManager.moveFocus(direction)
                true
            }
            NativeKeyEvent.ACTION_UP -> true
            else -> false
        }
    }
}

internal fun tvSliderVerticalFocusDirection(keyCode: Int): FocusDirection? = when (keyCode) {
    NativeKeyEvent.KEYCODE_DPAD_UP -> FocusDirection.Up
    NativeKeyEvent.KEYCODE_DPAD_DOWN -> FocusDirection.Down
    else -> null
}
