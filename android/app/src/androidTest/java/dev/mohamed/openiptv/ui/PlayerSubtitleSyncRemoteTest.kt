@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.ComponentName
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import com.google.common.util.concurrent.ListenableFuture
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlaybackService
import dev.mohamed.openiptv.subtitle.SubtitleCache
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real player, view model and subtitle store: a downloaded subtitle restored for a local film is
 * timed from Options with the remote while the film keeps playing.
 */
@RunWith(AndroidJUnit4::class)
class PlayerSubtitleSyncRemoteTest {
    @get:Rule val compose = createComposeRule()

    @Test fun optionsOpensLiveTimingThatTheRemoteAdjustsOverPlayingVideo() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        val subtitles = app.container.subtitleRepository
        withContext(Dispatchers.IO) { app.container.accountSession.initialize(); repository.initialize() }
        val originalSettings = repository.settings.settings.value
        val namespace = repository.personalizationBoundary.value.namespace
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        val video = File.createTempFile("subtitle-sync-", ".mp4", app.cacheDir)
        var providerId: Long? = null
        var movieId: String? = null
        var active: AppViewModel? = null
        var observerFuture: ListenableFuture<MediaController>? = null
        var contentMounted = false
        var phase = "landscape before mounting"
        val remote = DeviceRemote.create()
        try {
            remote.useLandscape(compose)
            phase = "fixture, saved subtitle and player request"
            val entry = withContext(Dispatchers.IO) {
                instrumentation.context.assets.open("saved-resume.mp4").use { input ->
                    video.outputStream().use { output -> input.copyTo(output) }
                }
                val id = repository.saveProvider(
                    ProviderProfile(name = "Subtitle sync fixture", type = ProviderType.CATALOG_SERVER, serverUrl = "http://127.0.0.1:1"),
                    ProviderSecrets(), syncImmediately = false,
                ).providerId.also { providerId = it }
                MediaEntry("$id:movie:subtitle-sync", id, "subtitle-sync", ContentType.MOVIE, name = "Subtitle sync fixture",
                    streamUrl = Uri.fromFile(video).toString(), containerExtension = "mp4",
                    metadata = mapOf("openiptv:server_id" to "99002:movie:subtitle-sync")).also {
                    movieId = it.id
                    repository.database.replaceCatalog(id, emptyList(), listOf(it))
                    repository.settings.update { settings -> settings.copy(previewMode = PreviewMode.OFF,
                        useExternalPlayer = false, startupPreference = StartupScreenPreference.SEARCH,
                        lastSelectedProviderId = id) }
                    // A line every two seconds across the whole two-minute film.
                    val srt = (0 until 60).joinToString("\n") { index ->
                        val start = index * 2
                        "${index + 1}\n${timestamp(start * 1_000L)} --> ${timestamp(start * 1_000L + 1_500L)}\nLine ${index + 1}\n"
                    }
                    val result = SubtitleSearchResult(id = "sync-fixture", fileId = 990_002L,
                        fileName = "Subtitle.Sync.Fixture.srt", language = "en", releaseName = "Subtitle Sync Fixture")
                    val artifact = SubtitleCache(app).store(result, srt.toByteArray(), result.fileName)
                    subtitles.select(it.id, artifact, namespace)
                }
            }
            instrumentation.runOnMainSync {
                active = AppViewModel(app).also { store.put("subtitle-sync-remote", it) }
            }
            val viewModel = requireNotNull(active)
            withTimeout(15_000L) { viewModel.state.first { it.initialized } }
            instrumentation.runOnMainSync { viewModel.requestPlay(entry.id) }
            withTimeout(15_000L) {
                viewModel.state.first { it.onlineSubtitles.mediaId == entry.id && it.onlineSubtitles.active }
            }
            assertEquals(0L, viewModel.state.value.onlineSubtitles.delayMs)
            compose.setContent {
                if (mounted.value) {
                    val realState by viewModel.state.collectAsState()
                    if (realState.currentPlayback != null) {
                        CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                            OpenIptvTheme(dynamic = false) {
                                PlayerScreen(
                                    state = realState, viewModel = viewModel, inPictureInPicture = false,
                                    enterPictureInPicture = {}, onClose = viewModel::closePlayer,
                                )
                            }
                        }
                    }
                }
            }
            contentMounted = true
            phase = "film ready"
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
                        ready = observer.playbackState == Player.STATE_READY && observer.playWhenReady
                    }
                    if (ready) break
                    delay(25L)
                }
            }

            phase = "Options names Subtitle timing"
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MENU, compose)
            compose.onNodeWithTag(PlayerTestTags.OptionsMenu).assertIsDisplayed()
            compose.onNodeWithText("Original timing").assertIsDisplayed()
            capture("options")
            compose.onNodeWithTag(PlayerTestTags.SubtitleTimingAction).performClick()

            phase = "the strip replaces the chrome and owns the remote"
            compose.onNodeWithTag(PlayerTestTags.SubtitleSync).assertIsDisplayed()
            compose.onNodeWithTag(PlayerTestTags.PrimaryControls).assertDoesNotExist()
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("0.0 s")
            repeat(3) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("+0.3 s")
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("+0.2 s")
            compose.onNodeWithText("Subtitles later").assertIsDisplayed()
            capture("strip-later")

            phase = "the offset saves once the remote rests"
            // Effect delays follow the Compose test clock.
            compose.mainClock.advanceTimeBy(SUBTITLE_SYNC_SAVE_IDLE_MS + 100L)
            compose.waitForIdle()
            assertEquals(200L, viewModel.state.value.onlineSubtitles.delayMs)
            assertEquals(200L, subtitles.selection(entry.id, namespace)?.delayMs)

            phase = "Up resets and Left goes earlier"
            press(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("0.0 s")
            repeat(5) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("−0.5 s")
            compose.onNodeWithText("Subtitles earlier").assertIsDisplayed()
            capture("strip-earlier")

            phase = "OK finishes at once and playback never stopped"
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithTag(PlayerTestTags.SubtitleSync).assertDoesNotExist()
            assertEquals(-500L, viewModel.state.value.onlineSubtitles.delayMs)
            assertEquals(-500L, subtitles.selection(entry.id, namespace)?.delayMs)
            instrumentation.runOnMainSync {
                assertTrue(observer.playWhenReady)
                assertEquals(entry.id, viewModel.state.value.currentPlayback?.mediaId)
            }

            phase = "Options shows the saved offset; Back finishes without leaving the film"
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MENU, compose)
            compose.onNodeWithText("−0.5 s · earlier").assertIsDisplayed()
            compose.onNodeWithTag(PlayerTestTags.SubtitleTimingAction).performClick()
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("−0.5 s")
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_BACK)
            compose.onNodeWithTag(PlayerTestTags.SubtitleSync).assertDoesNotExist()
            assertEquals(-400L, viewModel.state.value.onlineSubtitles.delayMs)
            assertEquals(entry.id, viewModel.state.value.currentPlayback?.mediaId)

            phase = "the Subtitles dialog hands off to the live strip"
            compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(KeyEvent.KEYCODE_MENU, compose)
            compose.onNodeWithTag(PlayerTestTags.SubtitleAction).performClick()
            compose.onNodeWithTag(PlayerTestTags.subtitleSection("Appearance")).performClick()
            compose.onNodeWithTag(PlayerTestTags.TrackPickerList)
                .performScrollToNode(hasTestTag(PlayerTestTags.SubtitleSyncAdjustLive))
            capture("dialog")
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncAdjustLive).performClick()
            compose.onNodeWithTag(PlayerTestTags.TrackPickerDialog).assertDoesNotExist()
            compose.onNodeWithTag(PlayerTestTags.SubtitleSyncValue).assertTextEquals("−0.4 s")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithTag(PlayerTestTags.SubtitleSync).assertDoesNotExist()
        } catch (failure: Throwable) {
            throw AssertionError("Subtitle sync phase: $phase", failure)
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
            withContext(Dispatchers.IO) {
                movieId?.let { runCatching { subtitles.clearSelection(it, namespace) } }
                providerId?.let { repository.deleteProvider(it) }
            }
            repository.settings.update { originalSettings }
            video.delete()
            remote.restoreNaturalOrientation(compose)
        }
    }

    private fun press(keyCode: Int) =
        compose.onNodeWithTag(PlayerTestTags.PlayerRoot).pressRemoteKey(keyCode, compose)

    private fun timestamp(ms: Long): String =
        "%02d:%02d:%02d,%03d".format(ms / 3_600_000L, ms / 60_000L % 60L, ms / 1_000L % 60L, ms % 1_000L)

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        try {
            val fileName = "subtitle-sync-$name.png"
            File(instrumentation.targetContext.filesDir, fileName).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            runCatching {
                PlatformTestStorageRegistry.getInstance().openOutputFile(fileName).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }.onFailure { Log.w("SubtitleSyncCapture", "Managed capture output unavailable", it) }
        } finally {
            bitmap.recycle()
        }
    }
}
