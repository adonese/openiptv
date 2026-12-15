package dev.mohamed.openiptv.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeriesEpisodesPlaybackIndependenceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun savedResumeActuallyOpensTheSelectedEpisodeWhileEpisodesAndVersionsAreBothPending() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val server = HeldVersionsServer(holdEpisodeResponses = true)
        val mounted = mutableStateOf(true)
        var contentMounted = false
        var viewModel: AppViewModel? = null
        var selectedEpisodeId: String? = null
        try {
            val source = withContext(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF,
                    useExternalPlayer = false, lastSelectedProviderId = null) }
                repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
                    .forEach { repository.deleteProvider(it.id) }
                suspend fun provider(label: String, type: ProviderType, url: String = "") =
                    repository.saveProvider(ProviderProfile(name = PROVIDER_PREFIX + " " + label,
                        type = type, serverUrl = url), ProviderSecrets(), syncImmediately = false)
                        .providerId.also { providers.add(it) }
                val originalProvider = provider("original", ProviderType.M3U)
                val originalRoot = MediaEntry(originalProvider.toString() + ":series:original",
                    originalProvider, "original", ContentType.SERIES,
                    name = SHOW_NAME, year = 2024, metadata = mapOf("tmdb_id" to "910031"))
                val originalEpisode = Episode(originalProvider.toString() + ":episode:original-1-1",
                    originalProvider, originalRoot.remoteId, 1, 1, "Original 4K episode",
                    "https://held-episodes.invalid/original-4k.mp4", durationMs = 120_000L)
                repository.database.replaceCatalog(originalProvider, emptyList(), listOf(originalRoot))
                repository.database.upsertSeriesEpisodes(originalRoot, mapOf(1 to listOf(originalEpisode)))
                // Save the actual original checkpoint before any catalog alias/outbox exists.
                assertTrue(repository.updateHistory(originalEpisode.id, 55_000L, 120_000L, ended = false))

                val catalogProvider = provider("selected", ProviderType.CATALOG_SERVER, server.baseUrl)
                val root = originalRoot.copy(id = catalogProvider.toString() + ":series:selected",
                    providerId = catalogProvider, remoteId = "selected", metadata = originalRoot.metadata + mapOf(
                        CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_ROOT_ID,
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString()))
                val episode = originalEpisode.copy(id = catalogProvider.toString() + ":episode:selected-1-1",
                    providerId = catalogProvider, seriesRemoteId = root.remoteId, name = "Selected 4K episode",
                    streamUrl = "https://held-episodes.invalid/selected-4k.mp4", metadata = mapOf(
                        CatalogServerProviderClient.METADATA_SERVER_ID to SERVER_EPISODE_ID,
                        CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to SERVER_PROVIDER_ID.toString(),
                        CatalogServerProviderClient.METADATA_PARENT_SERVER_ID to SERVER_ROOT_ID))
                repository.database.replaceCatalog(catalogProvider, emptyList(), listOf(root))
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)),
                    completeSnapshot = false)
                val profile = requireNotNull(repository.database.provider(catalogProvider))
                assertTrue(repository.database.updateProviderSync(catalogProvider, profile.configurationRevision, 0L, null))
                server.mediaBodies = mapOf(SERVER_ROOT_ID to JSONObject()
                    .put("id", SERVER_ROOT_ID).put("provider_id", SERVER_PROVIDER_ID)
                    .put("remote_id", root.remoteId).put("type", ContentType.SERIES.name)
                    .put("name", SHOW_NAME).put("year", 2024)
                    .put("external_ids", JSONObject().put("tmdb", "910031")).toString())
                val cached = requireNotNull(repository.cachedSeriesDetails(root.id))
                assertFalse("The fixture must have no complete queue receipt", cached.complete)
                assertEquals(null, cached.fetchedAt)
                assertEquals(episode.id, cached.details.preferredEpisode()?.id)
                assertEquals(55_000L, cached.details.preferredEpisode()?.watchProgress?.positionMs)
                selectedEpisodeId = episode.id
                root to episode
            }
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app).also { store.put("held-episodes-resume", it) }
            }
            val active = requireNotNull(viewModel)
            withTimeout(15_000L) { active.state.first { it.initialized } }
            instrumentation.runOnMainSync {
                active.selectProvider(source.first.providerId)
                active.openDetails(source.first.id)
            }
            val account = repository.personalizationBoundary.value
            val details = withTimeout(15_000L) {
                active.state.first { state ->
                    state.route == AppRoute.Details(source.first.id) &&
                        state.details.series?.preferredEpisode()?.id == source.second.id &&
                        state.details.seriesLoading && state.details.seriesVersionsLoading &&
                        !state.details.seriesQueueComplete && !state.details.loading
                }
            }
            assertEquals(source.first.providerId, details.selectedProviderId)
            assertEquals(55_000L, details.details.series!!.preferredEpisode()!!.watchProgress?.positionMs)
            withTimeout(15_000L) { server.episodesEntered.await(); server.entered.await() }
            assertFalse(server.episodesResponseReleased.get())
            assertFalse(server.responseReleased.get())
            assertTrue(server.episodesWaitingRequests.get() > 0)
            assertTrue(server.waitingRequests.get() > 0)
            compose.setContent {
                if (mounted.value) {
                    val state by active.state.collectAsState()
                    CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                        OpenIptvTheme(dynamic = false) {
                            DetailsScreen(state.details, active)
                        }
                    }
                }
            }
            contentMounted = true
            // Click the real saved Resume action; do not manually open playback or release HTTP.
            compose.onNodeWithTag(DetailsTestTags.SeriesContinueAction)
                .assertIsDisplayed().assertIsEnabled().assertTextEquals("Resume S1 E1").performClick()
            val playingState = withTimeout(15_000L) {
                active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == source.second.id }
            }
            val playing = requireNotNull(playingState.currentPlayback)
            assertEquals(source.second.streamUrl, playing.uri)
            assertEquals(source.first.id, playing.parentSeriesMediaId)
            assertEquals(source.first.providerId, playingState.selectedProviderId)
            assertEquals(45_000L, playing.startPositionMs)
            assertEquals(55_000L, playing.resumeCheckpointMs)
            assertEquals(account.namespace, playing.progressAccountNamespace)
            assertEquals(account.epoch, playing.progressAccountEpoch)
            assertEquals(source.second.id, playing.progressSourceSnapshot?.mediaId)
            assertEquals(source.first.providerId, playing.progressSourceSnapshot?.providerId)
            assertEquals(source.first.id, playing.progressSourceSnapshot?.rootMediaId)
            assertEquals(listOf(source.second.id), playing.episodeQueue.map(Episode::id))
            assertFalse(playing.episodeQueueComplete)
            assertNotNull(playing.progressSourceSnapshot)
            assertFalse("Resume must prepare before the episode response", server.episodesResponseReleased.get())
            assertFalse("Resume must prepare before related discovery", server.responseReleased.get())
            assertTrue(server.episodesWaitingRequests.get() > 0)
            assertTrue(server.waitingRequests.get() > 0)
        } finally {
            server.release()
            try {
                if (contentMounted) {
                    compose.runOnUiThread { mounted.value = false }
                    compose.waitForIdle()
                }
                instrumentation.runOnMainSync {
                    store.clear()
                    if (selectedEpisodeId != null && PlaybackRuntime.current.value?.mediaId == selectedEpisodeId) {
                        PlaybackRuntime.stopPlayer()
                        PlaybackRuntime.clear()
                    }
                }
                withContext(Dispatchers.IO) { providers.forEach { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                server.close()
            }
        }
    }

    private companion object {
        const val PROVIDER_PREFIX = "Held episodes resume test"
        const val SHOW_NAME = "Held episode refresh fixture (2024) [4K]"
        const val SERVER_PROVIDER_ID = 910031L
        const val SERVER_ROOT_ID = "910031:series:selected"
        const val SERVER_EPISODE_ID = "910031:episode:selected-1-1"
    }
}
