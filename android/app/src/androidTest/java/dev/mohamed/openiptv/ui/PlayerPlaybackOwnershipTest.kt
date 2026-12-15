@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.ComponentName
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlaybackService
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerPlaybackOwnershipTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun preparesBeforeCompositionAndStaleScreenCannotAutoplayPastTheNewRequest() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val store = ViewModelStore()
        val displayedState = mutableStateOf<AppUiState?>(null)
        val video = File.createTempFile("player-ownership-", ".mp4", app.cacheDir)
        var providerId: Long? = null
        var viewModel: AppViewModel? = null
        var observerFuture: ListenableFuture<MediaController>? = null
        var contentMounted = false
        var fixtureIds = emptySet<String>()
        try {
            val (series, episodes) = withContext(Dispatchers.IO) {
                instrumentation.context.assets.open("saved-resume.mp4").use { input ->
                    video.outputStream().use { output -> input.copyTo(output) }
                }
                val id = repository.saveProvider(
                    ProviderProfile(name = "Player callback ownership fixture", type = ProviderType.M3U),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                val root = MediaEntry("$id:series:ownership", id, "ownership", ContentType.SERIES,
                    name = "Player callback ownership fixture")
                val queue = (1..3).map { number ->
                    Episode("$id:episode:ownership-$number", id, root.remoteId, 1, number,
                        "Ownership episode $number", Uri.fromFile(video).toString(),
                        containerExtension = "mp4", durationMs = 120_000L)
                }
                fixtureIds = queue.map(Episode::id).toSet()
                repository.database.replaceCatalog(id, emptyList(), listOf(root))
                repository.database.upsertSeriesEpisodes(root, mapOf(1 to queue))
                repository.settings.update { it.copy(
                    previewMode = PreviewMode.OFF,
                    useExternalPlayer = false,
                    autoPlayNextEpisode = true,
                    startupPreference = StartupScreenPreference.SEARCH,
                    lastSelectedProviderId = id,
                ) }
                root to queue
            }
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app).also { store.put("player-callback-ownership", it) }
            }
            val active = requireNotNull(viewModel)
            withTimeout(15_000L) { active.state.first { it.initialized } }
            instrumentation.runOnMainSync { active.openDetails(series.id) }
            withTimeout(15_000L) {
                active.state.first {
                    it.details.entry?.id == series.id && it.details.seriesQueueComplete &&
                        it.details.series?.seasons?.get(1)?.map(Episode::id) == episodes.map(Episode::id)
                }
            }
            instrumentation.runOnMainSync { active.requestPlayEpisode(episodes[0], series) }
            withTimeout(15_000L) { active.state.first { it.currentPlayback?.mediaId == episodes[0].id } }
            instrumentation.runOnMainSync {
                val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                observerFuture = MediaController.Builder(app, token).buildAsync()
            }
            val observer = requireNotNull(observerFuture).get(15, TimeUnit.SECONDS)
            suspend fun awaitReady(mediaId: String) {
                withTimeout(30_000L) {
                    while (true) {
                        var ready = false
                        instrumentation.runOnMainSync {
                            assertNull("Synthetic video must load without a playback error", observer.playerError)
                            ready = observer.isConnected && observer.currentMediaItem?.mediaId == mediaId &&
                                observer.playbackState == Player.STATE_READY &&
                                observer.isCurrentMediaItemSeekable && observer.duration > 0L
                        }
                        if (ready) return@withTimeout
                        delay(25L)
                    }
                }
            }
            awaitReady(episodes[0].id)
            // The production request reaches a real ready player with no Player composition.
            assertNull(displayedState.value)
            instrumentation.runOnMainSync { displayedState.value = active.state.value }
            compose.setContent {
                displayedState.value?.let { screenState ->
                    OpenIptvTheme(dynamic = false) {
                        PlayerScreen(
                            state = screenState,
                            viewModel = active,
                            inPictureInPicture = false,
                            enterPictureInPicture = {},
                            onClose = active::closePlayer,
                        )
                    }
                }
            }
            contentMounted = true
            compose.waitForIdle()
            instrumentation.runOnMainSync { observer.pause() }

            // Hold A's composition while the real view model authorizes and publishes B. This
            // deterministically extends the interval before Compose disposes A's player listener.
            instrumentation.runOnMainSync { active.requestPlayEpisode(episodes[1], series) }
            withTimeout(15_000L) { active.state.first { it.currentPlayback?.mediaId == episodes[1].id } }
            val replacement = requireNotNull(active.state.value.currentPlayback)
            assertEquals(1, replacement.selectedEpisodeIndex)
            assertEquals(episodes.map(Episode::id), replacement.episodeQueue.map(Episode::id))
            assertEquals(episodes[1].id, PlaybackRuntime.current.value?.mediaId)
            assertEquals(episodes[0].id, displayedState.value?.currentPlayback?.mediaId)

            awaitReady(episodes[1].id)
            val oldCompletionDelivered = CompletableDeferred<Unit>()
            instrumentation.runOnMainSync {
                assertEquals(episodes[1].id, observer.currentMediaItem?.mediaId)
                observer.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED && observer.currentMediaItem?.mediaId == episodes[1].id) {
                            oldCompletionDelivered.complete(Unit)
                        }
                    }
                })
                observer.seekTo(observer.duration)
                observer.play()
            }
            withTimeout(15_000L) { oldCompletionDelivered.await() }
            val skipped = withTimeoutOrNull(5_000L) {
                active.state.first { it.currentPlayback?.mediaId != episodes[1].id }
            }
            assertNull("A's stale listener must not advance B to C before B is displayed", skipped)
            assertEquals(episodes[1].id, active.state.value.currentPlayback?.mediaId)

            // Positive control: once B owns the displayed listener, its own real completion
            // must retain normal autoplay. The guard cannot pass by ignoring every ENDED event.
            instrumentation.runOnMainSync { displayedState.value = active.state.value }
            compose.waitForIdle()
            instrumentation.runOnMainSync { observer.seekTo(0L); observer.play() }
            awaitReady(episodes[1].id)
            instrumentation.runOnMainSync {
                observer.seekTo(observer.duration)
                observer.play()
            }
            val advanced = withTimeout(15_000L) {
                active.state.first { it.currentPlayback?.mediaId == episodes[2].id }
            }
            assertEquals(2, advanced.currentPlayback?.selectedEpisodeIndex)
            assertTrue(advanced.settings.autoPlayNextEpisode)
        } finally {
            try {
                if (contentMounted) {
                    instrumentation.runOnMainSync { displayedState.value = null }
                    compose.waitForIdle()
                }
            } finally {
                try {
                    instrumentation.runOnMainSync {
                        try {
                            viewModel?.let { active ->
                                if (active.state.value.currentPlayback?.mediaId in fixtureIds) active.closePlayer()
                            }
                            if (PlaybackRuntime.current.value?.mediaId in fixtureIds) {
                                PlaybackRuntime.stopPlayer()
                                PlaybackRuntime.clear()
                            }
                        } finally {
                            observerFuture?.let(MediaController::releaseFuture)
                            store.clear()
                        }
                    }
                } finally {
                    try {
                        withContext(Dispatchers.IO) { providerId?.let { repository.deleteProvider(it) } }
                    } finally {
                        repository.settings.update { originalSettings }
                        video.delete()
                    }
                }
            }
        }
    }
}
