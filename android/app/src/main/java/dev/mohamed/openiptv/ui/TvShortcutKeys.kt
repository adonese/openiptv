package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

internal fun isTvRootShortcutKey(key: Key): Boolean =
    key == Key.Menu || key == Key.Search || key == Key.Guide || key == Key.Tv

internal fun Modifier.consumeTvRootShortcuts(): Modifier = onPreviewKeyEvent { event ->
    event.type == KeyEventType.KeyDown && isTvRootShortcutKey(event.key)
}

/**
 * Keeps a held activation key from becoming a new click after focus moves into a modal popup.
 *
 * Compose clickables track whether their own node received a down event. A popup created by a long
 * press is a new focus owner, so a later hardware repeat can otherwise look like that node's first
 * down and the eventual release activates its focused action.
 */
internal fun shouldConsumeTvModalActivationCarryOver(
    keyCode: Int,
    action: Int,
    repeatCount: Int,
): Boolean =
    action == NativeKeyEvent.ACTION_DOWN &&
        repeatCount > 0 &&
        isRemoteActivationKey(keyCode)

internal fun Modifier.consumeTvModalEscapingKeys(onBack: (() -> Unit)? = null): Modifier = onPreviewKeyEvent { event ->
    val nativeEvent = event.nativeKeyEvent
    if (nativeEvent.action != NativeKeyEvent.ACTION_DOWN && nativeEvent.action != NativeKeyEvent.ACTION_UP) {
        return@onPreviewKeyEvent false
    }
    if (nativeEvent.keyCode == NativeKeyEvent.KEYCODE_BACK || nativeEvent.keyCode == NativeKeyEvent.KEYCODE_ESCAPE) {
        if (nativeEvent.action == NativeKeyEvent.ACTION_UP) onBack?.invoke()
        return@onPreviewKeyEvent onBack != null
    }
    isTvModalEscapingKey(nativeEvent.keyCode) ||
        shouldConsumeTvModalActivationCarryOver(
            keyCode = nativeEvent.keyCode,
            action = nativeEvent.action,
            repeatCount = nativeEvent.repeatCount,
        )
}

internal fun isDetailsPlayKey(keyCode: Int): Boolean =
    keyCode == NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == NativeKeyEvent.KEYCODE_MEDIA_PLAY

/** Play/Pause on a TV Details page starts its Resume or Play, once per press; null leaves the key alone. */
internal fun Modifier.detailsPlayKey(onPlay: (() -> Unit)?): Modifier = onKeyEvent { event ->
    val nativeEvent = event.nativeKeyEvent
    if (onPlay == null || !isDetailsPlayKey(nativeEvent.keyCode)) return@onKeyEvent false
    if (oneShotTvKeyDisposition(nativeEvent.action, nativeEvent.repeatCount) == OneShotTvKeyDisposition.Invoke) onPlay()
    true
}

internal fun isRemoteActivationKey(keyCode: Int): Boolean = when (keyCode) {
    NativeKeyEvent.KEYCODE_DPAD_CENTER,
    NativeKeyEvent.KEYCODE_ENTER,
    NativeKeyEvent.KEYCODE_NUMPAD_ENTER,
    NativeKeyEvent.KEYCODE_BUTTON_A,
    NativeKeyEvent.KEYCODE_SPACE -> true
    else -> false
}

internal fun isTvModalEscapingKey(keyCode: Int): Boolean = when (keyCode) {
    NativeKeyEvent.KEYCODE_CHANNEL_UP,
    NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
    NativeKeyEvent.KEYCODE_LAST_CHANNEL,
    NativeKeyEvent.KEYCODE_MEDIA_PREVIOUS,
    NativeKeyEvent.KEYCODE_MEDIA_NEXT,
    NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    NativeKeyEvent.KEYCODE_MEDIA_PLAY,
    NativeKeyEvent.KEYCODE_MEDIA_PAUSE,
    NativeKeyEvent.KEYCODE_MEDIA_REWIND,
    NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    NativeKeyEvent.KEYCODE_MEDIA_STOP,
    NativeKeyEvent.KEYCODE_MEDIA_RECORD,
    NativeKeyEvent.KEYCODE_MENU,
    NativeKeyEvent.KEYCODE_SEARCH,
    NativeKeyEvent.KEYCODE_GUIDE,
    NativeKeyEvent.KEYCODE_TV -> true
    else -> false
}
