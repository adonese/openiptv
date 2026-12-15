@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.DISCOVERY_PREVIEW_DWELL_MS
import dev.mohamed.openiptv.playback.DiscoveryPreviewFailure
import dev.mohamed.openiptv.playback.PreviewNetwork
import dev.mohamed.openiptv.playback.DiscoveryPreviewState
import dev.mohamed.openiptv.playback.PlaybackRuntime
import java.net.InetAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.concurrent.thread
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
class LivePreviewHandoffTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun openingLivePreviewKeepsItsStreamPositionAndAllowsNormalRetry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = ApplicationProvider.getApplicationContext<OpenIptvApplication>()
        val viewModelStore = ViewModelStore()
        lateinit var viewModel: AppViewModel
        instrumentation.runOnMainSync {
            PlaybackRuntime.clear()
            viewModel = ViewModelProvider(viewModelStore, AppViewModel.factory(app))[AppViewModel::class.java]
        }
        LiveHlsFixture(instrumentation.context.assets.open("live-eof.ts").use { it.readBytes() }).use { fixture ->
            val spec = PlaybackSpec(
                mediaId = "fixture:live:handoff", title = "Live handoff", uri = fixture.uri,
                isLive = true, isOneOff = true, durableProgressAllowed = false,
                headers = mapOf("X-Preview-Fixture" to "preserved"), playbackAttempt = 1L,
            )
            val fullScreen = mutableStateOf(false)
            val fullSpec = mutableStateOf(spec)
            lateinit var coordinator: DiscoveryPreviewCoordinator
            lateinit var previewPlayer: ExoPlayer
            val discontinuities = AtomicInteger()
            val previewFailure = AtomicReference<DiscoveryPreviewFailure?>(null)
            val previewClock = TestCoroutineScheduler()
            try {
                compose.setContent {
                    OpenIptvTheme(dynamic = false) {
                        if (fullScreen.value) {
                            PlayerScreen(
                                state = AppUiState(route = AppRoute.Player, currentPlayback = fullSpec.value),
                                viewModel = viewModel, inPictureInPicture = false,
                                enterPictureInPicture = {}, onClose = {},
                            )
                        } else {
                            // This test covers handoff, while state-machine tests cover preview timeouts.
                            // Advance dwell explicitly so slow native emulator decoding cannot race
                            // a virtual startup/window timer or an external network callback.
                            val scope = remember { CoroutineScope(SupervisorJob() + StandardTestDispatcher(previewClock)) }
                            coordinator = remember {
                                DiscoveryPreviewCoordinator(
                                    context = app,
                                    scope = scope,
                                    initialMode = PreviewMode.ALWAYS,
                                    initialNetwork = PreviewNetwork.WIFI,
                                    initialLifecycleActive = true,
                                    initialRouteActive = true,
                                    resolvePlayback = { spec },
                                    onFailure = previewFailure::set,
                                )
                            }
                            DisposableEffect(coordinator) {
                                val unregister = PlaybackRuntime.registerLivePreview(coordinator::handoffOrClose)
                                onDispose { unregister(); coordinator.close(); scope.cancel() }
                            }
                            DiscoveryPreviewSurface(coordinator, Modifier.size(320.dp, 180.dp))
                        }
                    }
                }
                compose.runOnIdle {
                    coordinator.focus(MediaEntry(
                        id = spec.mediaId, providerId = 1, remoteId = "handoff", type = ContentType.LIVE,
                        name = spec.title, streamUrl = spec.uri,
                    ))
                    previewClock.advanceTimeBy(DISCOVERY_PREVIEW_DWELL_MS)
                    previewClock.runCurrent()
                }
                try {
                    compose.waitUntil(60_000) {
                        var playing = false
                        instrumentation.runOnMainSync {
                            previewClock.runCurrent()
                            playing = coordinator.state.value is DiscoveryPreviewState.Playing
                        }
                        playing
                    }
                } catch (error: Throwable) {
                    var playerStatus = "No active preview player"
                    instrumentation.runOnMainSync {
                        coordinator.player.value?.let {
                            playerStatus = "state=${it.playbackState}, position=${it.currentPosition}, " +
                                "playing=${it.isPlaying}, buffered=${it.totalBufferedDuration}, error=${it.playerError}"
                        }
                    }
                    throw AssertionError("Preview failed: ${coordinator.state.value}, $playerStatus, " +
                        "failure=${previewFailure.get()}, requests=${fixture.masterRequests.get()}", error)
                }
                var positionAtClick = 0L
                compose.runOnIdle {
                    previewPlayer = requireNotNull(coordinator.player.value)
                    // Different channels, catch-up/VOD, credentials and accounts cannot steal a preview.
                    assertNull(coordinator.takeLivePlayer(spec.copy(mediaId = "another-channel")))
                    assertNull(coordinator.takeLivePlayer(spec.copy(isLive = false)))
                    assertNull(coordinator.takeLivePlayer(spec.copy(uri = "https://example.test/other.m3u8")))
                    assertNull(coordinator.takeLivePlayer(spec.copy(headers = emptyMap())))
                    assertNull(coordinator.takeLivePlayer(spec.copy(progressAccountNamespace = "another-account")))
                    assertSame(previewPlayer, coordinator.player.value)
                    assertFalse(previewPlayer.trackSelectionParameters.forceLowestBitrate)
                    positionAtClick = previewPlayer.currentPosition
                    assertTrue("Live previews start near the live edge", positionAtClick > 30_000L)
                    previewPlayer.addListener(object : Player.Listener {
                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
                        ) {
                            discontinuities.incrementAndGet()
                        }
                    })
                    PlaybackRuntime.set(spec)
                    viewModel.playbackController.start(spec, app.container.settings.settings.value.bufferProfile)
                    fullScreen.value = true
                }
                try {
                    compose.waitUntil(60_000) {
                        var continued = false
                        instrumentation.runOnMainSync {
                            check(previewPlayer.playerError == null) {
                                "Transferred preview failed: ${previewPlayer.playerError}"
                            }
                            continued = previewPlayer.currentMediaItem?.mediaId == spec.mediaId &&
                                !previewPlayer.trackSelectionParameters.forceLowestBitrate &&
                                previewPlayer.isPlaying && previewPlayer.currentPosition >= positionAtClick + 1_500L
                        }
                        continued
                    }
                } catch (error: Throwable) {
                    var status = ""
                    instrumentation.runOnMainSync {
                        status = "state=${previewPlayer.playbackState}, playing=${previewPlayer.isPlaying}, " +
                            "position=${previewPlayer.currentPosition}, atClick=$positionAtClick, " +
                            "error=${previewPlayer.playerError}, requests=${fixture.masterRequests.get()}"
                    }
                    throw AssertionError("Preview handoff did not continue: $status", error)
                }
                compose.runOnIdle {
                    assertNull(coordinator.player.value)
                    assertEquals(0, discontinuities.get())
                    assertEquals("Opening full-screen must not reopen the stream", 1, fixture.masterRequests.get())
                    assertEquals(4_000L, previewPlayer.currentMediaItem?.liveConfiguration?.targetOffsetMs)
                    assertFalse(PlaybackRuntime.consumeLivePreviewContinuation(spec))

                    // A retry is a new request and must still reload the stream normally.
                    val retry = spec.copy(playbackAttempt = 2L)
                    PlaybackRuntime.set(retry)
                    viewModel.playbackController.start(retry, app.container.settings.settings.value.bufferProfile)
                    fullSpec.value = retry
                }
                compose.waitUntil(15_000) { fixture.masterRequests.get() == 2 }
                assertEquals("Provider request headers survive the handoff", 0, fixture.missingHeaders.get())
            } finally {
                compose.runOnIdle {
                    PlaybackRuntime.stopPlayer()
                    PlaybackRuntime.clear()
                    coordinator.close()
                    viewModelStore.clear()
                }
            }
        }
    }
}

/** An extending live window puts the preview 4 s behind live and a fresh balanced player 15 s behind. */
private class LiveHlsFixture(private val segment: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val startedAt = SystemClock.elapsedRealtime()
    private val programDate = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(System.currentTimeMillis() - 45_000L))
    val uri = "http://127.0.0.1:${server.localPort}/master.m3u8"
    val masterRequests = AtomicInteger()
    val missingHeaders = AtomicInteger()
    private val worker = thread(isDaemon = true, name = "live-preview-handoff-fixture") {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    // A canceled player connection can close before sending any HTTP request.
                    val request = reader.readLine() ?: return@use
                    val path = request.split(" ").getOrNull(1) ?: return@use
                    val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    if (headers.none { it.equals("X-Preview-Fixture: preserved", ignoreCase = true) }) {
                        missingHeaders.incrementAndGet()
                    }
                    val body = when (path) {
                        "/master.m3u8" -> {
                            masterRequests.incrementAndGet()
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100000,RESOLUTION=160x90\nlive.m3u8\n".toByteArray()
                        }
                        "/live.m3u8" -> buildString {
                            append("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n")
                            append("#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-PROGRAM-DATE-TIME:$programDate\n")
                            repeat(45 + ((SystemClock.elapsedRealtime() - startedAt) / 1_000L).toInt()) { index ->
                                if (index > 0) append("#EXT-X-DISCONTINUITY\n")
                                append("#EXTINF:1.0,\nsegment$index.ts\n")
                            }
                        }.toByteArray()
                        else -> segment
                    }
                    val type = if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            } catch (_: java.io.IOException) {
                // The player can cancel an in-flight segment during retry or test cleanup.
            }
        }
    }

    override fun close() {
        server.close()
        worker.join(5_000L)
    }
}
