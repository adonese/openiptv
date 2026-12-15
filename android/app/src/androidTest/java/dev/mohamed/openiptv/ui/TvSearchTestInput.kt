package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry

/** Whether TV Search's on-screen keyboard is on screen. */
internal fun ComposeTestRule.tvSearchKeyboardShown(): Boolean =
    onAllNodesWithTag(TvSearchTestTags.Keyboard).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

/**
 * Replaces TV Search's query, typing it on the keyboard as a Bluetooth keyboard would: Delete
 * until the query is empty, then one key per character, all in one burst of key events.
 */
internal fun ComposeTestRule.typeTvSearch(text: String, clearFirst: Boolean = true) {
    val start = TvSearchTestTags.key("a")
    // A TV has no touch screen. Phones and test devices start in touch mode, where keys take no focus.
    InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    waitUntil(15_000L) {
        onAllNodesWithTag(start).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
    onNodeWithTag(start).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
    waitUntilFocused(start)
    onNodeWithTag(start).performKeyInput {
        if (clearFirst) repeat(TV_SEARCH_MAX_QUERY_LENGTH) { pressKey(nativeKeyEvent(NativeKeyEvent.KEYCODE_DEL).key) }
        text.lowercase().forEach { character -> pressKey(nativeKeyEvent(tvSearchKeyCode(character)).key) }
    }
    waitForIdle()
}

private fun tvSearchKeyCode(character: Char): Int = when (character) {
    in 'a'..'z' -> NativeKeyEvent.KEYCODE_A + (character - 'a')
    in '0'..'9' -> NativeKeyEvent.KEYCODE_0 + (character - '0')
    ' ' -> NativeKeyEvent.KEYCODE_SPACE
    '-' -> NativeKeyEvent.KEYCODE_MINUS
    '.' -> NativeKeyEvent.KEYCODE_PERIOD
    '\'' -> NativeKeyEvent.KEYCODE_APOSTROPHE
    else -> error("No TV Search key types '$character'")
}
