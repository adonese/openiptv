@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.DiscoveryPreviewFailure
import dev.mohamed.openiptv.playback.DiscoveryPreviewState
import dev.mohamed.openiptv.playback.PreviewBlockReason
import dev.mohamed.openiptv.playback.PreviewFailureKind
import dev.mohamed.openiptv.playback.PreviewNetwork
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiscoveryPreviewBudgetUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun fourKOnlyPreviewKeepsArtworkWithoutOpeningExpensiveRendition() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val segment = instrumentation.context.assets.open("live-eof.ts").use { it.readBytes() }
        val failure = AtomicReference<DiscoveryPreviewFailure?>(null)
        val observations = AtomicInteger()
        val entry = MediaEntry(
            id = "preview-budget-live", providerId = 1L, remoteId = "preview-budget-live",
            type = ContentType.LIVE, name = "Budget fixture", streamUrl = "https://example.test/live",
        )
        BudgetHlsFixture(segment).use { fixture ->
            var ownedCoordinator: DiscoveryPreviewCoordinator? = null
            lateinit var coordinator: DiscoveryPreviewCoordinator
            try {
                compose.setContent {
                    val scope = rememberCoroutineScope()
                    coordinator = remember {
                        DiscoveryPreviewCoordinator(
                            context = instrumentation.targetContext,
                            scope = scope,
                            initialMode = PreviewMode.ALWAYS,
                            initialNetwork = PreviewNetwork.WIFI,
                            initialLifecycleActive = true,
                            initialRouteActive = true,
                            resolvePlayback = { id ->
                                PlaybackSpec(id, entry.name, uri = fixture.uri, isLive = true)
                            },
                            onFailure = failure::set,
                            onQualityObserved = { _, _ -> observations.incrementAndGet() },
                        ).also { ownedCoordinator = it }
                    }
                    DisposableEffect(coordinator) { onDispose { coordinator.close() } }
                    OpenIptvTheme(dynamic = false) {
                        Box(Modifier.size(320.dp, 180.dp)) {
                            Text("Static artwork")
                            DiscoveryPreviewSurface(coordinator, Modifier.matchParentSize())
                        }
                    }
                }
                compose.runOnIdle { coordinator.focus(entry) }

                // This must be an immediate format rejection, not the 15-second startup timeout.
                compose.waitUntil(8_000) { failure.get() != null }
                assertEquals(PreviewFailureKind.PLAYBACK, failure.get()?.kind)
                compose.runOnIdle {
                    assertTrue(coordinator.state.value is DiscoveryPreviewState.Failed)
                    assertNull(coordinator.player.value)
                    assertNull(coordinator.quality.value)
                }
                compose.onNodeWithText("Static artwork").assertIsDisplayed()
                assertEquals(0, observations.get())
                assertEquals(
                    "A 4K-only preview must stop at the master manifest",
                    listOf("/master.m3u8"),
                    fixture.requests.toList(),
                )

                compose.runOnIdle {
                    coordinator.focus(null)
                    coordinator.focus(entry)
                    assertEquals(
                        DiscoveryPreviewState.Blocked(entry.id, PreviewBlockReason.RECENT_FAILURE),
                        coordinator.state.value,
                    )
                    assertNull(coordinator.player.value)
                }
                assertEquals(listOf("/master.m3u8"), fixture.requests.toList())
            } finally {
                compose.runOnIdle { ownedCoordinator?.close() }
            }
        }
    }
}

private class BudgetHlsFixture(private val segment: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val uri = "http://127.0.0.1:${server.localPort}/master.m3u8"
    val requests = CopyOnWriteArrayList<String>()
    private val worker = thread(isDaemon = true, name = "preview-budget-fixture") {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    val path = reader.readLine().split(" ")[1]
                    while (!reader.readLine().isNullOrEmpty()) { }
                    requests.add(path)
                    val body = when (path) {
                        "/master.m3u8" -> """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=16000000,RESOLUTION=3840x2160,FRAME-RATE=60.0,CODECS="avc1.640033,mp4a.40.2"
                            expensive.m3u8
                        """.trimIndent().toByteArray()
                        "/expensive.m3u8" -> """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:1
                            #EXT-X-MEDIA-SEQUENCE:0
                            #EXTINF:1.0,
                            expensive.ts
                            #EXT-X-ENDLIST
                        """.trimIndent().toByteArray()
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
                // The coordinator may cancel a pending request while returning to artwork.
            }
        }
    }

    override fun close() {
        server.close()
        worker.join(5_000L)
    }
}
