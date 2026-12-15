@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.DISCOVERY_PREVIEW_DWELL_MS
import dev.mohamed.openiptv.playback.DiscoveryPreviewState
import dev.mohamed.openiptv.playback.PreviewBlockReason
import dev.mohamed.openiptv.playback.PreviewNetwork
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class DiscoveryPreviewVisibilityUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun offscreenAndDetachedSurfaceStopRealPlaybackAndReturningSurfaceRedwells() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = HeldPreviewFixture(instrumentation.context.assets.open("live-eof.ts").use { it.readBytes() })
        val clock = TestCoroutineScheduler()
        val resolutions = AtomicInteger()
        var showSurface by mutableStateOf(false)
        lateinit var coordinator: DiscoveryPreviewCoordinator
        lateinit var rootView: View
        lateinit var scrollState: ScrollState
        lateinit var scrollScope: CoroutineScope
        var ownedCoordinator: DiscoveryPreviewCoordinator? = null
        val entry = MediaEntry(
            id = "visible-preview", providerId = 1L, remoteId = "visible-preview",
            type = ContentType.LIVE, name = "Visible preview", streamUrl = "https://example.test/live.ts",
        )
        try {
            compose.setContent {
                rootView = LocalView.current.rootView
                val scope = remember { CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock)) }
                coordinator = remember {
                    DiscoveryPreviewCoordinator(
                        context = context,
                        scope = scope,
                        initialMode = PreviewMode.ALWAYS,
                        initialNetwork = PreviewNetwork.WIFI,
                        initialLifecycleActive = true,
                        initialRouteActive = true,
                        resolvePlayback = { id ->
                            resolutions.incrementAndGet()
                            PlaybackSpec(id, "Visible preview", uri = fixture.uri, mimeType = "video/mp2t")
                        },
                        onFailure = {},
                    ).also { ownedCoordinator = it }
                }
                DisposableEffect(coordinator) {
                    onDispose { coordinator.close(); scope.cancel() }
                }
                scrollState = rememberScrollState()
                scrollScope = rememberCoroutineScope()
                OpenIptvTheme(dynamic = false) {
                    KeepScreenOnForTest()
                    Column(Modifier.size(320.dp, 180.dp).verticalScroll(scrollState)) {
                        if (showSurface) DiscoveryPreviewSurface(coordinator, Modifier.size(320.dp, 180.dp))
                        else Spacer(Modifier.size(320.dp, 180.dp))
                        Spacer(Modifier.height(180.dp))
                    }
                }
            }
            compose.runOnIdle {
                coordinator.focus(entry)
                assertEquals(
                    DiscoveryPreviewState.Blocked(entry.id, PreviewBlockReason.SURFACE_HIDDEN),
                    coordinator.state.value,
                )
                clock.advanceTimeBy(DISCOVERY_PREVIEW_DWELL_MS)
                clock.runCurrent()
                assertEquals(0, resolutions.get())
                showSurface = true
            }
            compose.waitForIdle()
            lateinit var firstPlayer: ExoPlayer
            var firstToken = 0L
            compose.runOnIdle {
                firstToken = (coordinator.state.value as DiscoveryPreviewState.Dwelling).token
                assertEquals(0, resolutions.get())
                clock.advanceTimeBy(DISCOVERY_PREVIEW_DWELL_MS)
                clock.runCurrent()
                firstPlayer = requireNotNull(coordinator.player.value)
                // Loop the local fixture so slow native emulator frames cannot outrun this test.
                firstPlayer.repeatMode = Player.REPEAT_MODE_ONE
            }
            compose.waitUntil(10_000L) { fixture.requested.get() }
            compose.runOnIdle {
                val nativeView = requireNotNull(findPreviewView(rootView))
                assertTrue(coordinator.state.value is DiscoveryPreviewState.Loading)
                assertSame(firstPlayer, nativeView.player)
                assertTrue(nativeView.isAttachedToWindow)
                assertEquals(View.VISIBLE, nativeView.visibility)
                assertEquals("Loading video must leave the poster visible", 0f, nativeView.alpha)
                assertEquals(0f, firstPlayer.volume)
            }
            fixture.releaseStartup()
            waitForPlaying(coordinator, clock)
            compose.runOnIdle {
                assertEquals("The first rendered frame reveals the video", 1f, requireNotNull(findPreviewView(rootView)).alpha)
                assertEquals(1f, firstPlayer.volume)
                assertTrue(firstPlayer.playWhenReady)
                scrollScope.launch { scrollState.scrollTo(scrollState.maxValue) }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(
                    DiscoveryPreviewState.Blocked(entry.id, PreviewBlockReason.SURFACE_HIDDEN),
                    coordinator.state.value,
                )
                assertNull(coordinator.player.value)
                assertEquals(0f, firstPlayer.volume)
                assertFalse(firstPlayer.playWhenReady)
                assertEquals(0, firstPlayer.mediaItemCount)
                clock.advanceTimeBy(DISCOVERY_PREVIEW_DWELL_MS * 2)
                clock.runCurrent()
                assertEquals(1, resolutions.get())
                scrollScope.launch { scrollState.scrollTo(0) }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                val returned = coordinator.state.value as DiscoveryPreviewState.Dwelling
                assertTrue(returned.token > firstToken)
                assertEquals(1, resolutions.get())
                assertNull(coordinator.player.value)
                clock.advanceTimeBy(DISCOVERY_PREVIEW_DWELL_MS)
                clock.runCurrent()
                requireNotNull(coordinator.player.value).repeatMode = Player.REPEAT_MODE_ONE
            }
            waitForPlaying(coordinator, clock)
            compose.runOnIdle { showSurface = false }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(
                    DiscoveryPreviewState.Blocked(entry.id, PreviewBlockReason.SURFACE_HIDDEN),
                    coordinator.state.value,
                )
                assertNull(coordinator.player.value)
                assertEquals(0f, firstPlayer.volume)
                assertFalse(firstPlayer.playWhenReady)
                assertEquals(2, resolutions.get())
            }
        } finally {
            compose.runOnIdle { ownedCoordinator?.close() }
            fixture.close()
        }
    }

    private fun findPreviewView(view: View): PlayerView? {
        if (view is PlayerView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findPreviewView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun waitForPlaying(coordinator: DiscoveryPreviewCoordinator, clock: TestCoroutineScheduler) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitUntil(30_000L) {
            var playing = false
            instrumentation.runOnMainSync {
                clock.runCurrent()
                playing = coordinator.state.value is DiscoveryPreviewState.Playing
            }
            playing
        }
    }
}

/** Holds real stream bytes so startup assertions cannot race the native decoder's first frame. */
private class HeldPreviewFixture(private val video: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val startup = CountDownLatch(1)
    val requested = AtomicBoolean()
    val uri = "http://127.0.0.1:${server.localPort}/preview.ts"
    private val worker = thread(isDaemon = true, name = "preview-visible-fixture") {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    reader.readLine()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    requested.set(true)
                    startup.await()
                    socket.getOutputStream().apply {
                        write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n" +
                            "Content-Length: ${video.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        write(video)
                        flush()
                    }
                }
            } catch (_: java.io.IOException) {
                // Scrolling and route teardown may cancel a native loader request.
            }
        }
    }

    fun releaseStartup() = startup.countDown()

    override fun close() {
        releaseStartup()
        server.close()
        worker.join(5_000L)
    }
}
