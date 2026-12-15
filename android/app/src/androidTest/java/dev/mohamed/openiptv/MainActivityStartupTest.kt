package dev.mohamed.openiptv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.util.Log
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.core.M3U_ENTRY_HEADER_KEYS_METADATA
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.ui.DetailsTestTags
import dev.mohamed.openiptv.ui.HomeTestTags
import dev.mohamed.openiptv.ui.PlayerTestTags
import dev.mohamed.openiptv.ui.ProviderEditorTestTags
import dev.mohamed.openiptv.ui.SearchTestTags
import dev.mohamed.openiptv.ui.TopBarTestTags
import dev.mohamed.openiptv.ui.TvTextInputTestTags
import dev.mohamed.openiptv.ui.tvSearchKeyboardShown
import dev.mohamed.openiptv.ui.typeTvSearch
import dev.mohamed.openiptv.ui.TvBrowseRendererTestTags
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityStartupTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun launcherKeepsAppUiInForeground() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val packageName = context.packageName
        val device = UiDevice.getInstance(instrumentation)

        val activity = launchApp(context)
        try {
            device.wait(Until.hasObject(By.pkg(packageName)), 5_000)
            assertAppForeground(context.packageName, activity, device)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun activityBackedSearchRendersSeededCatalogResults() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val providerId = seedSearchCatalog(context)

        val activity = launchApp(context)
        try {
            navigateToSearch()
            compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                .performClick()
                .performTextReplacement("activity avatar")

            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Activity Avatar Movie").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Activity Avatar Movie").assertIsDisplayed()
            compose.onAllNodesWithText("No matches").assertCountEquals(0)

            compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                .performTextReplacement("tv movies activity avatar")
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Activity Avatar Movie").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Activity Avatar TV").fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodesWithText("Activity Avatar Show").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Activity Avatar Movie").assertIsDisplayed()
            compose.onAllNodesWithText("No matches").assertCountEquals(0)

            compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                .performTextReplacement("tv show activity avatar")
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Activity Avatar Show").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Activity Avatar Movie").fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodesWithText("Activity Avatar TV").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Activity Avatar Show").assertIsDisplayed()
            compose.onAllNodesWithText("No matches").assertCountEquals(0)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            removeSeedProvider(context, providerId)
        }
    }

    @Test
    fun activityBackedRelaunchRestoresLastOpenedSearchAndProvider() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val providerId = seedStartupRestoreCatalog(context)
        var firstActivity: Activity? = null
        var secondActivity: Activity? = null

        try {
            firstActivity = launchApp(context)
            selectProviderByName(ACTIVITY_STARTUP_PROVIDER_NAME)
            navigateToSearch()
            compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsDisplayed()

            val activityToFinish = firstActivity
            instrumentation.runOnMainSync { activityToFinish.finish() }
            instrumentation.waitForIdleSync()
            firstActivity = null

            secondActivity = launchApp(context)
            compose.waitUntil(timeoutMillis = ACTIVITY_ROUTE_TIMEOUT_MS) {
                compose.onAllNodesWithTag(SearchTestTags.GlobalQuery).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText(ACTIVITY_STARTUP_PROVIDER_NAME).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(SearchTestTags.GlobalQuery).assertIsDisplayed()
            compose.onNodeWithTag(TopBarTestTags.ProviderSelector)
                .assertIsDisplayed()
                .assertTextEquals(ACTIVITY_STARTUP_PROVIDER_NAME)
        } finally {
            firstActivity?.let { activity ->
                instrumentation.runOnMainSync { activity.finish() }
            }
            secondActivity?.let { activity ->
                instrumentation.runOnMainSync { activity.finish() }
            }
            removeSeedProvider(context, providerId)
        }
    }

    @Test
    fun activityBackedM3uImportSyncRendersImportedResults() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalM3uServer().use { server ->
            val providerId = syncM3uProvider(context, server.playlistUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                    .performClick()
                    .performTextReplacement("imported activity")

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Imported Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Imported Activity Movie").assertIsDisplayed()
                compose.onAllNodesWithText("No matches").assertCountEquals(0)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedProviderQuickSetupSavesAndRendersImportedM3uResults() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalM3uServer().use { server ->
            prepareProviderUiImport(context, server.playlistUrl)
            val activity = launchApp(context)
            try {
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(TopBarTestTags.AddProviderAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(TopBarTestTags.AddProviderAction).performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Add provider").fetchSemanticsNodes().isNotEmpty()
                }

                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
                    .performTextReplacement(server.playlistUrl)
                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("M3U URL or local content URI").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(server.playlistUrl).assertIsDisplayed()
                compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsEnabled().performClick()

                val providerId = waitForProviderWithPlaylist(context, server.playlistUrl)
                syncSavedProvider(context, providerId)

                navigateToSearch()
                compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                    .performClick()
                    .performTextReplacement("imported activity")

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Imported Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Imported Activity Movie").assertIsDisplayed()
                compose.onAllNodesWithText("No matches").assertCountEquals(0)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeProvidersWithPlaylist(context, server.playlistUrl)
            }
        }
    }

    @Test
    fun activityBackedProviderQuickSetupSavesAndRendersImportedXtreamResults() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalXtreamServer().use { server ->
            prepareProviderUiXtreamImport(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(TopBarTestTags.AddProviderAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(TopBarTestTags.AddProviderAction).performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Add provider").fetchSemanticsNodes().isNotEmpty()
                }

                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
                    .performTextReplacement(server.providerUrl)
                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText(server.baseUrl).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(server.baseUrl).assertIsDisplayed()
                compose.onNodeWithText("demo-user").assertIsDisplayed()
                compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsEnabled().performClick()

                val providerId = waitForProviderWithServerUrl(
                    context = context,
                    serverUrl = server.baseUrl,
                    username = "demo-user",
                    password = "demo-pass",
                )
                syncSavedProvider(context, providerId)

                navigateToSearch()
                compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                    .performClick()
                    .performTextReplacement("xtream activity")

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Xtream Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Xtream Activity Movie").assertIsDisplayed()
                compose.onAllNodesWithText("No matches").assertCountEquals(0)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeProvidersWithServerUrl(context, server.baseUrl)
            }
        }
    }

    @Test
    fun activityBackedProviderValidationFailureStaysInEditorAndContainsRootKeys() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        LocalXtreamServer(authenticated = false).use { server ->
            prepareProviderUiXtreamImport(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(TopBarTestTags.AddProviderAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(TopBarTestTags.AddProviderAction).performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Add provider").fetchSemanticsNodes().isNotEmpty()
                }

                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
                    .performTextReplacement(server.providerUrl)
                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText(server.baseUrl).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsEnabled().performClick()

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Invalid local Xtream account").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Add provider").assertIsDisplayed()
                compose.onNodeWithText("Invalid local Xtream account").assertIsDisplayed()
                assertTrue(runBlocking { repository(context).providersSnapshot().none { it.serverUrl == server.baseUrl } })

                listOf(
                    NativeKeyEvent.KEYCODE_MENU,
                    NativeKeyEvent.KEYCODE_SEARCH,
                    NativeKeyEvent.KEYCODE_GUIDE,
                    NativeKeyEvent.KEYCODE_TV,
                    NativeKeyEvent.KEYCODE_CHANNEL_UP,
                    NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
                ).forEach { keyCode ->
                    device.pressKeyCode(keyCode)
                    compose.waitForIdle()
                    compose.onNodeWithText("Add provider").assertIsDisplayed()
                    compose.onNodeWithText("Invalid local Xtream account").assertIsDisplayed()
                    assertAppForeground(context.packageName, activity, device)
                }
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeProvidersWithServerUrl(context, server.baseUrl)
            }
        }
    }

    @Test
    fun activityBackedProviderQuickSetupSaveSurfacesFirstSyncFailure() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalXtreamServer(emptyCatalog = true).use { server ->
            prepareProviderUiXtreamImport(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(TopBarTestTags.AddProviderAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(TopBarTestTags.AddProviderAction).performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Add provider").fetchSemanticsNodes().isNotEmpty()
                }

                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
                    .performTextReplacement(server.providerUrl)
                compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText(server.baseUrl).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsEnabled().performClick()

                val providerId = waitForProviderWithServerUrl(
                    context = context,
                    serverUrl = server.baseUrl,
                    username = "demo-user",
                    password = "demo-pass",
                )
                val failed = runCatching { syncSavedProvider(context, providerId) }

                assertTrue(failed.isFailure)
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Last sync failed: Xtream provider returned no live channels, movies, or series")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.onNodeWithText("Last sync failed: Xtream provider returned no live channels, movies, or series")
                    .assertIsDisplayed()
                assertEquals(
                    emptyList<String>(),
                    runBlocking { repository(context).search("xtream activity", providerId).map(MediaEntry::name) },
                )
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeProvidersWithServerUrl(context, server.baseUrl)
            }
        }
    }

    @Test
    fun activityBackedXtreamImportSyncRendersImportedResults() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalXtreamServer().use { server ->
            val providerId = syncXtreamProvider(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                    .performClick()
                    .performTextReplacement("xtream activity")

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Xtream Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Xtream Activity Movie").assertIsDisplayed()
                compose.onAllNodesWithText("No matches").assertCountEquals(0)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedXtreamEmptyCatalogSyncShowsProviderErrorAndKeepsExistingCatalog() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalXtreamServer(emptyCatalog = true).use { server ->
            val providerId = seedXtreamProviderWithExistingCatalog(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                val failed = runCatching { syncSavedProvider(context, providerId) }

                assertTrue(failed.isFailure)
                compose.waitUntil(timeoutMillis = 5_000) {
                    runBlocking {
                        repository(context).providersSnapshot().firstOrNull { it.id == providerId }
                            ?.lastSyncError
                            ?.contains("returned no live channels, movies, or series") == true
                    }
                }
                assertEquals(
                    listOf("Existing Xtream Channel"),
                    runBlocking { repository(context).search("existing xtream", providerId).map(MediaEntry::name) },
                )

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(TopBarTestTags.MoreAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(TopBarTestTags.MoreAction).performClick()
                compose.onNodeWithText("Providers").performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText(ACTIVITY_EMPTY_XTREAM_PROVIDER_NAME).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(ACTIVITY_EMPTY_XTREAM_PROVIDER_NAME).assertIsDisplayed()
                compose.onNodeWithText("Last sync failed: Xtream provider returned no live channels, movies, or series")
                    .assertIsDisplayed()
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedJellyfinEmptyCatalogSyncShowsProviderErrorAndKeepsExistingCatalog() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalJellyfinServer().use { server ->
            val providerId = seedJellyfinProviderWithExistingCatalog(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                val failed = runCatching { syncSavedProvider(context, providerId) }

                assertTrue(failed.isFailure)
                compose.waitUntil(timeoutMillis = 5_000) {
                    runBlocking {
                        repository(context).providersSnapshot().firstOrNull { it.id == providerId }
                            ?.lastSyncError
                            ?.contains("Jellyfin returned no playable channels, movies, or series") == true
                    }
                }
                assertEquals(
                    listOf("Existing Jellyfin Movie"),
                    runBlocking { repository(context).search("existing jellyfin", providerId).map(MediaEntry::name) },
                )

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(TopBarTestTags.MoreAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(TopBarTestTags.MoreAction).performClick()
                compose.onNodeWithText("Providers").performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText(ACTIVITY_EMPTY_JELLYFIN_PROVIDER_NAME).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(ACTIVITY_EMPTY_JELLYFIN_PROVIDER_NAME).assertIsDisplayed()
                compose.onNodeWithText("Last sync failed: Jellyfin returned no playable channels, movies, or series")
                    .assertIsDisplayed()
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun jellyfinImportUsesServerResumeStateForContinueWatching() {
        val context = getInstrumentation().targetContext
        LocalJellyfinServer(resumeMovie = true).use { server ->
            val providerId = syncJellyfinProvider(context, server.baseUrl)
            try {
                val resumed = runBlocking {
                    repository(context).resumeMedia(ContentType.MOVIE, providerId, limit = 20).single()
                }

                assertEquals("Jellyfin Resume Movie", resumed.name)
                assertEquals(1_800_000L, resumed.resumePositionMs)
                assertEquals(1_782_296_130_000L, resumed.lastPlayedAt)
            } finally {
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedPlaybackErrorCloseReturnsToComposeSearch() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        LocalFailingMediaServer().use { server ->
            val providerId = seedBrokenPlaybackCatalog(context, server.streamUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                replaceGlobalSearchQuery("broken activity")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Broken Activity Channel").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Broken Activity Channel").assertIsDisplayed().performClick()

                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isNotEmpty()
                }
                val retryTookFocus = runCatching {
                    compose.waitUntil(timeoutMillis = 5_000) {
                        compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorRetry)
                            .fetchSemanticsNodes()
                            .any { node -> node.config.getOrNull(SemanticsProperties.Focused) == true }
                    }
                }.isSuccess
                if (!retryTookFocus) {
                    val focusOwners = listOf(
                        PlayerTestTags.PlayerRoot,
                        PlayerTestTags.TogglePlayback,
                        PlayerTestTags.PlaybackErrorModal,
                        PlayerTestTags.PlaybackErrorClose,
                        PlayerTestTags.PlaybackErrorRetry,
                    ).filter { tag ->
                        compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
                            .any { node -> node.config.getOrNull(SemanticsProperties.Focused) == true }
                    }
                    throw AssertionError("Playback error Retry did not take focus; focused tags=$focusOwners")
                }
                val firstFailureRequestCount = server.requestCount
                assertAppForeground(context.packageName, activity, device)
                listOf(
                    NativeKeyEvent.KEYCODE_CHANNEL_UP,
                    NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
                    NativeKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    NativeKeyEvent.KEYCODE_SEARCH,
                    NativeKeyEvent.KEYCODE_GUIDE,
                    NativeKeyEvent.KEYCODE_TV,
                    NativeKeyEvent.KEYCODE_MENU,
                ).forEach { keyCode ->
                    device.pressKeyCode(keyCode)
                    compose.waitForIdle()
                    compose.onNodeWithTag(PlayerTestTags.PlaybackErrorModal).assertIsDisplayed()
                    assertAppForeground(context.packageName, activity, device)
                }
                device.pressKeyCode(NativeKeyEvent.KEYCODE_DPAD_CENTER)
                compose.waitUntil(timeoutMillis = 20_000) {
                    server.requestCount > firstFailureRequestCount &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isNotEmpty()
                }
                assertAppForeground(context.packageName, activity, device)

                device.pressKeyCode(NativeKeyEvent.KEYCODE_DPAD_LEFT)
                compose.waitForIdle()
                device.pressKeyCode(NativeKeyEvent.KEYCODE_DPAD_CENTER)

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty() &&
                        compose.onAllNodesWithText("Broken Activity Channel").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Broken Activity Channel").assertIsDisplayed()
                assertAppForeground(context.packageName, activity, device)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedPlaybackErrorBackReturnsToComposeSearch() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        LocalFailingMediaServer().use { server ->
            val providerId = seedBrokenPlaybackCatalog(context, server.streamUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                replaceGlobalSearchQuery("broken activity")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Broken Activity Channel").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Broken Activity Channel").assertIsDisplayed().performClick()

                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isNotEmpty()
                }
                assertAppForeground(context.packageName, activity, device)

                device.pressKeyCode(NativeKeyEvent.KEYCODE_BACK)

                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty() &&
                        compose.onAllNodesWithText("Broken Activity Channel").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Broken Activity Channel").assertIsDisplayed()
                assertAppForeground(context.packageName, activity, device)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedPlaybackErrorRetryCanRecoverToPlayer() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalPlayableMediaServer(initiallyFailing = true).use { server ->
            val providerId = seedPlayablePlaybackCatalog(context, server.streamUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                replaceGlobalSearchQuery("playable activity")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Playable Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Playable Activity Movie").assertIsDisplayed().performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(DetailsTestTags.PlayAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().performClick()

                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isNotEmpty()
                }
                val failedRequestCount = server.requestCount
                server.allowSuccess()
                compose.onNodeWithTag(PlayerTestTags.PlaybackErrorRetry).assertIsDisplayed().performClick()

                compose.waitUntil(timeoutMillis = 20_000) {
                    server.requestCount > failedRequestCount &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty() &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
                assertTrue(compose.onAllNodesWithText("Playable Activity Movie").fetchSemanticsNodes().isNotEmpty())
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedSuccessfulPlaybackConsumesRootShortcutKeys() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        LocalPlayableMediaServer().use { server ->
            val providerId = seedPlayablePlaybackCatalog(
                context,
                server.streamUrl,
                headers = mapOf(
                    "Authorization" to "Bearer activity-test",
                    "Referer" to "https://activity.example/",
                    "User-Agent" to "Activity Playback UA",
                ),
            )
            val activity = launchApp(context)
            try {
                navigateToSearch()
                compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                    .performClick()
                    .performTextReplacement("playable activity")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Playable Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Playable Activity Movie").assertIsDisplayed().performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(DetailsTestTags.PlayAction).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsDisplayed().performClick()

                compose.waitUntil(timeoutMillis = 20_000) {
                    server.requestCount > 0 &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty()
                }
                assertEquals("Bearer activity-test", server.lastRequestHeaders["authorization"])
                assertEquals("https://activity.example/", server.lastRequestHeaders["referer"])
                assertEquals("Activity Playback UA", server.lastRequestHeaders["user-agent"])
                assertAppForeground(context.packageName, activity, device)
                listOf(
                    NativeKeyEvent.KEYCODE_SEARCH,
                    NativeKeyEvent.KEYCODE_GUIDE,
                    NativeKeyEvent.KEYCODE_TV,
                    NativeKeyEvent.KEYCODE_MENU,
                    NativeKeyEvent.KEYCODE_MEDIA_STOP,
                    NativeKeyEvent.KEYCODE_MEDIA_RECORD,
                ).forEach { keyCode ->
                    device.pressKeyCode(keyCode)
                    compose.waitForIdle()
                    compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
                    compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).assertCountEquals(0)
                    assertAppForeground(context.packageName, activity, device)
                }
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedBackAndEscapeUseDeviceAppropriatePlayerJourney() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val isTelevision = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION
        LocalPlayableMediaServer().use { server ->
            val providerId = seedPlayablePlaybackCatalog(context, server.streamUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                replaceGlobalSearchQuery("playable activity")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Playable Activity Movie").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Playable Activity Movie").assertIsDisplayed().performClick()

                fun openPlayerFromDetails() {
                    compose.waitUntil(timeoutMillis = 5_000) {
                        compose.onAllNodesWithTag(DetailsTestTags.PlayAction).fetchSemanticsNodes().isNotEmpty()
                    }
                    val requestCountBeforePlayback = server.requestCount
                    compose.onNodeWithTag(DetailsTestTags.PlayAction).performClick()
                    compose.waitUntil(timeoutMillis = 20_000) {
                        server.requestCount > requestCountBeforePlayback &&
                            compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty() &&
                            compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty()
                    }
                    compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
                    if (isTelevision) {
                        pressDeviceKey(device, NativeKeyEvent.KEYCODE_DPAD_UP)
                        compose.waitUntil(timeoutMillis = 5_000) {
                            compose.onAllNodesWithTag(PlayerTestTags.TogglePlayback).fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.onNodeWithTag(PlayerTestTags.TogglePlayback)
                            .performSemanticsAction(SemanticsActions.RequestFocus) { requestFocus -> requestFocus() }
                        compose.waitUntil(timeoutMillis = 5_000) {
                            compose.onAllNodesWithTag(PlayerTestTags.TogglePlayback)
                                .fetchSemanticsNodes()
                                .any { node -> node.config.getOrNull(SemanticsProperties.Focused) == true }
                        }
                        compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsDisplayed().assertIsFocused()
                    }
                    assertAppForeground(context.packageName, activity, device)
                }

                fun closePlayerWith(keyCode: Int) {
                    pressDeviceKey(device, keyCode)
                    if (isTelevision) {
                        compose.waitUntil(timeoutMillis = 5_000) {
                            compose.onAllNodesWithTag(PlayerTestTags.PrimaryControls).fetchSemanticsNodes().isEmpty() &&
                                compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed().assertIsFocused()
                        pressDeviceKey(device, keyCode)
                    }
                    compose.waitUntil(timeoutMillis = 5_000) {
                        compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isEmpty() &&
                            compose.onAllNodesWithTag(DetailsTestTags.PlayAction).fetchSemanticsNodes().isNotEmpty()
                    }
                    assertAppForeground(context.packageName, activity, device)
                }

                openPlayerFromDetails()
                closePlayerWith(NativeKeyEvent.KEYCODE_BACK)
                if (isTelevision) {
                    openPlayerFromDetails()
                    closePlayerWith(NativeKeyEvent.KEYCODE_ESCAPE)
                }
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedFiniteLiveCatalogPlaybackSeeksPersistsAndAppearsInHistory() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        LocalPlayableMediaServer().use { server ->
            val providerId = seedPlayableLivePlaybackCatalog(context, server.streamUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                replaceGlobalSearchQuery("playable activity live")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Playable Activity Live").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Playable Activity Live").assertIsDisplayed().performClick()

                compose.waitUntil(timeoutMillis = 20_000) {
                    server.requestCount > 0 &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty() &&
                        compose.onAllNodesWithTag(PlayerTestTags.SeekSlider).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("ON DEMAND").assertIsDisplayed()
                compose.onNodeWithTag(PlayerTestTags.SeekSlider).assertIsDisplayed()
                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.SeekSlider)
                        .fetchSemanticsNodes()
                        .any { node ->
                            node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current?.let { it > 0f } == true
                        }
                }

                Log.i("StartupFixtureFocus", foregroundDiagnostic(activity))
                device.pressKeyCode(NativeKeyEvent.KEYCODE_BACK)
                compose.waitForIdle()
                if (compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty()) {
                    device.pressKeyCode(NativeKeyEvent.KEYCODE_BACK)
                }
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isEmpty()
                }
                compose.waitUntil(timeoutMillis = 10_000) {
                    runBlocking {
                        repository(context)
                            .resumeMedia(ContentType.LIVE, providerId, limit = 20)
                            .any { it.name == "Playable Activity Live" && it.resumePositionMs > 0L }
                    }
                }
                assertTrue(recentlyWatchedLiveNames(context, providerId).contains("Playable Activity Live"))
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedLivePlaybackHandlesHardwareChannelKeys() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        LocalPlayableMediaServer().use { server ->
            val providerId = seedHardwareZapLiveCatalog(context, server.baseUrl)
            val activity = launchApp(context)
            try {
                navigateToSearch()
                compose.onNodeWithTag(SearchTestTags.GlobalQuery)
                    .performClick()
                    .performTextReplacement("remote zap channel 1")
                compose.waitUntil(timeoutMillis = 5_000) {
                    compose.onAllNodesWithText("Remote Zap Channel 1").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Remote Zap Channel 1").assertIsDisplayed().performClick()

                waitForPlayerTitle("Remote Zap Channel 1")
                assertAppForeground(context.packageName, activity, device)

                pressDeviceKey(device, NativeKeyEvent.KEYCODE_CHANNEL_UP)
                waitForPlayerTitle("Remote Zap Channel 2")
                assertAppForeground(context.packageName, activity, device)

                pressDeviceKey(device, NativeKeyEvent.KEYCODE_CHANNEL_DOWN)
                waitForPlayerTitle("Remote Zap Channel 1")
                assertAppForeground(context.packageName, activity, device)

                pressDeviceKey(device, NativeKeyEvent.KEYCODE_CHANNEL_UP)
                waitForPlayerTitle("Remote Zap Channel 2")
                pressDeviceKey(device, NativeKeyEvent.KEYCODE_MEDIA_PREVIOUS)
                waitForPlayerTitle("Remote Zap Channel 1")
                assertAppForeground(context.packageName, activity, device)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    @Test
    fun activityBackedHomeContinueWatchingDirectPlaysResumeMovie() {
        val instrumentation = getInstrumentation()
        val context = instrumentation.targetContext
        LocalPlayableMediaServer().use { server ->
            val providerId = seedContinueWatchingCatalog(context, server.streamUrl)
            val activity = launchApp(context)
            try {
                try {
                    compose.waitUntil(timeoutMillis = ACTIVITY_ROUTE_TIMEOUT_MS) {
                        compose.onAllNodesWithText("Continue watching").fetchSemanticsNodes().isNotEmpty() &&
                            compose.onAllNodesWithText("Resume Activity Movie").fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.onNodeWithText("Continue watching").assertIsDisplayed()
                    assertTrue(
                        compose.onNodeWithText("Continue watching")
                            .fetchSemanticsNode()
                            .config
                            .getOrNull(SemanticsProperties.Heading) != null,
                    )
                    compose.onAllNodesWithText("Resume Activity Movie")[0].assertIsDisplayed()
                    // The TV carousel places its selected title below the clickable artwork.
                    // Activate this exact fixture's continuation card, not its reading caption.
                    compose.onNodeWithTag(HomeTestTags.continuationCard(
                        "local:" + providerId + ":movie:resume-activity-movie:CONTINUE"))
                        .assertIsDisplayed().assertIsEnabled().performClick()
                } catch (failure: Throwable) {
                    runCatching { homeContinuationGeometryDiagnostic(activity) }.onFailure { diagnosticFailure ->
                        Log.i("StartupFixtureFocus", "HomeCW diagnostic unavailable: " + diagnosticFailure.javaClass.simpleName)
                    }
                    throw failure
                }

                try {
                    compose.waitUntil(timeoutMillis = 20_000) {
                        server.requestCount > 0 &&
                            compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty() &&
                            compose.onAllNodesWithText("Resume Activity Movie").fetchSemanticsNodes().isNotEmpty() &&
                            compose.onAllNodesWithTag(DetailsTestTags.PlayAction).fetchSemanticsNodes().isEmpty()
                    }
                } catch (failure: Throwable) {
                    runCatching {
                        homeContinuationPlaybackDiagnostic(activity, providerId, server.requestCount)
                    }.onFailure { diagnosticFailure ->
                        Log.i("StartupFixtureFocus", "HomeCW playback diagnostic unavailable: " +
                            diagnosticFailure.javaClass.simpleName)
                    }
                    throw failure
                }
                compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
                assertTrue(compose.onAllNodesWithText("Resume Activity Movie").fetchSemanticsNodes().isNotEmpty())
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                removeSeedProvider(context, providerId)
            }
        }
    }

    private fun prepareProviderUiImport(context: Context, playlistUrl: String) {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.playlistUrl == playlistUrl }
                .forEach { repository.deleteProvider(it.id) }
        }
    }

    private fun prepareProviderUiXtreamImport(context: Context, serverUrl: String) {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.serverUrl == serverUrl }
                .forEach { repository.deleteProvider(it.id) }
        }
    }

    private fun waitForProviderWithPlaylist(context: Context, playlistUrl: String): Long {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        compose.waitUntil(timeoutMillis = 10_000) {
            runBlocking {
                repository.providersSnapshot().any { it.playlistUrl == playlistUrl }
            }
        }
        return runBlocking {
            repository.providersSnapshot().first { it.playlistUrl == playlistUrl }.id
        }
    }

    private fun waitForProviderWithServerUrl(
        context: Context,
        serverUrl: String,
        username: String,
        password: String,
    ): Long {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        compose.waitUntil(timeoutMillis = 10_000) {
            runBlocking {
                repository.providersSnapshot().any { provider ->
                    provider.serverUrl == serverUrl && repository.vault.get(provider.id).let { secrets ->
                        secrets.username == username && secrets.password == password
                    }
                }
            }
        }
        return runBlocking {
            repository.providersSnapshot().first { it.serverUrl == serverUrl }.id
        }
    }

    private fun syncSavedProvider(context: Context, providerId: Long) {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        runBlocking {
            repository.syncProvider(providerId)
        }
    }

    private fun removeProvidersWithPlaylist(context: Context, playlistUrl: String) {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        runBlocking {
            repository.providersSnapshot()
                .filter { it.playlistUrl == playlistUrl }
                .forEach { repository.deleteProvider(it.id) }
            repository.settings.update { it.copy(lastSelectedProviderId = null) }
        }
    }

    private fun removeProvidersWithServerUrl(context: Context, serverUrl: String) {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        runBlocking {
            repository.providersSnapshot()
                .filter { it.serverUrl == serverUrl }
                .forEach { repository.deleteProvider(it.id) }
            repository.settings.update { it.copy(lastSelectedProviderId = null) }
        }
    }

    /** Inspect the failed original viewport; never scroll, move focus, or retry an action. */
    private fun homeContinuationGeometryDiagnostic(activity: Activity) {
        val device = UiDevice.getInstance(getInstrumentation())
        val configuration = activity.resources.configuration
        val metrics = activity.resources.displayMetrics
        Log.i("StartupFixtureFocus", "HomeCW device=" + device.displayWidth + "x" + device.displayHeight +
            ", rotation=" + device.displayRotation + ", orientation=" + configuration.orientation +
            ", uiMode=" + (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) +
            ", screenDp=" + configuration.screenWidthDp + "x" + configuration.screenHeightDp +
            ", smallestWidthDp=" + configuration.smallestScreenWidthDp + ", density=" + metrics.density +
            ", densityDpi=" + metrics.densityDpi + ", fontScale=" + configuration.fontScale)
        Log.i("StartupFixtureFocus", "HomeCW " + foregroundDiagnostic(activity).take(3_000))

        fun nodes(label: String, interactions: SemanticsNodeInteractionCollection) {
            val snapshot = interactions.fetchSemanticsNodes()
            Log.i("StartupFixtureFocus", "HomeCW " + label + " count=" + snapshot.size)
            snapshot.take(4).forEachIndexed { index, node ->
                val unclipped = runCatching { interactions[index].getUnclippedBoundsInRoot().toString() }
                    .getOrElse { "unavailable:" + it.javaClass.simpleName }
                fun scroll(horizontal: Boolean): String {
                    val range = node.config.getOrNull(if (horizontal)
                        SemanticsProperties.HorizontalScrollAxisRange else SemanticsProperties.VerticalScrollAxisRange)
                    return range?.let { "value=" + it.value() + ", max=" + it.maxValue() +
                        ", reversed=" + it.reverseScrolling } ?: "none"
                }
                Log.i("StartupFixtureFocus", "HomeCW " + label + "[" + index + "] id=" + node.id +
                    ", tag=" + node.config.getOrNull(SemanticsProperties.TestTag) +
                    ", clippedRootPx=" + node.boundsInRoot + ", unclippedRootDp=" + unclipped +
                    ", focused=" + node.config.getOrNull(SemanticsProperties.Focused) +
                    ", click=" + (node.config.getOrNull(SemanticsActions.OnClick) != null) +
                    ", heading=" + (node.config.getOrNull(SemanticsProperties.Heading) != null) +
                    ", verticalScroll=" + scroll(false) + ", horizontalScroll=" + scroll(true))
            }
        }
        fun inspect(label: String, interactions: SemanticsNodeInteractionCollection) {
            runCatching { nodes(label, interactions) }.onFailure {
                Log.i("StartupFixtureFocus", "HomeCW " + label + " unavailable:" + it.javaClass.simpleName)
            }
        }
        inspect("header", compose.onAllNodesWithText("Continue watching"))
        inspect("card", compose.onAllNodesWithText("Resume Activity Movie"))
        inspect("headerUnmerged", compose.onAllNodesWithText("Continue watching", useUnmergedTree = true))
        inspect("cardUnmerged", compose.onAllNodesWithText("Resume Activity Movie", useUnmergedTree = true))
        inspect("renderer", compose.onAllNodesWithTag(TvBrowseRendererTestTags.List, useUnmergedTree = true))
        inspect("focus", compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Focused, true),
            useUnmergedTree = true))
    }

    /** Record the failed original card activation without changing its route or selection. */
    private fun homeContinuationPlaybackDiagnostic(activity: Activity, providerId: Long, requests: Int) {
        val current = dev.mohamed.openiptv.playback.PlaybackRuntime.current.value
        Log.i("StartupFixtureFocus", "HomeCW playback streamRequests=" + requests +
            ", runtimePresent=" + (current != null) + ", expectedMovie=" +
            (current?.mediaId == providerId.toString() + ":movie:resume-activity-movie"))
        Log.i("StartupFixtureFocus", "HomeCW playback " + foregroundDiagnostic(activity).take(3_000))
        fun inspect(label: String, interactions: SemanticsNodeInteractionCollection, limit: Int = 4) {
            runCatching {
                val nodes = interactions.fetchSemanticsNodes()
                Log.i("StartupFixtureFocus", "HomeCW playback " + label + " count=" + nodes.size)
                nodes.take(limit).forEachIndexed { index, node ->
                    var clickable = node
                    var parents = 0
                    while (clickable.config.getOrNull(SemanticsActions.OnClick) == null && parents++ < 8) {
                        clickable = clickable.parent ?: break
                    }
                    Log.i("StartupFixtureFocus", "HomeCW playback " + label + "[" + index +
                        "] id=" + node.id + ", tag=" + node.config.getOrNull(SemanticsProperties.TestTag) +
                        ", clippedRootPx=" + node.boundsInRoot + ", focused=" +
                        node.config.getOrNull(SemanticsProperties.Focused) + ", clickableTag=" +
                        clickable.config.getOrNull(SemanticsProperties.TestTag) + ", clickableRootPx=" +
                        clickable.boundsInRoot + ", hasClick=" +
                        (clickable.config.getOrNull(SemanticsActions.OnClick) != null))
                }
            }.onFailure {
                Log.i("StartupFixtureFocus", "HomeCW playback " + label + " unavailable:" + it.javaClass.simpleName)
            }
        }
        inspect("player", compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot))
        inspect("details", compose.onAllNodesWithTag(DetailsTestTags.ContentList))
        inspect("detailsPlay", compose.onAllNodesWithTag(DetailsTestTags.PlayAction))
        inspect("homeHeading", compose.onAllNodesWithText("Continue watching"))
        inspect("homeCards", compose.onAllNodes(SemanticsMatcher("continuation card") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("home-continuation-card-") == true
        }, useUnmergedTree = true))
        inspect("movie", compose.onAllNodesWithText("Resume Activity Movie"), limit = 8)
        inspect("movieUnmerged", compose.onAllNodesWithText("Resume Activity Movie", useUnmergedTree = true), limit = 8)
        inspect("focus", compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Focused, true),
            useUnmergedTree = true))
    }

    private fun assertAppForeground(expected: String, activity: Activity, device: UiDevice) {
        // Keep the package assertion; diagnose whether a real system window owns input.
        val actual = device.currentPackageName
        val message = if (actual == expected) "Foreground package" else
            "sampledPackage=$actual; " + foregroundDiagnostic(activity)
        assertEquals(message, expected, actual)
    }

    private fun foregroundDiagnostic(activity: Activity): String {
        var resumed = false
        var focused = false
        getInstrumentation().runOnMainSync {
            resumed = activity in ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            focused = activity.hasWindowFocus()
        }
        var accessibilityPackage: String? = null
        val windows = runCatching {
            val automation = getInstrumentation().uiAutomation
            accessibilityPackage = automation.rootInActiveWindow?.packageName?.toString()
            automation.windows.map { window ->
                val root = window.root
                val frameworkIds = linkedSetOf<String>()
                if (root?.packageName?.toString() == "android") {
                    val pending = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                    pending.add(root)
                    var visited = 0
                    while (pending.isNotEmpty() && visited++ < 48) {
                        val node = pending.removeFirst()
                        node.viewIdResourceName?.let(frameworkIds::add)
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
        return "Activity=${activity.javaClass.simpleName}, resumed=$resumed, windowFocused=$focused, " +
            "accessibilityPackage=$accessibilityPackage, windows=$windows"
    }

    private fun launchApp(context: Context): Activity {
        val packageName = context.packageName
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ?.putExtra("dev.mohamed.openiptv.account.extra.SKIP_ONBOARDING_ONCE", true)
            ?: error("No launcher intent for $packageName")
        return getInstrumentation().startActivitySync(intent) as Activity
    }

    private fun navigateToSearch() {
        val searchIsAvailable = {
            compose.onAllNodesWithTag(TopBarTestTags.SearchAction).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithText("Search").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(timeoutMillis = ACTIVITY_ROUTE_TIMEOUT_MS) {
            searchIsAvailable() ||
                compose.onAllNodesWithText("Home").fetchSemanticsNodes().isNotEmpty()
        }
        if (!searchIsAvailable()) {
            compose.onAllNodesWithText("Home")[0].performClick()
            compose.waitUntil(timeoutMillis = ACTIVITY_ROUTE_TIMEOUT_MS) {
                searchIsAvailable()
            }
        }
        if (compose.onAllNodesWithTag(TopBarTestTags.SearchAction).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag(TopBarTestTags.SearchAction).performClick()
        } else {
            compose.onNodeWithText("Search").performClick()
        }
        compose.waitUntil(timeoutMillis = ACTIVITY_ROUTE_TIMEOUT_MS) {
            compose.onAllNodesWithTag(SearchTestTags.GlobalQuery).fetchSemanticsNodes().isNotEmpty() ||
                compose.tvSearchKeyboardShown()
        }
    }

    private fun replaceGlobalSearchQuery(value: String) {
        // TV Search has an on-screen keyboard instead of a field.
        if (compose.tvSearchKeyboardShown()) {
            compose.typeTvSearch(value)
            return
        }
        val query = compose.onNodeWithTag(SearchTestTags.GlobalQuery)
        query.performClick()
        compose.waitForIdle()

        if (compose.onAllNodesWithTag(TvTextInputTestTags.Field).fetchSemanticsNodes().isEmpty()) {
            query.performTextReplacement(value)
            return
        }

        val field = compose.onNodeWithTag(TvTextInputTestTags.Field)
        field.performClick()
        field.performTextReplacement(value)
        field.performImeAction()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun pressDeviceKey(device: UiDevice, keyCode: Int) {
        assertTrue("Device did not accept key code $keyCode", device.pressKeyCode(keyCode))
        device.waitForIdle()
        compose.waitForIdle()
    }

    private fun waitForPlayerTitle(title: String) {
        compose.waitUntil(timeoutMillis = 20_000) {
            compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag(PlayerTestTags.PlaybackErrorModal).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
        compose.onNodeWithText(title).assertIsDisplayed()
    }

    private fun selectProviderByName(providerName: String) {
        compose.waitUntil(timeoutMillis = ACTIVITY_ROUTE_TIMEOUT_MS) {
            compose.onAllNodesWithTag(TopBarTestTags.ProviderSelector).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(TopBarTestTags.ProviderMenu).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText(providerName).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(providerName).performClick()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(TopBarTestTags.ProviderMenu).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText(providerName).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).assertTextEquals(providerName)
    }

    private fun seedSearchCatalog(context: Context): Long {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_SEARCH_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_SEARCH_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(providerId, "activity-avatar", ContentType.MOVIE, "Activity Avatar Movie"),
                    media(providerId, "activity-avatar-tv", ContentType.LIVE, "Activity Avatar TV", channelNumber = 7),
                    media(providerId, "activity-avatar-show", ContentType.SERIES, "Activity Avatar Show"),
                ),
            )
            providerId
        }
    }

    private fun seedStartupRestoreCatalog(context: Context): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_STARTUP_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_STARTUP_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(providerId, "activity-startup-movie", ContentType.MOVIE, "Activity Startup Movie"),
                ),
            )
            providerId
        }
    }

    private fun seedBrokenPlaybackCatalog(context: Context, streamUrl: String): Long {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_BROKEN_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_BROKEN_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "activity-broken-live",
                        type = ContentType.LIVE,
                        name = "Broken Activity Channel",
                        channelNumber = 13,
                    ).copy(streamUrl = streamUrl),
                ),
            )
            providerId
        }
    }

    private fun seedPlayablePlaybackCatalog(
        context: Context,
        streamUrl: String,
        headers: Map<String, String> = emptyMap(),
    ): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_PLAYABLE_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_PLAYABLE_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "activity-playable-movie",
                        type = ContentType.MOVIE,
                        name = "Playable Activity Movie",
                    ).copy(
                        streamUrl = streamUrl,
                        containerExtension = "wav",
                        durationMs = PLAYABLE_WAV_DURATION_MS,
                        headers = headers,
                        metadata = if (headers.isEmpty()) {
                            emptyMap()
                        } else {
                            mapOf(M3U_ENTRY_HEADER_KEYS_METADATA to headers.keys.joinToString(","))
                        },
                    ),
                ),
            )
            providerId
        }
    }

    private fun seedPlayableLivePlaybackCatalog(context: Context, streamUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_PLAYABLE_LIVE_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_PLAYABLE_LIVE_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "activity-playable-live",
                        type = ContentType.LIVE,
                        name = "Playable Activity Live",
                        channelNumber = 42,
                    ).copy(streamUrl = streamUrl, containerExtension = "wav"),
                ),
            )
            providerId
        }
    }

    private fun seedContinueWatchingCatalog(context: Context, streamUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_CONTINUE_WATCHING_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_CONTINUE_WATCHING_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "resume-activity-movie",
                        type = ContentType.MOVIE,
                        name = "Resume Activity Movie",
                    ).copy(
                        streamUrl = streamUrl,
                        containerExtension = "wav",
                        durationMs = PLAYABLE_WAV_DURATION_MS,
                        resumePositionMs = 20_000L,
                        lastPlayedAt = System.currentTimeMillis(),
                    ),
                ),
            )
            providerId
        }
    }

    private fun seedHardwareZapLiveCatalog(context: Context, baseUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_REMOTE_ZAP_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = ACTIVITY_REMOTE_ZAP_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "remote-zap-1",
                        type = ContentType.LIVE,
                        name = "Remote Zap Channel 1",
                        channelNumber = 1,
                    ).copy(streamUrl = "$baseUrl/remote-zap-1.wav", containerExtension = "wav"),
                    media(
                        providerId = providerId,
                        remoteId = "remote-zap-2",
                        type = ContentType.LIVE,
                        name = "Remote Zap Channel 2",
                        channelNumber = 2,
                    ).copy(streamUrl = "$baseUrl/remote-zap-2.wav", containerExtension = "wav"),
                    media(
                        providerId = providerId,
                        remoteId = "remote-zap-3",
                        type = ContentType.LIVE,
                        name = "Remote Zap Channel 3",
                        channelNumber = 3,
                    ).copy(streamUrl = "$baseUrl/remote-zap-3.wav", containerExtension = "wav"),
                ),
            )
            providerId
        }
    }

    private fun syncM3uProvider(context: Context, playlistUrl: String): Long {
        val repository = (context.applicationContext as OpenIptvApplication).container.repository
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_M3U_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(
                    name = ACTIVITY_M3U_PROVIDER_NAME,
                    type = ProviderType.M3U,
                    playlistUrl = playlistUrl,
                ),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.syncProvider(providerId)
            providerId
        }
    }

    private fun syncXtreamProvider(context: Context, serverUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_XTREAM_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(
                    name = ACTIVITY_XTREAM_PROVIDER_NAME,
                    type = ProviderType.XTREAM,
                    serverUrl = serverUrl,
                ),
                ProviderSecrets(username = "demo-user", password = "demo-pass"),
                syncImmediately = false,
            )
            repository.syncProvider(providerId)
            providerId
        }
    }

    private fun syncJellyfinProvider(context: Context, serverUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_JELLYFIN_PROVIDER_NAME || it.serverUrl == serverUrl }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(
                    name = ACTIVITY_JELLYFIN_PROVIDER_NAME,
                    type = ProviderType.JELLYFIN,
                    serverUrl = serverUrl,
                ),
                ProviderSecrets(username = "jelly-user", password = "jelly-pass"),
                syncImmediately = false,
            )
            repository.syncProvider(providerId)
            providerId
        }
    }

    private fun seedXtreamProviderWithExistingCatalog(context: Context, serverUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_EMPTY_XTREAM_PROVIDER_NAME || it.serverUrl == serverUrl }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(
                    name = ACTIVITY_EMPTY_XTREAM_PROVIDER_NAME,
                    type = ProviderType.XTREAM,
                    serverUrl = serverUrl,
                ),
                ProviderSecrets(username = "demo-user", password = "demo-pass"),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "existing-xtream",
                        type = ContentType.LIVE,
                        name = "Existing Xtream Channel",
                        channelNumber = 1,
                    ),
                ),
            )
            providerId
        }
    }

    private fun seedJellyfinProviderWithExistingCatalog(context: Context, serverUrl: String): Long {
        val repository = repository(context)
        return runBlocking {
            repository.settings.update { AppSettings() }
            repository.providersSnapshot()
                .filter { it.name == ACTIVITY_EMPTY_JELLYFIN_PROVIDER_NAME || it.serverUrl == serverUrl }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(
                    name = ACTIVITY_EMPTY_JELLYFIN_PROVIDER_NAME,
                    type = ProviderType.JELLYFIN,
                    serverUrl = serverUrl,
                ),
                ProviderSecrets(username = "jelly-user", password = "jelly-pass"),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    media(
                        providerId = providerId,
                        remoteId = "existing-jellyfin",
                        type = ContentType.MOVIE,
                        name = "Existing Jellyfin Movie",
                    ),
                ),
            )
            providerId
        }
    }

    private fun removeSeedProvider(context: Context, providerId: Long) {
        runBlocking {
            repository(context).deleteProvider(providerId)
            repository(context).settings.update { it.copy(lastSelectedProviderId = null) }
        }
    }

    private fun repository(context: Context) =
        (context.applicationContext as OpenIptvApplication).container.repository

    private fun recentlyWatchedLiveNames(context: Context, providerId: Long): List<String> =
        runBlocking {
            repository(context)
                .media(ContentType.LIVE, LibraryFilter(providerId = providerId, sortMode = SortMode.RECENTLY_WATCHED), 30)
                .filter { it.lastPlayedAt != null }
                .map(MediaEntry::name)
        }

    private fun media(
        providerId: Long,
        remoteId: String,
        type: ContentType,
        name: String,
        channelNumber: Int? = null,
    ): MediaEntry =
        MediaEntry(
            id = "$providerId:${type.name.lowercase()}:$remoteId",
            providerId = providerId,
            remoteId = remoteId,
            type = type,
            name = name,
            streamUrl = "https://example.invalid/$remoteId",
            channelNumber = channelNumber,
        )

    companion object {
        private const val ACTIVITY_SEARCH_PROVIDER_NAME = "Activity Search"
        private const val ACTIVITY_STARTUP_PROVIDER_NAME = "Activity Startup Restore"
        private const val ACTIVITY_M3U_PROVIDER_NAME = "Activity M3U Import"
        private const val ACTIVITY_XTREAM_PROVIDER_NAME = "Activity Xtream Import"
        private const val ACTIVITY_JELLYFIN_PROVIDER_NAME = "Activity Jellyfin Import"
        private const val ACTIVITY_EMPTY_XTREAM_PROVIDER_NAME = "Activity Empty Xtream"
        private const val ACTIVITY_EMPTY_JELLYFIN_PROVIDER_NAME = "Activity Empty Jellyfin"
        private const val ACTIVITY_BROKEN_PROVIDER_NAME = "Activity Broken Playback"
        private const val ACTIVITY_PLAYABLE_PROVIDER_NAME = "Activity Playable Playback"
        private const val ACTIVITY_PLAYABLE_LIVE_PROVIDER_NAME = "Activity Playable Live Playback"
        private const val ACTIVITY_REMOTE_ZAP_PROVIDER_NAME = "Activity Remote Zap Playback"
        private const val ACTIVITY_CONTINUE_WATCHING_PROVIDER_NAME = "Activity Continue Watching"
        private const val PLAYABLE_WAV_DURATION_MS = 60_000L
        private const val ACTIVITY_ROUTE_TIMEOUT_MS = 15_000L
    }
}

private class LocalFailingMediaServer : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val requests = AtomicInteger()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-failing-media-server")
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"
    val streamUrl: String = "$baseUrl/broken.ts"
    val requestCount: Int get() = requests.get()

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        requests.incrementAndGet()
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        while (reader.readLine()?.isNotBlank() == true) Unit
        val body = "broken stream".toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 404 Not Found\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }
}

private class LocalPlayableMediaServer(initiallyFailing: Boolean = false) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val failResponses = AtomicBoolean(initiallyFailing)
    private val requests = AtomicInteger()
    private val latestHeaders = AtomicReference<Map<String, String>>(emptyMap())
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-playable-media-server")
    private val wav = silenceWav(durationMs = 60_000L)
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"
    val streamUrl: String = "$baseUrl/playable.wav"
    val requestCount: Int get() = requests.get()
    val lastRequestHeaders: Map<String, String> get() = latestHeaders.get()

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    fun allowSuccess() {
        failResponses.set(false)
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        requests.incrementAndGet()
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        reader.readLine()
        val headersByName = mutableMapOf<String, String>()
        while (true) {
            val line = reader.readLine()?.takeIf { it.isNotBlank() } ?: break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headersByName[line.substring(0, separator).lowercase()] = line.substring(separator + 1).trim()
            }
        }
        latestHeaders.set(headersByName)
        if (failResponses.get()) {
            writeUnavailable(socket)
            return
        }
        val range = byteRangeFor(headersByName["range"], wav.size)
        val start = range?.first ?: 0
        val endInclusive = range?.last ?: wav.lastIndex
        val bodyLength = endInclusive - start + 1
        val status = if (range == null) "HTTP/1.1 200 OK" else "HTTP/1.1 206 Partial Content"
        val headers = buildString {
            append(status).append("\r\n")
            append("Content-Type: audio/wav\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (range != null) append("Content-Range: bytes $start-$endInclusive/${wav.size}\r\n")
            append("Content-Length: $bodyLength\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(wav, start, bodyLength)
        output.flush()
    }

    private fun writeUnavailable(socket: Socket) {
        val headers = (
            "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        socket.getOutputStream().apply {
            write(headers)
            flush()
        }
    }

    private fun byteRangeFor(rangeHeader: String?, totalSize: Int): IntRange? {
        val rangeValue = rangeHeader
            ?.takeIf { it.startsWith("bytes=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.substringBefore(',')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val separator = rangeValue.indexOf('-').takeIf { it >= 0 } ?: return null
        val first = rangeValue.substring(0, separator).trim()
        val last = rangeValue.substring(separator + 1).trim()
        val start = if (first.isBlank()) {
            val suffixLength = last.toIntOrNull() ?: return null
            (totalSize - suffixLength).coerceAtLeast(0)
        } else {
            first.toIntOrNull() ?: return null
        }
        val endInclusive = if (last.isBlank() || first.isBlank()) {
            totalSize - 1
        } else {
            last.toIntOrNull()?.coerceAtMost(totalSize - 1) ?: return null
        }
        return (start.takeIf { it in 0..endInclusive } ?: return null)..endInclusive
    }

    private fun silenceWav(durationMs: Long): ByteArray {
        val sampleRate = 8_000
        val channels = 1
        val bitsPerSample = 16
        val dataSize = (sampleRate * channels * (bitsPerSample / 8) * durationMs / 1_000L).toInt()
        val bytes = ByteArray(44 + dataSize)
        fun ascii(offset: Int, value: String) {
            value.toByteArray(Charsets.US_ASCII).copyInto(bytes, destinationOffset = offset)
        }
        fun intLe(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
            bytes[offset + 2] = (value ushr 16).toByte()
            bytes[offset + 3] = (value ushr 24).toByte()
        }
        fun shortLe(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
        }

        ascii(0, "RIFF")
        intLe(4, 36 + dataSize)
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        intLe(16, 16)
        shortLe(20, 1)
        shortLe(22, channels)
        intLe(24, sampleRate)
        intLe(28, sampleRate * channels * (bitsPerSample / 8))
        shortLe(32, channels * (bitsPerSample / 8))
        shortLe(34, bitsPerSample)
        ascii(36, "data")
        intLe(40, dataSize)
        return bytes
    }
}

private class LocalM3uServer : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-m3u-server")
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"
    val playlistUrl: String = "$baseUrl/playlist.m3u"

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        while (reader.readLine()?.isNotBlank() == true) Unit
        val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
        val body = when (path) {
            "/playlist.m3u" -> playlist()
            else -> ""
        }.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: audio/x-mpegurl; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }

    private fun playlist(): String = """
        #EXTM3U
        #EXTINF:-1 tvg-id="imported-news" tvg-name="Imported Activity News" group-title="Live TV",Imported Activity News
        $baseUrl/live/news.ts
        #EXTINF:3600 tvg-id="imported-movie" tvg-name="Imported Activity Movie" group-title="Movies" type="movie",Imported Activity Movie
        $baseUrl/movie/activity.mp4
    """.trimIndent()
}

private class LocalXtreamServer(
    private val emptyCatalog: Boolean = false,
    private val authenticated: Boolean = true,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-xtream-server")
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"
    val providerUrl: String = "$baseUrl/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts"

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        while (reader.readLine()?.isNotBlank() == true) Unit
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val uri = URI.create("http://127.0.0.1$target")
        val path = uri.path.orEmpty()
        val action = uri.rawQuery
            .orEmpty()
            .split('&')
            .mapNotNull { part ->
                val index = part.indexOf('=')
                if (index <= 0) null else part.substring(0, index) to part.substring(index + 1)
            }
            .firstOrNull { it.first == "action" }
            ?.second
            .orEmpty()
        val (contentType, responseBody) = when (path) {
            "/player_api.php" -> "application/json; charset=utf-8" to playerApi(action)
            "/xmltv.php" -> "application/xml; charset=utf-8" to """<?xml version="1.0" encoding="UTF-8"?><tv></tv>"""
            else -> "application/json; charset=utf-8" to "[]"
        }
        writeResponse(socket, contentType, responseBody)
    }

    private fun playerApi(action: String): String = when (action) {
        "" -> """
            {
              "user_info": {
                "auth": ${if (authenticated) 1 else 0},
                "status": "${if (authenticated) "Active" else "Disabled"}",
                "message": "${if (authenticated) "" else "Invalid local Xtream account"}",
                "active_cons": "0",
                "max_connections": "1"
              },
              "server_info": {
                "timezone": "UTC"
              }
            }
        """.trimIndent()
        "get_live_categories" -> """[{"category_id":"201","category_name":"Activity Live"}]"""
        "get_vod_categories" -> """[{"category_id":"101","category_name":"Activity Movies"}]"""
        "get_series_categories" -> "[]"
        "get_live_streams" -> if (emptyCatalog) {
            "[]"
        } else {
            """
            [
              {
                "stream_id": "701",
                "name": "Xtream Activity News",
                "category_id": "201",
                "container_extension": "ts",
                "num": "1"
              }
            ]
        """.trimIndent()
        }
        "get_vod_streams" -> if (emptyCatalog) {
            "[]"
        } else {
            """
            [
              {
                "stream_id": "501",
                "name": "Xtream Activity Movie",
                "category_id": "101",
                "container_extension": "mp4",
                "duration_secs": "3600",
                "added": "1700000000"
              }
            ]
        """.trimIndent()
        }
        "get_series" -> "[]"
        else -> "[]"
    }

    private fun writeResponse(socket: Socket, contentType: String, responseBody: String) {
        val body = responseBody.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }
}

private class LocalJellyfinServer(private val resumeMovie: Boolean = false) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-jellyfin-server")
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        while (reader.readLine()?.isNotBlank() == true) Unit
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val path = URI.create("http://127.0.0.1$target").path.orEmpty()
        val responseBody = when (path) {
            "/Users/AuthenticateByName" -> """
                {
                  "AccessToken": "local-jellyfin-token",
                  "User": {
                    "Id": "local-user",
                    "Name": "Local Jellyfin User"
                  }
                }
            """.trimIndent()
            "/Users/Me" -> """
                {
                  "Id": "local-user",
                  "Name": "Local Jellyfin User"
                }
            """.trimIndent()
            "/LiveTv/Channels",
            "/LiveTv/Programs" -> """{"Items":[]}"""
            "/Users/local-user/Items" -> if (resumeMovie) resumeLibrary() else """{"Items":[]}"""
            else -> """{"Items":[]}"""
        }
        writeResponse(socket, responseBody)
    }

    private fun resumeLibrary(): String = """
        {
          "Items": [
            {
              "Id": "resume-movie",
              "Name": "Jellyfin Resume Movie",
              "Type": "Movie",
              "Overview": "A movie with server-side Jellyfin progress.",
              "Genres": ["Drama"],
              "RunTimeTicks": 72000000000,
              "DateCreated": "2025-01-01T00:00:00.000Z",
              "PremiereDate": "2024-01-01T00:00:00.000Z",
              "ProductionYear": 2024,
              "CommunityRating": 7.5,
              "UserData": {
                "PlaybackPositionTicks": 18000000000,
                "LastPlayedDate": "2026-06-24T10:15:30.000Z"
              }
            }
          ]
        }
    """.trimIndent()

    private fun writeResponse(socket: Socket, responseBody: String) {
        val body = responseBody.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }
}
