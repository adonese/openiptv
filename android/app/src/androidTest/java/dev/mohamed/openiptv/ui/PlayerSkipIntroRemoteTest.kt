@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.common.util.concurrent.ListenableFuture
import dev.mohamed.openiptv.OpenIptvApplication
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real player and view model over a private local episode with an intro and credits: Skip Intro
 * stays clear of the controls, the remote moves between them, and the next-episode card shows.
 * Pass `-e uxCapture true` to save each step's chrome as `skip-intro-*.png` in the app's files.
 */
@RunWith(AndroidJUnit4::class)
class PlayerSkipIntroRemoteTest {
    @get:Rule val compose = createComposeRule()

    @Test fun skipIntroStaysClearOfTheControlsAndTheRemoteMovesBetweenThem() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) { app.container.accountSession.initialize(); repository.initialize() }
        val originalSettings = repository.settings.settings.value
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        val video = File.createTempFile("player-skip-intro-", ".mp4", app.cacheDir)
        var providerId: Long? = null
        var active: AppViewModel? = null
        var observerFuture: ListenableFuture<MediaController>? = null
        var contentMounted = false
        var phase = "fixture"
        try {
            lateinit var series: MediaEntry
            lateinit var first: Episode
            lateinit var second: Episode
            withContext(Dispatchers.IO) {
                instrumentation.context.assets.open("saved-resume.mp4").use { input ->
                    video.outputStream().use { output -> input.copyTo(output) }
                }
                val id = repository.saveProvider(
                    ProviderProfile(name = "Skip intro fixture", type = ProviderType.CATALOG_SERVER, serverUrl = "http://127.0.0.1:1"),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                series = MediaEntry("$id:series:skip", id, "skip", ContentType.SERIES,
                    name = "Skip show fixture", metadata = mapOf("openiptv:server_id" to "99002:series:skip"))
                first = Episode("$id:episode:skip1", id, series.remoteId, 1, 1, "Pilot",
                    Uri.fromFile(video).toString(), containerExtension = "mp4", durationMs = 120_000L,
                    metadata = mapOf("openiptv:server_id" to "99002:episode:skip1"))
                second = Episode("$id:episode:skip2", id, series.remoteId, 1, 2, "The Second One",
                    Uri.fromFile(video).toString(), containerExtension = "mp4", durationMs = 120_000L,
                    metadata = mapOf("openiptv:server_id" to "99002:episode:skip2"))
                repository.database.replaceCatalog(id, emptyList(), listOf(series))
                repository.database.upsertSeriesEpisodes(series, mapOf(1 to listOf(first, second)))
                repository.settings.update { settings -> settings.copy(previewMode = PreviewMode.OFF,
                    useExternalPlayer = false, startupPreference = StartupScreenPreference.SEARCH,
                    lastSelectedProviderId = id, autoPlayNextEpisode = true) }
            }
            instrumentation.runOnMainSync { active = AppViewModel(app).also { store.put("player-skip-intro", it) } }
            val viewModel = requireNotNull(active)
            withTimeout(15_000L) { viewModel.state.first { it.initialized } }
            instrumentation.runOnMainSync { viewModel.requestPlayEpisode(first, series) }
            withTimeout(15_000L) { viewModel.state.first { it.currentPlayback?.mediaId == first.id } }
            compose.setContent {
                if (mounted.value) {
                    val realState by viewModel.state.collectAsState()
                    val spec = realState.currentPlayback
                    if (spec != null) CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                        OpenIptvTheme(dynamic = false) {
                            PlayerScreen(
                                state = realState.copy(
                                    currentPlayback = spec.copy(
                                        segments = listOf(
                                            MediaSegment(MediaSegmentType.INTRO, 0L, 60_000L),
                                            MediaSegment(MediaSegmentType.CREDITS, 95_000L, 120_000L),
                                        ),
                                        episodeQueue = listOf(first, second),
                                        selectedEpisodeIndex = 0,
                                        seriesTitle = series.name,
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
            instrumentation.runOnMainSync {
                observerFuture = MediaController.Builder(app,
                    SessionToken(app, ComponentName(app, PlaybackService::class.java))).buildAsync()
            }
            val observer = requireNotNull(observerFuture).get(15, TimeUnit.SECONDS)
            phase = "episode ready"
            withTimeout(30_000L) {
                while (true) {
                    var ready = false
                    instrumentation.runOnMainSync {
                        ready = observer.playbackState == Player.STATE_READY && observer.duration > 50_000L
                    }
                    if (ready) break
                    tick()
                }
            }

            phase = "Skip Intro takes focus above the controls"
            compose.waitUntilFocused(PlayerTestTags.SegmentAction, 10_000L)
            settle()
            capture("1-intro-controls")
            assertSkipClearsTheTimeline()

            phase = "Down enters the controls; Skip Intro stays above them"
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(PlayerTestTags.TogglePlayback)
            settle()
            capture("2-down-into-controls")
            compose.onNodeWithTag(PlayerTestTags.SegmentAction).assertIsDisplayed()
            assertSkipClearsTheTimeline()
            assertSubtitlesClear(PlayerTestTags.SegmentAction)

            phase = "Up from the timeline returns to Skip Intro"
            press(KeyEvent.KEYCODE_DPAD_UP)
            compose.waitUntilFocused(PlayerTestTags.SeekSlider)
            press(KeyEvent.KEYCODE_DPAD_UP)
            compose.waitUntilFocused(PlayerTestTags.SegmentAction)
            settle()
            capture("3-up-back-to-skip")

            phase = "the controls hide and Skip Intro has the remote again"
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntilFocused(PlayerTestTags.TogglePlayback)
            repeat(70) { tick() }
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithTag(PlayerTestTags.PrimaryControls).fetchSemanticsNodes().isEmpty()
            }
            compose.waitUntilFocused(PlayerTestTags.SegmentAction)
            settle()
            capture("4-controls-hidden")
            val root = compose.onRoot().getUnclippedBoundsInRoot()
            val skip = compose.onNodeWithTag(PlayerTestTags.SegmentAction).getUnclippedBoundsInRoot()
            assertEquals("Skip Intro drops to the corner", (root.bottom - 46.dp).value, skip.bottom.value, 2f)
            assertSubtitlesClear(PlayerTestTags.SegmentAction)

            phase = "OK skips the intro"
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            withTimeout(10_000L) {
                while (true) {
                    var position = 0L
                    instrumentation.runOnMainSync { position = observer.currentPosition }
                    if (position >= 59_000L) break
                    tick()
                }
            }
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithTag(PlayerTestTags.SegmentAction).fetchSemanticsNodes().isEmpty()
            }
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithTag(PlayerTestTags.PrimaryControls).fetchSemanticsNodes().isEmpty() &&
                    subtitleView().bottomPaddingFraction == .08f
            }

            phase = "the next-episode card at the credits"
            // The countdown is paced by frames: an auto-advancing clock would spin through all of it
            // inside the first idle wait. From here the test moves the clock itself.
            compose.mainClock.autoAdvance = false
            instrumentation.runOnMainSync { observer.seekTo(96_000L); observer.play() }
            withTimeout(15_000L) {
                while (compose.onAllNodesWithTag(NextEpisodeCardTestTags.Card).fetchSemanticsNodes().isEmpty()) tick()
            }
            repeat(4) { tick() }
            compose.waitUntilFocused(NextEpisodeCardTestTags.PlayNow)
            capture("5-credits-card")
            compose.onNodeWithTag(NextEpisodeCardTestTags.Countdown).assertIsDisplayed()
            compose.onAllNodesWithTag(PlayerTestTags.PrimaryControls).fetchSemanticsNodes().let {
                assertTrue("The card replaces the controls", it.isEmpty())
            }
            repeat(15) { tick() }
            capture("6-credits-card-later")
            compose.dispatchAndroidBack()
            repeat(3) { tick() }
            assertTrue(
                "Back hides the card (its countdown keeps running)",
                compose.onAllNodesWithTag(NextEpisodeCardTestTags.Card).fetchSemanticsNodes().isEmpty(),
            )
            compose.mainClock.autoAdvance = true
        } catch (failure: Throwable) {
            val focused = runCatching {
                compose.onAllNodes(isFocused(), useUnmergedTree = true).fetchSemanticsNodes()
                    .map { it.config.getOrNull(SemanticsProperties.TestTag) }
            }.getOrNull()
            throw AssertionError("Skip intro phase: $phase; focused $focused", failure)
        } finally {
            compose.mainClock.autoAdvance = true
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
        }
    }

    /** Skip Intro's bottom edge stays above the timeline's focus area: nothing of it sits in the band. */
    private fun assertSkipClearsTheTimeline() {
        val skip = compose.onNodeWithTag(PlayerTestTags.SegmentAction).getUnclippedBoundsInRoot()
        val timeline = compose.onNodeWithTag(PlayerTestTags.SeekSlider).getUnclippedBoundsInRoot()
        assertTrue("Skip Intro ($skip) must sit above the timeline ($timeline)", skip.bottom <= timeline.top - 8.dp)
    }

    /** Default-positioned subtitles sit above [tag]'s top edge (with the controls, above them too). */
    private fun assertSubtitlesClear(tag: String) {
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        val top = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().top
        val subtitleBottom = root.bottom - (root.bottom - root.top) * subtitleView().bottomPaddingFraction
        assertTrue("Subtitles ($subtitleBottom) must sit above $tag ($top)", subtitleBottom <= top + 1.dp)
    }

    private fun subtitleView(): SubtitlePlaybackView {
        var found: SubtitlePlaybackView? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            fun search(view: View) {
                if (view is SubtitlePlaybackView) found = view
                if (view is ViewGroup) for (i in 0 until view.childCount) search(view.getChildAt(i))
            }
            search(ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window.decorView)
        }
        return requireNotNull(found) { "No subtitle surface" }
    }

    /** Lets real playback and the player's virtual-clock effects move on together. */
    private suspend fun tick() {
        compose.mainClock.advanceTimeBy(100L)
        delay(100L)
    }

    private suspend fun settle() {
        repeat(5) { tick() }
        compose.waitForIdle()
    }

    private suspend fun press(keyCode: Int) {
        compose.onNode(isFocused()).pressRemoteKey(keyCode, compose)
        repeat(3) { tick() }
    }

    private fun capture(name: String) {
        val bounds = listOf(PlayerTestTags.SegmentAction, PlayerTestTags.SeekSlider, NextEpisodeCardTestTags.Card)
            .joinToString(" ") { tag ->
                if (compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()) "$tag=-"
                else "$tag=${compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()}"
            }
        Log.i("PlayerSkipIntro", "$name $bounds")
        if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // A software draw of the window: the chrome over black, without the video surface.
        var bitmap: Bitmap? = null
        instrumentation.runOnMainSync {
            val window = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window
            val view = window.decorView
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                val canvas = Canvas(it)
                canvas.drawColor(android.graphics.Color.rgb(40, 60, 40))
                view.draw(canvas)
            }
        }
        File(instrumentation.targetContext.filesDir, "skip-intro-$name.png").outputStream().use {
            requireNotNull(bitmap).compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
