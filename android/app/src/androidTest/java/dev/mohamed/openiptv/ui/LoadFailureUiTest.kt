package dev.mohamed.openiptv.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoadFailureUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun libraryFailureShowsPersistentRetryAction() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    LibraryScreen(
                        state = LibraryState(
                            type = ContentType.MOVIE,
                            error = "Database temporarily unavailable",
                        ),
                        continuationFeed = ContinuationFeedState(),
                        viewModel = viewModel,
                    )
                }
            }
        }

        // The TV library publishes its empty shelf projection off Main. Await the
        // rendered failure; Compose idleness alone cannot synchronize that worker.
        try {
            compose.waitUntil(timeoutMillis = 10_000L) {
                compose.onNodeWithText("Library failed").isDisplayed()
            }
        } finally {
            captureUiUxScreen("library-failure-short")
        }
        compose.onNodeWithText("Library failed").assertIsDisplayed()
        compose.onNodeWithText("Database temporarily unavailable").assertIsDisplayed()
        compose.onNodeWithTag(LibraryScreenTestTags.Retry)
            .assertIsDisplayed()
            .assertHasClickAction()
        compose.onAllNodesWithText("No results").assertCountEquals(0)
    }

    @Test
    fun guideFailureShowsPersistentRetryAction() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    GuideScreen(
                        state = GuideState(error = "Guide database temporarily unavailable"),
                        viewModel = viewModel,
                    )
                }
            }
        }

        compose.onNodeWithText("Guide failed").assertIsDisplayed()
        compose.onNodeWithText("Guide database temporarily unavailable").assertIsDisplayed()
        compose.onNodeWithTag(GuideScreenTestTags.Retry)
            .assertIsDisplayed()
            .assertHasClickAction()
        compose.onAllNodesWithText("No guide data").assertCountEquals(0)
    }

    @Test
    fun guideRefreshFailureKeepsCachedChannelsAvailable() {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val channel = MediaEntry(
            id = "cached-news",
            providerId = 1,
            remoteId = "cached-news",
            type = ContentType.LIVE,
            name = "Cached News",
        )
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    GuideScreen(
                        state = GuideState(
                            channels = listOf(channel),
                            error = "Guide refresh unavailable",
                        ),
                        viewModel = viewModel,
                    )
                }
            }
        }

        compose.onNodeWithText("Cached News").assertIsDisplayed()
        compose.onNodeWithText("Programme schedule unavailable · Guide refresh unavailable").assertIsDisplayed()
        compose.onNodeWithTag(RefreshStatusTestTags.Retry).assertIsDisplayed().assertHasClickAction()
        compose.onAllNodesWithText("Guide failed").assertCountEquals(0)
    }
}
