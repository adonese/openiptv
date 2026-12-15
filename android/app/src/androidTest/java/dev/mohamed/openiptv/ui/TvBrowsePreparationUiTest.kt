package dev.mohamed.openiptv.ui

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvBrowsePreparationUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun homeTitleParsingDoesNotBlockTheShell() = assertProductionTitlesPrepareOffMain(home = true)

    @Test
    fun libraryRecommendationDeduplicationDoesNotBlockTheShell() =
        assertProductionTitlesPrepareOffMain(home = false)

    private fun assertProductionTitlesPrepareOffMain(home: Boolean) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parsedOnMain = AtomicBoolean(false)
        val shellClicks = AtomicInteger(0)
        val metadata = object : Map<String, String> by emptyMap() {
            override fun get(key: String): String? {
                val onMain = Looper.myLooper() == Looper.getMainLooper()
                if (onMain) parsedOnMain.set(true)
                started.countDown()
                // Fail through the assertion below instead of hanging the old production UI.
                if (onMain) return null
                check(release.await(10, TimeUnit.SECONDS)) { "Title preparation was not released" }
                return null
            }
        }
        val entry = MediaEntry(
            id = "prepared-movie", providerId = 1L, remoteId = "movie",
            type = ContentType.MOVIE, name = "EN - Prepared movie (2026) FHD", metadata = metadata,
        )
        val item = FeedItem("prepared-feed", FeedContinuationType.CONTINUE, entry)
        val app = ApplicationProvider.getApplicationContext<OpenIptvApplication>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val viewModelStore = ViewModelStore()
        try {
            lateinit var viewModel: AppViewModel
            instrumentation.runOnMainSync {
                viewModel = ViewModelProvider(
                    viewModelStore,
                    ViewModelProvider.AndroidViewModelFactory(app),
                )[AppViewModel::class.java]
            }
            compose.setContent {
                OpenIptvTheme(dynamic = false) {
                    CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                        KeepScreenOnForTest()
                        Column {
                            TextButton(
                                onClick = { shellClicks.incrementAndGet() },
                                modifier = Modifier.testTag("responsive-shell"),
                            ) { Text("Shell action") }
                            if (home) {
                                TvHomeBrowse(
                                    state = AppUiState(
                                        settings = AppSettings(previewMode = PreviewMode.OFF),
                                        homeRows = listOf(HomeRow("Movies", listOf(entry), ContentType.MOVIE)),
                                    ),
                                    viewModel = viewModel,
                                )
                            } else {
                                LibraryScreen(
                                    state = LibraryState(type = ContentType.MOVIE),
                                    continuationFeed = ContinuationFeedState(
                                        sections = listOf(FeedSection("recommended_for_you", "For you", listOf(item))),
                                    ),
                                    viewModel = viewModel,
                                    previewMode = PreviewMode.OFF,
                                )
                            }
                        }
                    }
                }
            }
            assertTrue("Production title preparation must start", started.await(3, TimeUnit.SECONDS))
            assertFalse("Production title processing must run off Main", parsedOnMain.get())
            compose.onNodeWithTag("responsive-shell").performClick()
            compose.runOnIdle { assertTrue(shellClicks.get() == 1) }
            release.countDown()
            val tag = if (home) TvDiscoveryTestTags.card(entry.id) else TvPersonalizedRailTestTags.card(item.id)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            release.countDown()
            instrumentation.runOnMainSync { viewModelStore.clear() }
        }
    }

    @Test
    fun mainRemainsResponsiveAndDownWaitsForPreparedCards() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val preparedOnMain = AtomicBoolean(true)
        val contentSignal = mutableIntStateOf(0)
        try {
            compose.setContent {
                val prepared by rememberPreparedTvBrowseShelves("route", "input") {
                    preparedOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    listOf(shelf("ready"))
                }
                val journey = remember { BrowseJourneyState() }
                OpenIptvTheme(dynamic = false) {
                    CompositionLocalProvider(
                        LocalAppDeviceClass provides AppDeviceClass.Television,
                        LocalBrowseJourneyState provides journey,
                        LocalBrowseJourneyRouteKey provides "route",
                        LocalContentFocusSignal provides contentSignal.intValue,
                    ) {
                        KeepScreenOnForTest()
                        Column {
                            TextButton(
                                onClick = { contentSignal.intValue++ },
                                modifier = Modifier.testTag("enter-content"),
                            ) { Text("Enter content") }
                            TvBrowseRenderer(
                                routeKey = "route", resetKey = "route", shelves = prepared.shelves,
                                previewCoordinator = null, onItemClick = {},
                            )
                        }
                    }
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertFalse("Catalog preparation must not run on Main", preparedOnMain.get())
            // This action and idle check must finish while the expensive worker remains held.
            compose.onNodeWithTag("enter-content").performClick()
            compose.runOnIdle { assertTrue(contentSignal.intValue > 0) }
            release.countDown()
            compose.waitUntilFocused("ready", timeoutMillis = 5_000)
            compose.onNodeWithTag("ready").assertIsFocused()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun refreshRetainsCardsAndActionsButAnAccountChangeClearsThemAndRejectsTheOldBatch() {
        val owner = mutableIntStateOf(1)
        val revision = mutableIntStateOf(1)
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val selectedAction = AtomicReference<String>()
        try {
            compose.setContent {
                val capturedOwner = owner.intValue
                val capturedRevision = revision.intValue
                val prepared = rememberPreparedTvBrowseProjection(
                    capturedOwner,
                    emptyList<TvBrowseShelf>() to emptyMap<String, String>(),
                    capturedRevision,
                ) {
                    if (capturedOwner == 1 && capturedRevision == 2) {
                        refreshStarted.countDown()
                        check(releaseRefresh.await(10, TimeUnit.SECONDS))
                    }
                    val title = "owner-$capturedOwner-revision-$capturedRevision"
                    listOf(shelf(title)) to mapOf(title to "action:$title")
                }
                val (shelves, actions) = prepared.value.projection
                Column {
                    shelves.forEach { shelf ->
                        TextButton(onClick = { selectedAction.set(actions.getValue(shelf.key)) }) {
                            Text(shelf.title)
                        }
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("owner-1-revision-1").fetchSemanticsNodes().isNotEmpty()
            }
            compose.runOnIdle { revision.intValue = 2 }
            compose.waitUntil(5_000) { refreshStarted.count == 0L }
            compose.onNodeWithText("owner-1-revision-1").assertExists()
            compose.onNodeWithText("owner-1-revision-1").performClick()
            assertTrue(selectedAction.get() == "action:owner-1-revision-1")
            compose.runOnIdle { owner.intValue = 2 }
            compose.onNodeWithText("owner-1-revision-1").assertDoesNotExist()
            releaseRefresh.countDown()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("owner-2-revision-2").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("owner-1-revision-2").assertDoesNotExist()
            compose.onNodeWithText("owner-2-revision-2").performClick()
            assertTrue(selectedAction.get() == "action:owner-2-revision-2")
        } finally {
            releaseRefresh.countDown()
        }
    }

    private fun shelf(id: String) = TvBrowseShelf(
        key = id, title = id,
        items = listOf(
            TvBrowseItem(
                key = id,
                entry = MediaEntry(id = id, providerId = 1L, remoteId = id, type = ContentType.SERIES, name = id),
                displayTitle = id, metadata = "", testTag = id,
            ),
        ),
    )
}
