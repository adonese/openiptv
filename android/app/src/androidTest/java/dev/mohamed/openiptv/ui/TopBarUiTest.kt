package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TopBarUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun phoneTopBarKeepsActionsVisibleWithLongProviderName() {
        val provider = longProvider()
        val selectedProvider = AtomicReference<Long?>(provider.id)
        val route = AtomicReference<AppRoute?>()
        val addClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.width(320.dp)) {
                    TopBarContent(
                        state = AppUiState(
                            initialized = true,
                            providers = listOf(provider),
                            selectedProviderId = provider.id,
                        ),
                        deviceClass = AppDeviceClass.Phone,
                        onBack = {},
                        onSelectProvider = { selectedProvider.set(it) },
                        onNavigateRoot = { route.set(it) },
                        onAddProvider = { addClicks.incrementAndGet() },
                    )
                }
            }
        }

        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).assertIsDisplayed().performClick()
        compose.onNodeWithText("All providers").assertIsDisplayed().performClick()
        compose.onNodeWithTag(TopBarTestTags.SearchAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(TopBarTestTags.AddProviderAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(TopBarTestTags.MoreAction).assertIsDisplayed().performClick()
        compose.onNodeWithText("Settings").assertIsDisplayed().performClick()

        assertEquals(null, selectedProvider.get())
        assertEquals(AppRoute.Settings, route.get())
        assertEquals(1, addClicks.get())
    }

    @Test
    fun topBarMenusSynchronouslyBridgeIntoRouteModalSuppressionWithoutDepthImbalance() {
        lateinit var routeModalState: RouteModalState
        lateinit var topBarContribution: RouteModalContribution
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                routeModalState = remember { RouteModalState() }
                topBarContribution = remember(routeModalState) {
                    RouteModalContribution(routeModalState)
                }
                Box(Modifier.width(320.dp)) {
                    TopBarContent(
                        state = AppUiState(initialized = true),
                        deviceClass = AppDeviceClass.Phone,
                        onBack = {},
                        onSelectProvider = {},
                        onNavigateRoot = {},
                        onAddProvider = {},
                        onMenuModalActiveChange = topBarContribution::update,
                    )
                }
            }
        }

        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).performClick()
        compose.runOnIdle {
            assertTrue(topBarContribution.isActive)
            assertTrue(routeModalState.isActive)
            assertEquals(1, routeModalState.depth)
        }
        compose.onNode(
            hasText("All providers") and hasAnyAncestor(hasTestTag(TopBarTestTags.ProviderMenu)),
        ).performClick()
        compose.runOnIdle {
            assertFalse(topBarContribution.isActive)
            assertFalse(routeModalState.isActive)
            assertEquals(0, routeModalState.depth)
        }

        compose.onNodeWithTag(TopBarTestTags.MoreAction).performClick()
        compose.runOnIdle {
            assertTrue(topBarContribution.isActive)
            assertTrue(routeModalState.isActive)
            assertEquals(1, routeModalState.depth)
        }
        compose.onNodeWithText("Settings").performClick()
        compose.runOnIdle {
            assertFalse(topBarContribution.isActive)
            assertFalse(routeModalState.isActive)
            assertEquals(0, routeModalState.depth)
        }
    }

    @Test
    fun providerMenuBoundsLongProviderNamesOnPhone() {
        val provider = longProvider()
        val selectedProvider = AtomicReference<Long?>()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.width(320.dp)) {
                    TopBarContent(
                        state = AppUiState(
                            initialized = true,
                            providers = listOf(provider),
                            selectedProviderId = null,
                        ),
                        deviceClass = AppDeviceClass.Phone,
                        onBack = {},
                        onSelectProvider = { selectedProvider.set(it) },
                        onNavigateRoot = {},
                        onAddProvider = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).performClick()

        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val menuWidth = compose.onNodeWithTag(TopBarTestTags.ProviderMenu)
            .fetchSemanticsNode()
            .boundsInRoot
            .width

        assertTrue(
            "Provider menu should stay within the phone width cap",
            menuWidth <= topBarProviderMenuMaxWidth(AppDeviceClass.Phone).value * density + 1f,
        )

        compose.onNodeWithText(provider.name).assertIsDisplayed().performClick()
        assertEquals(provider.id, selectedProvider.get())
    }

    @Test
    fun tvTopBarKeepsAddProviderVisibleWithLongProviderName() {
        val provider = longProvider()
        val addClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.width(520.dp)) {
                    TopBarContent(
                        state = AppUiState(
                            initialized = true,
                            providers = listOf(provider),
                            selectedProviderId = provider.id,
                        ),
                        deviceClass = AppDeviceClass.Television,
                        onBack = {},
                        onSelectProvider = {},
                        onNavigateRoot = {},
                        onAddProvider = { addClicks.incrementAndGet() },
                    )
                }
            }
        }

        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).assertIsDisplayed()
        compose.onNodeWithTag(TopBarTestTags.AddProviderAction).assertIsDisplayed().performClick()
        compose.onAllNodesWithTag(TopBarTestTags.SearchAction).assertCountEquals(0)
        compose.onAllNodesWithTag(TopBarTestTags.MoreAction).assertCountEquals(0)

        assertEquals(1, addClicks.get())
    }

    @Test
    fun providerMenuContainsTvShortcutKeys() {
        val provider = longProvider()
        val appShellKeyCount = AtomicInteger()
        val navFocusRequests = AtomicInteger()
        val route = AtomicReference<AppRoute?>()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val topBarModalActive = remember { mutableStateOf(false) }
                Box(
                    Modifier
                        .width(520.dp)
                        .onKeyEvent {
                            appShellKeyCount.incrementAndGet()
                            handleTvShortcut(
                                event = it,
                                deviceClass = AppDeviceClass.Television,
                                route = AppRoute.Home,
                                modalActive = topBarModalActive.value,
                                onFocusNavigation = { navFocusRequests.incrementAndGet() },
                                onNavigateRoot = { route.set(it) },
                            )
                        },
                ) {
                    TopBarContent(
                        state = AppUiState(
                            initialized = true,
                            providers = listOf(provider),
                            selectedProviderId = provider.id,
                        ),
                        deviceClass = AppDeviceClass.Television,
                        onBack = {},
                        onSelectProvider = {},
                        onNavigateRoot = { route.set(it) },
                        onAddProvider = {},
                        onMenuModalActiveChange = { topBarModalActive.value = it },
                    )
                }
            }
        }

        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).performClick()
        compose.onNodeWithText("All providers").assertIsDisplayed()
        listOf(
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
        ).forEach { keyCode ->
            compose.onNodeWithText("All providers").performKeyPress(nativeKey(keyCode))
        }

        compose.onNodeWithText("All providers").assertIsDisplayed()
        assertEquals(0, appShellKeyCount.get())
        assertEquals(0, navFocusRequests.get())
        assertEquals(null, route.get())
    }

    @Test
    fun moreMenuContainsShortcutKeys() {
        val appShellKeyCount = AtomicInteger()
        val route = AtomicReference<AppRoute?>()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(
                    Modifier
                        .width(320.dp)
                        .onKeyEvent {
                            appShellKeyCount.incrementAndGet()
                            false
                        },
                ) {
                    TopBarContent(
                        state = AppUiState(initialized = true),
                        deviceClass = AppDeviceClass.Phone,
                        onBack = {},
                        onSelectProvider = {},
                        onNavigateRoot = { route.set(it) },
                        onAddProvider = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(TopBarTestTags.MoreAction).performClick()
        compose.onNodeWithTag(TopBarTestTags.MoreMenu).assertIsDisplayed()
        listOf(
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
        ).forEach { keyCode ->
            compose.onNodeWithText("Settings").performKeyPress(nativeKey(keyCode))
        }

        compose.onNodeWithTag(TopBarTestTags.MoreMenu).assertIsDisplayed()
        assertEquals(0, appShellKeyCount.get())
        assertEquals(null, route.get())
    }

    private fun longProvider() = ProviderProfile(
        id = 77L,
        name = "Extremely long household provider name that must not crowd out app actions",
        type = ProviderType.XTREAM,
        serverUrl = "https://provider.example.test",
    )

    private fun nativeKey(keyCode: Int): KeyEvent =
        KeyEvent(NativeKeyEvent(NativeKeyEvent.ACTION_DOWN, keyCode))
}
