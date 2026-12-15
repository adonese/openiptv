package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchEditionsNavigationUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun providerDetailsBackRestoresTheVersionThenTheScrolledSearch() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        // A fresh instrumentation process must restore its durable account namespace before
        // fixture reads/writes. Production does this in the account launcher gate.
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val viewModel = AppViewModel(app)
        val store = ViewModelStore().apply { put("editions-navigation", viewModel) }
        val remote = DeviceRemote.create()
        val showApp = mutableStateOf(true)
        try {
            seedCatalog(app, providers)
            remote.useLandscape(compose)
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.setContent {
                if (showApp.value) {
                    OpenIptvApp(
                        viewModel = viewModel,
                        inPictureInPicture = false,
                        enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television,
                    )
                }
            }
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.initialized }
            compose.runOnIdle {
                viewModel.navigateRoot(AppRoute.Search)
                viewModel.selectProvider(null)
                viewModel.setSearchQuery(QUERY)
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                !viewModel.state.value.searchLoading && viewModel.state.value.searchResults.size == 23
            }
            // Cached episodes are searchable by their parent series title as well.
            assertEquals(21, viewModel.state.value.searchResults.count { it.type != ContentType.EPISODE })
            assertEquals(2, viewModel.state.value.searchResults.count { it.type == ContentType.EPISODE })
            val originalResults = viewModel.state.value.searchResults
            val groups = groupSearchResults(originalResults.filter { it.type == ContentType.SERIES }.distinctBy { it.id })
            val targetGroup = groups.single { it.editions.size == 2 }
            val targetIndex = groups.indexOf(targetGroup)
            assertTrue("The fixture must exercise a scrolled search result", targetIndex >= 10)
            val searchCardTag = TvDiscoveryTestTags.card(targetGroup.primary.id)
            // Results are prepared on the Default dispatcher; wait for the published row.
            val firstCardTag = TvDiscoveryTestTags.card(groups.first().primary.id)
            compose.waitUntil(timeoutMillis = 10_000L) {
                compose.onAllNodesWithTag(firstCardTag).fetchSemanticsNodes().isNotEmpty()
            }
            // The series share one row beside the keyboard. Walk along it to the scrolled result.
            compose.onNodeWithTag(firstCardTag)
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntilFocused(firstCardTag)
            groups.take(targetIndex + 1).zipWithNext().forEach { (from, to) ->
                compose.onNodeWithTag(TvDiscoveryTestTags.card(from.primary.id))
                    .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
                compose.waitUntilFocused(TvDiscoveryTestTags.card(to.primary.id))
            }
            compose.waitUntilFocused(searchCardTag)
            val searchCardBounds = compose.onNodeWithTag(searchCardTag).fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag(searchCardTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

            val editionsRoute = AppRoute.SearchEditions(targetGroup.primary.id)
            compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.route == editionsRoute }
            compose.onNodeWithTag(SearchEditionsTestTags.Screen).assertIsDisplayed()
            compose.onAllNodesWithTag(SearchTestTags.ResultsList).assertCountEquals(0)
            assertEquals(targetGroup.editions, viewModel.state.value.searchEditions)

            val selected = targetGroup.editions.last()
            val firstTag = SearchEditionsTestTags.edition(targetGroup.primary.id)
            val selectedTag = SearchEditionsTestTags.edition(selected.id)
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.searchEditionsWatchHistory[selected.id]?.episode?.episodeNumber == 4
            }
            assertEquals(targetGroup.editions.map { it.id }.toSet(), viewModel.state.value.searchEditionsWatchHistory.keys)
            compose.onNodeWithTag(SearchEditionsTestTags.history(targetGroup.primary.id), useUnmergedTree = true)
                .assertIsDisplayed().assert(hasText("S2 E4", substring = true))
            compose.waitUntilFocused(firstTag)
            compose.onNodeWithTag(firstTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.waitUntilFocused(selectedTag)
            compose.onNodeWithTag(selectedTag)
                .assert(hasText("Resume S2 E4", substring = true))
            compose.onNodeWithTag(selectedTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.waitUntil(timeoutMillis = 10_000) {
                viewModel.state.value.route == AppRoute.Details(selected.id) &&
                    viewModel.state.value.details.entry?.id == selected.id &&
                    viewModel.state.value.details.series?.seasons?.get(2)?.size == 2
            }
            assertEquals(selected.providerId, viewModel.state.value.details.entry?.providerId)
            assertEquals(selected.remoteId, viewModel.state.value.details.entry?.remoteId)

            // Return while the durable write is still in flight; its invalidation must refresh
            // the source summary without changing the selected provider or moving focus.
            val episodes = requireNotNull(viewModel.state.value.details.series).seasons.getValue(2)
            compose.runOnIdle { viewModel.markEpisodeWatched(episodes.first()) }
            compose.dispatchAndroidBack()
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.route == editionsRoute &&
                    viewModel.state.value.searchEditionsWatchHistory[selected.id]?.completed == true
            }
            compose.waitUntilFocused(selectedTag)
            compose.onNodeWithTag(selectedTag)
                .assertIsDisplayed().assertIsFocused().assert(hasText("Watched S2 E4"))
            assertEquals(targetGroup.editions.map { it.id }.toSet(), viewModel.state.value.searchEditionsWatchHistory.keys)

            // Progress can also change while this preserved page is visible.
            val nextPlayedAt = viewModel.state.value.searchEditionsWatchHistory.getValue(selected.id).playedAt + 1L
            runBlocking { repository.updateHistory(episodes.last().id, 300_000L, 3_600_000L, false, nextPlayedAt) }
            compose.waitUntil(timeoutMillis = 5_000) {
                viewModel.state.value.searchEditionsWatchHistory[selected.id]?.mediaId == episodes.last().id
            }
            compose.onNodeWithTag(selectedTag).assertIsFocused().assert(hasText("Resume S2 E5", substring = true))
            compose.dispatchAndroidBack()
            compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.route == AppRoute.Search }
            compose.waitUntilFocused(searchCardTag)
            compose.onNodeWithTag(searchCardTag).assertIsDisplayed().assertIsFocused()
            val restoredBounds = compose.onNodeWithTag(searchCardTag).fetchSemanticsNode().boundsInRoot
            assertEquals(searchCardBounds.top, restoredBounds.top, 2f)
            assertEquals(searchCardBounds.left, restoredBounds.left, 2f)
            assertEquals(QUERY, viewModel.state.value.searchQuery)
            assertEquals(originalResults.map { it.id }, viewModel.state.value.searchResults.map { it.id })

            // Re-entering the saved page must still focus a version, including after a nested return.
            compose.onNodeWithTag(searchCardTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.waitUntil(timeoutMillis = 5_000) { viewModel.state.value.route == editionsRoute }
            compose.waitUntilFocused(selectedTag)
            compose.onNodeWithTag(selectedTag).assertIsDisplayed().assertIsFocused()
            compose.dispatchAndroidBack()
            compose.waitUntilFocused(searchCardTag)
            assertTrue(!viewModel.state.value.canGoBack)
        } finally {
            // Unmount collectors and loading animations before clearing their ViewModel.
            compose.runOnUiThread { showApp.value = false }
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            runBlocking { providers.forEach { repository.deleteProvider(it) } }
            repository.settings.update { originalSettings }
            remote.restoreNaturalOrientation(compose)
        }
    }

    private fun seedCatalog(app: OpenIptvApplication, createdProviders: MutableList<Long>) = runBlocking {
        val repository = app.container.repository
        repository.settings.update { it.copy(previewMode = PreviewMode.OFF, lastSelectedProviderId = null) }
        repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }.forEach { repository.deleteProvider(it.id) }
        val first = repository.saveProvider(
            ProviderProfile(name = "$PROVIDER_PREFIX Cinema", type = ProviderType.M3U),
            ProviderSecrets(), syncImmediately = false,
        ).providerId.also { createdProviders.add(it) }
        val second = repository.saveProvider(
            ProviderProfile(name = "$PROVIDER_PREFIX Atlas", type = ProviderType.M3U),
            ProviderSecrets(), syncImmediately = false,
        ).providerId.also { createdProviders.add(it) }
        repository.database.replaceCatalog(
            providerId = first,
            categories = emptyList(),
            media = (0 until 18).map { index ->
                entry(first, "series-$index", "Editions Review Journey ${index.toString().padStart(2, '0')}")
            } + listOf(
                entry(first, "sopranos", "AR-SUBS - The Sopranos Editions Review Journey (1999)"),
                entry(first, "movie", "Editions Review Journey Movie").copy(type = ContentType.MOVIE, id = "$first:movie:movie"),
            ),
        )
        val continuedSeries = entry(second, "sopranos-original", "EN - The Sopranos Editions Review Journey (1999)")
        repository.database.replaceCatalog(
            providerId = second,
            categories = emptyList(),
            media = listOf(continuedSeries),
        )
        val episodes = (4..5).map { number ->
            Episode(
                id = "$second:episode:sopranos-original-2-$number",
                providerId = second,
                seriesRemoteId = continuedSeries.remoteId,
                seasonNumber = 2,
                episodeNumber = number,
                name = "Episode $number",
                streamUrl = "https://example.invalid/sopranos-2-$number.mp4",
                durationMs = 3_600_000L,
            )
        }
        repository.database.upsertSeriesEpisodes(continuedSeries, mapOf(2 to episodes))
        repository.updateHistory(episodes.first().id, 600_000L, 3_600_000L, false, playedAt = 1_000L)
    }

    private fun entry(providerId: Long, remoteId: String, title: String) = MediaEntry(
        id = "$providerId:series:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = ContentType.SERIES,
        name = title,
    )

    private companion object {
        const val PROVIDER_PREFIX = "Search editions navigation test"
        const val QUERY = "editions review journey"
    }
}
