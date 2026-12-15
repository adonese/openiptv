@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.ComponentName
import android.graphics.Bitmap
import android.util.Log
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import com.google.common.util.concurrent.ListenableFuture
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlaybackService
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real player, view model, cached catalog and outbox. Every stream is a private local fixture. */
@RunWith(AndroidJUnit4::class)
class PlayerRatingRemoteTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pauseNeverAsksForARatingOptionsAndTheEndDo() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) { app.container.accountSession.initialize(); repository.initialize() }
        val originalSettings = repository.settings.settings.value
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        val video = File.createTempFile("player-rating-", ".mp4", app.cacheDir)
        var providerId: Long? = null
        lateinit var series: MediaEntry
        lateinit var episode: Episode
        var active: AppViewModel? = null
        var observerFuture: ListenableFuture<MediaController>? = null
        var contentMounted = false
        var orientationChanged = false
        var phase = "landscape before mounting"
        val remote = DeviceRemote.create()
        try {
            orientationChanged = true
            remote.useLandscape(compose)
            phase = "fixture and player request"
            val entry = withContext(Dispatchers.IO) {
                instrumentation.context.assets.open("saved-resume.mp4").use { input ->
                    video.outputStream().use { output -> input.copyTo(output) }
                }
                val id = repository.saveProvider(
                    ProviderProfile(name = "Player rating remote fixture", type = ProviderType.CATALOG_SERVER, serverUrl = "http://127.0.0.1:1"),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                series = MediaEntry("$id:series:rating", id, "rating", ContentType.SERIES,
                    name = "Rating show fixture", metadata = mapOf("openiptv:server_id" to "99001:series:rating"))
                episode = Episode("$id:episode:rating", id, series.remoteId, 1, 1, "Rating episode fixture",
                    Uri.fromFile(video).toString(), containerExtension = "mp4", durationMs = 120_000L,
                    metadata = mapOf("openiptv:server_id" to "99001:episode:rating"))
                MediaEntry("$id:movie:rating", id, "rating", ContentType.MOVIE, name = "Rating remote fixture",
                    streamUrl = Uri.fromFile(video).toString(), containerExtension = "mp4",
                    metadata = mapOf("openiptv:server_id" to "99001:movie:rating")).also {
                    repository.database.replaceCatalog(id, emptyList(), listOf(it, series))
                    repository.database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))
                    repository.recordContentRating(it, ContentRating.LIKED_IT, repository.personalizationBoundary.value)
                    repository.settings.update { settings -> settings.copy(previewMode = PreviewMode.OFF,
                        useExternalPlayer = false, startupPreference = StartupScreenPreference.SEARCH,
                        lastSelectedProviderId = id) }
                }
            }
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("player-rating-remote", it) }
            }
            val viewModel = requireNotNull(active)
            withTimeout(15_000L) { viewModel.state.first { it.initialized } }
            instrumentation.runOnMainSync { viewModel.requestPlay(entry.id) }
            withTimeout(15_000L) { viewModel.state.first { it.currentPlayback?.mediaId == entry.id } }
            assertNotNull(viewModel.state.value.currentPlayback?.playerRatingIdentity())
            compose.setContent {
                if (mounted.value) {
                    val realState by viewModel.state.collectAsState()
                    val spec = realState.currentPlayback
                    if (spec != null) CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                        OpenIptvTheme(dynamic = false) {
                            PlayerScreen(
                                state = realState.copy(
                                    currentPlayback = spec.copy(
                                        segments = listOf(MediaSegment(MediaSegmentType.INTRO, 0L, 100_000L)),
                                    ),
                                ),
                                viewModel = viewModel, inPictureInPicture = false,
                                enterPictureInPicture = {}, onClose = viewModel::closePlayer,
                            )
                        }
                    }
                }
            }
            contentMounted = true
            phase = "initial movie ready"
            instrumentation.runOnMainSync {
                observerFuture = MediaController.Builder(app,
                    SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
            }
            val observer = requireNotNull(observerFuture).get(15, TimeUnit.SECONDS)
            withTimeout(30_000L) {
                while (true) {
                    var ready = false
                    instrumentation.runOnMainSync {
                        assertNull(observer.playerError)
                        ready = observer.playbackState == Player.STATE_READY && observer.duration > 50_000L
                    }
                    if (ready) break
                    delay(25L)
                }
            }
            phase = "movie pause leaves the picture alone"
            // A pause is for the viewer's own reasons; it never brings up a rating row.
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MEDIA_PAUSE, compose)
            compose.waitUntil(5_000L) {
                var paused = false
                instrumentation.runOnMainSync { paused = !observer.playWhenReady }
                paused
            }
            compose.waitForIdle()
            compose.onAllNodesWithTag("player-rating-row").assertCountEquals(0)
            phase = "Options rates the movie"
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MENU, compose)
            withTimeout(10_000L) { viewModel.state.first { it.playerRating.target?.id == entry.id } }
            compose.waitForIdle()
            compose.onNodeWithTag(PlayerTestTags.OptionsMenu).assertIsDisplayed()
            // Options rates in place: its thumbs row shows the saved rating, with no dialog.
            compose.onNodeWithTag(PlayerTestTags.RateAction).assertIsDisplayed()
            compose.onNodeWithText("Your rating").assertIsDisplayed()
            compose.onNodeWithTag("content-rating-LIKED_IT").assertIsSelected()
            captureRating("options-movie")
            // The remote's Back closes Options and nothing else; the controls stay up.
            compose.onNodeWithTag(PlayerTestTags.OptionsMenu).pressRemoteKey(KeyEvent.KEYCODE_BACK, compose)
            compose.waitUntil(5_000L) { compose.onAllNodesWithTag(PlayerTestTags.OptionsMenu).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag(PlayerTestTags.PrimaryControls).assertExists()
            compose.dispatchAndroidBack()
            if (compose.onAllNodesWithTag(PlayerTestTags.PrimaryControls).fetchSemanticsNodes().isNotEmpty()) {
                compose.dispatchAndroidBack() // The first Back may dismiss the focused Skip action.
            }
            compose.onNodeWithTag(PlayerTestTags.PrimaryControls).assertDoesNotExist()
            instrumentation.runOnMainSync {
                assertFalse(observer.playWhenReady)
                assertEquals(entry.id, viewModel.state.value.currentPlayback?.mediaId)
                assertEquals(ContentRating.LIKED_IT, viewModel.state.value.playerRating.rating)
                // This finite tail accrues real watch time before a real STATE_ENDED callback.
                observer.seekTo(observer.duration - 33_000L)
                observer.play()
            }
            phase = "natural movie completion"
            var endNavigationEntered = false
            withTimeout(45_000L) {
                while (true) {
                    var ended = false
                    var remaining = Long.MAX_VALUE
                    instrumentation.runOnMainSync {
                        ended = observer.playbackState == Player.STATE_ENDED
                        remaining = observer.duration - observer.currentPosition
                    }
                    if (ended) break
                    if (!endNavigationEntered && remaining in 1L..4_000L) {
                        compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_DPAD_UP, compose)
                        compose.waitUntilFocused(PlayerTestTags.TogglePlayback)
                        endNavigationEntered = true
                    }
                    // Keep player Compose polling/engagement timers running alongside real media.
                    compose.mainClock.advanceTimeBy(100L)
                    delay(100L)
                }
            }
            assertTrue("End feedback must replace active Replay navigation with neutral focus", endNavigationEntered)
            phase = "movie end neutral feedback"
            compose.waitUntilFocused("player-rating-dismiss")
            compose.onNodeWithTag("player-rating-row").assertIsDisplayed()
            assertRatingChoicesFit(movieEnded = true)
            captureRating("movie-end")
            var endedPosition = 0L
            instrumentation.runOnMainSync { endedPosition = observer.currentPosition }
            compose.onNodeWithTag("player-rating-dismiss").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
            compose.onNodeWithTag("player-rating-row").assertDoesNotExist()
            compose.waitUntilFocused(PlayerTestTags.TogglePlayback)
            instrumentation.runOnMainSync {
                assertEquals(Player.STATE_ENDED, observer.playbackState)
                assertEquals(endedPosition, observer.currentPosition)
                assertEquals(entry.id, viewModel.state.value.currentPlayback?.mediaId)
                assertNull("Player feedback must not need a Details route", viewModel.state.value.details.entry)
                viewModel.requestPlayEpisode(episode, series)
            }
            phase = "episode ready"
            withTimeout(15_000L) { viewModel.state.first { it.currentPlayback?.mediaId == episode.id } }
            compose.waitForIdle()
            withTimeout(30_000L) {
                while (true) {
                    var ready = false
                    instrumentation.runOnMainSync {
                        ready = observer.currentMediaItem?.mediaId == episode.id && observer.playbackState == Player.STATE_READY
                    }
                    if (ready) break
                    compose.mainClock.advanceTimeBy(50L)
                    delay(50L)
                }
            }
            // Exercise the mounted screen's user pause path, rather than racing its listener
            // with the independently retained observer controller.
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MEDIA_PAUSE, compose)
            phase = "Options rates the paused episode's show"
            var pausedPosition = 0L
            compose.waitUntil(5_000L) {
                var paused = false
                instrumentation.runOnMainSync { paused = !observer.playWhenReady; pausedPosition = observer.currentPosition }
                paused
            }
            compose.waitForIdle()
            compose.onAllNodesWithTag("player-rating-row").assertCountEquals(0)
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MENU, compose)
            compose.waitUntil(10_000L) { viewModel.state.value.playerRating.target?.id == series.id }
            compose.waitForIdle()
            compose.onNodeWithText("Rate this show").assertIsDisplayed()
            compose.onNodeWithTag("content-rating-LIKED_IT").performClick()
            withTimeout(10_000L) { viewModel.state.first { it.playerRating.rating == ContentRating.LIKED_IT && !it.playerRating.saving } }
            assertEquals(ContentRating.LIKED_IT, repository.contentRating(series, repository.personalizationBoundary.value))
            compose.onNodeWithTag("content-rating-LIKED_IT").assertIsSelected()
            captureRating("options-show")
            instrumentation.runOnMainSync {
                assertFalse(observer.playWhenReady)
                assertEquals(pausedPosition, observer.currentPosition)
                assertEquals(series.id, viewModel.state.value.playerRating.target?.id)
                assertNull(viewModel.state.value.details.entry)
            }
        } catch (failure: Throwable) {
            throw AssertionError("Player rating phase: " + phase, failure)
        } finally {
            if (contentMounted) {
                instrumentation.runOnMainSync { mounted.value = false }
                compose.waitForIdle()
            }
            instrumentation.runOnMainSync {
                active?.closePlayer()
                observerFuture?.let(MediaController::releaseFuture)
                PlaybackRuntime.stopPlayer()
                PlaybackRuntime.clear()
                store.clear()
            }
            withContext(Dispatchers.IO) { providerId?.let { repository.deleteProvider(it) } }
            repository.settings.update { originalSettings }
            video.delete()
            if (orientationChanged) remote.restoreNaturalOrientation(compose)
        }
    }
    private fun assertRatingChoicesFit(movieEnded: Boolean) {
        val root = compose.onNodeWithTag(PlayerTestTags.PlayerRoot).getUnclippedBoundsInRoot()
        val tags = listOf("NOT_MY_THING", "LIKED_IT", "LOVED_IT") +
            if (movieEnded) listOf("dismiss") else emptyList()
        tags.forEach { suffix ->
            val node = compose.onNodeWithTag("player-rating-" + suffix).assertIsDisplayed()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("Every TV rating choice must fit without horizontal scrolling: " + suffix,
                bounds.left >= root.left && bounds.right <= root.right)
        }
    }

    private fun captureRating(name: String) {
        if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        try {
            val fileName = "player-rating-" + name + ".png"
            // Preserve a private fallback if this emulator's managed-output directory is broken.
            File(instrumentation.targetContext.filesDir, fileName).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            runCatching {
                PlatformTestStorageRegistry.getInstance().openOutputFile(fileName).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }.onFailure { Log.w("PlayerRatingCapture", "Managed capture output unavailable", it) }
        } finally {
            bitmap.recycle()
        }
    }

}
