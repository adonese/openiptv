package dev.mohamed.openiptv.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StaleEpisodeIntentUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aStaleLostEpisodeCannotPlayDarkAfterTheProviderReusesItsIds() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        var viewModel: AppViewModel? = null
        var fixtureEpisodeId: String? = null
        try {
            val original = runBlocking(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF, useExternalPlayer = false,
                    lastSelectedProviderId = null) }
                repository.providersSnapshot().filter { it.name == PROVIDER_NAME }
                    .forEach { repository.deleteProvider(it.id) }
                val providerId = repository.saveProvider(
                    ProviderProfile(name = PROVIDER_NAME, type = ProviderType.M3U),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providers.add(it) }
                val root = MediaEntry("$providerId:series:reused", providerId, "reused", ContentType.SERIES,
                    name = "Lost (2004)", year = 2004, metadata = mapOf("tmdb_id" to "4607"))
                val episode = Episode("$providerId:episode:reused-1-1", providerId, "reused", 1, 1,
                    "Lost fixture episode", "https://stale-intent.invalid/lost/1.mp4", durationMs = 120_000L)
                repository.database.replaceCatalog(providerId, emptyList(), listOf(root))
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to listOf(episode)))
                root to episode
            }
            val originalRoot = original.first
            val originalEpisode = original.second
            fixtureEpisodeId = originalEpisode.id
            compose.runOnUiThread {
                viewModel = AppViewModel(app)
                store.put("stale-episode-intent", requireNotNull(viewModel))
            }
            val active = requireNotNull(viewModel)
            compose.setContent {
                if (mounted.value) {
                    val state by active.state.collectAsState()
                    OpenIptvTheme { DetailsScreen(state.details, active) }
                }
            }
            compose.waitUntil(timeoutMillis = 15_000) { active.state.value.initialized }
            compose.runOnIdle { active.openDetails(originalRoot.id) }
            compose.waitUntil(timeoutMillis = 15_000) {
                active.state.value.details.entry?.id == originalRoot.id &&
                    active.state.value.details.series?.seasons?.get(1)?.singleOrNull()?.id == originalEpisode.id &&
                    !active.state.value.details.seriesLoading
            }
            val correctedRoot = originalRoot.copy(name = "Dark (2017)", year = 2017,
                metadata = mapOf("tmdb_id" to "70523"))
            val correctedEpisode = originalEpisode.copy(name = "Dark fixture episode",
                streamUrl = "https://stale-intent.invalid/dark/1.mp4")
            runBlocking(Dispatchers.IO) {
                repository.database.replaceCatalog(correctedRoot.providerId, emptyList(), listOf(correctedRoot))
                repository.database.upsertSeriesEpisodes(correctedRoot, mapOf(1 to listOf(correctedEpisode)))
                // Ensure the provider can resolve the corrected ID: rejection must come from the
                // stale caller's original work intent, not a missing stream or offline provider.
                assertEquals(correctedEpisode.streamUrl, repository.playback(correctedEpisode.id).uri)
            }
            val previousMessage = active.state.value.message?.id
            compose.runOnIdle { active.requestPlayEpisode(originalEpisode, originalRoot) }
            compose.waitUntil(timeoutMillis = 15_000) {
                val state = active.state.value
                state.currentPlayback != null ||
                    (state.message != null && state.message.id != previousMessage &&
                        state.message.text.contains("playback", ignoreCase = true))
            }

            assertNull("The old Lost intent must not open a newly rehydrated Dark stream",
                active.state.value.currentPlayback)
            assertEquals(AppRoute.Details(originalRoot.id), active.state.value.route)
            assertTrue(active.state.value.message?.text?.isNotBlank() == true)
        } finally {
            compose.runOnUiThread { mounted.value = false }
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                viewModel?.let { active ->
                    if (fixtureEpisodeId != null && active.state.value.currentPlayback?.mediaId == fixtureEpisodeId) {
                        active.closePlayer()
                    }
                }
                store.clear()
                if (fixtureEpisodeId != null && PlaybackRuntime.current.value?.mediaId == fixtureEpisodeId) {
                    PlaybackRuntime.stopPlayer()
                    PlaybackRuntime.clear()
                }
            }
            runBlocking { providers.forEach { repository.deleteProvider(it) } }
            repository.settings.update { originalSettings }
        }
    }

    private companion object {
        const val PROVIDER_NAME = "Stale episode intent test"
    }
}
