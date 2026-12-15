package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MultiViewFocusUiTest {
    @get:Rule val compose = createComposeRule()
    private val specs = listOf("First tile", "Second tile").mapIndexed { index, title ->
        PlaybackSpec(mediaId = "focus-tile-$index", title = title, uri = "file:///dev/null", isOneOff = true)
    }

    @Test fun eachMultiviewTileHasOneKeyboardStopAndWorkingActivation() {
        show()
        compose.waitUntilFocused(hasContentDescription(specs.first().title))
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_TAB, compose)
        compose.onNodeWithContentDescription(specs.last().title).assertIsFocused()
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithContentDescription(specs.last().title).assert(isSelected())
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_TAB, compose)
        compose.onNodeWithContentDescription("Close").assertIsFocused()
    }

    @Test fun remoteMovesToAndActivatesTheNextAudioTile() {
        show()
        compose.waitUntilFocused(hasContentDescription(specs.first().title))
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithContentDescription(specs.last().title).assertIsFocused()
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithContentDescription(specs.last().title).assert(isSelected())
        captureUiUxScreen("multiview-audio-focus")
    }

    @Test fun largeTextMultiviewKeepsCloseVisibleAndUsable() {
        val closes = AtomicInteger()
        show(fontScale = 2f, onClose = { closes.incrementAndGet() })
        compose.waitUntilFocused(hasContentDescription(specs.first().title))
        val node = compose.onNodeWithContentDescription("Close").assertIsDisplayed().fetchSemanticsNode()
        captureUiUxScreen("multiview-large-text-before-focus")
        assertEquals("Close must not be horizontally clipped", node.size.width.toFloat(), node.boundsInRoot.width, 1f)
        assertEquals("Close must not be vertically clipped", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        val viewport = compose.onNodeWithTag(PlayerTestTags.MultiViewRoot).fetchSemanticsNode().boundsInRoot
        assertTrue("Close must remain within the multiview viewport",
            node.boundsInRoot.left >= viewport.left && node.boundsInRoot.right <= viewport.right &&
                node.boundsInRoot.top >= viewport.top && node.boundsInRoot.bottom <= viewport.bottom)
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithContentDescription("Close").assertIsFocused()
        captureUiUxScreen("multiview-large-text")
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(1, closes.get())
    }

    private fun show(fontScale: Float = 1f, onClose: () -> Unit = {}) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val mode = LocalInputModeManager.current
                LaunchedEffect(Unit) { mode.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f, fontScale)) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(640.dp).height(360.dp)) {
                        MultiViewScreen(specs, onClose, SubtitleSize.SYSTEM)
                    }
                }
            }
        }
    }
}
