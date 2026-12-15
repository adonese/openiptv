package dev.mohamed.openiptv.ui

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.playback.PlaybackCapabilities
import dev.mohamed.openiptv.playback.PlaybackTimelineKind
import dev.mohamed.openiptv.subtitle.Media3SubtitleParser
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun bufferingWithPlaybackRequestedOffersPauseInsteadOfAnotherPlay() {
        val toggles = AtomicInteger()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isPlaying = false,
            playbackState = Player.STATE_BUFFERING,
            playWhenReady = true,
            onToggle = { toggles.incrementAndGet() },
        )

        compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
            .assertContentDescriptionEquals("Pause")
            .performClick()
        assertEquals(1, toggles.get())
    }

    @Test
    fun completedMediaOffersPlayEvenWhenItsLastIntentWasPlaying() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Phone,
            isLive = false,
            isPlaying = false,
            playbackState = Player.STATE_ENDED,
            playWhenReady = true,
        )

        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertContentDescriptionEquals("Play")
    }

    @Test
    fun passivePlayerViewConfigurationDisablesNativeFocusAndClickHandling() {
        lateinit var view: PlayerView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            view = PlayerView(ApplicationProvider.getApplicationContext())

            view.configurePassivePlaybackSurface(
                attachedPlayer = null,
                subtitleSize = SubtitleSize.SYSTEM,
            )

            assertFalse(view.useController)
            assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FIT, view.resizeMode)
            assertFalse(view.isFocusable)
            assertFalse(view.isFocusableInTouchMode)
            assertFalse(view.isClickable)
            assertFalse(view.isLongClickable)
            assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, view.descendantFocusability)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, view.importantForAccessibility)
            assertTrue(view.layoutParams is FrameLayout.LayoutParams)
        }
    }

    @Test
    fun subtitlePlaybackAndroidViewMeasuresWithMarginLayoutParams() {
        lateinit var playbackView: SubtitlePlaybackView
        compose.setContent {
            AndroidView(
                factory = { context ->
                    SubtitlePlaybackView(context).also {
                        playbackView = it
                        it.configure(attachedPlayer = null, subtitleSize = SubtitleSize.SYSTEM)
                    }
                },
                modifier = Modifier.size(320.dp).testTag("subtitle-playback-android-view"),
            )
        }

        compose.onNodeWithTag("subtitle-playback-android-view").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(playbackView.layoutParams is ViewGroup.MarginLayoutParams)
            assertTrue(playbackView.playerView.layoutParams is FrameLayout.LayoutParams)
        }
    }

    @Test
    fun playbackErrorDialogKeepsRemoteActionsInsideModal() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(retryCount, closeCount)

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorRetry)
                .fetchSemanticsNodes()
                .any { it.config.getOrNull(SemanticsProperties.Focused) == true }
        }
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsFocused()

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        assertEquals(0, retryCount.get())
        assertEquals(0, closeCount.get())

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        assertEquals(1, retryCount.get())
        assertEquals(0, closeCount.get())

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.ACTION_DOWN))
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, NativeKeyEvent.ACTION_UP))
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        assertEquals(1, retryCount.get())
        assertEquals(0, closeCount.get())

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        assertEquals(1, retryCount.get())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun playbackErrorDialogRtlRemoteTraversalFollowsVisibleActions() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(retryCount, closeCount, layoutDirection = LayoutDirection.Rtl)
        compose.waitUntilFocused(PlayerTestTags.PlaybackErrorRetry)

        val retryBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).fetchSemanticsNode().boundsInRoot
        val closeBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).fetchSemanticsNode().boundsInRoot
        assertTrue("RTL places Close to the right of Retry", closeBounds.left > retryBounds.right)

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        assertEquals(0, retryCount.get())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun playbackErrorDialogKeyboardTraversalVisitsEachActionOnce() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(retryCount, closeCount)
        compose.waitUntilFocused(PlayerTestTags.PlaybackErrorRetry)

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_TAB, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_TAB, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsFocused()

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_TAB, NativeKeyEvent.ACTION_DOWN, metaState = NativeKeyEvent.META_SHIFT_ON))
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_TAB, NativeKeyEvent.ACTION_UP, metaState = NativeKeyEvent.META_SHIFT_ON))
        compose.waitForIdle()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_ENTER, compose)

        assertEquals(0, retryCount.get())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun playbackErrorDialogHandlesAndroidBackDispatcher() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(retryCount, closeCount)

        pressBack()
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).assertIsDisplayed()
        assertEquals(0, retryCount.get())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun playbackErrorDialogReportsRouteModalActiveWhileVisible() {
        val routeModalActive = AtomicReference(false)
        val visible = mutableStateOf(true)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalRouteModalActive provides { active -> routeModalActive.set(active) }) {
                    if (visible.value) {
                        PlaybackErrorDialog(
                            error = PlaybackException("Source error", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
                            onRetry = {},
                            onClose = {},
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        assertTrue(routeModalActive.get())

        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()

        assertFalse(routeModalActive.get())
    }

    @Test
    fun playbackErrorDialogBoundsLongProviderErrors() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        val longProviderError = (1..80).joinToString(
            separator = " ",
            prefix = "Source failed while opening provider stream ",
        ) { index -> "diagnostic-$index=https://user:secret@provider.example.test/live/$index.ts" }
        showPlaybackErrorDialog(
            retryCount = retryCount,
            closeCount = closeCount,
            errorMessage = longProviderError,
            containerWidth = 520.dp,
            containerHeight = 360.dp,
        )

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorTitle, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorMessage, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorGuidance, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsDisplayed().performClick()
        compose.waitForIdle()

        val modalBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .fetchSemanticsNode()
            .boundsInRoot
        val retryBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .fetchSemanticsNode()
            .boundsInRoot
        val messageBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorMessage, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot

        assertTrue("Long provider errors should be capped before the action row", messageBounds.bottom < retryBounds.top)
        assertTrue("Retry should stay inside the compact modal", retryBounds.bottom <= modalBounds.bottom)
        assertEquals(1, retryCount.get())
        assertEquals(0, closeCount.get())
    }

    @Test
    fun playbackErrorDialogLargeTextKeepsActionsVisibleAndGuidanceScrollable() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(
            retryCount = retryCount,
            closeCount = closeCount,
            errorMessage = "Source error: Response code: 458",
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            containerWidth = 520.dp,
            containerHeight = 360.dp,
            fontScale = 2f,
        )

        val modalBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).getUnclippedBoundsInRoot()
        listOf(PlayerTestTags.PlaybackErrorClose, PlayerTestTags.PlaybackErrorRetry).forEach { tag ->
            compose.onNodeWithTag(tag).assertIsDisplayed()
            val actionBounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue("$tag keeps a usable target at 200% text", actionBounds.bottom - actionBounds.top >= 48.dp)
            assertTrue("$tag stays within the modal", actionBounds.bottom <= modalBounds.bottom)
        }
        compose.waitUntilFocused(PlayerTestTags.PlaybackErrorRetry)
        val messageTopBeforeScroll = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorMessage, useUnmergedTree = true)
            .getUnclippedBoundsInRoot().top
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        val messageTopAfterScroll = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorMessage, useUnmergedTree = true)
            .getUnclippedBoundsInRoot().top
        assertTrue("D-pad Down scrolls the recovery text", messageTopAfterScroll < messageTopBeforeScroll)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorGuidance, useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).performClick()

        assertEquals(1, retryCount.get())
        assertEquals(0, closeCount.get())
    }

    @Test
    fun playbackErrorDialogNarrowLargeTextWrapsActionsInsideModal() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(
            retryCount = retryCount,
            closeCount = closeCount,
            containerWidth = 320.dp,
            containerHeight = 360.dp,
            fontScale = 2f,
        )

        val modalBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).getUnclippedBoundsInRoot()
        listOf(PlayerTestTags.PlaybackErrorClose, PlayerTestTags.PlaybackErrorRetry).forEach { tag ->
            compose.onNodeWithTag(tag).assertIsDisplayed()
            val actionBounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue("$tag keeps a usable target at 200% text", actionBounds.bottom - actionBounds.top >= 48.dp)
            assertTrue("$tag stays inside the modal horizontally", actionBounds.left >= modalBounds.left && actionBounds.right <= modalBounds.right)
            assertTrue("$tag stays inside the modal vertically", actionBounds.top >= modalBounds.top && actionBounds.bottom <= modalBounds.bottom)
        }
        val closeBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).getUnclippedBoundsInRoot()
        val retryBounds = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).getUnclippedBoundsInRoot()
        assertTrue("Narrow actions wrap onto separate rows", closeBounds.bottom <= retryBounds.top)
        compose.waitUntilFocused(PlayerTestTags.PlaybackErrorRetry)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsFocused()
        val messageTop = compose.onNodeWithTag(PlayerTestTags.PlaybackErrorMessage, useUnmergedTree = true)
            .getUnclippedBoundsInRoot().top
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        assertTrue("Down at the last wrapped action scrolls the recovery text",
            compose.onNodeWithTag(PlayerTestTags.PlaybackErrorMessage, useUnmergedTree = true)
                .getUnclippedBoundsInRoot().top < messageTop)
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorClose).performClick()

        assertEquals(0, retryCount.get())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun playbackErrorDialogExplainsHttp458StreamLimitInPlainWords() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(
            retryCount = retryCount,
            closeCount = closeCount,
            errorMessage = "Source error: Response code: 458",
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )

        compose.onNodeWithText("Too many streams at once").assertIsDisplayed()
        compose.onNodeWithText(
            "Your provider allows only so many streams at a time, and they are in use.",
        ).assertIsDisplayed()
        compose.onNodeWithText("Stop watching on other devices, wait a minute, then try again.").assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorDetail, useUnmergedTree = true).assertTextEquals("HTTP 458")
    }

    @Test
    fun playbackErrorDialogIgnoresChannelKeys() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        showPlaybackErrorDialog(retryCount, closeCount)

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_CHANNEL_UP))
        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_CHANNEL_DOWN))
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).assertIsDisplayed()
        assertEquals(0, retryCount.get())
        assertEquals(0, closeCount.get())
    }

    @Test
    fun playbackErrorDialogConsumesEscapingHardwareKeys() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        showPlaybackErrorDialog(retryCount, closeCount, bubbledKeyCount)

        listOf(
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
        ).forEach { keyCode ->
            compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal)
                .performKeyPress(nativeKey(keyCode))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).assertIsDisplayed()
        assertEquals(0, retryCount.get())
        assertEquals(0, closeCount.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvModalEscapingKeyModifierConsumesPlayerAndNavigationKeys() {
        val bubbledKeyCount = AtomicInteger()
        val backCount = AtomicInteger()
        showModalKeyConsumer(bubbledKeyCount, backCount)

        listOf(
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
        ).forEach { keyCode ->
            compose.onNodeWithTag(ModalKeyConsumerTag)
                .performKeyPress(nativeKey(keyCode))
        }
        compose.onNodeWithTag(ModalKeyConsumerTag)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, backCount.get())

        compose.onNodeWithTag(ModalKeyConsumerTag)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, backCount.get())

        compose.onNodeWithTag(ModalKeyConsumerTag)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_ESCAPE, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, backCount.get())

        compose.onNodeWithTag(ModalKeyConsumerTag)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_ESCAPE, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        assertEquals(0, bubbledKeyCount.get())
        assertEquals(2, backCount.get())
    }

    @Test
    fun multiViewScreenContainsRemoteActions() {
        val closeCount = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.onKeyEvent {
                    if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                        bubbledKeyCount.incrementAndGet()
                    }
                    false
                }) {
                    KeepScreenOnForTest()
                    MultiViewScreen(
                        specs = emptyList(),
                        onClose = { closeCount.incrementAndGet() },
                        subtitleSize = SubtitleSize.SYSTEM,
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.MultiViewRoot).assertIsDisplayed()
        listOf(
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_MEDIA_NEXT,
        ).forEach { keyCode ->
            compose.onNodeWithTag(PlayerTestTags.MultiViewRoot)
                .performKeyPress(nativeKey(keyCode))
        }
        compose.onNodeWithTag(PlayerTestTags.MultiViewRoot)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        assertEquals(0, closeCount.get())
        assertEquals(0, bubbledKeyCount.get())

        compose.onNodeWithTag(PlayerTestTags.MultiViewRoot)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        assertEquals(1, closeCount.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun playbackErrorDialogContainsDeviceRemoteActions() {
        val retryCount = AtomicInteger()
        val closeCount = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()
        showPlaybackErrorDialog(retryCount, closeCount, bubbledKeyCount)

        compose.waitUntilFocused(PlayerTestTags.PlaybackErrorRetry)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        // Native key injection needs the dialog window's exported action-container focus, not just
        // an idle Compose tree. Keep a single activation after that prerequisite.
        val retryReady = device.wait(Until.hasObject(By.focused(true).hasDescendant(By.text("Retry"))), 5_000L)
        captureUiUxScreen("playback-error-native-retry-ready")
        captureUiUxInputRouting("playback-error-native-retry-ready")
        assertTrue("The native Retry action must own focus", retryReady == true)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntil(timeoutMillis = 5_000L) { retryCount.get() == 1 }

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).assertIsDisplayed()
        assertEquals(1, retryCount.get())
        assertEquals(0, closeCount.get())
        assertEquals(0, bubbledKeyCount.get())

        listOf(
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
            NativeKeyEvent.KEYCODE_LAST_CHANNEL,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY,
            NativeKeyEvent.KEYCODE_MEDIA_PAUSE,
            NativeKeyEvent.KEYCODE_MEDIA_REWIND,
            NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            NativeKeyEvent.KEYCODE_MENU,
        ).forEach { keyCode ->
            remote.pressKey(keyCode, compose)
        }

        compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).assertIsDisplayed()
        assertEquals(1, retryCount.get())
        assertEquals(0, closeCount.get())
        assertEquals(0, bubbledKeyCount.get())

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.waitUntilFocused(PlayerTestTags.PlaybackErrorClose)
        val closeReady = device.wait(Until.hasObject(By.focused(true).hasDescendant(By.text("Close"))), 5_000L)
        captureUiUxScreen("playback-error-native-close-ready")
        captureUiUxInputRouting("playback-error-native-close-ready")
        assertTrue("The native Close action must own focus", closeReady == true)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntil(timeoutMillis = 5_000L) { closeCount.get() == 1 }

        assertEquals(1, retryCount.get())
        assertEquals(1, closeCount.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun sleepTimerMenuFocusesFirstOptionAndContainsShortcutKeys() {
        val bubbledKeyCount = AtomicInteger()
        val dismissedCount = AtomicInteger()
        compose.setContent {
            val expanded = remember { mutableStateOf(true) }
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.onKeyEvent {
                    if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                        bubbledKeyCount.incrementAndGet()
                    }
                    false
                }) {
                    SleepTimerMenu(
                        expanded = expanded.value,
                        sleepDeadline = 0L,
                        onSetDeadline = {},
                        onCancelDeadline = {},
                        onDismiss = {
                            dismissedCount.incrementAndGet()
                            expanded.value = false
                        },
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.SleepTimerFirstOption)
            .assertIsDisplayed()
            .assertIsFocused()
        listOf(
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
        ).forEach { keyCode ->
            compose.onNodeWithTag(PlayerTestTags.SleepTimerFirstOption)
                .performKeyPress(nativeKey(keyCode))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.SleepTimerMenu).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, dismissedCount.get())

        compose.onNodeWithTag(PlayerTestTags.SleepTimerFirstOption)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.SleepTimerMenu).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, dismissedCount.get())

        compose.onNodeWithTag(PlayerTestTags.SleepTimerFirstOption)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        compose.onAllNodesWithTag(PlayerTestTags.SleepTimerMenu).assertCountEquals(0)
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, dismissedCount.get())
    }

    @Test
    fun sleepTimerMenuDeviceBackDismissesOnlyTheMenu() {
        val remote = DeviceRemote.create()
        val bubbledKeyCount = AtomicInteger()
        val dismissedCount = AtomicInteger()
        compose.setContent {
            val expanded = remember { mutableStateOf(true) }
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.onKeyEvent {
                    if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                        bubbledKeyCount.incrementAndGet()
                    }
                    false
                }) {
                    SleepTimerMenu(
                        expanded = expanded.value,
                        sleepDeadline = 0L,
                        onSetDeadline = {},
                        onCancelDeadline = {},
                        onDismiss = {
                            dismissedCount.incrementAndGet()
                            expanded.value = false
                        },
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.SleepTimerMenu).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onAllNodesWithTag(PlayerTestTags.SleepTimerMenu).assertCountEquals(0)
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, dismissedCount.get())
    }

    @Test
    fun trackPickerDialogFocusesDefaultOptionAndContainsShortcutKeys() {
        val bubbledKeyCount = AtomicInteger()
        val dismissedCount = AtomicInteger()
        val defaultCount = AtomicInteger()
        compose.setContent {
            val visible = remember { mutableStateOf(true) }
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.onKeyEvent {
                    if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                        bubbledKeyCount.incrementAndGet()
                    }
                    false
                }) {
                    if (visible.value) {
                        TrackPickerDialogContent(
                            title = "Audio track",
                            defaultLabel = "Automatic",
                            options = listOf(
                                TrackPickerUiOption(
                                    key = "0:0",
                                    label = "English",
                                    selected = false,
                                    enabled = true,
                                    onClick = {},
                                ),
                            ),
                            onDefault = {
                                defaultCount.incrementAndGet()
                                visible.value = false
                            },
                            onDismiss = {
                                dismissedCount.incrementAndGet()
                                visible.value = false
                            },
                        )
                    }
                }
            }
        }

        compose.waitUntilFocused(PlayerTestTags.TrackPickerDefaultOption)
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption)
            .assertIsDisplayed()
            .assertIsFocused()
        listOf(
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
        ).forEach { keyCode ->
            compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption)
                .performKeyPress(nativeKey(keyCode))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, dismissedCount.get())
        assertEquals(0, defaultCount.get())

        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()

        compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(0, dismissedCount.get())
        assertEquals(0, defaultCount.get())

        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        compose.onAllNodesWithTag(PlayerTestTags.TrackPickerDialog).assertCountEquals(0)
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, dismissedCount.get())
        assertEquals(0, defaultCount.get())
    }

    @Test
    fun trackPickerDialogDeviceBackDismissesWithoutSelectingDefault() {
        val remote = DeviceRemote.create()
        val bubbledKeyCount = AtomicInteger()
        val dismissedCount = AtomicInteger()
        val defaultCount = AtomicInteger()
        compose.setContent {
            val visible = remember { mutableStateOf(true) }
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.onKeyEvent {
                    if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                        bubbledKeyCount.incrementAndGet()
                    }
                    false
                }) {
                    if (visible.value) {
                        TrackPickerDialogContent(
                            title = "Audio track",
                            defaultLabel = "Automatic",
                            options = listOf(
                                TrackPickerUiOption(
                                    key = "0:0",
                                    label = "English",
                                    selected = false,
                                    enabled = true,
                                    onClick = {},
                                ),
                            ),
                            onDefault = {
                                defaultCount.incrementAndGet()
                                visible.value = false
                            },
                            onDismiss = {
                                dismissedCount.incrementAndGet()
                                visible.value = false
                            },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onAllNodesWithTag(PlayerTestTags.TrackPickerDialog).assertCountEquals(0)
        assertEquals(0, bubbledKeyCount.get())
        assertEquals(1, dismissedCount.get())
        assertEquals(0, defaultCount.get())
    }

    @Test
    fun subtitlePickerChangesSavedSizeWithoutClosingTheDialog() {
        val selectedSize = mutableStateOf(SubtitleSize.SYSTEM)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    TrackPickerDialogContent(
                        title = "Subtitles",
                        defaultLabel = "Off",
                        options = listOf(
                            TrackPickerUiOption(
                                key = "0:0",
                                label = "English",
                                selected = true,
                                enabled = true,
                                onClick = {},
                            ),
                        ),
                        subtitleSize = selectedSize.value,
                        onSubtitleSizeChange = { selectedSize.value = it },
                        onDefault = {},
                        onDismiss = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Appearance")).performClick()
        compose.onNodeWithTag(SettingsTestTags.enumRow("Subtitle size")).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.enumOption("Subtitle size", SubtitleSize.LARGE.label))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertEquals(SubtitleSize.LARGE, selectedSize.value)
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Tracks")).performClick()
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:0")).assertIsSelected()
    }

    @Test
    fun tvSubtitlePickerFocusesAndChangesAppearanceWithoutClosing() {
        val selectedStyle = mutableStateOf(SubtitleStyle.CLEAN)
        val remote = DeviceRemote.create()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    TrackPickerDialogContent(
                        title = "Subtitles",
                        defaultLabel = "Off",
                        options = listOf(
                            TrackPickerUiOption(
                                key = "0:0",
                                label = "English",
                                selected = true,
                                enabled = true,
                                onClick = {},
                            ),
                        ),
                        subtitleSize = SubtitleSize.SYSTEM,
                        onSubtitleSizeChange = {},
                        subtitleStyle = selectedStyle.value,
                        onSubtitleStyleChange = { selectedStyle.value = it },
                        onDefault = {},
                        onDismiss = {},
                    )
                }
            }
        }

        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:0"))
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Tracks")).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Appearance")).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(
            SettingsTestTags.enumOption("Subtitle appearance", SubtitleStyle.CLEAN.label),
        ).assertIsDisplayed().assertIsFocused().assertIsSelected()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)

        compose.onNodeWithTag(
            SettingsTestTags.enumOption("Subtitle appearance", SubtitleStyle.OUTLINE.label),
        ).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        assertEquals(SubtitleStyle.OUTLINE, selectedStyle.value)
        compose.onNodeWithTag(
            SettingsTestTags.enumOption("Subtitle appearance", SubtitleStyle.OUTLINE.label),
        ).assertIsFocused().assertIsSelected()
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertIsDisplayed()
    }

    @Test
    fun tvSubtitleTranslateKeepsRemoteFocusThroughTheTranslation() {
        val remote = DeviceRemote.create()
        val english = SubtitleDownloadArtifact(
            resultId = "2640373:2714667", fileId = 2714667L, language = "en", label = "en · Ozark.S01E03",
            format = SubtitleFormat.SRT, localFile = File("opensubtitles-2714667.srt"), text = "",
        )
        val arabic = english.copy(
            resultId = "translation:0123456789abcdef0123456789abcdef", language = "ar",
            label = "ar · Translated from English",
        )
        fun applied(artifact: SubtitleDownloadArtifact) = OnlineSubtitleUiState(
            mediaId = "1:episode:89846", query = "Ozark", activeResultId = artifact.resultId,
            activeArtifact = artifact, parsedSubtitle = Media3SubtitleParser.parse(SRT_ONE_CUE.toByteArray(), SubtitleFormat.SRT),
            translationAvailable = true,
        )
        val state = mutableStateOf(applied(english))
        val translations = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    TrackPickerDialogContent(
                        title = "Subtitles", defaultLabel = "Off", options = emptyList(),
                        onlineSubtitles = state.value, onlineSearchAvailable = true,
                        subtitleTranslationLanguages = listOf(SubtitleLanguage.ARABIC),
                        onTranslate = {
                            translations.incrementAndGet()
                            state.value = state.value.copy(
                                translation = SubtitleTranslationUiState(SubtitleLanguage.ARABIC, english.resultId),
                            )
                        },
                        onDefault = {}, onDismiss = {},
                    )
                }
            }
        }
        compose.waitUntilFocused(PlayerTestTags.onlineSubtitleResult(english.resultId))
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(PlayerTestTags.SubtitleTranslate).assertIsFocused()
        compose.onNodeWithText("Translate to Arabic").assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertEquals(1, translations.get()) }
        compose.onNodeWithText("Translating to Arabic…").assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.SubtitleTranslateProgress).assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(
                translation = state.value.translation?.copy(translatedBatches = 3, totalBatches = 15),
            )
        }
        compose.onNodeWithText("Translating to Arabic… 3 of 15").assertIsDisplayed()
        // Pressing again while it runs neither restarts it nor moves the remote.
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(PlayerTestTags.SubtitleTranslate).assertIsFocused()
        compose.runOnIdle { assertEquals(1, translations.get()) }
        // A failure says why and offers the action again.
        compose.runOnIdle {
            state.value = state.value.copy(
                translation = state.value.translation?.copy(running = false, error = "Translation didn't work. Try again."),
            )
        }
        compose.onNodeWithTag(PlayerTestTags.SubtitleTranslateError).assertIsDisplayed()
        compose.onNodeWithText("Try again: translate to Arabic").assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.SubtitleTranslate).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertEquals(2, translations.get()) }
        // The finished translation becomes the applied row and keeps the remote's focus.
        compose.runOnIdle { state.value = applied(arabic) }
        compose.onNodeWithTag(PlayerTestTags.SubtitleTranslate).assertDoesNotExist()
        compose.waitUntilFocused(PlayerTestTags.onlineSubtitleResult(arabic.resultId))
        compose.onNodeWithText("Arabic · Translated from English").assertIsDisplayed()
    }

    @Test
    fun tvSubtitleSearchKeepsRemoteFocusWhileLoadingAndReachesResults() {
        val remote = DeviceRemote.create()
        val result = SubtitleSearchResult(
            id = "subtitle:42", fileId = 42L, fileName = "Example.srt", language = "ar", releaseName = "Example",
        )
        val state = mutableStateOf(OnlineSubtitleUiState(mediaId = "movie:1", query = "Example"))
        val searches = AtomicInteger()
        val selections = AtomicInteger()
        val languages = mutableListOf<SubtitleLanguage>()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    TrackPickerDialogContent(
                        title = "Subtitles", defaultLabel = "Off", options = emptyList(),
                        onlineSubtitles = state.value, onlineSearchAvailable = true,
                        onlineSubtitleLanguage = state.value.language ?: SubtitleLanguage.ENGLISH,
                        onOnlineLanguageChange = { language ->
                            languages += language
                            state.value = state.value.copy(language = language, loading = true)
                        },
                        onOnlineSearch = { searches.incrementAndGet(); state.value = state.value.copy(loading = true) },
                        onOnlineSelect = { selections.incrementAndGet(); state.value = state.value.copy(loading = true) },
                        onDefault = {}, onDismiss = {},
                    )
                }
            }
        }
        compose.waitUntilFocused(PlayerTestTags.TrackPickerDefaultOption)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        // Opening Online search searches once in the chosen language.
        compose.runOnIdle { assertEquals(1, searches.get()) }
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(PlayerTestTags.OnlineSubtitleQuery).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.OnlineSubtitleSearch).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(PlayerTestTags.OnlineSubtitleSearch).assertIsFocused()
        // Down lands on the chosen language, not the nearest chip.
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(PlayerTestTags.onlineSubtitleLanguage(SubtitleLanguage.ENGLISH.name))
            .assertIsFocused().assertIsSelected()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(listOf(SubtitleLanguage.ARABIC), languages)
        compose.onNodeWithTag(PlayerTestTags.onlineSubtitleLanguage(SubtitleLanguage.ARABIC.name))
            .assertIsFocused().assertIsSelected()
        compose.runOnIdle {
            state.value = state.value.copy(
                loading = false, results = listOf(result), resultsLanguage = SubtitleLanguage.ARABIC,
            )
        }
        compose.onNodeWithText("1 Arabic subtitle · best match first").assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.onlineSubtitleResult(result.id)).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(PlayerTestTags.onlineSubtitleResult(result.id)).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(PlayerTestTags.onlineSubtitleResult(result.id)).assertIsFocused()
        assertEquals(1, selections.get())
    }

    @Test
    fun onlineSubtitlePickerSearchesSelectsAndAdjustsTimingWithoutClosing() {
        val searches = AtomicInteger()
        val selections = AtomicInteger()
        val delayChange = AtomicLong(Long.MIN_VALUE)
        val result = SubtitleSearchResult(
            id = "subtitle:42",
            fileId = 42L,
            fileName = "Example.Release.srt",
            language = "en",
            releaseName = "Example Release",
            trusted = true,
            rating = 8.0,
        )
        val source = "1\n00:00:01,000 --> 00:00:02,000\nHello"
        val parsed = Media3SubtitleParser.parse(source.toByteArray(), SubtitleFormat.SRT)
        val artifact = SubtitleDownloadArtifact(
            resultId = result.id,
            fileId = result.fileId,
            language = result.language,
            label = result.displayLabel,
            format = SubtitleFormat.SRT,
            localFile = File("Example.Release.srt"),
            text = source,
            delayMs = 250L,
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    TrackPickerDialogContent(
                        title = "Subtitles",
                        defaultLabel = "Off",
                        options = emptyList(),
                        onlineSubtitles = OnlineSubtitleUiState(
                            mediaId = "movie:1",
                            query = "Example",
                            results = listOf(result),
                            activeResultId = result.id,
                            activeArtifact = artifact,
                            parsedSubtitle = parsed,
                            delayMs = 250L,
                        ),
                        onlineSearchAvailable = true,
                        onOnlineSearch = { searches.incrementAndGet() },
                        onOnlineSelect = { selections.incrementAndGet() },
                        onSubtitleDelayChange = delayChange::set,
                        onDefault = {},
                        onDismiss = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.OnlineSubtitleQuery).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.OnlineSubtitleSearch).assertIsEnabled().performClick()
        assertEquals(1, searches.get())
        compose.onNodeWithText("+0.25 s · later").assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.subtitleOffset(-50L)).performClick()
        assertEquals(-50L, delayChange.get())
        compose.onNodeWithTag(PlayerTestTags.onlineSubtitleResult(result.id))
            .performScrollTo()
            .assertIsSelected()
            .performClick()
        assertEquals(1, selections.get())
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertIsDisplayed()
    }

    @Test
    fun liveTvControlsExposeZappingActionsOnTv() {
        val previousCount = AtomicInteger()
        val downCount = AtomicInteger()
        val upCount = AtomicInteger()
        val goLiveCount = AtomicInteger()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            previousChannelTitle = "Previous channel",
            onPrevious = { previousCount.incrementAndGet() },
            onDown = { downCount.incrementAndGet() },
            onUp = { upCount.incrementAndGet() },
            onGoLive = { goLiveCount.incrementAndGet() },
        )

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.PreviousChannel).assertIsEnabled().performClick()
        compose.onNodeWithTag(PlayerTestTags.ChannelDown).assertIsEnabled().performClick()
        compose.onNodeWithTag(PlayerTestTags.ChannelUp).assertIsEnabled().performClick()
        compose.onNodeWithTag(PlayerTestTags.GoLive)
            .assertContentDescriptionEquals("Go live")
            .assertIsEnabled()
            .performClick()
        compose.waitForIdle()

        assertEquals(1, previousCount.get())
        assertEquals(1, downCount.get())
        assertEquals(1, upCount.get())
        assertEquals(1, goLiveCount.get())
    }

    @Test
    fun liveTvControlsHideZappingActionsButExposeGoLiveOffTv() {
        val goLiveCount = AtomicInteger()
        showPlayerControls(deviceClass = AppDeviceClass.Phone, onGoLive = { goLiveCount.incrementAndGet() })

        compose.onAllNodesWithTag(PlayerTestTags.PreviousChannel).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.ChannelDown).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.ChannelUp).assertCountEquals(0)
        compose.onNodeWithTag(PlayerTestTags.GoLive).assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(1, goLiveCount.get())
    }

    @Test
    fun vodControlsHideGoLiveAction() {
        showPlayerControls(deviceClass = AppDeviceClass.Phone, isLive = false)

        compose.onAllNodesWithTag(PlayerTestTags.GoLive).assertCountEquals(0)
    }

    @Test
    fun catalogVodControlsHideSourceSyncEvenIfTheRuntimeWindowIsDynamic() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Phone,
            isLive = false,
            playbackCapabilities = PlaybackCapabilities(
                timelineKind = PlaybackTimelineKind.LIVE,
                canSeekWithinSession = true,
                supportsDurableProgress = false,
                correctedLiveCatalogHint = false,
            ),
        )

        compose.onAllNodesWithTag(PlayerTestTags.GoLive).assertCountEquals(0)
    }

    @Test
    fun liveDvrControlsExposeSeekingWithoutClaimingDurableResume() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = true,
            duration = 120_000L,
            playbackCapabilities = PlaybackCapabilities(
                timelineKind = PlaybackTimelineKind.LIVE,
                canSeekWithinSession = true,
                supportsDurableProgress = false,
                correctedLiveCatalogHint = false,
            ),
        )

        compose.onNodeWithTag(PlayerTestTags.SeekSlider).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.GoLive).assertIsDisplayed()
        compose.onNodeWithText("LIVE · DVR").assertIsDisplayed()
    }

    @Test
    fun runtimeConfirmedStaticLiveCatalogItemUsesOnDemandControls() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = true,
            duration = 120_000L,
            playbackCapabilities = PlaybackCapabilities(
                timelineKind = PlaybackTimelineKind.STATIC,
                canSeekWithinSession = true,
                supportsDurableProgress = true,
                correctedLiveCatalogHint = true,
            ),
        )

        compose.onNodeWithTag(PlayerTestTags.SeekSlider).assertIsDisplayed()
        compose.onAllNodesWithTag(PlayerTestTags.GoLive).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.PreviousChannel).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.ChannelDown).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.ChannelUp).assertCountEquals(0)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onAllNodesWithTag(PlayerTestTags.RecordAction).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.MultiViewAction).assertCountEquals(0)
        compose.onNodeWithText("ON DEMAND").assertIsDisplayed()
    }

    @Test
    fun trackActionsAreDisabledUntilControllerExists() {
        showPlayerControls(deviceClass = AppDeviceClass.Television)

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.AudioAction).assertIsNotEnabled()
        compose.onNodeWithTag(PlayerTestTags.SubtitleAction).assertIsNotEnabled()
    }

    @Test
    fun trackActionsReflectAvailableMediaTracks() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            audioTrackActionEnabled = true,
            subtitleTrackActionEnabled = false,
        )

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.AudioAction).assertIsEnabled()
        compose.onNodeWithTag(PlayerTestTags.SubtitleAction).assertIsNotEnabled()
    }

    @Test
    fun diagnosticsAreAnExplicitSelectedPlayerAction() {
        val toggles = AtomicInteger()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            diagnosticsAvailable = true,
            diagnosticsVisible = true,
            onDiagnostics = { toggles.incrementAndGet() },
        )

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.DiagnosticsAction)
            .assertIsDisplayed()
            .assertTextEquals("Hide diagnostics")
            .performClick()
        assertEquals(1, toggles.get())
    }

    @Test
    fun skipIntroActionTakesTvFocusAndRemoteCenterSeeksExactlyOnce() {
        val seekTarget = AtomicLong(-1L)
        val activations = AtomicInteger()
        val actionVisible = mutableStateOf(true)
        val action = PlayerSegmentAction(
            kind = PlayerSegmentActionKind.SKIP_INTRO,
            segment = MediaSegment(MediaSegmentType.INTRO, 10_000L, 65_000L, source = "NORMALIZED_TEST"),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.size(width = 640.dp, height = 360.dp)) {
                    if (actionVisible.value) {
                        PlayerSegmentActionButton(
                            action = action,
                            requestFocus = true,
                            onFocusChanged = {},
                            onClick = {
                                activations.incrementAndGet()
                                seekTarget.set(action.segment.endMs)
                                // The player hides first and does not wait for a stale position callback.
                                actionVisible.value = false
                            },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(56.dp),
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.SegmentAction)
            .assertIsDisplayed()
            .assertIsFocused()
            .assertContentDescriptionEquals("Skip intro")
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        compose.onNodeWithTag(PlayerTestTags.SegmentAction)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        assertEquals(1, activations.get())
        assertEquals(65_000L, seekTarget.get())
        compose.onNodeWithTag(PlayerTestTags.SegmentAction).assertDoesNotExist()
    }

    @Test
    fun segmentActionLeavesTheUiAtItsExclusiveEndBoundary() {
        val position = mutableLongStateOf(20_000L)
        val intro = MediaSegment(MediaSegmentType.INTRO, 20_000L, 70_000L, source = "NORMALIZED_TEST")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.size(width = 640.dp, height = 360.dp)) {
                    playerSegmentActionAt(listOf(intro), position.longValue, hasNextEpisode = true)?.let { action ->
                        PlayerSegmentActionButton(
                            action = action,
                            requestFocus = false,
                            onFocusChanged = {},
                            onClick = {},
                            modifier = Modifier.align(Alignment.BottomEnd).padding(48.dp),
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.SegmentAction).assertIsDisplayed()
        compose.runOnIdle { position.longValue = intro.endMs }
        compose.onNodeWithTag(PlayerTestTags.SegmentAction).assertDoesNotExist()
    }

    @Test
    fun creditsActionInvokesNextEpisodeWithoutOpeningPlayerChrome() {
        val nextEpisodeRequests = AtomicInteger()
        val action = PlayerSegmentAction(
            kind = PlayerSegmentActionKind.NEXT_EPISODE,
            segment = MediaSegment(MediaSegmentType.CREDITS, 2_400_000L, 2_460_000L, source = "NORMALIZED_TEST"),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.size(width = 640.dp, height = 360.dp)) {
                    PlayerSegmentActionButton(
                        action = action,
                        requestFocus = true,
                        onFocusChanged = {},
                        onClick = { nextEpisodeRequests.incrementAndGet() },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(48.dp),
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.SegmentAction)
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Next episode")
            .performClick()
        assertEquals(1, nextEpisodeRequests.get())
        compose.onNodeWithTag(PlayerTestTags.PrimaryControls).assertDoesNotExist()
    }

    @Test
    fun favoriteActionOffersAddWhenItemIsNotFavorite() {
        showPlayerControls(deviceClass = AppDeviceClass.Television, favorite = false)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.FavoriteAction)
            .assertTextEquals("Add to My list")
    }

    @Test
    fun favoriteActionOffersRemoveWhenItemIsFavorite() {
        showPlayerControls(deviceClass = AppDeviceClass.Television, favorite = true)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.FavoriteAction)
            .assertTextEquals("Remove from My list")
    }

    @Test
    fun favoriteActionIsHiddenForUnsupportedPlaybackTargets() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            favoriteSupported = false,
        )

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onAllNodesWithTag(PlayerTestTags.FavoriteAction).assertCountEquals(0)
    }

    @Test
    fun previousChannelOptionIsHiddenUntilAChannelExists() {
        showPlayerControls(deviceClass = AppDeviceClass.Television, previousChannelTitle = null)

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onAllNodesWithTag(PlayerTestTags.PreviousChannel).assertCountEquals(0)
        compose.onNodeWithTag(PlayerTestTags.ChannelDown).assertIsEnabled()
        compose.onNodeWithTag(PlayerTestTags.ChannelUp).assertIsEnabled()
    }

    @Test
    fun playerControlsCanFocusPrimaryPlaybackAction() {
        showPlayerControls(deviceClass = AppDeviceClass.Television, focusPrimaryAction = true)

        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
    }

    @Test
    fun tvPlayerUsesSmallVisualControlsWithFullRemoteTargets() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = false,
            duration = 60_000L,
            focusPrimaryAction = true,
        )

        val playTarget = compose.onNodeWithTag(PlayerTestTags.TogglePlayback).getUnclippedBoundsInRoot()
        val playVisual = compose.onNodeWithTag(PlayerTestTags.TogglePlaybackVisual, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val seekTarget = compose.onNodeWithTag(PlayerTestTags.SeekSlider).getUnclippedBoundsInRoot()
        val seekTrack = compose.onNodeWithTag(PlayerTestTags.SeekTrack, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val seekThumb = compose.onNodeWithTag(PlayerTestTags.SeekThumb, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()

        assertTrue("Play remains a 48 dp remote target", playTarget.right - playTarget.left >= 48.dp && playTarget.bottom - playTarget.top >= 48.dp)
        assertTrue("The visible play button stays compact", playVisual.right - playVisual.left <= 40.dp && playVisual.bottom - playVisual.top <= 40.dp)
        // Layout rounds dp sizes to whole pixels (3 dp is 8 px at the Pixel 2's density).
        val trackHeightPx = with(compose.density) { (seekTrack.bottom - seekTrack.top).roundToPx() }
        val maximumTrackHeightPx = with(compose.density) { 3.dp.roundToPx() }
        assertTrue("The progress track stays thin", trackHeightPx <= maximumTrackHeightPx)
        assertTrue("The seek thumb stays small until focused", seekThumb.right - seekThumb.left <= 10.dp)
        assertTrue("Seeking retains a generous focus target", seekTarget.bottom - seekTarget.top >= 40.dp)
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
    }

    @Test
    fun nextEpisodeCardTakesFocusOnPlayNowAndOffersTheCredits() {
        val episodes = (1..2).map { number ->
            Episode(
                id = "episode:$number",
                providerId = 1L,
                seriesRemoteId = "series:1",
                seasonNumber = 1,
                episodeNumber = number,
                name = "Show - S01E0$number - Chapter $number",
                streamUrl = "https://example.invalid/episode/$number",
                durationMs = 48 * 60_000L,
            )
        }
        val spec = PlaybackSpec(
            mediaId = episodes.first().id,
            title = episodes.first().name,
            uri = episodes.first().streamUrl,
            episodeQueue = episodes,
            selectedEpisodeIndex = 0,
            seriesTitle = "Show",
        )
        val content = requireNotNull(
            nextEpisodeCardContent(spec, positionMs = 1_190_000L, durationMs = 1_200_000L, dismissed = false, autoPlay = true, ended = false),
        )
        val playNow = AtomicInteger()
        val credits = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.size(960.dp, 540.dp)) {
                        NextEpisodeCard(
                            content = content,
                            series = spec.nextEpisodeArtworkSeries(content.next, details = null),
                            countdownElapsedMs = { 3_200L },
                            requestFocus = true,
                            onPlayNow = { playNow.incrementAndGet() },
                            onWatchCredits = { credits.incrementAndGet() },
                            onFocusChanged = {},
                        )
                    }
                }
            }
        }

        compose.waitUntilFocused(NextEpisodeCardTestTags.PlayNow)
        compose.onNodeWithText("NEXT EPISODE").assertIsDisplayed()
        compose.onNodeWithText("S1 E2 · Chapter 2").assertIsDisplayed()
        compose.onNodeWithText("Show · 48 min").assertIsDisplayed()
        compose.onNodeWithText("Playing in 7s").assertIsDisplayed()
        // Left and Right seek in the player, so Down reaches Watch credits.
        compose.onNodeWithTag(NextEpisodeCardTestTags.PlayNow)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(NextEpisodeCardTestTags.WatchCredits).assertIsFocused().performClick()
        compose.onNodeWithTag(NextEpisodeCardTestTags.PlayNow).performClick()
        compose.runOnIdle {
            assertEquals(1, credits.get())
            assertEquals(1, playNow.get())
        }
    }

    @Test
    fun subtitleSelectionReturnsRemoteFocusToPlayPauseInsteadOfReopeningSubtitles() {
        val toggleCount = AtomicInteger()
        val subtitleDialogOpenCount = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    val primaryFocusRequester = remember { FocusRequester() }
                    val audioFocusRequester = remember { FocusRequester() }
                    val subtitleFocusRequester = remember { FocusRequester() }
                    val sleepFocusRequester = remember { FocusRequester() }
                    val inputModeManager = LocalInputModeManager.current
                    val subtitleDialogVisible = remember { mutableStateOf(false) }
                    val returnTarget = remember { mutableStateOf(PlayerControlReturnTarget.PRIMARY) }

                    LaunchedEffect(Unit) {
                        inputModeManager.requestInputMode(InputMode.Keyboard)
                        primaryFocusRequester.requestFocus()
                    }
                    LaunchedEffect(subtitleDialogVisible.value, returnTarget.value) {
                        if (!subtitleDialogVisible.value) {
                            withFrameNanos { }
                            val requester = when (returnTarget.value) {
                                PlayerControlReturnTarget.PRIMARY -> primaryFocusRequester
                                PlayerControlReturnTarget.AUDIO -> audioFocusRequester
                                PlayerControlReturnTarget.SUBTITLES -> subtitleFocusRequester
                                PlayerControlReturnTarget.SLEEP -> sleepFocusRequester
                            }
                            runCatching { requester.requestFocus() }
                        }
                    }

                    Box(Modifier.height(360.dp)) {
                        KeepScreenOnForTest()
                        PlayerControls(
                            spec = PlaybackSpec(
                                mediaId = "movie:1",
                                title = "Movie",
                                uri = "https://example.invalid/movie.m3u8",
                                isLive = false,
                                favoriteSupported = false,
                            ),
                            controller = null,
                            isPlaying = true,
                            playbackState = Player.STATE_READY,
                            position = 10_000L,
                            duration = 60_000L,
                            playbackCapabilities = PlaybackCapabilities(
                                timelineKind = PlaybackTimelineKind.STATIC,
                                canSeekWithinSession = true,
                                supportsDurableProgress = true,
                                correctedLiveCatalogHint = false,
                            ),
                            sleepDeadline = 0L,
                            onToggle = { toggleCount.incrementAndGet() },
                            onGoLive = {},
                            onSeek = {},
                            previousChannelTitle = null,
                            onPreviousChannel = {},
                            onChannelDown = {},
                            onChannelUp = {},
                            onAudio = {},
                            onSubtitles = {
                                returnTarget.value = playerControlReturnTargetAfterOverlay(
                                    PlayerOverlayKind.SUBTITLE_TRACKS,
                                )
                                subtitleDialogOpenCount.incrementAndGet()
                                subtitleDialogVisible.value = true
                            },
                            onPip = {},
                            onExternal = {},
                            onFavorite = {},
                            onRecord = {},
                            onMultiView = {},
                            onSleep = {},
                            onClose = {},
                            pictureInPictureAvailable = false,
                            audioTrackActionEnabled = true,
                            subtitleTrackActionEnabled = true,
                            primaryActionFocusRequester = primaryFocusRequester,
                            audioActionFocusRequester = audioFocusRequester,
                            subtitleActionFocusRequester = subtitleFocusRequester,
                            sleepActionFocusRequester = sleepFocusRequester,
                        )
                        if (subtitleDialogVisible.value) {
                            TrackPickerDialogContent(
                                title = "Subtitles",
                                defaultLabel = "Off",
                                options = listOf(
                                    TrackPickerUiOption(
                                        key = "0:0",
                                        label = "English",
                                        selected = false,
                                        enabled = true,
                                        onClick = { subtitleDialogVisible.value = false },
                                    ),
                                ),
                                onDefault = { subtitleDialogVisible.value = false },
                                onDismiss = { subtitleDialogVisible.value = false },
                            )
                        }
                    }
                }
            }
        }

        compose.waitUntilFocused(PlayerTestTags.TogglePlayback)
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(PlayerTestTags.SeekForward)
        compose.onNodeWithTag(PlayerTestTags.SeekForward)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(PlayerTestTags.OptionsAction)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.SubtitleAction).performClick()
        compose.waitUntilFocused(PlayerTestTags.TrackPickerDefaultOption)
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption).assertIsFocused()
        assertEquals(1, subtitleDialogOpenCount.get())

        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:0"))
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:0")).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:0"))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        compose.onAllNodesWithTag(PlayerTestTags.TrackPickerDialog).assertCountEquals(0)
        compose.waitUntilFocused(PlayerTestTags.TogglePlayback)
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()

        compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        assertEquals(1, toggleCount.get())
        assertEquals(1, subtitleDialogOpenCount.get())
    }

    @Test
    fun tvPlayerControlsFollowRemoteDpadGraphWithoutFocusLabelOrActivation() {
        val remote = DeviceRemote.create()
        val actions = AtomicInteger()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = false,
            duration = 60_000L,
            focusPrimaryAction = true,
            audioTrackActionEnabled = true,
            subtitleTrackActionEnabled = true,
            favoriteSupported = false,
            pictureInPictureAvailable = false,
            onToggle = { actions.incrementAndGet() },
            onSeekBack = { actions.incrementAndGet() },
            onSeekForward = { actions.incrementAndGet() },
            onSeek = { actions.incrementAndGet() },
        )

        // User decision 2026-11-02: ordinary focus shows no label on any control.
        assertNoControlFocusLabel()
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
        compose.onAllNodesWithTag(PlayerTestTags.Close).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(PlayerTestTags.SeekBack).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.SeekForward).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.SeekSlider).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.SeekSlider).assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
        assertNoControlFocusLabel()
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)
        compose.runOnIdle { assertEquals(0, actions.get()) }
    }

    @Test
    fun tvLiveFocusScanShowsNoLabelsWhileHeldOkStillExplainsSync() {
        val actions = AtomicInteger()
        val remote = DeviceRemote.create()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            focusPrimaryAction = true,
            onToggle = { actions.incrementAndGet() },
            onDown = { actions.incrementAndGet() },
            onUp = { actions.incrementAndGet() },
            onGoLive = { actions.incrementAndGet() },
        )
        // User decision 2026-11-02: no ordinary-focus label, including channel and sync icons.
        assertNoControlFocusLabel()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(PlayerTestTags.ChannelDown).assertIsFocused()
        assertNoControlFocusLabel()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        val sync = compose.onNodeWithTag(PlayerTestTags.GoLive)
        sync.assertIsFocused()
        assertNoControlFocusLabel()
        // Screen readers still announce the icon's description.
        sync.assertContentDescriptionEquals("Go live")
        sync.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        sync.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN, repeatCount = 1))
        sync.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.onNodeWithTag(PlayerTestTags.ControlHelp).assertIsDisplayed()
        compose.onNodeWithText(playerControlHelpMessage("Go live")).assertIsDisplayed()
        assertNoControlFocusLabel()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.ChannelUp).assertIsFocused()
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)
        assertNoControlFocusLabel()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).assertIsFocused()
        compose.onAllNodesWithTag(PlayerTestTags.ControlFocusLabel).assertCountEquals(0)
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)
        compose.runOnIdle { assertEquals(0, actions.get()) }
    }

    @Test
    fun tvHeldHelpStaysAbovePausedRatingControlsAndClearsInRatingRow() {
        val remote = DeviceRemote.create()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = false,
            isPlaying = false,
            duration = 60_000L,
            focusPrimaryAction = true,
            ratingState = PlayerRatingState(),
        )
        // User decision 2026-11-02: the paused chrome no longer labels the focused control.
        assertNoControlFocusLabel()
        val toggle = compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
        toggle.assertIsFocused()
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN, repeatCount = 1))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        val helpBounds = compose.onNodeWithTag(PlayerTestTags.ControlHelp).getUnclippedBoundsInRoot()
        val timelineBounds = compose.onNodeWithTag(PlayerTestTags.SeekSlider).getUnclippedBoundsInRoot()
        assertTrue("Held help must stay above the timeline and transport", helpBounds.bottom <= timelineBounds.top)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag("player-rating-${ContentRating.entries.first().name}").assertIsFocused()
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)
        assertNoControlFocusLabel()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
        assertNoControlFocusLabel()
    }

    @Test
    fun tvPauseAndRemoteFocusScanShowNoFocusLabelWhileHeldOkStillExplains() {
        val remote = DeviceRemote.create()
        val playing = mutableStateOf(true)
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = false,
            duration = 60_000L,
            focusPrimaryAction = true,
            playingState = playing,
        )
        val toggle = compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
        toggle.assertIsFocused()
        // Pause from the remote: the chrome stays with Play/pause focused and no label pops up.
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertFalse(playing.value) }
        toggle.assertIsFocused()
        assertNoControlFocusLabel()

        listOf(
            NativeKeyEvent.KEYCODE_DPAD_LEFT to PlayerTestTags.SeekBack,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT to PlayerTestTags.TogglePlayback,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT to PlayerTestTags.SeekForward,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT to PlayerTestTags.OptionsAction,
            NativeKeyEvent.KEYCODE_DPAD_UP to PlayerTestTags.SeekSlider,
            NativeKeyEvent.KEYCODE_DPAD_DOWN to PlayerTestTags.TogglePlayback,
        ).forEach { (keyCode, focusedTag) ->
            remote.pressKey(keyCode, compose)
            compose.onNodeWithTag(focusedTag).assertIsFocused()
            assertNoControlFocusLabel()
        }
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)

        // The opt-in held-OK help still explains the focused control.
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN, repeatCount = 1))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.onNodeWithTag(PlayerTestTags.ControlHelp).assertIsDisplayed()
        compose.onNodeWithText(playerControlHelpMessage("Play / pause")).assertIsDisplayed()
        assertNoControlFocusLabel()
        compose.runOnIdle { assertFalse("Held OK must not toggle playback", playing.value) }
    }

    private fun assertNoControlFocusLabel() {
        compose.onAllNodesWithTag(PlayerTestTags.ControlFocusLabel, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun tvTrackSummariesKeepSingleAudioDisabledAndOnlineSubtitlesReachable() {
        val subtitleOpens = AtomicInteger()
        val audio = Format.Builder().setSampleMimeType("audio/aac").setLanguage("en").build()
        val tracks = Tracks(listOf(Tracks.Group(TrackGroup("audio", audio), false,
            intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
        val summary = playerTrackMenuSummary(tracks, textDisabled = true, onlineSearchAvailable = true)
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            audioTrackActionEnabled = tracks.hasAlternateAudioTracks(),
            subtitleTrackActionEnabled = true,
            trackMenuSummary = summary,
            onSubtitles = { subtitleOpens.incrementAndGet() },
        )
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.AudioAction).assertIsNotEnabled()
        compose.onNodeWithText(summary.audio).assertIsDisplayed()
        compose.onNodeWithText(summary.subtitles).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.SubtitleAction).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, subtitleOpens.get()) }
        compose.onAllNodesWithTag(PlayerTestTags.OptionsMenu).assertCountEquals(0)
    }

    @Test
    fun tvPlayerControlLongPressShowsContextualHelpWithoutActivation() {
        val toggleCount = AtomicInteger()
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            isLive = false,
            duration = 60_000L,
            focusPrimaryAction = true,
            onToggle = { toggleCount.incrementAndGet() },
        )

        val toggle = compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
        toggle.assertIsFocused()
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)

        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.runOnIdle { assertEquals(1, toggleCount.get()) }
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)

        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN, repeatCount = 1))
        compose.onNodeWithTag(PlayerTestTags.ControlHelp).assertIsDisplayed()
        compose.onNodeWithText("Play / pause").assertIsDisplayed()
        compose.onNodeWithText("Start or pause playback").assertIsDisplayed()
        compose.onNodeWithText("OK selects", substring = true).assertDoesNotExist()
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN, repeatCount = 2))
        toggle.performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.runOnIdle { assertEquals(1, toggleCount.get()) }

        val remote = DeviceRemote.create()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(PlayerTestTags.SeekForward).assertIsFocused()
        compose.onAllNodesWithTag(PlayerTestTags.ControlHelp).assertCountEquals(0)
    }

    @Test
    fun phoneVodControlsKeepSecondaryActionsReachableInNarrowWidth() {
        val pipCount = AtomicInteger()
        showPlayerControls(
            deviceClass = AppDeviceClass.Phone,
            isLive = false,
            containerWidth = 320.dp,
            duration = 60_000L,
            onPip = { pipCount.incrementAndGet() },
        )

        compose.onNodeWithTag(PlayerTestTags.PrimaryControls).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.SecondaryActions).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.Close).assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.PictureInPicture)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitForIdle()

        assertEquals(1, pipCount.get())
    }

    @Test
    fun pictureInPictureActionIsHiddenWhenDeviceDisablesIt() {
        showPlayerControls(
            deviceClass = AppDeviceClass.Television,
            pictureInPictureAvailable = false,
        )

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onAllNodesWithTag(PlayerTestTags.PictureInPicture).assertCountEquals(0)
    }

    @Test
    fun bufferingOverlayDistinguishesStartupAndRebuffering() {
        val diagnostics = mutableStateOf(PlaybackDiagnosticsSnapshot())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                PlayerBufferingOverlay(diagnostics.value)
            }
        }

        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay).assertIsDisplayed()
        compose.onNodeWithText("Connecting…").assertIsDisplayed()

        compose.runOnIdle { diagnostics.value = PlaybackDiagnosticsSnapshot(sawReady = true) }

        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay).assertIsDisplayed()
        compose.onNodeWithText("Buffering…").assertIsDisplayed()
    }

    @Test
    fun stalledBufferingOverlayExposesRetryAction() {
        val retryCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                PlayerBufferingOverlay(
                    diagnostics = PlaybackDiagnosticsSnapshot(bufferingStartedAtMs = 1_000),
                    nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS,
                    onRetry = { retryCount.incrementAndGet() },
                )
            }
        }

        compose.onNodeWithText("Still connecting…").assertIsDisplayed()
        compose.onNodeWithTag(PlayerTestTags.BufferingRetry).assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertEquals(1, retryCount.get())
    }

    @Test
    fun stalledBufferingOverlayReportsRouteModalActiveWhileRetryIsAvailable() {
        val routeModalActive = AtomicReference(false)
        val nowMs = mutableStateOf(1_000L + STALLED_BUFFERING_THRESHOLD_MS)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalRouteModalActive provides { active -> routeModalActive.set(active) }) {
                    PlayerBufferingOverlay(
                        diagnostics = PlaybackDiagnosticsSnapshot(bufferingStartedAtMs = 1_000L),
                        nowMs = nowMs.value,
                        onRetry = {},
                    )
                }
            }
        }

        compose.waitForIdle()
        assertTrue(routeModalActive.get())

        compose.runOnIdle { nowMs.value = 1_000L + STALLED_BUFFERING_THRESHOLD_MS - 1L }
        compose.waitForIdle()

        assertFalse(routeModalActive.get())
    }

    @Test
    fun stalledBufferingOverlayOwnsFocusAndContainsDeviceRemoteActions() {
        val retryCount = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(
                    Modifier
                        .size(260.dp)
                        .onKeyEvent {
                            if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                bubbledKeyCount.incrementAndGet()
                            }
                            false
                        },
                ) {
                    AndroidView(
                        factory = { context ->
                            PlayerView(context).apply {
                                configurePassivePlaybackSurface(
                                    attachedPlayer = null,
                                    subtitleSize = SubtitleSize.SYSTEM,
                                )
                            }
                        },
                        modifier = Modifier.size(260.dp),
                    )
                    PlayerBufferingOverlay(
                        diagnostics = PlaybackDiagnosticsSnapshot(bufferingStartedAtMs = 1_000),
                        modifier = Modifier.align(Alignment.Center),
                        nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS,
                        onRetry = { retryCount.incrementAndGet() },
                    )
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay).assertIsDisplayed().assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        assertEquals(1, retryCount.get())
        assertEquals(0, bubbledKeyCount.get())

        listOf(
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
            NativeKeyEvent.KEYCODE_LAST_CHANNEL,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_MEDIA_REWIND,
            NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            NativeKeyEvent.KEYCODE_MENU,
        ).forEach { keyCode ->
            remote.pressKey(keyCode, compose)
        }

        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay).assertIsDisplayed()
        assertEquals(1, retryCount.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun stalledBufferingRetryHandlesRemoteConfirmOnKeyUp() {
        val retryCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                PlayerBufferingOverlay(
                    diagnostics = PlaybackDiagnosticsSnapshot(bufferingStartedAtMs = 1_000),
                    nowMs = 1_000 + STALLED_BUFFERING_THRESHOLD_MS,
                    onRetry = { retryCount.incrementAndGet() },
                )
            }
        }

        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay).assertIsFocused()
        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_DOWN))
        compose.waitForIdle()
        assertEquals(0, retryCount.get())

        compose.onNodeWithTag(PlayerTestTags.BufferingOverlay)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.waitForIdle()

        assertEquals(1, retryCount.get())
    }

    @Test
    fun stalledBufferingRetryConsumesModalEscapingKeys() {
        tvModalEscapingKeyCodes.forEach { keyCode ->
            assertEquals(
                StalledBufferingRetryKeyAction.Consume,
                stalledBufferingRetryKeyAction(keyCode, NativeKeyEvent.ACTION_DOWN),
            )
            assertEquals(
                StalledBufferingRetryKeyAction.Consume,
                stalledBufferingRetryKeyAction(keyCode, NativeKeyEvent.ACTION_UP),
            )
        }
    }

    @Test
    fun stalledBufferingRetryConsumesDirectionalKeys() {
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_LEFT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_DPAD_UP,
            NativeKeyEvent.KEYCODE_DPAD_DOWN,
        ).forEach { keyCode ->
            assertEquals(
                StalledBufferingRetryKeyAction.Consume,
                stalledBufferingRetryKeyAction(keyCode, NativeKeyEvent.ACTION_DOWN),
            )
            assertEquals(
                StalledBufferingRetryKeyAction.Consume,
                stalledBufferingRetryKeyAction(keyCode, NativeKeyEvent.ACTION_UP),
            )
        }
    }

    @Test
    fun keepScreenOnWhileActiveSetsAndRestoresTheViewFlag() {
        val active = mutableStateOf(true)
        val viewRef = AtomicReference<android.view.View>()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val view = LocalView.current
                SideEffect { viewRef.set(view) }
                KeepScreenOnWhile(active = active.value)
            }
        }
        compose.waitForIdle()

        compose.runOnIdle {
            assertTrue(viewRef.get().keepScreenOn)
            active.value = false
        }
        compose.waitForIdle()

        compose.runOnIdle {
            assertFalse(viewRef.get().keepScreenOn)
        }
    }

    private fun showPlaybackErrorDialog(
        retryCount: AtomicInteger,
        closeCount: AtomicInteger,
        bubbledKeyCount: AtomicInteger? = null,
        errorMessage: String = "Source error",
        errorCode: Int = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        containerWidth: Dp? = null,
        containerHeight: Dp? = null,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float? = null,
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalLayoutDirection provides layoutDirection,
                    LocalDensity provides Density(density.density, fontScale ?: density.fontScale),
                ) {
                    Box(
                        Modifier
                            .then(if (containerWidth != null) Modifier.width(containerWidth) else Modifier)
                            .then(if (containerHeight != null) Modifier.height(containerHeight) else Modifier)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount?.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        KeepScreenOnForTest()
                        PlaybackErrorDialog(
                            error = PlaybackException(errorMessage, null, errorCode),
                            onRetry = { retryCount.incrementAndGet() },
                            onClose = { closeCount.incrementAndGet() },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        captureUiUxScreen("playback-error-${containerWidth?.value ?: 520f}-${fontScale ?: 1f}-$layoutDirection")
    }

    private fun showPlayerControls(
        deviceClass: AppDeviceClass,
        isLive: Boolean = true,
        isPlaying: Boolean = true,
        playbackState: Int = Player.STATE_READY,
        playWhenReady: Boolean = isPlaying,
        containerWidth: Dp? = null,
        duration: Long = 0L,
        previousChannelTitle: String? = "Previous channel",
        onPrevious: () -> Unit = {},
        onDown: () -> Unit = {},
        onUp: () -> Unit = {},
        onGoLive: () -> Unit = {},
        onToggle: () -> Unit = {},
        onSeek: (Float) -> Unit = {},
        onSeekBack: () -> Unit = {},
        onSeekForward: () -> Unit = {},
        onPip: () -> Unit = {},
        pictureInPictureAvailable: Boolean = true,
        focusPrimaryAction: Boolean = false,
        audioTrackActionEnabled: Boolean = false,
        subtitleTrackActionEnabled: Boolean = false,
        trackMenuSummary: PlayerTrackMenuSummary = PlayerTrackMenuSummary(),
        ratingState: PlayerRatingState? = null,
        playingState: MutableState<Boolean>? = null,
        onSubtitles: () -> Unit = {},
        favorite: Boolean = false,
        favoriteSupported: Boolean = true,
        diagnosticsAvailable: Boolean = false,
        diagnosticsVisible: Boolean = false,
        onDiagnostics: () -> Unit = {},
        playbackCapabilities: PlaybackCapabilities = PlaybackCapabilities(
            timelineKind = if (isLive) PlaybackTimelineKind.LIVE else PlaybackTimelineKind.STATIC,
            canSeekWithinSession = !isLive,
            supportsDurableProgress = !isLive,
            correctedLiveCatalogHint = false,
        ),
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides deviceClass) {
                    val modifier = if (containerWidth != null) Modifier.width(containerWidth).height(260.dp) else Modifier
                    Box(modifier) {
                        KeepScreenOnForTest()
                        val primaryFocusRequester = remember { FocusRequester() }
                        val ratingFocusRequesters = remember { List(PLAYER_RATING_FOCUS_TARGETS) { FocusRequester() } }
                        val inputModeManager = LocalInputModeManager.current
                        if (focusPrimaryAction) {
                            LaunchedEffect(Unit) {
                                inputModeManager.requestInputMode(InputMode.Keyboard)
                                primaryFocusRequester.requestFocus()
                            }
                        }
                        PlayerControls(
                            spec = PlaybackSpec(
                                mediaId = "live:1",
                                title = if (isLive) "Live channel" else "Movie",
                                uri = "https://example.invalid/live.m3u8",
                                isLive = isLive,
                                favorite = favorite,
                                favoriteSupported = favoriteSupported,
                            ),
                            controller = null,
                            isPlaying = playingState?.value ?: isPlaying,
                            playbackState = playbackState,
                            playWhenReady = playingState?.value ?: playWhenReady,
                            position = 0,
                            duration = duration,
                            playbackCapabilities = playbackCapabilities,
                            sleepDeadline = 0,
                            onToggle = {
                                playingState?.let { it.value = !it.value }
                                onToggle()
                            },
                            onGoLive = onGoLive,
                            onSeek = onSeek,
                            onSeekBack = onSeekBack,
                            onSeekForward = onSeekForward,
                            previousChannelTitle = previousChannelTitle,
                            onPreviousChannel = onPrevious,
                            onChannelDown = onDown,
                            onChannelUp = onUp,
                            onAudio = {},
                            onSubtitles = onSubtitles,
                            onExternal = {},
                            onFavorite = {},
                            onRecord = {},
                            onMultiView = {},
                            onSleep = {},
                            onClose = {},
                            onPip = onPip,
                            pictureInPictureAvailable = pictureInPictureAvailable,
                            audioTrackActionEnabled = audioTrackActionEnabled,
                            subtitleTrackActionEnabled = subtitleTrackActionEnabled,
                            trackMenuSummary = trackMenuSummary,
                            ratingState = ratingState,
                            ratingFocusRequesters = ratingFocusRequesters,
                            diagnosticsAvailable = diagnosticsAvailable,
                            diagnosticsVisible = diagnosticsVisible,
                            onToggleDiagnostics = onDiagnostics,
                            primaryActionFocusRequester = primaryFocusRequester.takeIf { focusPrimaryAction },
                        )
                    }
                }
            }
        }
    }

    private fun showModalKeyConsumer(
        bubbledKeyCount: AtomicInteger,
        backCount: AtomicInteger,
    ) {
        compose.setContent {
            val focusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            Box(Modifier.onKeyEvent {
                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                    bubbledKeyCount.incrementAndGet()
                }
                false
            }) {
                Box(
                    Modifier
                        .testTag(ModalKeyConsumerTag)
                        .size(24.dp)
                        .focusRequester(focusRequester)
                        .focusable()
                        .consumeTvModalEscapingKeys(onBack = { backCount.incrementAndGet() }),
                )
            }
        }
    }

    private fun nativeKey(
        keyCode: Int,
        action: Int = NativeKeyEvent.ACTION_DOWN,
        repeatCount: Int = 0,
        metaState: Int = 0,
    ): KeyEvent = KeyEvent(NativeKeyEvent(0L, 0L, action, keyCode, repeatCount, metaState))

    private companion object {
        const val SRT_ONE_CUE = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"
        const val ModalKeyConsumerTag = "modal-key-consumer"
    }
}
