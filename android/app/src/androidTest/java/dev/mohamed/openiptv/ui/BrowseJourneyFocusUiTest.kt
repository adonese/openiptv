package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class BrowseJourneyFocusUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun dpadOpenAndBackRestoreTheFocusedScrolledCard() {
        val remote = DeviceRemote.create()
        val media = (0 until 24).map(::channel)
        val clickCount = AtomicInteger()
        val clickedMediaId = AtomicReference<String?>(null)
        val composedRoute = AtomicReference("uncomposed")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val journeyState = remember {
                    BrowseJourneyState().apply {
                        rememberFocusedTarget(BROWSE_KEY, media[TARGET_INDEX].id)
                        requestFocusRestore(BROWSE_KEY)
                    }
                }
                val stateHolder = rememberSaveableStateHolder()
                var showingDetails by remember { mutableStateOf(false) }
                SideEffect { composedRoute.set(if (showingDetails) "details" else "browse") }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journeyState,
                ) {
                    KeepScreenOnForTest()
                    if (!showingDetails) {
                        stateHolder.SaveableStateProvider(BROWSE_KEY) {
                            CompositionLocalProvider(LocalBrowseJourneyRouteKey provides BROWSE_KEY) {
                                val rowState = rememberLazyListState()
                                LazyRow(
                                    state = rowState,
                                    modifier = Modifier.fillMaxSize().testTag(ROW_TAG),
                                ) {
                                    itemsIndexed(media, key = { _, entry -> entry.id }) { index, entry ->
                                        MediaCard(
                                            entry = entry,
                                            onClick = {
                                                clickCount.incrementAndGet()
                                                clickedMediaId.set(entry.id)
                                                showingDetails = true
                                            },
                                            modifier = Modifier
                                                .width(220.dp)
                                                .testTag(cardTag(index)),
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        BackHandler {
                            journeyState.requestFocusRestore(BROWSE_KEY)
                            showingDetails = false
                        }
                        DetailsContent(
                            entry = media[TARGET_INDEX],
                            programs = emptyList(),
                            series = null,
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                            requestInitialActionFocus = true,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ROW_TAG).performScrollToIndex(TARGET_INDEX)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(cardTag(TARGET_INDEX))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitForIdle()
        compose.onNodeWithTag(cardTag(TARGET_INDEX)).assertIsFocused()

        val beforeCenter = runCatching { browseForegroundDiagnostic() }
            .getOrElse { "unavailable:${it.javaClass.simpleName}" }
        Log.i("BrowseFixtureFocus", "beforeNativeCenter: $beforeCenter")
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        val beforeAssertion = "callbacks=${clickCount.get()}, clickedMediaId=${clickedMediaId.get()}, " +
            "composedRoute=${composedRoute.get()}"
        Log.i("BrowseFixtureFocus", "afterNativeCenter: $beforeAssertion")
        try {
            compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().assertIsFocused()
        } catch (failure: AssertionError) {
            // Diagnose the original failure before the Activity rule tears the window down.
            val witness = runCatching {
                val playNodes = compose.onAllNodesWithTag(DetailsTestTags.PlayAction).fetchSemanticsNodes()
                "playNodes=${playNodes.size}, playFocus=" +
                    playNodes.take(2).map { it.config.getOrNull(SemanticsProperties.Focused) } +
                    ", playBounds=" + playNodes.take(2).map { it.boundsInRoot } +
                    "; " + browseForegroundDiagnostic()
            }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
            Log.e("BrowseFixtureFocus", "beforeAssertion: $beforeAssertion; failureWitness: $witness")
            throw failure
        }
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onNodeWithTag(cardTag(TARGET_INDEX)).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun searchDiscoveryBackRestoresTheExactFocusedResultCard() {
        val remote = DeviceRemote.create()
        val media = (0 until 18).map { index ->
            MediaEntry(
                id = "1:movie:search-$index",
                providerId = 1L,
                remoteId = "search-$index",
                type = ContentType.MOVIE,
                name = "Search Focus Movie $index",
            )
        }
        val targetIndex = 11
        val target = media[targetIndex]
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val journeyState = remember { BrowseJourneyState() }
                val stateHolder = rememberSaveableStateHolder()
                var showingDetails by remember { mutableStateOf(false) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journeyState,
                ) {
                    KeepScreenOnForTest()
                    if (!showingDetails) {
                        stateHolder.SaveableStateProvider(SEARCH_KEY) {
                            CompositionLocalProvider(LocalBrowseJourneyRouteKey provides SEARCH_KEY) {
                                SearchContent(
                                    state = AppUiState(
                                        initialized = true,
                                        searchQuery = "search focus movie",
                                        searchResults = media,
                                    ),
                                    onSearchQueryChange = {},
                                    onEntryClick = { showingDetails = true },
                                )
                            }
                        }
                    } else {
                        BackHandler {
                            journeyState.requestFocusRestore(SEARCH_KEY)
                            showingDetails = false
                        }
                        DetailsContent(
                            entry = target,
                            programs = emptyList(),
                            series = null,
                            onPlay = {},
                            onToggleFavorite = {},
                            onRecordNow = {},
                            onOpenMultiView = {},
                            onPlayEpisode = {},
                            onPlayProgram = {},
                            onRecordProgram = {},
                            onOpenDetails = {},
                            requestInitialActionFocus = true,
                        )
                    }
                }
            }
        }

        val targetTag = TvDiscoveryTestTags.card(target.id)
        // Default-dispatched card preparation is independent of Compose's idle clock.
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodesWithTag(TvDiscoveryTestTags.card(media.first().id))
                .fetchSemanticsNodes().isNotEmpty()
        }
        // Every result is a film, so they share one shelf. Walk along it as the remote does.
        val firstTag = TvDiscoveryTestTags.card(media.first().id)
        compose.onNodeWithTag(firstTag)
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(firstTag)
        media.take(targetIndex + 1).zipWithNext().forEach { (from, to) ->
            compose.onNodeWithTag(TvDiscoveryTestTags.card(from.id)).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.waitUntilFocused(TvDiscoveryTestTags.card(to.id))
        }
        compose.onNodeWithTag(targetTag).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().assertIsFocused()
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.waitUntilFocused(targetTag)
        compose.onNodeWithTag(targetTag).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun removingFocusedCardMovesFocusToTheCardNowOccupyingItsPosition() {
        val remote = DeviceRemote.create()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val journeyState = remember { BrowseJourneyState() }
                var media by remember { mutableStateOf((0 until 8).map(::channel)) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journeyState,
                    LocalBrowseJourneyRouteKey provides BROWSE_KEY,
                ) {
                    KeepScreenOnForTest()
                    val rowState = rememberLazyListState()
                    ReconcileBrowseFocusShelvesEffect(
                        listOf(BrowseFocusShelf("recommendations", media.map(MediaEntry::id))),
                    )
                    RestoreBrowseShelfFocusEffect(rowState, media.map(MediaEntry::id))
                    LazyRow(
                        state = rowState,
                        modifier = Modifier.fillMaxSize().testTag(ROW_TAG),
                    ) {
                        itemsIndexed(media, key = { _, entry -> entry.id }) { _, entry ->
                            MediaCard(
                                entry = entry,
                                journeyFocusKey = entry.id,
                                onClick = {
                                    journeyState.requestFocusRestore(BROWSE_KEY)
                                    media = media.filterNot { it.id == entry.id }
                                },
                                modifier = Modifier.width(220.dp).testTag(cardTag(entry.remoteId.toInt())),
                            )
                        }
                    }
                }
            }
        }

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(ROW_TAG).performScrollToIndex(REMOVED_INDEX)
        compose.onNodeWithTag(cardTag(REMOVED_INDEX))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitForIdle()
        compose.onNodeWithTag(cardTag(REMOVED_INDEX)).assertIsFocused()

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        compose.waitUntil(timeoutMillis = 5_000L) {
            runCatching {
                compose.onNodeWithTag(cardTag(REMOVED_INDEX + 1)).assertIsFocused()
            }.isSuccess
        }
        compose.onNodeWithTag(cardTag(REMOVED_INDEX + 1)).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun dpadEpisodePlayerBackRestoresTheFocusedEpisode() {
        val series = series()
        val episodes = (1..30).map(::episode)
        val targetTitle = episodes[EPISODE_TARGET_INDEX].rowTitle()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val inputModeManager = LocalInputModeManager.current
                LaunchedEffect(Unit) {
                    inputModeManager.requestInputMode(InputMode.Keyboard)
                }
                val journeyState = remember { BrowseJourneyState() }
                val stateHolder = rememberSaveableStateHolder()
                var showingPlayer by remember { mutableStateOf(false) }
                var visibleEpisodes by remember { mutableStateOf(episodes) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journeyState,
                ) {
                    KeepScreenOnForTest()
                    if (!showingPlayer) {
                        stateHolder.SaveableStateProvider(DETAILS_KEY) {
                            CompositionLocalProvider(LocalBrowseJourneyRouteKey provides DETAILS_KEY) {
                                DetailsContent(
                                    entry = series,
                                    programs = emptyList(),
                                    series = SeriesDetails(series, mapOf(1 to visibleEpisodes)),
                                    onPlay = {},
                                    onToggleFavorite = {},
                                    onRecordNow = {},
                                    onOpenMultiView = {},
                                    onPlayEpisode = {
                                        journeyState.requestFocusRestore(DETAILS_KEY)
                                        showingPlayer = true
                                    },
                                    onPlayProgram = {},
                                    onRecordProgram = {},
                                    onOpenDetails = {},
                                    requestInitialActionFocus = true,
                                )
                            }
                        }
                    } else {
                        val playerFocusRequester = remember { FocusRequester() }
                        LaunchedEffect(Unit) { playerFocusRequester.requestFocus() }
                        BackHandler {
                            val playedAt = System.currentTimeMillis()
                            visibleEpisodes = visibleEpisodes.map { episode ->
                                if (episode.id != episodes[EPISODE_TARGET_INDEX].id) {
                                    episode
                                } else {
                                    episode.copy(
                                        durationMs = 100_000L,
                                        resumePositionMs = 40_000L,
                                        lastPlayedAt = playedAt,
                                        watchProgress = WatchProgress(
                                            mediaId = episode.id,
                                            positionMs = 40_000L,
                                            durationMs = 100_000L,
                                            completed = false,
                                            playedAt = playedAt,
                                        ),
                                    )
                                }
                            }
                            showingPlayer = false
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .focusRequester(playerFocusRequester)
                                .focusable()
                                .testTag(PLAYER_TAG),
                        ) {
                            Text("Episode player")
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag(DetailsTestTags.EpisodeList).performScrollToNode(hasText(targetTitle))
        compose.onNode(hasText(targetTitle))
            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
        compose.waitUntilFocused(hasText(targetTitle))
        compose.onNode(hasText(targetTitle)).assertIsFocused()

        compose.onNode(hasText(targetTitle))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.waitUntilFocused(PLAYER_TAG)
        compose.onNodeWithTag(PLAYER_TAG).assertIsDisplayed().assertIsFocused()
        compose.dispatchAndroidBack()

        compose.waitUntilFocused(hasText(targetTitle))
        compose.onNode(hasText(targetTitle)).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Resume · 40% watched", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun browseForegroundDiagnostic(): String {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var activities = emptyList<String>()
        instrumentation.runOnMainSync {
            activities = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).take(4).map {
                    "class=${it.javaClass.simpleName}, windowFocused=${it.hasWindowFocus()}"
                }
        }
        var accessibilityRoot: String? = null
        val windows = runCatching {
            val automation = instrumentation.uiAutomation
            accessibilityRoot = automation.rootInActiveWindow?.let { "${it.packageName}/${it.className}" }
            var visited = 0
            automation.windows.take(4).map { window ->
                val root = window.root
                val frameworkIds = linkedSetOf<String>()
                if (root != null && root.packageName?.toString() == "android") {
                    val pending = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                    pending.add(root)
                    while (pending.isNotEmpty() && visited < 48) {
                        val node = pending.removeFirst()
                        visited += 1
                        node.viewIdResourceName?.takeIf { it.startsWith("android:") }?.let(frameworkIds::add)
                        val remaining = (48 - visited - pending.size).coerceAtLeast(0)
                        repeat(node.childCount.coerceAtMost(remaining)) { index ->
                            node.getChild(index)?.let(pending::addLast)
                        }
                    }
                }
                "type=${window.type}, active=${window.isActive}, focused=${window.isFocused}, " +
                    "root=${root?.packageName}/${root?.className}, frameworkIds=$frameworkIds"
            }
        }.getOrElse { listOf("unavailable:${it.javaClass.simpleName}") }
        return "resumedActivities=$activities, accessibilityRoot=$accessibilityRoot, windows=$windows"
    }

    private fun channel(index: Int): MediaEntry =
        MediaEntry(
            id = "1:live:$index",
            providerId = 1L,
            remoteId = index.toString(),
            type = ContentType.LIVE,
            name = "Channel $index",
        )

    private fun series(): MediaEntry =
        MediaEntry(
            id = "1:series:focus-show",
            providerId = 1L,
            remoteId = "focus-show",
            type = ContentType.SERIES,
            name = "Focus Show",
        )

    private fun episode(number: Int): Episode =
        Episode(
            id = "1:episode:$number",
            providerId = 1L,
            seriesRemoteId = "focus-show",
            seasonNumber = 1,
            episodeNumber = number,
            name = "Episode $number",
            streamUrl = "https://example.invalid/$number.mp4",
        )

    private fun cardTag(index: Int): String = "browse-card-$index"

    private companion object {
        const val BROWSE_KEY = "library-live"
        const val SEARCH_KEY = "search"
        const val DETAILS_KEY = "details:1:series:focus-show"
        const val ROW_TAG = "browse-row"
        const val PLAYER_TAG = "episode-player"
        const val TARGET_INDEX = 14
        const val REMOVED_INDEX = 3
        const val EPISODE_TARGET_INDEX = 18
    }
}
