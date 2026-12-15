package dev.mohamed.openiptv.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DetailsStartOverPlaybackUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun detailsStartOverResetsBothVersionsAndTheChosenPlaybackCheckpointFloor() {
        verifyStartOver(oneOff = false)
    }

    @Test
    fun oneOffDetailsStartOverKeepsDurableProgressUntouched() {
        verifyStartOver(oneOff = true)
    }

    private fun verifyStartOver(oneOff: Boolean) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        runBlocking(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val providers = mutableListOf<Long>()
        val store = ViewModelStore()
        val showDetails = mutableStateOf(true)
        var viewModel: AppViewModel? = null
        val entries = mutableListOf<MediaEntry>()
        try {
            runBlocking(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF, useExternalPlayer = false,
                    lastSelectedProviderId = null) }
                repository.providersSnapshot().filter { it.name.startsWith(PROVIDER_PREFIX) }
                    .forEach { repository.deleteProvider(it.id) }
                listOf("4K", "HD").forEachIndexed { index, quality ->
                    val providerId = repository.saveProvider(
                        ProviderProfile(name = "$PROVIDER_PREFIX $quality", type = ProviderType.M3U),
                        ProviderSecrets(), syncImmediately = false,
                    ).providerId.also { providers.add(it) }
                    val remoteId = "movie-$index"
                    val movie = MediaEntry("$providerId:movie:$remoteId", providerId, remoteId, ContentType.MOVIE,
                        name = "Details start over fixture (2022) [$quality]", year = 2022,
                        streamUrl = "https://details-start-over.invalid/$quality.mp4",
                        durationMs = if (index == 0) 120_000L else 90_000L,
                        metadata = mapOf("tmdb_id" to "2026100207"))
                    repository.database.replaceCatalog(providerId, emptyList(), listOf(movie))
                    entries += movie
                }
                repository.updateHistory(entries.first().id, 40_000L, 120_000L, false)
            }
            val chosen = entries.last()
            val progressBefore = entries.associate { it.id to repository.database.watchProgress(it.id) }
            assertTrue(progressBefore.values.all { it?.positionMs == 40_000L })
            compose.runOnUiThread {
                viewModel = AppViewModel(app)
                store.put("details-start-over", requireNotNull(viewModel))
            }
            val activeViewModel = requireNotNull(viewModel)
            compose.setContent {
                if (showDetails.value) {
                    val state by activeViewModel.state.collectAsState()
                    OpenIptvTheme { DetailsScreen(state.details, activeViewModel) }
                }
            }
            compose.waitUntil(timeoutMillis = 15_000) { activeViewModel.state.value.initialized }
            compose.runOnIdle {
                if (oneOff) {
                    activeViewModel.searchFootballFixture(FootballFixture(
                        id = "one-off-start-over", providerId = chosen.providerId, league = "Fixture",
                        kickoffAt = 0L, homeTeam = "Fixture", awayTeam = "Search", broadcaster = "",
                    ))
                    activeViewModel.selectSearchResult(chosen)
                } else {
                    activeViewModel.openDetails(chosen.id)
                }
            }
            compose.waitUntil(timeoutMillis = 15_000) {
                activeViewModel.state.value.route == AppRoute.Details(chosen.id) &&
                    activeViewModel.state.value.details.entry?.id == chosen.id &&
                    !activeViewModel.state.value.details.loading
            }
            compose.onNodeWithTag(DetailsTestTags.StartOverAction).performClick()
            compose.waitUntil(timeoutMillis = 15_000) {
                activeViewModel.state.value.route == AppRoute.Player &&
                    activeViewModel.state.value.currentPlayback?.mediaId == chosen.id
            }
            val playback = requireNotNull(activeViewModel.state.value.currentPlayback)
            assertEquals(chosen.id, playback.mediaId)
            assertEquals(chosen.streamUrl, playback.uri)
            assertEquals(0L, playback.startPositionMs)
            if (oneOff) {
                assertTrue(playback.isOneOff)
                assertFalse(playback.durableProgressAllowed)
                assertEquals(progressBefore, entries.associate { it.id to repository.database.watchProgress(it.id) })
            } else {
                // Inspect persisted shared checkpoints as well as the actual resolved playback floor.
                entries.forEach { entry ->
                    assertEquals(0L, repository.database.watchProgress(entry.id)!!.positionMs)
                    assertEquals(0L, repository.database.mediaById(entry.id)!!.resumePositionMs)
                }
                assertEquals(0L, playback.resumeCheckpointMs)
                assertEquals(0L, activeViewModel.state.value.details.entry!!.resumePositionMs)
                assertFalse(playback.isOneOff)
                assertTrue(playback.durableProgressAllowed)
            }
        } finally {
            compose.runOnUiThread { showDetails.value = false }
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                viewModel?.let { active ->
                    if (active.state.value.currentPlayback?.mediaId in entries.map { it.id }) active.closePlayer()
                }
                store.clear()
                if (PlaybackRuntime.current.value?.mediaId in entries.map { it.id }) {
                    PlaybackRuntime.stopPlayer()
                    PlaybackRuntime.clear()
                }
            }
            runBlocking { providers.forEach { repository.deleteProvider(it) } }
            repository.settings.update { originalSettings }
        }
    }

    private companion object {
        const val PROVIDER_PREFIX = "Details start over test"
    }
}
