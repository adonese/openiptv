package dev.mohamed.openiptv.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester

/** The list owner survives even when its first content-entry target leaves composition. */
@Composable
internal fun UtilityContentEntryFocusEffect(
    listState: LazyListState,
    firstFocusRequester: FocusRequester,
    contentKey: Any,
    hasItems: Boolean,
) {
    val enabled = LocalAppDeviceClass.current.usesSideNavigation
    val signal = LocalContentFocusSignal.current
    var handledSignal by remember { mutableIntStateOf(signal) }
    LaunchedEffect(signal, contentKey) {
        if (!enabled || signal <= 0 || signal == handledSignal) return@LaunchedEffect
        if (hasItems) listState.scrollToItem(0)
        repeat(12) {
            withFrameNanos { }
            if (runCatching { firstFocusRequester.requestFocus() }.getOrDefault(false)) {
                handledSignal = signal
                return@LaunchedEffect
            }
        }
    }
}
