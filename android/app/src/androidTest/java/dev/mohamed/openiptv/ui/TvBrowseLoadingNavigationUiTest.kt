package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.zIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real TV navigation and browse focus while independent catalog/feed loads are outstanding. */
@RunWith(AndroidJUnit4::class)
class TvBrowseLoadingNavigationUiTest {
    @get:Rule val compose = createComposeRule()

    private val series = AppRoute.Library(ContentType.SERIES)
    private val route = mutableStateOf<AppRoute>(series)
    private val loading = mutableStateOf(true)
    private val shelves = mutableStateOf(listOf(shelf("saved")))
    private val contentSignal = mutableIntStateOf(0)
    private val journey = BrowseJourneyState()

    @Test
    fun remoteInputAfterClickingSeriesDoesNotActivateHome() {
        showBrowse()
        enterSeries()
        // Go through Android for both inputs so this exercises the touch-mode transition.
        val tab = compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series"))
            .fetchSemanticsNode().boundsInWindow.center
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        assertTrue(device.click(tab.x.toInt(), tab.y.toInt()))
        compose.waitForIdle()
        assertSeriesSelected()

        DeviceRemote.create().pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)

        assertSeriesSelected()
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsFocused()
    }

    @Test
    fun rightDuringLoadingIsNotUndoneWhenRefreshFinishes() {
        showBrowse()
        enterSeries()
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("saved-1").assertIsFocused()

        compose.runOnIdle { loading.value = false }

        compose.onNodeWithTag("saved-1").assertIsFocused()
        assertSeriesSelected()
        compose.runOnIdle { assertNull(journey.pendingFocusRestore("library-series")) }
    }

    @Test
    fun returningToTheSeriesTabDuringLoadingIsNotUndoneWhenRefreshFinishes() {
        showBrowse()
        enterSeries()
        press(NativeKeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsFocused()

        compose.runOnIdle { loading.value = false }

        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsFocused()
        assertSeriesSelected()
    }

    @Test
    fun replacingTheFocusedLoadingShelfDoesNotNavigateToHome() {
        showBrowse()
        enterSeries()
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("saved-1").assertIsFocused()

        // Cached cards can be replaced while the other, independent request is still loading.
        compose.runOnIdle { shelves.value = listOf(shelf("fresh")) }
        assertSeriesSelected()
        // If removal recovers focus to the tab, Down must enter the replacement cards.
        // Right on a focused Series tab would intentionally open Search.
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused("fresh-0")
        press(NativeKeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("fresh-1").assertIsFocused()
        compose.runOnIdle { loading.value = false }

        compose.onNodeWithTag("fresh-1").assertIsFocused()
        assertSeriesSelected()
    }

    private fun showBrowse() {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val navigation = remember { FocusRequester() }
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalTelevisionNavigationFocusRequester provides navigation,
                    LocalBrowseJourneyState provides journey,
                    LocalBrowseJourneyRouteKey provides "library-series",
                    LocalBrowseJourneyFocusRestoreSettled provides !loading.value,
                    LocalContentFocusSignal provides contentSignal.intValue,
                    LocalTvShellContentTopInset provides TvBrowseNavigationOverlayHeight,
                ) {
                    KeepScreenOnForTest()
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) {
                            TelevisionTopNavigation(
                                state = AppUiState(route = route.value),
                                onNavigateRoot = { route.value = it },
                                onSelectProvider = {},
                                onOpenProviderEditor = {},
                                navFocusRequester = navigation,
                                onRequestContentFocus = {
                                    journey.cancelFocusRestore("library-series")
                                    contentSignal.intValue++
                                },
                                onModalActiveChange = {},
                                autoDim = true,
                                revealSignal = 0,
                                dimSignal = 0,
                                modifier = Modifier.zIndex(2f),
                            )
                            if (route.value == series) {
                                TvBrowseRenderer(
                                    routeKey = "library:series",
                                    resetKey = "series",
                                    shelves = shelves.value,
                                    previewCoordinator = null,
                                    onItemClick = {},
                                    resolveMissingFocusTarget = !loading.value,
                                )
                            } else {
                                Text("Page: ${route.value}")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun enterSeries() {
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series"))
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        press(NativeKeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused("saved-0")
    }

    private fun press(key: Int) = compose.onRoot().pressRemoteKey(key, compose)

    private fun assertSeriesSelected() {
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsSelected()
        compose.runOnIdle { assertEquals(series, route.value) }
    }

    private fun shelf(id: String) = TvBrowseShelf(
        key = id,
        title = "Series picks",
        items = (0..5).map { index ->
            val key = "$id-$index"
            val entry = MediaEntry(
                id = key, providerId = 1L, remoteId = key,
                type = ContentType.SERIES, name = "Series $index",
            )
            TvBrowseItem(key, entry, entry.name, "Drama", testTag = key)
        },
    )
}
