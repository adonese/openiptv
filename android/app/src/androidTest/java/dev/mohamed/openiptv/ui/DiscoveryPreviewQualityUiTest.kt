package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onChild
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PreviewNetwork
import dev.mohamed.openiptv.playback.PreviewVideoQuality
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiscoveryPreviewQualityUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun audioOnlyVariantsAreExcludedWhileUnknownCodecsStayConservative() {
        assertTrue(!dev.mohamed.openiptv.playback.isPreviewVideoVariant(
            androidx.media3.common.Format.Builder().setCodecs("mp4a.40.2").build()))
        assertTrue(dev.mohamed.openiptv.playback.isPreviewVideoVariant(
            androidx.media3.common.Format.Builder().build()))
    }

    @Test
    fun badgeUpdatesWithoutNavigationWhenTheRenditionChanges() {
        val quality = mutableStateOf(requireNotNull(PreviewVideoQuality.from(1920, 1080, 50f, 4_000_000)))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.size(320.dp, 180.dp)) {
                    DiscoveryPreviewQualityBadge(quality.value)
                }
            }
        }
        compose.onNodeWithTag("discovery-preview-quality").assertIsDisplayed()
            .onChild().assertTextEquals("Stream · 1080p · 50 fps · 4 Mbps")
        compose.runOnIdle { quality.value = requireNotNull(PreviewVideoQuality.from(854, 480)) }
        compose.onNodeWithTag("discovery-preview-quality").assertIsDisplayed()
            .onChild().assertTextEquals("Stream · 480p")
    }

    @Test
    fun lowestRenditionPlaysWhile4kIsLearnedWithoutRequestingThe4kPlaylist() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fixture = instrumentation.context.assets.open("live-eof.ts").use { it.readBytes() }
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true, name = "preview-manifest-fixture") {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().split(" ")[1]
                        while (!reader.readLine().isNullOrEmpty()) { }
                        requests.add(path)
                        val body = when (path) {
                            "/master.m3u8" -> """
                                #EXTM3U
                                #EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS="avc1.42c033,mp4a.40.2"
                                high.m3u8
                                #EXT-X-STREAM-INF:BANDWIDTH=100000,RESOLUTION=160x90,CODECS="avc1.42c00a,mp4a.40.2"
                                low.m3u8
                            """.trimIndent().toByteArray()
                            "/low.m3u8", "/high.m3u8" -> """
                                #EXTM3U
                                #EXT-X-TARGETDURATION:1
                                #EXT-X-MEDIA-SEQUENCE:0
                                #EXTINF:1.0,
                                segment.ts
                                #EXT-X-ENDLIST
                            """.trimIndent().toByteArray()
                            else -> fixture
                        }
                        val type = if (path.endsWith("m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body)
                            flush()
                        }
                    }
                } catch (error: java.io.IOException) {
                    if (!server.isClosed) throw error
                }
            }
        }
        val observation = AtomicReference<PreviewVideoQuality?>(null)
        val decodedHeight = AtomicReference<Int?>(null)
        var ownedCoordinator: DiscoveryPreviewCoordinator? = null
        lateinit var coordinator: DiscoveryPreviewCoordinator
        try {
            compose.setContent {
                val scope = rememberCoroutineScope()
                coordinator = remember {
                    DiscoveryPreviewCoordinator(
                        context = instrumentation.targetContext, scope = scope, initialMode = PreviewMode.ALWAYS,
                        initialNetwork = PreviewNetwork.WIFI, initialLifecycleActive = true, initialRouteActive = true,
                        resolvePlayback = { id -> PlaybackSpec(id, "Adaptive fixture",
                            uri = "http://127.0.0.1:${server.localPort}/master.m3u8") },
                        onFailure = {},
                        onQualityObserved = { _, quality ->
                            decodedHeight.set(coordinator.player.value?.videoFormat?.height)
                            observation.set(quality)
                        },
                    ).also { ownedCoordinator = it }
                }
                DisposableEffect(coordinator) { onDispose { coordinator.close() } }
                OpenIptvTheme(dynamic = false) {
                    DiscoveryPreviewSurface(coordinator, Modifier.size(320.dp, 180.dp))
                }
            }
            compose.runOnIdle {
                coordinator.focus(MediaEntry(id = "adaptive", providerId = 1, remoteId = "adaptive",
                    type = ContentType.LIVE, name = "Adaptive fixture", streamUrl = "https://example.test/live"))
            }
            compose.waitUntil(20_000) { observation.get() != null }
            assertEquals(2160, observation.get()?.height)
            assertEquals("MEDIA3_MANIFEST", observation.get()?.source)
            assertEquals(90, decodedHeight.get())
            assertTrue(requests.contains("/low.m3u8"))
            assertTrue("High rendition must never be opened: $requests", !requests.contains("/high.m3u8"))
        } finally {
            compose.runOnIdle { ownedCoordinator?.close() }
            server.close()
            worker.join(5000)
        }
    }

    @Test
    fun renderedPreviewObservesRealVideoAndFocusChangeClearsItsReading() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = File.createTempFile("preview-quality", ".ts", context.cacheDir)
        instrumentation.context.assets.open("live-eof.ts").use { input ->
            fixture.outputStream().use { output -> input.copyTo(output) }
        }
        val observation = AtomicReference<Pair<PlaybackSpec, PreviewVideoQuality>?>(null)
        var ownedCoordinator: DiscoveryPreviewCoordinator? = null
        lateinit var coordinator: DiscoveryPreviewCoordinator
        try {
            compose.setContent {
                val scope = rememberCoroutineScope()
                coordinator = remember {
                    DiscoveryPreviewCoordinator(
                        context = context, scope = scope, initialMode = PreviewMode.ALWAYS,
                        initialNetwork = PreviewNetwork.WIFI, initialLifecycleActive = true,
                        initialRouteActive = true,
                        resolvePlayback = { id -> PlaybackSpec(id, "Fixture", uri = fixture.toURI().toString(), mimeType = "video/mp2t") },
                        onFailure = {},
                        onQualityObserved = { spec, quality -> observation.set(spec to quality) },
                    ).also { ownedCoordinator = it }
                }
                DisposableEffect(coordinator) { onDispose { coordinator.close() } }
                OpenIptvTheme(dynamic = false) {
                    DiscoveryPreviewSurface(coordinator, Modifier.size(320.dp, 180.dp))
                }
            }
            compose.runOnIdle {
                coordinator.focus(MediaEntry(
                    id = "fixture-channel", providerId = 1, remoteId = "fixture-channel",
                    type = ContentType.LIVE, name = "Fixture", streamUrl = "https://example.test/live.ts",
                ))
                assertNull(coordinator.quality.value)
            }
            compose.waitUntil(20_000) { observation.get() != null }
            val (spec, quality) = requireNotNull(observation.get())
            assertEquals("fixture-channel", spec.mediaId)
            assertEquals(160, quality.width)
            assertEquals(90, quality.height)
            compose.runOnIdle {
                coordinator.focus(null)
                assertNull(coordinator.quality.value)
                assertNull(coordinator.player.value)
            }
        } finally {
            compose.runOnIdle { ownedCoordinator?.close() }
            fixture.delete()
        }
    }
}
