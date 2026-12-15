package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TelevisionNavigationUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun rapidSeriesFocusAndDownEnterSeriesContentInTheRealShell() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        // The Compose test Activity skips MainActivity's account bootstrap. Restore the saved
        // account boundary before creating fixtures or starting the real application shell.
        app.container.accountSession.initialize()
        val repository = app.container.repository
        val originalSettings = repository.settings.settings.value
        var seededProviderId: Long? = null
        try {
            val providerId = runBlocking {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF) }
                val (id) = repository.saveProvider(
                    ProviderProfile(name = "Navigation focus regression", type = ProviderType.M3U),
                    ProviderSecrets(),
                    syncImmediately = false,
                )
                seededProviderId = id
                repository.database.replaceCatalog(
                    providerId = id,
                    categories = emptyList(),
                    media = listOf(
                        MediaEntry(
                            id = "$id:series:navigation-show",
                            providerId = id,
                            remoteId = "navigation-show",
                            type = ContentType.SERIES,
                            name = "Navigation Focus Show",
                        ),
                    ),
                )
                id
            }
            val viewModel = AppViewModel(app)
            compose.setContent {
                KeepScreenOnForTest()
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                OpenIptvApp(
                    viewModel = viewModel,
                    inPictureInPicture = false,
                    enterPictureInPicture = {},
                    deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle {
                viewModel.selectProvider(providerId)
                viewModel.navigateRoot(AppRoute.Library(ContentType.SERIES))
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                !viewModel.state.value.library.loading &&
                    viewModel.state.value.library.items.any { it.id == "$providerId:series:navigation-show" }
            }
            compose.runOnIdle { viewModel.navigateRoot(AppRoute.Home) }
            focusTab("Home")

            // Cross Sports, whose content uses the navigation bar as a normal header rather
            // than an overlay. Rebuilding the bar there used to reset focus back to Home.
            listOf("Home", "Live TV", "Sports").forEach { label ->
                compose.onNodeWithTag(TelevisionNavigationTestTags.item(label))
                    .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            }
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Movies")).assertIsFocused().assertIsSelected()

            // Dispatch both final presses in one main-thread turn. Series has focus, but the
            // shell still holds its Movies composition when Down arrives.
            dispatchRapidKeys(NativeKeyEvent.KEYCODE_DPAD_RIGHT, NativeKeyEvent.KEYCODE_DPAD_DOWN)

            val seriesCard = TvDiscoveryTestTags.card("$providerId:series:navigation-show")
            compose.waitUntilFocused(seriesCard, timeoutMillis = 10_000)
            compose.onNodeWithTag(seriesCard).assertIsFocused()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsSelected()
            compose.runOnIdle {
                assertEquals(AppRoute.Library(ContentType.SERIES), viewModel.state.value.route)
            }

            focusTab("Home")
            dispatchRapidKeys(
                NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                NativeKeyEvent.KEYCODE_DPAD_RIGHT,
                NativeKeyEvent.KEYCODE_DPAD_DOWN,
            )
            compose.waitUntilFocused(seriesCard, timeoutMillis = 10_000)
            compose.onNodeWithTag(seriesCard).assertIsFocused()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsSelected()
            compose.runOnIdle {
                assertEquals(AppRoute.Library(ContentType.SERIES), viewModel.state.value.route)
            }
        } finally {
            runBlocking {
                try {
                    seededProviderId?.let { repository.deleteProvider(it) }
                } finally {
                    repository.settings.update { originalSettings }
                }
            }
        }
    }

    @Test
    fun backAtARootTabStepsToTheTabBarThenAsksBeforeExiting() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        app.container.accountSession.initialize()
        val repository = app.container.repository
        val originalSettings = repository.settings.settings.value
        var seededProviderId: Long? = null
        try {
            val providerId = runBlocking {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF) }
                val (id) = repository.saveProvider(
                    ProviderProfile(name = "Back to exit", type = ProviderType.M3U),
                    ProviderSecrets(),
                    syncImmediately = false,
                )
                seededProviderId = id
                repository.database.replaceCatalog(
                    providerId = id,
                    categories = emptyList(),
                    media = listOf(
                        MediaEntry(
                            id = "$id:series:back-show", providerId = id, remoteId = "back-show",
                            type = ContentType.SERIES, name = "Back To Exit Show",
                        ),
                    ),
                )
                id
            }
            val viewModel = AppViewModel(app)
            compose.setContent {
                KeepScreenOnForTest()
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                OpenIptvApp(
                    viewModel = viewModel,
                    inPictureInPicture = false,
                    enterPictureInPicture = {},
                    deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle {
                viewModel.selectProvider(providerId)
                viewModel.navigateRoot(AppRoute.Library(ContentType.SERIES))
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                !viewModel.state.value.library.loading &&
                    viewModel.state.value.library.items.any { it.id == "$providerId:series:back-show" }
            }
            focusTab("Series")
            dispatchRapidKeys(NativeKeyEvent.KEYCODE_DPAD_DOWN)
            val card = TvDiscoveryTestTags.card("$providerId:series:back-show")
            compose.waitUntilFocused(card, timeoutMillis = 10_000)

            // Back in the content only moves to the current tab.
            val remote = DeviceRemote.create()
            remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
            compose.waitUntilFocused(TelevisionNavigationTestTags.item("Series"))
            compose.onNodeWithTag(TelevisionExitConfirmationTestTags.Hint).assertDoesNotExist()
            assertEquals(false, resumedActivity().isFinishing)

            // Back on the tab asks first; the app stays open. The prompt lasts three seconds, so
            // hold the virtual clock: idling would otherwise run its timeout immediately.
            compose.mainClock.autoAdvance = false
            remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithTag(TelevisionExitConfirmationTestTags.Hint).assertExists()
            assertEquals(false, resumedActivity().isFinishing)
            // The tab keeps focus, so the next Back is read as the confirmation.
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsFocused()
            // Without a second press the prompt goes away and nothing happens.
            compose.mainClock.advanceTimeBy(TV_EXIT_CONFIRMATION_WINDOW_MS + 500)
            compose.onNodeWithTag(TelevisionExitConfirmationTestTags.Hint).assertDoesNotExist()
            compose.mainClock.autoAdvance = true
            assertEquals(false, resumedActivity().isFinishing)
            compose.runOnIdle {
                assertEquals(AppRoute.Library(ContentType.SERIES), viewModel.state.value.route)
            }
        } finally {
            runBlocking {
                try {
                    seededProviderId?.let { repository.deleteProvider(it) }
                } finally {
                    repository.settings.update { originalSettings }
                }
            }
        }
    }

    private fun resumedActivity(): ComponentActivity {
        var activity: ComponentActivity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ComponentActivity>()
                .single()
        }
        return activity!!
    }

    @Test
    fun remoteTraversalKeepsTheFocusedTabSelectedAndItsPageVisible() {
        val state = mutableStateOf(AppUiState(route = AppRoute.Home))
        var requestedContentRoute: AppRoute? = null
        showNavigation(
            state = { state.value },
            onNavigateRoot = { state.value = state.value.copy(route = it) },
            onRequestContentFocus = { requestedContentRoute = it },
        )
        focusTab("Home")

        val tabs = listOf(
            "Live TV" to AppRoute.Library(ContentType.LIVE),
            "Sports" to AppRoute.Sports,
            "Movies" to AppRoute.Library(ContentType.MOVIE),
            "Series" to AppRoute.Library(ContentType.SERIES),
        )
        var previousLabel = "Home"
        tabs.forEach { (label, route) ->
            compose.onNodeWithTag(TelevisionNavigationTestTags.item(previousLabel))
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.onNodeWithTag(TelevisionNavigationTestTags.item(label))
                .assertIsFocused().assertIsSelected()
            compose.onNodeWithText("Page: $route").assertExists()
            compose.runOnIdle { assertEquals(route, state.value.route) }
            previousLabel = label
        }

        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series"))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.runOnIdle { assertEquals(AppRoute.Library(ContentType.SERIES), requestedContentRoute) }

        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series"))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Movies"))
            .assertIsFocused().assertIsSelected()
        compose.onNodeWithText("Page: ${AppRoute.Library(ContentType.MOVIE)}").assertExists()
    }

    @Test
    fun crossingTabsOpensOnlyTheTabWhereFocusRests() {
        val state = mutableStateOf(AppUiState(route = AppRoute.Home))
        val opened = mutableListOf<AppRoute>()
        showNavigation(
            state = { state.value },
            onNavigateRoot = { route ->
                opened += route
                state.value = state.value.copy(route = route)
            },
        )
        focusTab("Home")

        // Four presses in one main-thread turn: focus only passes Live TV, Sports and Movies.
        dispatchRapidKeys(
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
            NativeKeyEvent.KEYCODE_DPAD_RIGHT,
        )
        compose.waitUntilFocused(TelevisionNavigationTestTags.item("Series"))
        compose.waitUntil(timeoutMillis = 5_000) { state.value.route == AppRoute.Library(ContentType.SERIES) }
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsFocused().assertIsSelected()
        compose.runOnIdle { assertEquals(listOf<AppRoute>(AppRoute.Library(ContentType.SERIES)), opened) }
    }

    @Test
    fun providerFilterLivesInMoreWithTheCurrentChoiceChecked() {
        val first = ProviderProfile(id = 1L, name = "First provider", type = ProviderType.M3U)
        val second = ProviderProfile(id = 2L, name = "Second provider", type = ProviderType.M3U)
        val state = mutableStateOf(
            AppUiState(route = AppRoute.Home, providers = listOf(first, second), selectedProviderId = second.id),
        )
        var chosen: Long? = -1L
        showNavigation(
            state = { state.value },
            onNavigateRoot = {},
            onSelectProvider = { chosen = it },
        )
        // The tab bar holds tabs only; the provider is a rare choice behind More.
        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).assertDoesNotExist()
        compose.onNodeWithTag(TopBarTestTags.MoreAction).performClick()
        compose.onNodeWithTag(TopBarTestTags.ProviderSelector)
            .assertTextContains("Provider: Second provider")
            .performClick()

        fun choice(name: String) = compose.onNode(hasText(name) and hasAnyAncestor(hasTestTag(TopBarTestTags.ProviderMenu)))
        choice("Second provider").assertIsSelected()
        choice("All providers").assertIsNotSelected()
        choice("First provider").assertIsNotSelected().performClick()
        compose.runOnIdle { assertEquals(first.id, chosen) }
        compose.onNodeWithTag(TopBarTestTags.ProviderMenu).assertDoesNotExist()

        // With one provider there is nothing to choose, so More does not offer it.
        compose.runOnIdle { state.value = state.value.copy(providers = listOf(first), selectedProviderId = null) }
        compose.onNodeWithTag(TopBarTestTags.MoreAction).performClick()
        compose.onNodeWithTag(TopBarTestTags.MoreMenu).assertExists()
        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).assertDoesNotExist()
    }

    @Test
    fun downTargetsTheFocusedTabEvenBeforeTheNewPageComposes() {
        val state = AppUiState(route = AppRoute.Home)
        var navigatedRoute: AppRoute? = null
        var requestedContentRoute: AppRoute? = null
        showNavigation(
            state = { state },
            // Keep Home visible to represent a route update still waiting to compose.
            onNavigateRoot = { navigatedRoute = it },
            onRequestContentFocus = { requestedContentRoute = it },
        )
        focusTab("Home")

        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Home"))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV"))
            .assertIsFocused()
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)

        compose.runOnIdle {
            assertEquals(AppRoute.Library(ContentType.LIVE), navigatedRoute)
            assertEquals(AppRoute.Library(ContentType.LIVE), requestedContentRoute)
        }
    }

    @Test
    fun externalRouteChangeAlignsNavigationFocusWithTheVisiblePage() {
        val state = mutableStateOf(AppUiState(route = AppRoute.Home))
        showNavigation(
            state = { state.value },
            onNavigateRoot = { state.value = state.value.copy(route = it) },
        )
        focusTab("Home")

        compose.runOnIdle { state.value = state.value.copy(route = AppRoute.Library(ContentType.SERIES)) }
        compose.waitUntilFocused(TelevisionNavigationTestTags.item("Series"))
        compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series"))
            .assertIsFocused().assertIsSelected()
        compose.onNodeWithText("Page: ${AppRoute.Library(ContentType.SERIES)}").assertExists()
    }

    @Test
    fun focusingSearchActivatesSearchAndDownTargetsSearch() {
        val state = mutableStateOf(AppUiState(route = AppRoute.Home))
        var requestedContentRoute: AppRoute? = null
        showNavigation(
            state = { state.value },
            onNavigateRoot = { state.value = state.value.copy(route = it) },
            onRequestContentFocus = { requestedContentRoute = it },
        )
        compose.onNodeWithTag(TopBarTestTags.SearchAction)
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(TopBarTestTags.SearchAction)
        compose.onNodeWithTag(TopBarTestTags.SearchAction).assertIsFocused().assertIsSelected()
        compose.onNodeWithText("Page: ${AppRoute.Search}").assertExists()

        compose.onNodeWithTag(TopBarTestTags.SearchAction)
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.runOnIdle { assertEquals(AppRoute.Search, requestedContentRoute) }
    }

    private fun showNavigation(
        state: () -> AppUiState,
        onNavigateRoot: (AppRoute) -> Unit,
        onRequestContentFocus: (AppRoute) -> Unit = {},
        onSelectProvider: (Long?) -> Unit = {},
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputModeManager.requestInputMode(InputMode.Keyboard) }
                val navFocusRequester = remember { FocusRequester() }
                KeepScreenOnForTest()
                Column {
                    TelevisionTopNavigation(
                        state = state(),
                        onNavigateRoot = onNavigateRoot,
                        onSelectProvider = onSelectProvider,
                        onOpenProviderEditor = {},
                        navFocusRequester = navFocusRequester,
                        onRequestContentFocus = onRequestContentFocus,
                        onModalActiveChange = {},
                        autoDim = false,
                        revealSignal = 0,
                        dimSignal = 0,
                    )
                    Text("Page: ${state().route}")
                }
            }
        }
    }

    private fun focusTab(label: String) {
        compose.onNodeWithTag(TelevisionNavigationTestTags.item(label))
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(TelevisionNavigationTestTags.item(label))
    }

    private fun dispatchRapidKeys(vararg keys: Int) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ComponentActivity>()
                .single()
            keys.forEach { key ->
                activity.dispatchKeyEvent(NativeKeyEvent(NativeKeyEvent.ACTION_DOWN, key))
                activity.dispatchKeyEvent(NativeKeyEvent(NativeKeyEvent.ACTION_UP, key))
            }
        }
    }
}
