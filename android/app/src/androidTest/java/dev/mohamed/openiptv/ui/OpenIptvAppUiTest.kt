package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry.getInstrumentation
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenIptvAppUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun televisionStartupFailureFocusesRetryAndAllowsAnotherAttempt() {
        enterDpadInputMode()
        var retries = 0
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                StartupFailurePane(
                    message = "The library could not be opened.",
                    requestInitialFocus = true,
                    onRetry = { retries++ },
                )
            }
        }

        compose.onNodeWithTag(StartupTestTags.Error).assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag(StartupTestTags.Retry)
                .fetchSemanticsNodes()
                .any { it.config.getOrNull(SemanticsProperties.Focused) == true }
        }
        compose.onNodeWithTag(StartupTestTags.Retry).assertIsFocused().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun televisionShellKeepsNavigationTargetsStableAcrossRoutes() {
        val remote = DeviceRemote.create()
        remote.useLandscape(compose)
        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val viewModel = AppViewModel(app)
        try {
            compose.setContent {
                OpenIptvApp(
                    viewModel = viewModel,
                    inPictureInPicture = false,
                    enterPictureInPicture = {},
                    deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.navigateRoot(AppRoute.Home) }
            // A signed-in device can restore focus to an existing card; put focus on
            // navigation before inspecting its bounds and changing routes.
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Home"))
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag(TelevisionNavigationTestTags.item("Home"))
                    .fetchSemanticsNodes()
                    .any { it.config.getOrNull(SemanticsProperties.Focused) == true }
            }

            compose.onNodeWithTag(TelevisionNavigationTestTags.Bar).assertIsDisplayed()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Home")).assertIsFocused()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Live TV")).assertIsDisplayed()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Movies")).assertIsDisplayed()
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series")).assertIsDisplayed()
            compose.onNodeWithTag(TopBarTestTags.SearchAction).assertIsDisplayed()
            compose.onNodeWithTag(TopBarTestTags.MoreAction).assertIsDisplayed()
            val homeTargetBounds = compose.onNodeWithTag(TelevisionNavigationTestTags.item("Home"))
                .fetchSemanticsNode()
                .boundsInRoot
            val homeIndicatorBounds = compose.onNodeWithTag(
                TelevisionNavigationTestTags.focusIndicator("Home"),
                useUnmergedTree = true,
            ).fetchSemanticsNode().boundsInRoot
            assertTrue(homeTargetBounds.height >= with(compose.density) { 48.dp.toPx() })
            assertTrue(homeIndicatorBounds.height <= with(compose.density) { 4.dp.toPx() })
            assertTrue(homeIndicatorBounds.width <= with(compose.density) { 24.dp.toPx() })
            assertTrue(homeIndicatorBounds.top > homeTargetBounds.top)
            assertTrue(homeIndicatorBounds.bottom < homeTargetBounds.bottom)
            val seriesBounds = compose.onNodeWithTag(TelevisionNavigationTestTags.item("Series"))
                .fetchSemanticsNode()
                .boundsInRoot
            compose.onAllNodesWithTag(TopBarTestTags.ProviderSelector)
                .fetchSemanticsNodes()
                .singleOrNull()
                ?.boundsInRoot
                ?.let { providerBounds ->
                    val providerGap = providerBounds.left - seriesBounds.right
                    assertTrue("Provider context should follow Series instead of a flexible void", providerGap >= 0f)
                    assertTrue(
                        "Provider context should stay within 24dp of Series",
                        providerGap <= with(compose.density) { 24.dp.toPx() },
                    )
                }
            val navigationTags = listOf("Home", "Live TV", "Sports", "Movies", "Series")
            val initialBounds = navigationTags.associateWith { label ->
                compose.onNodeWithTag(TelevisionNavigationTestTags.item(label))
                    .fetchSemanticsNode().boundsInRoot
            }
            listOf(
                AppRoute.Library(ContentType.LIVE),
                AppRoute.Library(ContentType.SERIES),
                AppRoute.Home,
            ).forEach { route ->
                compose.runOnIdle { viewModel.navigateRoot(route) }
                compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.route == route }
                compose.waitForIdle()
                navigationTags.forEach { label ->
                    val actual = compose.onNodeWithTag(TelevisionNavigationTestTags.item(label))
                        .fetchSemanticsNode().boundsInRoot
                    val expected = initialBounds.getValue(label)
                    assertEquals("$label moved horizontally after navigating to $route", expected.left, actual.left, 1f)
                    assertEquals("$label changed width after navigating to $route", expected.width, actual.width, 1f)
                }
            }
            compose.onAllNodesWithTag(SideNavigationTestTags.item("Home")).assertCountEquals(0)
        } finally {
            remote.restoreNaturalOrientation(compose)
        }
    }

    @Test
    fun guideBackReturnsToTheScreenThatOpenedIt() {
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val viewModel = AppViewModel(app)
        compose.setContent {
            OpenIptvApp(
                viewModel = viewModel,
                inPictureInPicture = false,
                enterPictureInPicture = {},
                deviceClassOverride = AppDeviceClass.Television,
            )
        }
        compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
        compose.runOnIdle { viewModel.navigateRoot(AppRoute.Sports) }
        compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.route == AppRoute.Sports }
        compose.runOnIdle { viewModel.navigateRoot(AppRoute.Guide) }
        compose.waitUntil(timeoutMillis = 5_000) {
            viewModel.state.value.route == AppRoute.Guide && viewModel.state.value.canGoBack
        }
        compose.onNodeWithTag(GuideScreenTestTags.Header).assertIsDisplayed()

        DeviceRemote.create().pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.route == AppRoute.Sports }
        assertTrue(!viewModel.state.value.canGoBack)
    }

    @Test
    fun playerRouteProvidesTvDeviceClassToRealPlayerControls() {
        enterDpadInputMode()
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val providerId = seedTvPlaybackCatalog(app)
        val mediaId = mediaId(providerId, "tv-live-a")
        val viewModel = AppViewModel(app)
        try {
            compose.setContent {
                OpenIptvApp(
                    viewModel = viewModel,
                    inPictureInPicture = false,
                    enterPictureInPicture = {},
                    openCurrentExternally = { false },
                    deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.requestPlay(mediaId) }
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithTag(PlayerTestTags.PlayerRoot).fetchSemanticsNodes().isNotEmpty()
            }
            // A live tune shows the Now/Next banner, not the controls; Up/Down change channel and
            // OK enters the controls.
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithTag(LiveTuneBannerTestTags.Banner).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithTag(PlayerTestTags.PrimaryControls).assertCountEquals(0)
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot)
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithTag(PlayerTestTags.TogglePlayback)
                    .fetchSemanticsNodes()
                    .any { it.config.getOrNull(SemanticsProperties.Focused) == true }
            }

            compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
            compose.onNodeWithTag(PlayerTestTags.OptionsAction).assertIsDisplayed()
            compose.onAllNodesWithTag(PlayerTestTags.PreviousChannel).assertCountEquals(0)
            compose.onNodeWithTag(PlayerTestTags.ChannelDown).assertIsDisplayed()
            compose.onNodeWithTag(PlayerTestTags.ChannelUp).assertIsDisplayed()
            compose.onAllNodesWithTag(PlayerTestTags.SecondaryActions).assertCountEquals(0)
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).assertIsDisplayed()
            listOf(
                NativeKeyEvent.KEYCODE_SEARCH,
                NativeKeyEvent.KEYCODE_GUIDE,
                NativeKeyEvent.KEYCODE_TV,
                NativeKeyEvent.KEYCODE_MEDIA_STOP,
                NativeKeyEvent.KEYCODE_MEDIA_RECORD,
            ).forEach { keyCode ->
                compose.onNodeWithTag(PlayerTestTags.TogglePlayback).performKeyPress(nativeKeyEvent(keyCode))
                compose.onNodeWithTag(PlayerTestTags.TogglePlayback).performKeyPress(nativeKeyEvent(keyCode, NativeKeyEvent.ACTION_UP))
                compose.onNodeWithTag(PlayerTestTags.TogglePlayback).assertIsFocused()
                compose.onNodeWithTag(PlayerTestTags.ChannelUp).assertIsDisplayed()
            }
        } finally {
            runCatching { compose.runOnIdle { viewModel.closePlayer() } }
            removeProvider(app, providerId)
        }
    }

    @Test
    fun tvSearchRouteRendersDatabaseResultsInARowPerType() {
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val providerId = seedTvSearchCatalog(app)
        val viewModel = AppViewModel(app)
        try {
            compose.setContent {
                OpenIptvApp(
                    viewModel = viewModel,
                    inPictureInPicture = false,
                    enterPictureInPicture = {},
                    openCurrentExternally = { false },
                    deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.navigateRoot(AppRoute.Search) }
            compose.typeTvSearch("section activity")

            compose.waitUntil(timeoutMillis = 10_000) {
                !viewModel.state.value.searchLoading && viewModel.state.value.searchResults.size == 3
            }
            compose.onNodeWithTag(SearchTestTags.ResultsList).assertIsDisplayed()
            val results = listOf(
                mediaId(providerId, "section-live") to "Section Activity Live",
                "$providerId:movie:section-movie" to "Section Activity Movie",
                "$providerId:series:section-show" to "Section Activity Show",
            )
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithTag(TvDiscoveryTestTags.card(results.first().first)).fetchSemanticsNodes().isNotEmpty()
            }
            results.forEach { (mediaId, title) ->
                // Each type has its own row. Scroll the list to the row; the card's nearest
                // scroller is its row, which cannot scroll vertically.
                compose.onNodeWithTag(SearchTestTags.ResultsList)
                    .performScrollToNode(hasAnyDescendant(hasTestTag(TvDiscoveryTestTags.card(mediaId))))
                compose.onNodeWithTag(TvDiscoveryTestTags.card(mediaId))
                    .assertIsDisplayed()
                    .assert(hasContentDescription(title, substring = true))
            }
            compose.onAllNodesWithTag(TvSearchTestTags.NoMatches).assertCountEquals(0)
        } finally {
            removeProvider(app, providerId)
        }
    }

    @Test
    fun previousChannelTogglesBetweenLastTwoLiveChannels() {
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val providerId = seedTvPlaybackCatalog(app)
        val firstMediaId = mediaId(providerId, "tv-live-a")
        val secondMediaId = mediaId(providerId, "tv-live-b")
        val viewModel = AppViewModel(app)
        try {
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.requestPlay(firstMediaId) }
            compose.waitUntil(timeoutMillis = 10_000) {
                viewModel.state.value.currentPlayback?.mediaId == firstMediaId
            }

            compose.runOnIdle { viewModel.playAdjacentChannel(1) }
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.currentPlayback?.mediaId == secondMediaId &&
                    viewModel.state.value.previousLiveChannel?.id == firstMediaId
            }

            compose.runOnIdle { viewModel.playPreviousChannel() }
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.currentPlayback?.mediaId == firstMediaId &&
                    viewModel.state.value.previousLiveChannel?.id == secondMediaId
            }

            compose.runOnIdle { viewModel.playPreviousChannel() }
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.currentPlayback?.mediaId == secondMediaId &&
                    viewModel.state.value.previousLiveChannel?.id == firstMediaId
            }
        } finally {
            runCatching { compose.runOnIdle { viewModel.closePlayer() } }
            removeProvider(app, providerId)
        }
    }

    @Test
    fun dismissingLockedChannelPromptClearsPendingZapTarget() {
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val providerId = seedTvPlaybackCatalog(app, includeLockedChannel = true)
        val currentMediaId = mediaId(providerId, "tv-live-a")
        val skippedMediaId = mediaId(providerId, "tv-live-c")
        val viewModel = AppViewModel(app)
        try {
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.requestPlay(currentMediaId) }
            compose.waitUntil(timeoutMillis = 10_000) {
                viewModel.state.value.currentPlayback?.mediaId == currentMediaId
            }

            compose.runOnIdle { viewModel.playAdjacentChannel(1) }
            compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.parentalPromptVisible }
            assertEquals(currentMediaId, viewModel.state.value.currentPlayback?.mediaId)

            compose.runOnIdle { viewModel.dismissParentalPrompt() }
            compose.waitUntil(timeoutMillis = 5_000) { !viewModel.state.value.parentalPromptVisible }
            compose.runOnIdle { viewModel.playAdjacentChannel(1) }
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.parentalPromptVisible ||
                    viewModel.state.value.currentPlayback?.mediaId == skippedMediaId
            }

            assertTrue(viewModel.state.value.parentalPromptVisible)
            assertEquals(currentMediaId, viewModel.state.value.currentPlayback?.mediaId)
        } finally {
            runCatching { compose.runOnIdle { viewModel.closePlayer() } }
            removeProvider(app, providerId)
        }
    }

    @Test
    fun returningFromProviderEditorRestoresFocusToProvidersContent() {
        enterDpadInputMode()
        val app = getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val providerId = seedTvProviderEditorProfile(app)
        val viewModel = AppViewModel(app)
        try {
            compose.setContent {
                OpenIptvApp(
                    viewModel = viewModel,
                    inPictureInPicture = false,
                    enterPictureInPicture = {},
                    deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.navigateRoot(AppRoute.Providers) }
            compose.waitUntil(timeoutMillis = 10_000) {
                viewModel.state.value.route == AppRoute.Providers &&
                    viewModel.state.value.providers.any { provider -> provider.id == providerId }
            }
            compose.runOnIdle { viewModel.openProviderEditor(providerId) }
            compose.waitUntil(timeoutMillis = 10_000) {
                viewModel.state.value.route == AppRoute.ProviderEditor(providerId) &&
                    viewModel.state.value.providerEditor.profile?.id == providerId
            }

            compose.runOnIdle { viewModel.back() }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.route == AppRoute.Providers }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag(ProviderCardTestTags.TypeChip)
                    .fetchSemanticsNodes()
                    .any { node -> node.config.getOrNull(SemanticsProperties.Focused) == true }
            }
        } finally {
            removeProvider(app, providerId)
        }
    }

    private fun seedTvPlaybackCatalog(app: OpenIptvApplication, includeLockedChannel: Boolean = false): Long {
        val repository = app.container.repository
        return runBlocking {
            repository.settings.update { AppSettings(adultContentHidden = !includeLockedChannel) }
            runCatching { repository.settings.clearParentalPin() }
            repository.providersSnapshot()
                .filter { it.name == TV_PLAYER_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = TV_PLAYER_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    liveChannel(providerId, "tv-live-a", "TV Player Channel 1", 1),
                    liveChannel(providerId, "tv-live-b", "TV Player Channel 2", 2, locked = includeLockedChannel),
                    liveChannel(providerId, "tv-live-c", "TV Player Channel 3", 3),
                ),
            )
            if (includeLockedChannel) repository.settings.setParentalPin("1234")
            providerId
        }
    }

    /** Managed phone images start in touch mode; a physical television starts in D-pad mode. */
    private fun enterDpadInputMode() {
        DeviceRemote.create().pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
    }

    private fun seedTvSearchCatalog(app: OpenIptvApplication): Long {
        val repository = app.container.repository
        return runBlocking {
            repository.settings.update { AppSettings() }
            runCatching { repository.settings.clearParentalPin() }
            repository.providersSnapshot()
                .filter { it.name == TV_SEARCH_PROVIDER_NAME }
                .forEach { repository.deleteProvider(it.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = TV_SEARCH_PROVIDER_NAME, type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            repository.database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(
                    catalogEntry(providerId, "section-live", ContentType.LIVE, "Section Activity Live", channelNumber = 21),
                    catalogEntry(providerId, "section-movie", ContentType.MOVIE, "Section Activity Movie"),
                    catalogEntry(providerId, "section-show", ContentType.SERIES, "Section Activity Show"),
                ),
            )
            providerId
        }
    }

    private fun seedTvProviderEditorProfile(app: OpenIptvApplication): Long {
        val repository = app.container.repository
        return runBlocking {
            repository.providersSnapshot()
                .filter { provider -> provider.name == TV_PROVIDER_EDITOR_NAME }
                .forEach { provider -> repository.deleteProvider(provider.id) }
            val (providerId) = repository.saveProvider(
                ProviderProfile(
                    name = TV_PROVIDER_EDITOR_NAME,
                    type = ProviderType.M3U,
                    playlistUrl = "https://provider.example.test/original.m3u",
                ),
                ProviderSecrets(),
                syncImmediately = false,
            )
            providerId
        }
    }

    private fun removeProvider(app: OpenIptvApplication, providerId: Long) {
        val repository = app.container.repository
        runBlocking {
            repository.deleteProvider(providerId)
            repository.settings.update { it.copy(lastSelectedProviderId = null) }
            runCatching { repository.settings.clearParentalPin() }
        }
    }

    private fun liveChannel(providerId: Long, remoteId: String, name: String, channelNumber: Int, locked: Boolean = false): MediaEntry =
        MediaEntry(
            id = mediaId(providerId, remoteId),
            providerId = providerId,
            remoteId = remoteId,
            type = ContentType.LIVE,
            name = name,
            streamUrl = "http://127.0.0.1:9/$remoteId.ts",
            channelNumber = channelNumber,
            locked = locked,
        )

    private fun catalogEntry(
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
            streamUrl = "http://127.0.0.1:9/$remoteId",
            channelNumber = channelNumber,
        )

    private fun mediaId(providerId: Long, remoteId: String): String =
        "$providerId:live:$remoteId"

    private companion object {
        const val TV_PLAYER_PROVIDER_NAME = "OpenIptvApp TV Player"
        const val TV_PROVIDER_EDITOR_NAME = "OpenIptvApp TV Provider Editor"
        const val TV_SEARCH_PROVIDER_NAME = "OpenIptvApp TV Search"
    }
}
