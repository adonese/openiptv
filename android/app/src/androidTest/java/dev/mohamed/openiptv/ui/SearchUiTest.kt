package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun tvSearchTextFieldUsesSearchDialog() {
        var query by mutableStateOf("")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    SearchTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = "Search all providers",
                        testTag = SearchTestTags.GlobalQuery,
                    )
                }
            }
        }

        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(TvTextInputTestTags.Title).assertTextEquals("Search all providers")
        compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()
        compose.onNodeWithTag(TvTextInputTestTags.Field)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Search))
            .performClick()
            .performTextReplacement("bbc news hd")
        compose.onNodeWithTag(TvTextInputTestTags.Field).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).assertCountEquals(0)
        compose.onNodeWithText("bbc news hd").assertIsDisplayed()
        assertEquals("bbc news hd", query)
    }

    @Test
    fun tvSearchDialogClearAppearsForNewDraftText() {
        var query by mutableStateOf("")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    SearchTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = "Search all providers",
                        testTag = SearchTestTags.GlobalQuery,
                    )
                }
            }
        }

        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithTag(TvTextInputTestTags.Clear).assertCountEquals(0)

        compose.onNodeWithTag(TvTextInputTestTags.Field)
            .performClick()
            .performTextReplacement("mistyped search")
        compose.onNodeWithTag(TvTextInputTestTags.Clear).assertIsDisplayed().performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()
        compose.onNodeWithTag(TvTextInputTestTags.Field)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onAllNodesWithTag(TvTextInputTestTags.Clear).assertCountEquals(0)
        assertEquals("", query)
    }

    @Test
    fun tvSearchDialogSelectsExistingValueForReplacement() {
        var query by mutableStateOf("old provider query")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    SearchTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = "Search all providers",
                        testTag = SearchTestTags.GlobalQuery,
                    )
                }
            }
        }

        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(TvTextInputTestTags.Field)
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.TextSelectionRange,
                    TextRange(0, "old provider query".length),
                ),
            )
            .performTextReplacement("new query")
        compose.onNodeWithTag(TvTextInputTestTags.Field).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).assertCountEquals(0)
        compose.onNodeWithText("new query").assertIsDisplayed()
        assertEquals("new query", query)
    }

    @Test
    fun tvSearchFieldBoundsLongProviderLabels() {
        val longProviderLabel = "Search Household Provider Name With Regional Sports Movies Kids News Ultra High Definition Backup Line"
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(320.dp)) {
                        SearchTextField(
                            value = "",
                            onValueChange = {},
                            label = longProviderLabel,
                            testTag = SearchTestTags.GlobalQuery,
                        )
                    }
                }
            }
        }

        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val fieldHeight = compose.onNodeWithTag(SearchTestTags.GlobalQuery)
            .fetchSemanticsNode()
            .boundsInRoot
            .height

        assertTrue("TV search field labels should stay to one line", fieldHeight <= 76f * density)
    }

    @Test
    fun tvSearchContentRendersLiveAndMovieResultsInTypeShelves() {
        val now = System.currentTimeMillis()
        val liveId = "7:live:avatar-tv"
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(640.dp).height(720.dp)) {
                        SearchContent(
                            state = AppUiState(
                                initialized = true,
                                providers = listOf(ProviderProfile(id = 7L, name = "Mixed Provider", type = ProviderType.M3U)),
                                selectedProviderId = 7L,
                                searchQuery = "avatar",
                                searchResults = listOf(
                                    MediaEntry(
                                        id = "7:movie:avatar",
                                        providerId = 7L,
                                        remoteId = "avatar",
                                        type = ContentType.MOVIE,
                                        name = "Avatar Movie",
                                    ),
                                    MediaEntry(
                                        id = liveId,
                                        providerId = 7L,
                                        remoteId = "avatar-tv",
                                        type = ContentType.LIVE,
                                        name = "Avatar TV",
                                    ),
                                ),
                                searchPrograms = mapOf(
                                    liveId to listOf(
                                        Program(
                                            id = "program:avatar-tv",
                                            providerId = 7L,
                                            channelId = "avatar-tv",
                                            title = "Avatar TV Live Now",
                                            startAt = now - 30_000L,
                                            endAt = now + 30_000L,
                                        ),
                                    ),
                                ),
                            ),
                            onSearchQueryChange = {},
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        waitForSearchCard(liveId)
        waitForSearchCard("7:movie:avatar")
        compose.onNodeWithTag(TvSearchTestTags.Query).assertIsDisplayed().assertTextEquals("avatar")
        compose.onNodeWithTag(SearchTestTags.ResultsList).assertIsDisplayed()
        compose.onNodeWithTag(TvDiscoveryTestTags.card(liveId))
            .assertIsDisplayed()
            .assert(hasContentDescription("Avatar TV Live Now", substring = true))
        compose.onNodeWithTag(TvDiscoveryTestTags.card("7:movie:avatar")).assertIsDisplayed()
        // One shelf per type, in the server's order: the movie ranked first.
        val movies = compose.onNodeWithTag(SearchTestTags.resultRow(ContentType.MOVIE)).fetchSemanticsNode().boundsInRoot
        val live = compose.onNodeWithTag(SearchTestTags.resultRow(ContentType.LIVE)).fetchSemanticsNode().boundsInRoot
        assertTrue("movies=$movies live=$live", movies.top < live.top)
        compose.onAllNodesWithText("No matches").assertCountEquals(0)
    }

    @Test
    fun tvSearchTileNamesOnlyAStandoutQualityOnTheTileAndAccessibility() {
        val entry = MediaEntry(
            id = "7:movie:quality",
            providerId = 7L,
            remoteId = "quality",
            type = ContentType.MOVIE,
            name = "Quality Movie",
            metadata = declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                fileSizeBytes = 2_500_000_000L,
                source = "XTREAM_VOD_INFO",
            ),
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(640.dp).height(720.dp)) {
                        SearchContent(
                            state = AppUiState(
                                initialized = true,
                                searchQuery = "quality",
                                searchResults = listOf(entry),
                            ),
                            onSearchQueryChange = {},
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        // The production Search projection runs off the UI thread. Await its
        // published card before checking the merged accessibility semantics.
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(entry.id)).fetchSemanticsNodes().isNotEmpty()
        }
        // Like every card, the tile names a quality only when it stands out; the size stays in Details.
        compose.onNodeWithText("4K", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText("2.5 GB", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag(TvDiscoveryTestTags.SummaryTitle).assertDoesNotExist()
        compose.onNodeWithTag(TvDiscoveryTestTags.card(entry.id))
            .assert(hasContentDescription("4K", substring = true))
    }

    @Test
    fun tvSearchQualityMetadataDoesNotInterruptHorizontalDpadFocus() {
        fun result(id: String, bytes: Long) = MediaEntry(
            id = "7:movie:$id",
            providerId = 7L,
            remoteId = id,
            type = ContentType.MOVIE,
            name = "Structured Result $id",
            metadata = declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                fileSizeBytes = bytes,
                source = "XTREAM_VOD_INFO",
            ),
        )
        val first = result("one", 1_000_000_000L)
        val second = result("two", 2_000_000_000L)
        val tvDensity = Density(density = 1f, fontScale = 1f)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) {
                    inputModeManager.requestInputMode(InputMode.Keyboard)
                }
                // Keep the horizontal-focus fixture at TV width even on a high-density phone.
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides tvDensity,
                ) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        SearchContent(
                            state = AppUiState(
                                initialized = true,
                                searchQuery = "structured",
                                searchResults = listOf(first, second),
                            ),
                            onSearchQueryChange = {},
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(first.id)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(TvDiscoveryTestTags.card(first.id))
            .assert(hasContentDescription("4K", substring = true))
        compose.onNodeWithTag(TvDiscoveryTestTags.card(first.id))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(TvDiscoveryTestTags.card(first.id))
        val firstBounds = compose.onNodeWithTag(TvDiscoveryTestTags.card(first.id)).fetchSemanticsNode().boundsInRoot
        val secondBounds = compose.onNodeWithTag(TvDiscoveryTestTags.card(second.id)).fetchSemanticsNode().boundsInRoot
        assertTrue("The horizontal-focus fixture needs two cards in the same row",
            secondBounds.left > firstBounds.left && kotlin.math.abs(firstBounds.top - secondBounds.top) < 1f)
        compose.onNodeWithTag(TvDiscoveryTestTags.card(first.id))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.waitUntilFocused(TvDiscoveryTestTags.card(second.id))
        compose.onNodeWithTag(TvDiscoveryTestTags.card(second.id)).assertIsFocused()
    }

    @Test
    fun tvSearchOpensAllDistinctProviderVersionsIncludingDifferentSubtitleTracks() {
        val arabic = MediaEntry(
            id = "7:movie:rafa-ar",
            providerId = 7L,
            remoteId = "rafa-ar",
            type = ContentType.MOVIE,
            name = "AR-DOC-S - Rafa (2026)",
        )
        val german = arabic.copy(
            id = "8:movie:rafa-de",
            providerId = 8L,
            remoteId = "rafa-de",
            name = "DE - Rafa (2026)",
        )
        val germanWithSubtitles = german.copy(
            id = "8:movie:rafa-de-subtitles",
            remoteId = "rafa-de-subtitles",
            metadata = mapOf("subtitle:selectable" to "VERIFIED", "subtitle:languages" to "en"),
        )
        val entries = listOf(arabic, german, germanWithSubtitles)
        val representative = groupSearchResults(entries)
            .single().primary
        var selectedId: String? = null
        var openedEditions: List<MediaEntry>? = null
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        SearchContent(
                            state = AppUiState(
                                initialized = true,
                                providers = listOf(
                                    ProviderProfile(id = 7L, name = "Arabic source", type = ProviderType.M3U),
                                    ProviderProfile(id = 8L, name = "German source", type = ProviderType.M3U),
                                ),
                                searchQuery = "Rafa",
                                searchResults = entries,
                            ),
                            onSearchQueryChange = {},
                            onEntryClick = { selectedId = it.id },
                            onOpenEditions = { openedEditions = it },
                        )
                    }
                }
            }
        }

        waitForSearchCard(representative.id)
        compose.onNodeWithTag(TvDiscoveryTestTags.card(representative.id))
            .assert(hasContentDescription("3 versions", substring = true))
            .performClick()
        compose.runOnIdle {
            assertEquals(entries, openedEditions)
            assertEquals(null, selectedId)
        }
        compose.onAllNodesWithText("Rafa · Editions").assertCountEquals(0)
    }

    @Test
    fun tvDiscoveryCardKeepsTitleInsideAndResumeAccessibleAtTwoHundredPercentFontScale() {
        val movie = MediaEntry(
            id = "7:movie:resume",
            providerId = 7L,
            remoteId = "resume",
            type = ContentType.MOVIE,
            name = "A Long Resumable Discovery Movie Title",
            durationMs = 5_400_000L,
            resumePositionMs = 2_400_000L,
        )
        val testDensity = Density(density = 1f, fontScale = 2f)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides testDensity,
                ) {
                    Box(Modifier.width(960.dp).height(720.dp)) {
                        SearchContent(
                            state = AppUiState(
                                initialized = true,
                                searchQuery = "resumable",
                                searchResults = listOf(movie),
                            ),
                            onSearchQueryChange = {},
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        waitForSearchCard(movie.id)
        val cardBounds = compose.onNodeWithTag(TvDiscoveryTestTags.card(movie.id)).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag(TvDiscoveryTestTags.card(movie.id))
            .assert(hasContentDescription("Resume · 50 min left", substring = true))
        // The title is named under its artwork, within the screen's width.
        val titleBounds = compose.onAllNodesWithText(movie.name, useUnmergedTree = true).fetchSemanticsNodes()
            .maxBy { it.boundsInRoot.top }.boundsInRoot
        assertTrue(titleBounds.top >= cardBounds.bottom - 1f && titleBounds.height > 0f)
        assertTrue(titleBounds.right <= with(testDensity) { 960.dp.toPx() })
        assertTrue(cardBounds.height >= with(testDensity) { 100.dp.toPx() })
    }

    @Test
    fun tvSearchContentShowsPersistentFailureWithRetryAction() {
        val retryCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(640.dp)) {
                        SearchContent(
                            state = AppUiState(
                                initialized = true,
                                searchQuery = "avatar",
                                searchError = "Unable to search library",
                            ),
                            onSearchQueryChange = {
                                assertEquals("avatar", it)
                                retryCount.incrementAndGet()
                            },
                            onEntryClick = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("Search failed").assertIsDisplayed()
        compose.onNodeWithText("Unable to search library").assertIsDisplayed()
        compose.onAllNodesWithText("No matches").assertCountEquals(0)
        compose.onNodeWithTag(SearchTestTags.Retry).assertIsDisplayed().performClick()

        assertEquals(1, retryCount.get())
    }

    @Test
    fun tvSearchDialogConsumesModalHardwareKeysBeforeRootNavigation() {
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()
        var query by mutableStateOf("")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(
                        Modifier.onKeyEvent {
                            if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                                bubbledKeyCount.incrementAndGet()
                            }
                            false
                        },
                    ) {
                        SearchTextField(
                            value = query,
                            onValueChange = { query = it },
                            label = "Search all providers",
                            testTag = SearchTestTags.GlobalQuery,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performClick()
        compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()

        listOf(
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
            NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
        ).forEach { keyCode ->
            remote.pressKey(keyCode, compose)
            compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()
        }
        assertEquals(0, bubbledKeyCount.get())

        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).assertCountEquals(0)
        assertEquals("", query)
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvSearchDialogReportsRouteModalActiveToRootShortcutGate() {
        var query by mutableStateOf("")
        var routeModalActive by mutableStateOf(false)
        val route = AtomicReference<AppRoute?>()
        val navFocusRequests = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalRouteModalActive provides { active -> routeModalActive = active },
                ) {
                    SearchTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = "Search all providers",
                        testTag = SearchTestTags.GlobalQuery,
                    )
                }
            }
        }

        compose.onNodeWithTag(SearchTestTags.GlobalQuery).performClick()
        compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()

        compose.runOnIdle {
            assertTrue(routeModalActive)
            assertTrue(
                handleTvShortcut(
                    event = nativeKeyEvent(NativeKeyEvent.KEYCODE_GUIDE),
                    deviceClass = AppDeviceClass.Television,
                    route = AppRoute.Search,
                    modalActive = routeModalActive,
                    onFocusNavigation = { navFocusRequests.incrementAndGet() },
                    onNavigateRoot = { route.set(it) },
                ),
            )
        }

        compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()
        assertEquals(null, route.get())
        assertEquals(0, navFocusRequests.get())
    }

    @Test
    fun searchTextFieldUsesSearchImeAction() {
        var query by mutableStateOf("")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                SearchTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "Search all providers",
                    modifier = Modifier.testTag(SearchTestTags.GlobalQuery),
                )
            }
        }

        compose.onNodeWithTag(SearchTestTags.GlobalQuery)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Search))
            .performClick()
            .performTextReplacement("bbc news hd")
        compose.waitForIdle()

        assertEquals("bbc news hd", query)
    }

    @Test
    fun searchTextFieldClearActionClearsNonEmptyQuery() {
        var query by mutableStateOf("bbc news hd")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                SearchTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "Search all providers",
                    modifier = Modifier.testTag(SearchTestTags.GlobalQuery),
                )
            }
        }

        compose.onNodeWithTag(SearchTestTags.ClearQuery).assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertEquals("", query)
        compose.onAllNodesWithTag(SearchTestTags.ClearQuery).assertCountEquals(0)
        compose.onNodeWithTag(SearchTestTags.GlobalQuery)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Search))
    }

    /** Default-dispatched preparation is independent of Compose's test clock. */
    private fun waitForSearchCard(entryId: String) {
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(entryId)).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
