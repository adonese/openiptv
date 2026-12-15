package dev.mohamed.openiptv.ui

import androidx.compose.ui.input.key.Key
import android.view.KeyEvent as NativeKeyEvent
import dev.mohamed.openiptv.domain.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvShortcutActionTest {
    @Test
    fun tvShortcutsNavigateWhenNoModalIsOpen() {
        assertEquals(
            TvShortcutAction.Navigate(AppRoute.Search),
            tvShortcutActionFor(Key.Search, AppDeviceClass.Television, AppRoute.Home, modalActive = false),
        )
        assertEquals(
            TvShortcutAction.Navigate(AppRoute.Guide),
            tvShortcutActionFor(Key.Guide, AppDeviceClass.Television, AppRoute.Home, modalActive = false),
        )
        assertEquals(
            TvShortcutAction.Navigate(AppRoute.Library(ContentType.LIVE)),
            tvShortcutActionFor(Key.Tv, AppDeviceClass.Television, AppRoute.Home, modalActive = false),
        )
    }

    @Test
    fun nativeTvShortcutsNavigateWhenComposeKeyIsUnknown() {
        assertEquals(
            TvShortcutAction.Navigate(AppRoute.Search),
            tvShortcutActionFor(NativeKeyEvent.KEYCODE_SEARCH, AppDeviceClass.Television, AppRoute.Home, modalActive = false),
        )
        assertEquals(
            TvShortcutAction.Navigate(AppRoute.Guide),
            tvShortcutActionFor(NativeKeyEvent.KEYCODE_GUIDE, AppDeviceClass.Television, AppRoute.Home, modalActive = false),
        )
        assertEquals(
            TvShortcutAction.Navigate(AppRoute.Library(ContentType.LIVE)),
            tvShortcutActionFor(NativeKeyEvent.KEYCODE_TV, AppDeviceClass.Television, AppRoute.Home, modalActive = false),
        )
    }

    @Test
    fun shortcutNavigationRequestsContentFocusAfterMatchingTvRouteIsComposed() {
        assertEquals(
            true,
            shouldRequestShortcutContentFocus(AppRoute.Search, AppRoute.Search, AppDeviceClass.Television),
        )
        assertEquals(
            false,
            shouldRequestShortcutContentFocus(AppRoute.Search, AppRoute.Guide, AppDeviceClass.Television),
        )
        assertEquals(
            false,
            shouldRequestShortcutContentFocus(AppRoute.Search, AppRoute.Search, AppDeviceClass.Phone),
        )
    }

    @Test
    fun oneShotTvActionsInvokeOnceAndConsumeHardwareRepeats() {
        assertEquals(
            OneShotTvKeyDisposition.Invoke,
            oneShotTvKeyDisposition(NativeKeyEvent.ACTION_DOWN, repeatCount = 0),
        )
        assertEquals(
            OneShotTvKeyDisposition.Consume,
            oneShotTvKeyDisposition(NativeKeyEvent.ACTION_DOWN, repeatCount = 1),
        )
        assertEquals(
            OneShotTvKeyDisposition.Consume,
            oneShotTvKeyDisposition(NativeKeyEvent.ACTION_DOWN, repeatCount = 20),
        )
        assertEquals(
            OneShotTvKeyDisposition.Ignore,
            oneShotTvKeyDisposition(NativeKeyEvent.ACTION_UP, repeatCount = 0),
        )
    }

    @Test
    fun browseNavigationDimsOnlyWhileContentOwnsFocus() {
        assertEquals(.72f, televisionNavigationTargetAlpha(true, false, false, false))
        assertEquals(1f, televisionNavigationTargetAlpha(true, true, false, false))
        assertEquals(1f, televisionNavigationTargetAlpha(true, false, true, false))
        assertEquals(1f, televisionNavigationTargetAlpha(false, false, false, false))
    }

    @Test
    fun upRevealsTheOverlayNavigationWithoutClaimingHeldOrModalKeys() {
        assertTrue(
            shouldRevealTelevisionNavigation(
                Key.DirectionUp,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 0,
                overlayNavigation = true,
                modalActive = false,
            ),
        )
        assertFalse(
            shouldRevealTelevisionNavigation(
                Key.DirectionUp,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 1,
                overlayNavigation = true,
                modalActive = false,
            ),
        )
        assertFalse(
            shouldRevealTelevisionNavigation(
                Key.DirectionUp,
                NativeKeyEvent.ACTION_DOWN,
                repeatCount = 0,
                overlayNavigation = true,
                modalActive = true,
            ),
        )
    }

    @Test
    fun modalBlocksHeldActivationCarryOverButAllowsAFreshSelection() {
        listOf(
            NativeKeyEvent.KEYCODE_DPAD_CENTER,
            NativeKeyEvent.KEYCODE_ENTER,
            NativeKeyEvent.KEYCODE_NUMPAD_ENTER,
            NativeKeyEvent.KEYCODE_BUTTON_A,
            NativeKeyEvent.KEYCODE_SPACE,
        ).forEach { keyCode ->
            assertEquals(
                "Held activation repeat should be contained for keyCode=$keyCode",
                true,
                shouldConsumeTvModalActivationCarryOver(
                    keyCode = keyCode,
                    action = NativeKeyEvent.ACTION_DOWN,
                    repeatCount = 1,
                ),
            )
            assertEquals(
                "A fresh selection must remain available for keyCode=$keyCode",
                false,
                shouldConsumeTvModalActivationCarryOver(
                    keyCode = keyCode,
                    action = NativeKeyEvent.ACTION_DOWN,
                    repeatCount = 0,
                ),
            )
            assertEquals(
                "The carried release is harmless without a down for keyCode=$keyCode",
                false,
                shouldConsumeTvModalActivationCarryOver(
                    keyCode = keyCode,
                    action = NativeKeyEvent.ACTION_UP,
                    repeatCount = 0,
                ),
            )
        }
        assertEquals(
            false,
            shouldConsumeTvModalActivationCarryOver(
                keyCode = NativeKeyEvent.KEYCODE_DPAD_LEFT,
                action = NativeKeyEvent.ACTION_DOWN,
                repeatCount = 3,
            ),
        )
    }

    @Test
    fun normalDirectionalTraversalRemainsUnclaimedByRootShortcuts() {
        listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight).forEach { key ->
            assertNull(
                tvShortcutActionFor(
                    key = key,
                    deviceClass = AppDeviceClass.Television,
                    route = AppRoute.Library(ContentType.LIVE),
                    modalActive = false,
                ),
            )
        }
    }

    @Test
    fun tvShortcutsAreIgnoredWhileModalIsOpen() {
        assertNull(tvShortcutActionFor(Key.Menu, AppDeviceClass.Television, AppRoute.Home, modalActive = true))
        assertNull(tvShortcutActionFor(Key.Search, AppDeviceClass.Television, AppRoute.Home, modalActive = true))
        assertNull(tvShortcutActionFor(Key.Guide, AppDeviceClass.Television, AppRoute.Home, modalActive = true))
        assertNull(tvShortcutActionFor(Key.Tv, AppDeviceClass.Television, AppRoute.Home, modalActive = true))
    }

    @Test
    fun activeModalConsumesTvEscapingKeysAtAppRoot() {
        tvModalEscapingKeyCodes.forEach { keyCode ->
            listOf(NativeKeyEvent.ACTION_DOWN, NativeKeyEvent.ACTION_UP).forEach { action ->
                assertEquals(
                    "TV modal should consume keyCode=$keyCode action=$action",
                    true,
                    shouldConsumeActiveModalTvEscapingKey(
                        keyCode = keyCode,
                        action = action,
                        deviceClass = AppDeviceClass.Television,
                        modalActive = true,
                    ),
                )
                assertEquals(
                    "Inactive modal should not consume keyCode=$keyCode action=$action",
                    false,
                    shouldConsumeActiveModalTvEscapingKey(
                        keyCode = keyCode,
                        action = action,
                        deviceClass = AppDeviceClass.Television,
                        modalActive = false,
                    ),
                )
                assertEquals(
                    "Phones should not use TV modal shortcut consumption for keyCode=$keyCode action=$action",
                    false,
                    shouldConsumeActiveModalTvEscapingKey(
                        keyCode = keyCode,
                        action = action,
                        deviceClass = AppDeviceClass.Phone,
                        modalActive = true,
                    ),
                )
            }
        }
    }

    @Test
    fun providerEditorKeepsTvShortcutsInsideTheEditor() {
        assertEquals(TvShortcutAction.Consume, tvShortcutActionFor(Key.Search, AppDeviceClass.Television, AppRoute.ProviderEditor(), modalActive = false))
        assertEquals(TvShortcutAction.Consume, tvShortcutActionFor(Key.Guide, AppDeviceClass.Television, AppRoute.ProviderEditor(), modalActive = false))
        assertEquals(TvShortcutAction.Consume, tvShortcutActionFor(Key.Tv, AppDeviceClass.Television, AppRoute.ProviderEditor(), modalActive = false))
        assertEquals(TvShortcutAction.Consume, tvShortcutActionFor(Key.Menu, AppDeviceClass.Television, AppRoute.ProviderEditor(), modalActive = false))
        assertEquals(TvShortcutAction.Consume, tvShortcutActionFor(NativeKeyEvent.KEYCODE_SEARCH, AppDeviceClass.Television, AppRoute.ProviderEditor(), modalActive = false))
    }

    @Test
    fun providerEditorConsumesTvEscapingKeysAnywhereOnTheRoute() {
        tvModalEscapingKeyCodes.forEach { keyCode ->
            listOf(NativeKeyEvent.ACTION_DOWN, NativeKeyEvent.ACTION_UP).forEach { action ->
                assertEquals(
                    "Provider editor should consume keyCode=$keyCode action=$action",
                    true,
                    shouldConsumeProviderEditorTvEscapingKey(
                        keyCode = keyCode,
                        action = action,
                        deviceClass = AppDeviceClass.Television,
                        route = AppRoute.ProviderEditor(),
                        modalActive = false,
                    ),
                )
            }
        }
    }

    @Test
    fun providerEditorDoesNotConsumeEscapingKeysOnPhonesOrOtherRoutes() {
        assertEquals(
            false,
            shouldConsumeProviderEditorTvEscapingKey(
                keyCode = NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                action = NativeKeyEvent.ACTION_DOWN,
                deviceClass = AppDeviceClass.Phone,
                route = AppRoute.ProviderEditor(),
                modalActive = false,
            ),
        )
        assertEquals(
            false,
            shouldConsumeProviderEditorTvEscapingKey(
                keyCode = NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                action = NativeKeyEvent.ACTION_DOWN,
                deviceClass = AppDeviceClass.Television,
                route = AppRoute.Home,
                modalActive = false,
            ),
        )
    }

    @Test
    fun playPauseAndPlayStartDetailsPlaybackButPauseAndOkDoNot() {
        assertTrue(isDetailsPlayKey(NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertTrue(isDetailsPlayKey(NativeKeyEvent.KEYCODE_MEDIA_PLAY))
        assertFalse(isDetailsPlayKey(NativeKeyEvent.KEYCODE_MEDIA_PAUSE))
        assertFalse(isDetailsPlayKey(NativeKeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun phonesDoNotUseTvShortcuts() {
        assertNull(tvShortcutActionFor(Key.Search, AppDeviceClass.Phone, AppRoute.Home, modalActive = false))
    }

    private val tvModalEscapingKeyCodes = listOf(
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
        NativeKeyEvent.KEYCODE_TV,
    )

    @Test
    fun backAtARootTabStepsOutToTheTabBarThenConfirmsBeforeExiting() {
        // From the content rows Back only moves focus to the current tab.
        assertEquals(TvRootBackAction.FOCUS_NAVIGATION, tvRootBackAction(navigationHasFocus = false, exitArmedAt = null, now = 1_000))
        // On the tab bar the first Back asks, a second press within the window exits.
        assertEquals(TvRootBackAction.ARM_EXIT, tvRootBackAction(navigationHasFocus = true, exitArmedAt = null, now = 1_000))
        assertEquals(TvRootBackAction.EXIT, tvRootBackAction(navigationHasFocus = true, exitArmedAt = 1_000, now = 1_400))
        assertEquals(TvRootBackAction.EXIT,
            tvRootBackAction(navigationHasFocus = true, exitArmedAt = 1_000, now = 1_000 + TV_EXIT_CONFIRMATION_WINDOW_MS))
        // Back clears focus after the prompt arms; the confirmation still counts.
        assertEquals(TvRootBackAction.EXIT, tvRootBackAction(navigationHasFocus = false, exitArmedAt = 1_000, now = 2_000))
        // One physical press delivered twice must not confirm its own prompt.
        assertEquals(TvRootBackAction.IGNORE, tvRootBackAction(navigationHasFocus = true, exitArmedAt = 1_000, now = 1_005))
        // After the window the next Back asks again.
        assertEquals(TvRootBackAction.ARM_EXIT,
            tvRootBackAction(navigationHasFocus = true, exitArmedAt = 1_000, now = 1_001 + TV_EXIT_CONFIRMATION_WINDOW_MS))
    }
}
