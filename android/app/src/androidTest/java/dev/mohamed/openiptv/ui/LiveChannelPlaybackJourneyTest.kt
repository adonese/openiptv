@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** First Live TV activation crosses the real TV shell, repository and decoder with no warm preview. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 24)
class LiveChannelPlaybackJourneyTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun firstLiveCardRendersVideoWhileItsUncachedDetailsResponseIsHeld() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        val originalSettings = repository.settings.settings.value
        val store = ViewModelStore()
        val mounted = mutableStateOf(true)
        val remote = DeviceRemote.create()
        val catalog = HeldVersionsServer(holdResponses = false, holdMediaResponses = true)
        val video = SavedResumeVideoServer(instrumentation.context.assets.open("saved-resume.mp4").use { it.readBytes() })
        var providerId: Long? = null
        var contentMounted = false
        var optionalDetails: Job? = null
        var rootView: View? = null
        var viewModel: AppViewModel? = null
        var stage = "prepare uncached live channel"
        var observed = "No video sample"
        try {
            val id = withContext(Dispatchers.IO) {
                val saved = repository.saveProvider(ProviderProfile(name = "Cold live playback journey",
                    type = ProviderType.CATALOG_SERVER, serverUrl = catalog.baseUrl), ProviderSecrets(),
                    syncImmediately = false).providerId.also { providerId = it }
                val channel = JSONObject().put("id", SERVER_ID).put("provider_id", SERVER_PROVIDER_ID)
                    .put("remote_id", "cold-live").put("type", ContentType.LIVE.name)
                    .put("name", "Cold Live Channel").put("stream_url", video.uri)
                    .put("headers", JSONObject()).put("container_extension", "mp4")
                catalog.mediaBodies = mapOf(SERVER_ID to channel.toString())
                catalog.mediaPageBody = JSONObject().put("items", JSONArray().put(channel))
                    .put("total", 1).put("catalog_generation", 1).toString()
                catalog.catalogBody = JSONObject().put("categories", JSONArray())
                    .put("media", JSONObject(catalog.mediaPageBody)).put("catalog_generation", 1).toString()
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF, useExternalPlayer = false,
                    startupPreference = StartupScreenPreference.LIVE, lastSelectedProviderId = saved) }
                saved
            }
            val mediaId = "$id:live:cold-live"
            assertNull(withContext(Dispatchers.IO) { repository.database.mediaById(mediaId) })
            stage = "settle landscape TV window"
            remote.useLandscape(compose)
            compose.waitUntil(15_000L) {
                var settled = false
                instrumentation.runOnMainSync {
                    val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ComponentActivity>().singleOrNull()
                    val decor = host?.window?.decorView
                    settled = host != null && !host.isDestroyed && !host.isChangingConfigurations &&
                        host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        decor != null && decor.isAttachedToWindow && decor.width > decor.height && decor.height > 0
                }
                settled
            }
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app).also { store.put("cold-live", it) }
            }
            val active = requireNotNull(viewModel)
            // Enter keyboard input mode before mounting navigation: RIGHT on a focused
            // Live TV tab would navigate to Sports before the card can receive focus.
            remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
            compose.setContent {
                if (mounted.value) {
                    rootView = LocalView.current.rootView
                    OpenIptvApp(viewModel = active, inPictureInPicture = false, enterPictureInPicture = {},
                        deviceClassOverride = AppDeviceClass.Television)
                }
            }
            contentMounted = true
            stage = "load first live card from catalog"
            withTimeout(15_000L) {
                active.state.first { it.initialized && it.route == AppRoute.Library(ContentType.LIVE) &&
                    it.library.items.any { item -> item.id == mediaId } }
            }
            val cardTag = TvDiscoveryTestTags.card(mediaId)
            compose.waitUntil(15_000L) {
                compose.onAllNodesWithTag(cardTag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            assertEquals("Preview must not warm up this first playback", 0, video.requests.get())
            assertEquals("There must be no prior details response", 0, catalog.mediaRequests.get())
            stage = "hold real optional channel detail lookup"
            optionalDetails = launch(Dispatchers.IO) { repository.media(mediaId) }
            withTimeout(5_000L) { catalog.mediaEntered.await() }
            assertTrue(catalog.mediaWaitingRequests.get() > 0)
            assertFalse(catalog.mediaResponseReleased.get())
            val boundary = repository.personalizationBoundary.value
            stage = "activate live card with remote"
            compose.onNodeWithTag(cardTag).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitUntilFocused(cardTag)
            compose.onNodeWithTag(cardTag).assertIsFocused()
                .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
            stage = "open Player while channel details remain held"
            val playing = withTimeout(10_000L) {
                active.state.first { it.route == AppRoute.Player && it.currentPlayback?.mediaId == mediaId }
            }.currentPlayback!!
            assertEquals(video.uri, playing.uri)
            assertEquals(boundary.namespace, playing.progressAccountNamespace)
            assertEquals(boundary.epoch, playing.progressAccountEpoch)
            assertEquals(id, playing.progressSourceSnapshot?.providerId)
            stage = "attach production video surface"
            compose.waitUntil(15_000L) {
                var attached = false
                instrumentation.runOnMainSync {
                    val view = rootView?.findLivePlayerView()
                    attached = view?.isAttachedToWindow == true && view.player != null
                }
                attached
            }
            stage = "decode first video frame"
            var firstFramePosition: Long? = null
            val decoded = withTimeoutOrNull(15_000L) {
                while (firstFramePosition == null) {
                    var surface: SurfaceView? = null
                    var position: Long? = null
                    instrumentation.runOnMainSync {
                        val view = rootView?.findLivePlayerView()
                        val player = view?.player
                        surface = view?.videoSurfaceView as? SurfaceView
                        if (player != null) {
                            observed = "id=${player.currentMediaItem?.mediaId}, state=${player.playbackState}, " +
                                "position=${player.currentPosition}, playing=${player.isPlaying}, error=${player.playerError?.errorCodeName}"
                            if (player.currentMediaItem?.mediaId == mediaId && player.isPlaying) position = player.currentPosition
                        }
                    }
                    if (position != null && surface?.hasLiveFixtureFrame() == true) firstFramePosition = position
                    else delay(100L)
                }
                true
            }
            assertTrue("The first live click must decode video while details are blocked; $observed", decoded == true)
            stage = "observe video advance"
            val baseline = requireNotNull(firstFramePosition)
            val advanced = withTimeoutOrNull(5_000L) {
                var moved = false
                while (!moved) {
                    instrumentation.runOnMainSync {
                        val player = rootView?.findLivePlayerView()?.player
                        moved = player?.isPlaying == true && player.currentMediaItem?.mediaId == mediaId &&
                            player.currentPosition >= baseline + 1_000L
                    }
                    if (!moved) delay(100L)
                }
                true
            }
            assertTrue("The decoded live channel must advance", advanced == true)
            assertTrue(video.requests.get() > 0)
            assertFalse("Playback must not need the channel detail response", catalog.mediaResponseReleased.get())
            assertTrue(catalog.mediaWaitingRequests.get() > 0)
            assertEquals("Activation must not start another optional details request", 1, catalog.mediaRequests.get())
        } catch (failure: Throwable) {
            val state = viewModel?.state?.value
            throw AssertionError("Live activation failed at '$stage': route=${state?.route}, message=${state?.message?.text}, " +
                "items=${state?.library?.items?.map { it.id }}, detailsRequests=${catalog.mediaRequests.get()}, " +
                "detailsReleased=${catalog.mediaResponseReleased.get()}, videoRequests=${video.requests.get()}, " +
                "paths=${catalog.requestedPaths.takeLast(12)}, player=[$observed]", failure)
        } finally {
            optionalDetails?.cancel()
            catalog.release()
            optionalDetails?.join()
            try {
                if (contentMounted) {
                    compose.runOnUiThread { mounted.value = false }
                    compose.waitForIdle()
                }
                instrumentation.runOnMainSync { PlaybackRuntime.stopPlayer(); PlaybackRuntime.clear(); store.clear() }
                withContext(Dispatchers.IO) { providerId?.let { repository.deleteProvider(it) } }
                repository.settings.update { originalSettings }
            } finally {
                catalog.close()
                video.close()
                remote.restoreNaturalOrientation(compose)
            }
        }
    }

    private companion object {
        const val SERVER_PROVIDER_ID = 910052L
        const val SERVER_ID = "910052:live:cold-live"
    }
}

private fun View.findLivePlayerView(): PlayerView? {
    if (this is PlayerView) return this
    if (this is ViewGroup) repeat(childCount) { getChildAt(it).findLivePlayerView()?.let { player -> return player } }
    return null
}

private fun SurfaceView.hasLiveFixtureFrame(): Boolean {
    val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
    val copied = CountDownLatch(1)
    var result = PixelCopy.ERROR_SOURCE_NO_DATA
    try {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            if (holder.surface.isValid) PixelCopy.request(this, bitmap, { result = it; copied.countDown() }, Handler(Looper.getMainLooper()))
            else copied.countDown()
        }
        if (!copied.await(1, TimeUnit.SECONDS) || result != PixelCopy.SUCCESS) return false
        val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        return Color.green(pixel) > 180 && Color.red(pixel) < 60 && Color.blue(pixel) < 60
    } finally {
        if (copied.count == 0L) bitmap.recycle()
    }
}
