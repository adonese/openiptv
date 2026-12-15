package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import androidx.compose.ui.semantics.SemanticsActions
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLiveStreamChooserUiTest {
    @get:Rule val compose = createComposeRule()
    private val remote = DeviceRemote.create()
    private fun live(id: Int) = MediaEntry("offer-$id", 1L, "$id", ContentType.LIVE, name = "Same match")

    @Test fun terminalEmptyRemoteEditUsesExistingEditorAndPreservesQueryUntilSubmitted() {
        val submissions = mutableListOf<String>()
        val state = AppUiState(searchQuery = "match", searchLiveFixtureIntent = 1,
            settings = AppSettings(previewMode = PreviewMode.OFF))
        showRecoveryChooser(state = { state }, onQuery = { submissions += it })

        compose.onNodeWithTag(LiveStreamChooserTags.Empty).assertIsDisplayed()
        compose.onAllNodesWithTag(LiveStreamChooserTags.Preview).assertCountEquals(0)
        compose.onAllNodesWithTag(LiveStreamChooserTags.Watch).assertCountEquals(0)
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(TvTextInputTestTags.Field).assertTextContains("match")
        compose.runOnIdle { assertEquals(emptyList<String>(), submissions) }
        closeSoftKeyboard()
        remote.pressKey(KeyEvent.KEYCODE_BACK, compose)
        compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).assertCountEquals(0)
        compose.waitUntilFocused(SearchTestTags.GlobalQuery)
        compose.runOnIdle { assertEquals(emptyList<String>(), submissions) }

        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(TvTextInputTestTags.Field).performTextReplacement("team")
        closeSoftKeyboard()
        compose.onNodeWithTag(TvTextInputTestTags.Done).performClick()
        compose.runOnIdle { assertEquals(listOf("team"), submissions) }
        compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).assertCountEquals(0)
    }

    @Test fun incompleteRetryKeepsHeaderReachableAndPartialOffersSelectable() {
        var state by mutableStateOf(AppUiState(searchQuery = "match", searchResultsComplete = false,
            searchError = "Search failed", settings = AppSettings(previewMode = PreviewMode.OFF)))
        var retries = 0
        var watched: String? = null
        showRecoveryChooser(state = { state }, onRetry = {
            retries++
            state = state.copy(searchLoading = true, searchError = null)
        }, onEntry = { watched = it.id })

        compose.onNodeWithTag(LiveStreamChooserTags.Incomplete).assertIsDisplayed()
        compose.onAllNodesWithTag(LiveStreamChooserTags.Empty).assertCountEquals(0)
        compose.onAllNodesWithTag(LiveStreamChooserTags.Watch).assertCountEquals(0)
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.SearchRetry).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsFocused()
        compose.onNodeWithTag(LiveStreamChooserTags.Loading).assertIsDisplayed()
        compose.onAllNodesWithTag(LiveStreamChooserTags.Empty).assertCountEquals(0)
        compose.onAllNodesWithTag(LiveStreamChooserTags.Preview).assertCountEquals(0)
        compose.runOnIdle { assertEquals(1, retries); assertEquals("match", state.searchQuery) }
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        // A stopped, incomplete request without an error message is still not a no-match result.
        compose.runOnIdle { state = state.copy(searchLoading = false) }
        compose.onNodeWithTag(LiveStreamChooserTags.Incomplete).assertIsDisplayed()
        compose.onAllNodesWithTag(LiveStreamChooserTags.Empty).assertCountEquals(0)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.SearchRetry).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsFocused()
        // First partial offers remove the focused recovery control before the search settles.
        compose.runOnIdle { state = state.copy(searchResults = listOf(live(1), live(2))) }
        compose.waitUntilFocused(SearchTestTags.GlobalQuery)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-2")).assertIsFocused()
        compose.runOnIdle { state = state.copy(searchLoading = false, searchError = "Partial results") }
        compose.onNodeWithTag(RefreshStatusTestTags.Retry).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsFocused()
        compose.runOnIdle { assertEquals(3, retries); assertEquals("match", state.searchQuery) }
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-2")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.Watch).assertIsFocused().assertIsEnabled()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-2")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertEquals("offer-2", watched) }
    }

    @Test fun firstPartialOffersDoNotStealFocusFromHeaderOrOpenEditor() {
        var state by mutableStateOf(AppUiState(searchQuery = "match", searchLoading = true,
            searchResultsComplete = false, settings = AppSettings(previewMode = PreviewMode.OFF)))
        showRecoveryChooser(state = { state })
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.runOnIdle { state = state.copy(searchResults = listOf(live(1))) }
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsFocused()
        compose.runOnIdle { state = state.copy(searchResults = emptyList()) }
        // Native remote injection does not wait for recomposition before sending the key.
        // Establish the empty layout and retained header focus before testing its Down route.
        compose.onNodeWithTag(LiveStreamChooserTags.Loading).assertIsDisplayed()
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsDisplayed()
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).assertDoesNotExist()
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsFocused()
        reportRecoveryFocus("before-down")
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        reportRecoveryFocus("after-down")
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        // Opening a native dialog is asynchronous; establish editor readiness before
        // publishing results so a failure identifies arrival handling, not window startup.
        compose.waitUntilFocused(TvTextInputTestTags.Field)
        compose.onNodeWithTag(TvTextInputTestTags.Field).assertIsFocused()
        compose.runOnIdle { state = state.copy(searchResults = listOf(live(1))) }
        compose.onNodeWithTag(TvTextInputTestTags.Field).assertIsFocused().assertTextContains("match")
        closeSoftKeyboard()
        remote.pressKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntilFocused(SearchTestTags.GlobalQuery)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).assertIsFocused()
    }

    @Test fun firstFixtureOffersDoNotStealFocusFromOpenEditor() {
        var state by mutableStateOf(AppUiState(searchQuery = "match", searchLiveFixtureIntent = 1,
            searchLoading = true, searchResultsComplete = false, settings = AppSettings(previewMode = PreviewMode.OFF)))
        showRecoveryChooser(state = { state })
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.EditSearch).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        // Opening a native dialog is asynchronous; establish editor readiness before
        // publishing results so a failure identifies arrival handling, not window startup.
        compose.waitUntilFocused(TvTextInputTestTags.Field)
        compose.onNodeWithTag(TvTextInputTestTags.Field).assertIsFocused()
        compose.runOnIdle { state = state.copy(searchResults = listOf(live(1))) }
        compose.onNodeWithTag(TvTextInputTestTags.Field).assertIsFocused().assertTextContains("match")
        closeSoftKeyboard()
        remote.pressKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntilFocused(SearchTestTags.GlobalQuery)
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).assertIsFocused()
    }

    private fun reportRecoveryFocus(phase: String) {
        val focused = compose.onAllNodes(isFocused(), useUnmergedTree = true)
            .fetchSemanticsNodes().joinToString { it.config.toString() }
        println("RecoveryFocus[$phase] semantics=$focused")
        compose.runOnIdle {
            val activities = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
            println("RecoveryFocus[$phase] native=" + activities.joinToString {
                "${it.javaClass.simpleName}: windowFocused=${it.window.decorView.hasWindowFocus()}"
            })
        }
    }

    private fun showRecoveryChooser(
        state: () -> AppUiState,
        onQuery: (String) -> Unit = {},
        onRetry: () -> Unit = {},
        onEntry: (MediaEntry) -> Unit = {},
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.size(960.dp, 540.dp).onPreviewKeyEvent {
                        println("RecoveryFocus[input] $it")
                        false
                    }) {
                        TvLiveStreamChooser(
                            state = state(), providerName = null, providerLabels = emptyMap(),
                            onSearchQueryChange = onQuery, onRetrySearch = onRetry, onEntryClick = onEntry,
                            onSelectType = {}, resolvePreviewPlayback = { awaitCancellation() },
                            onPreviewQualityObserved = { _, _ -> },
                        )
                    }
                }
            }
        }
    }

    @Test fun remoteWatchAndBackRestoreExactOfferDespiteMetadataAndAppend() = checkWatchRestore(terminalError = false)

    @Test fun removedWatchedOfferFallsBackAfterTerminalIncompleteSearchFailure() = checkWatchRestore(terminalError = true)

    private fun checkWatchRestore(terminalError: Boolean) {
        var state by mutableStateOf(AppUiState(route = AppRoute.Search, searchQuery = "match", searchLiveFixtureIntent = 1,
            searchResults = (1..8).map(::live), settings = AppSettings(previewMode = PreviewMode.OFF)))
        var playing by mutableStateOf(false)
        var watched: String? = null
        val journey = BrowseJourneyState()
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journey, LocalBrowseJourneyRouteKey provides "search") {
                    KeepScreenOnForTest()
                    Box(Modifier.size(960.dp, 540.dp)) {
                        if (playing) {
                            Text("Playback requested")
                            BackHandler { journey.requestFocusRestore("search"); playing = false }
                        } else holder.SaveableStateProvider("search") {
                            SearchContent(state, onSearchQueryChange = {}, onEntryClick = { watched = it.id; playing = true })
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).assertIsFocused()
        repeat(5) { remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose) }
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-6")).assertIsFocused()
        compose.runOnIdle { state = state.copy(searchResults = state.searchResults.reversed().map { if (it.id == "offer-6") it.copy(observedVideoHeight = 1080, observedVideoWidth = 1920) else it } + live(9)) }
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-6")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.Watch).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-6")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle { assertEquals("offer-6", watched) }
        remote.pressKey(KeyEvent.KEYCODE_BACK, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-6")).assertIsFocused().assertIsDisplayed()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-5")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-6")).assertIsFocused()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.runOnIdle {
            state = state.copy(searchResults = emptyList(), searchLoading = false,
                searchResultsComplete = !terminalError, searchError = if (terminalError) "Provider unavailable" else null)
        }
        remote.pressKey(KeyEvent.KEYCODE_BACK, compose)
        compose.waitUntilFocused(SearchTestTags.GlobalQuery)
        compose.runOnIdle { assertEquals(null, journey.pendingFocusRestore("search")) }
    }

    @Test fun fixtureIntentShowsLiveOffersThenSearchReturnsToEveryType() {
        val film = live(2).copy(type = ContentType.MOVIE, name = "Match film")
        var state by mutableStateOf(AppUiState(route = AppRoute.Search, searchQuery = "match",
            searchResults = listOf(live(1), film), settings = AppSettings(previewMode = PreviewMode.OFF)))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    SearchContent(state, onSearchQueryChange = {}, onEntryClick = {})
                }
            }
        }
        compose.onNodeWithTag(TvSearchTestTags.Keyboard).assertIsDisplayed()
        compose.runOnIdle { state = state.copy(searchLiveFixtureIntent = 2, searchResults = listOf(live(1), live(3))) }
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).assertIsDisplayed()
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-3")).assertIsDisplayed()
        compose.onAllNodesWithTag(TvSearchTestTags.Keyboard).assertCountEquals(0)
        // Leaving the fixture brings back the keyboard with every type, live channels included.
        compose.runOnIdle { state = state.copy(searchLiveFixtureIntent = null, searchResults = listOf(live(1), film)) }
        compose.onNodeWithTag(TvSearchTestTags.Keyboard).assertIsDisplayed()
        compose.waitUntil(10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(film.id)).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag(TvDiscoveryTestTags.card("offer-1")).fetchSemanticsNodes().isNotEmpty()
        }
    }
    @Test fun headerFocusDoesNotResolvePreviewAndLeavingComparisonCancelsIt() {
        val resolutions = AtomicInteger()
        val cancellations = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.size(960.dp, 540.dp)) {
                        TvLiveStreamChooser(
                            state = AppUiState(searchQuery = "match", searchResults = listOf(live(1)), settings = AppSettings(previewMode = PreviewMode.ALWAYS)),
                            providerName = null, providerLabels = emptyMap(), onSearchQueryChange = {}, onRetrySearch = {},
                            onEntryClick = {}, onSelectType = {}, onPreviewQualityObserved = { _, _ -> },
                            resolvePreviewPlayback = {
                                resolutions.incrementAndGet()
                                try { awaitCancellation() } finally { cancellations.incrementAndGet() }
                            },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        Thread.sleep(2300)
        compose.runOnIdle { assertEquals(0, resolutions.get()) }
        compose.onNodeWithTag(LiveStreamChooserTags.row("offer-1")).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntil(8000) { resolutions.get() == 1 }
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntil(3000) { cancellations.get() == 1 }
        compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsFocused()
    }

    @Test fun mixedSearchOpensEachLiveOfferDirectlyWithoutVersions() {
        var opened: String? = null
        var editions = 0
        val movie = live(3).copy(type = ContentType.MOVIE, name = "A film")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.size(960.dp, 540.dp)) {
                        SearchContent(AppUiState(searchQuery = "match", searchResults = listOf(live(1), movie, live(2)), settings = AppSettings(previewMode = PreviewMode.OFF)),
                            onSearchQueryChange = {}, onEntryClick = { opened = it.id }, onOpenEditions = { editions++ })
                    }
                }
            }
        }
        compose.waitUntil(10000) { compose.onAllNodesWithTag(TvDiscoveryTestTags.card("offer-2")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TvDiscoveryTestTags.card("offer-2")).performClick()
        compose.runOnIdle { assertEquals("offer-2", opened); assertEquals(0, editions) }
    }

}
