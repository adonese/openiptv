package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.account.RecentSearch
import dev.mohamed.openiptv.account.SearchAssistance
import dev.mohamed.openiptv.account.SearchSuggestion
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvSearchScreenUiTest {
    @get:Rule val compose = createComposeRule()

    private var state by mutableStateOf(AppUiState(route = AppRoute.Search, settings = AppSettings(previewMode = PreviewMode.OFF)))
    private var assistance by mutableStateOf(SearchAssistance())
    private val typed = mutableListOf<String>()
    private val submitted = mutableListOf<String>()
    private val deleted = mutableListOf<RecentSearch?>()
    private val replayedTypes = mutableListOf<ContentType?>()
    private var retries = 0

    @Test
    fun keysTypeSpaceEraseAndClearWithoutSavingEveryKeyPress() {
        showSearch()
        focus(TvSearchTestTags.key("a"))
        press(TvSearchTestTags.key("a"), KeyEvent.KEYCODE_DPAD_CENTER)
        assertQuery("a")
        press(TvSearchTestTags.key("a"), KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntilFocused(TvSearchTestTags.key("b"))
        press(TvSearchTestTags.key("b"), KeyEvent.KEYCODE_DPAD_CENTER)
        assertQuery("ab")
        focus(TvSearchTestTags.Space)
        press(TvSearchTestTags.Space, KeyEvent.KEYCODE_DPAD_CENTER)
        press(TvSearchTestTags.Space, KeyEvent.KEYCODE_DPAD_CENTER)
        assertQuery("ab ")
        focus(TvSearchTestTags.Delete)
        press(TvSearchTestTags.Delete, KeyEvent.KEYCODE_DPAD_CENTER)
        assertQuery("ab")
        compose.onNodeWithTag(TvSearchTestTags.Query).assertTextEquals("ab")
        focus(TvSearchTestTags.Clear)
        press(TvSearchTestTags.Clear, KeyEvent.KEYCODE_DPAD_CENTER)
        assertQuery("")
        compose.onNodeWithTag(TvSearchTestTags.Prompt).assertIsDisplayed()
        // Typing searches as it goes; only a chosen query or an opened result is remembered.
        compose.runOnIdle { assertEquals(emptyList<String>(), submitted) }
    }

    @Test
    fun hardwareKeysTypeFasterThanFramesAndFireTvMediaKeysEdit() {
        showSearch()
        focus(TvSearchTestTags.key("a"))
        compose.onNodeWithTag(TvSearchTestTags.key("a")).performKeyInput {
            listOf(KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_E).forEach { pressKey(nativeKeyEvent(it).key) }
        }
        assertQuery("the")
        press(TvSearchTestTags.key("a"), KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        press(TvSearchTestTags.key("a"), KeyEvent.KEYCODE_X)
        assertQuery("the x")
        press(TvSearchTestTags.key("a"), KeyEvent.KEYCODE_MEDIA_REWIND)
        assertQuery("the ")
        press(TvSearchTestTags.key("a"), KeyEvent.KEYCODE_DEL)
        assertQuery("the")
        // Typing never activated the focused key.
        compose.onNodeWithTag(TvSearchTestTags.key("a")).assertIsFocused()
    }

    @Test
    fun resultsSitBesideTheKeysBestTypeFirstAndTheRemoteMovesBetweenThem() {
        val movies = (0..2).map { result(it, ContentType.MOVIE) }
        val series = (3..14).map { result(it, ContentType.SERIES) }
        state = state.copy(searchQuery = "search result", searchResults = movies + series)
        showSearch()
        waitForCard(movies.first())

        val viewport = compose.onNodeWithTag(VIEWPORT).fetchSemanticsNode().boundsInRoot
        val keyboard = compose.onNodeWithTag(TvSearchTestTags.Keyboard).fetchSemanticsNode().boundsInRoot
        val movieRow = compose.onNodeWithTag(SearchTestTags.resultRow(ContentType.MOVIE)).fetchSemanticsNode().boundsInRoot
        val seriesRow = compose.onNodeWithTag(SearchTestTags.resultRow(ContentType.SERIES)).fetchSemanticsNode().boundsInRoot
        assertTrue("Results sit beside the keyboard: keys=$keyboard movies=$movieRow", movieRow.left >= keyboard.right)
        assertTrue("The best match's type leads: movies=$movieRow series=$seriesRow", movieRow.top < seriesRow.top)
        assertTrue("The next row stays discoverable", seriesRow.top < viewport.bottom)
        val first = card(movies[0]).fetchSemanticsNode().boundsInRoot
        val second = card(movies[1]).fetchSemanticsNode().boundsInRoot
        assertEquals(first.top, second.top, 1f)
        assertTrue(second.left > first.right)
        compose.onAllNodesWithTag(MediaCardTestTags.BackdropArtwork, useUnmergedTree = true).assertCountEquals(0)
        captureUiUxScreen("tv-search-results")

        // Right from the keyboard's last column enters the results beside it.
        focus(TvSearchTestTags.key("f"))
        move(TvSearchTestTags.key("f"), KeyEvent.KEYCODE_DPAD_RIGHT, tag(movies[0]))
        move(tag(movies[0]), KeyEvent.KEYCODE_DPAD_RIGHT, tag(movies[1]))
        move(tag(movies[1]), KeyEvent.KEYCODE_DPAD_DOWN, tag(series[1]))
        (2..8).forEach { index -> move(tag(series[index - 1]), KeyEvent.KEYCODE_DPAD_RIGHT, tag(series[index])) }
        card(series[8]).assertIsDisplayed()
        move(tag(series[8]), KeyEvent.KEYCODE_DPAD_UP, tag(movies[2]))
        move(tag(movies[2]), KeyEvent.KEYCODE_DPAD_LEFT, tag(movies[1]))
        move(tag(movies[1]), KeyEvent.KEYCODE_DPAD_LEFT, tag(movies[0]))
        // Left from the first result returns to the key last used, as does Back.
        move(tag(movies[0]), KeyEvent.KEYCODE_DPAD_LEFT, TvSearchTestTags.key("f"))
        move(TvSearchTestTags.key("f"), KeyEvent.KEYCODE_DPAD_RIGHT, tag(movies[0]))
        move(tag(movies[0]), KeyEvent.KEYCODE_BACK, TvSearchTestTags.key("f"))
    }

    @Test
    fun aCardNamesItsYearVersionsAndStandoutQuality() {
        val english = result(0, ContentType.SERIES).copy(name = "EN - Hunter x Hunter (2011)")
        val arabic = result(1, ContentType.SERIES).copy(name = "AR-SUBS - Hunter x Hunter (2011)")
        var opened: List<MediaEntry>? = null
        state = state.copy(searchQuery = "hunter", searchResults = listOf(english, arabic))
        showSearch(onOpenEditions = { opened = it })
        waitForCard(english)
        card(english).assert(hasContentDescription("Hunter x Hunter. 2011 · 2 versions"))
        card(english).performClick()
        compose.runOnIdle { assertEquals(listOf(english, arabic), opened) }
    }

    @Test
    fun blankSearchOffersRecentSearchesThatFitAndReplay() {
        assistance = SearchAssistance(recentSearches = listOf(
            RecentSearch("Yesterday", ContentType.SERIES, ""),
            // Saved under the old type filter as well; listed once.
            RecentSearch("Yesterday", null, ""),
            RecentSearch("Older", ContentType.MOVIE, ""),
            RecentSearch("Oldest one", null, ""),
            RecentSearch("Fourth", null, ""),
        ))
        showSearch()
        compose.onNodeWithTag(TvSearchTestTags.Prompt).assertIsDisplayed()
        // A heading, how to remove one, and three recent searches fit under the keys on a 540 dp TV screen.
        val viewport = compose.onNodeWithTag(VIEWPORT).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Recent searches").assertIsDisplayed()
        compose.onNodeWithText("Hold OK to remove").assertIsDisplayed()
        compose.onAllNodesWithTag(TvSearchTestTags.recent("Yesterday")).assertCountEquals(1)
        val last = compose.onNodeWithTag(TvSearchTestTags.recent("Oldest one")).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The last recent search must be on screen: $last", last.bottom <= viewport.bottom)
        compose.onAllNodesWithTag(TvSearchTestTags.recent("Fourth")).assertCountEquals(0)
        captureUiUxScreen("tv-search-blank")

        // Down from the bottom row of keys reaches the recent searches.
        focus(TvSearchTestTags.key("5"))
        move(TvSearchTestTags.key("5"), KeyEvent.KEYCODE_DPAD_DOWN, TvSearchTestTags.recent("Yesterday"))
        press(TvSearchTestTags.recent("Yesterday"), KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals(listOf("Yesterday"), submitted)
            assertEquals("Yesterday", state.searchQuery)
            // Saved again under its own type rather than as a second entry.
            assertEquals(listOf<ContentType?>(ContentType.SERIES), replayedTypes)
        }
        // The chosen row leaves with the recent searches; focus waits on the last key used.
        compose.waitUntilFocused(TvSearchTestTags.key("5"))
    }

    @Test
    fun holdingARecentSearchForgetsIt() {
        val yesterday = RecentSearch("Yesterday", ContentType.SERIES, "")
        val older = RecentSearch("Older", ContentType.MOVIE, "")
        assistance = SearchAssistance(recentSearches = listOf(yesterday, older))
        showSearch()
        compose.onNodeWithTag(TvSearchTestTags.recent("Older")).performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(listOf<RecentSearch?>(older), deleted) }
        compose.onAllNodesWithTag(TvSearchTestTags.recent("Older")).assertCountEquals(0)
        compose.onNodeWithTag(TvSearchTestTags.recent("Yesterday")).assertIsDisplayed()
    }

    @Test
    fun aChosenSuggestionSearchesAndHandsFocusToItsResults() {
        val match = result(0, ContentType.SERIES).copy(name = "Match title")
        state = state.copy(searchQuery = "matc")
        assistance = SearchAssistance(suggestions = listOf(SearchSuggestion("Match title", "id", "Match title", ContentType.SERIES)))
        showSearch()
        val suggestion = TvSearchTestTags.suggestion("Match title")
        compose.waitUntil(5_000L) { compose.onAllNodesWithTag(suggestion).fetchSemanticsNodes().isNotEmpty() }
        focus(suggestion)
        press(suggestion, KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals(listOf("Match title"), submitted) }
        compose.runOnIdle { state = state.copy(searchResults = listOf(match), searchLoading = false) }
        compose.waitUntilFocused(tag(match), timeoutMillis = 10_000L)
    }

    @Test
    fun theLastResultsStayWhileTheNextQueryLoadsThenNoMatchesSaysSo() {
        val movie = result(0, ContentType.MOVIE).copy(name = "Journey Film")
        val series = result(1, ContentType.SERIES).copy(name = "Journey Series")
        state = state.copy(searchQuery = "jour", searchResults = listOf(movie))
        showSearch()
        waitForCard(movie)
        compose.runOnIdle { state = state.copy(searchQuery = "journ", searchResults = emptyList(), searchLoading = true) }
        compose.waitForIdle()
        card(movie).assertIsDisplayed()
        compose.onAllNodesWithTag(TvSearchTestTags.NoMatches).assertCountEquals(0)
        compose.runOnIdle { state = state.copy(searchResults = listOf(series), searchLoading = false) }
        waitForCard(series)
        compose.onAllNodesWithTag(tag(movie)).assertCountEquals(0)

        compose.runOnIdle { state = state.copy(searchQuery = "journx", searchResults = emptyList(), searchLoading = true) }
        compose.runOnIdle { state = state.copy(searchLoading = false) }
        compose.waitUntil(10_000L) { compose.onAllNodesWithTag(TvSearchTestTags.NoMatches).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag(tag(series)).assertCountEquals(0)
    }

    @Test
    fun aFailedSearchOffersRetry() {
        state = state.copy(searchQuery = "avatar", searchError = "Unable to search library")
        showSearch()
        compose.waitUntil(10_000L) { compose.onAllNodesWithText("Search failed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Search failed").assertIsDisplayed()
        compose.onNodeWithText("Unable to search library").assertIsDisplayed()
        compose.onNodeWithTag(SearchTestTags.Retry).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun arabicLettersTypeFromAGridThatReadsRightToLeft() {
        showSearch()
        focus(TvSearchTestTags.Layout)
        press(TvSearchTestTags.Layout, KeyEvent.KEYCODE_DPAD_CENTER)
        val alef = TvSearchTestTags.key("ا")
        compose.waitUntil(5_000L) { compose.onAllNodesWithTag(alef).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag(TvSearchTestTags.key("a")).assertCountEquals(0)
        val alefBounds = compose.onNodeWithTag(alef).fetchSemanticsNode().boundsInRoot
        val baBounds = compose.onNodeWithTag(TvSearchTestTags.key("ب")).fetchSemanticsNode().boundsInRoot
        assertTrue("Alef starts the grid on the right: alef=$alefBounds ba=$baBounds", alefBounds.left > baBounds.left)
        focus(alef)
        press(alef, KeyEvent.KEYCODE_DPAD_CENTER)
        assertQuery("ا")
        captureUiUxScreen("tv-search-arabic")
    }

    private fun showSearch(onOpenEditions: (List<MediaEntry>) -> Unit = {}) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(1f, 1f),
                    LocalTvShellContentTopInset provides TvBrowseNavigationOverlayHeight,
                    LocalSearchAssistanceUi provides SearchAssistanceUi(
                        data = assistance,
                        request = { _, _ -> },
                        submit = {},
                        selectType = { type -> replayedTypes += type },
                        delete = { recent ->
                            deleted += recent
                            assistance = assistance.copy(
                                recentSearches = if (recent == null) emptyList() else assistance.recentSearches - recent,
                            )
                        },
                    ),
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.size(960.dp, 540.dp).testTag(VIEWPORT)) {
                        SearchContent(
                            state = state,
                            onSearchQueryChange = { query ->
                                submitted += query
                                state = state.copy(searchQuery = query, searchResults = emptyList(), searchLoading = true)
                            },
                            onRetrySearch = { retries++ },
                            onEntryClick = {},
                            onOpenEditions = onOpenEditions,
                            onTypeSearchQuery = { query ->
                                typed += query
                                state = state.copy(searchQuery = query)
                            },
                            readSearchQuery = { state.searchQuery },
                        )
                    }
                }
            }
        }
    }

    private fun focus(tag: String) {
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(tag)
    }

    private fun press(tag: String, keyCode: Int) = compose.onNodeWithTag(tag).pressRemoteKey(keyCode, compose)

    private fun move(from: String, keyCode: Int, to: String) {
        press(from, keyCode)
        compose.waitUntilFocused(to)
        compose.onNodeWithTag(to).assertIsDisplayed().assertIsFocused()
    }

    private fun assertQuery(expected: String) = compose.runOnIdle { assertEquals(expected, state.searchQuery) }

    private fun tag(entry: MediaEntry) = TvDiscoveryTestTags.card(entry.id)

    private fun card(entry: MediaEntry) = compose.onNodeWithTag(tag(entry))

    private fun waitForCard(entry: MediaEntry) = compose.waitUntil(10_000L) {
        compose.onAllNodesWithTag(tag(entry)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun result(index: Int, type: ContentType) = MediaEntry(
        id = "tv-search-$index", providerId = 1L, remoteId = "result-$index", type = type,
        name = "Search result ${index.toString().padStart(2, '0')}",
    )

    private companion object {
        const val VIEWPORT = "tv-search-viewport"
    }
}
