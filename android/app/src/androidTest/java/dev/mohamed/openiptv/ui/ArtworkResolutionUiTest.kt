package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArtworkResolutionUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun tinySuccessfulDownloadFallsThroughToSharpBackup() {
        ArtworkFixture().use { server ->
            val entry = MediaEntry("quality", 1, "quality", ContentType.MOVIE, name = "Quality",
                backdropUrl = server.url("/small"), logoUrl = server.url("/large"))
            compose.setContent { OpenIptvTheme(dynamic = false) { MediaBackdrop(entry, Modifier.size(320.dp, 180.dp).testTag("art")) } }
            compose.waitUntil(10_000) { server.requests.contains("/large") }
            compose.waitUntil(10_000) { centerColor().blue > .8f && centerColor().red < .2f }
            assertTrue(server.requests.contains("/small"))
            captureUiUxScreen("thumbnail-sharp-online-fallback")
        }
    }

    @Test fun unavailableSharperBackupKeepsUsableSmallArtwork() {
        ArtworkFixture().use { server ->
            val entry = MediaEntry("quality-fallback", 1, "quality-fallback", ContentType.MOVIE, name = "Fallback",
                backdropUrl = server.url("/small"), logoUrl = server.url("/missing"))
            compose.setContent { OpenIptvTheme(dynamic = false) { MediaBackdrop(entry, Modifier.size(320.dp, 180.dp).testTag("art")) } }
            compose.waitUntil(10_000) { server.requests.contains("/missing") }
            compose.waitUntil(10_000) { centerColor().red > .8f && centerColor().blue < .2f }
            captureUiUxScreen("thumbnail-native-small-fallback")
        }
    }

    @Test fun savedViewingFrameIsReservedForDetailsWhileBrowsingKeepsArtwork() = runBlocking {
        ArtworkFixture().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val boundary = app.container.repository.personalizationBoundary.value
            val entry = MediaEntry("frame-${System.nanoTime()}", 1, "movie", ContentType.MOVIE, name = "Frame",
                backdropUrl = server.url("/large"))
            val frame = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            Canvas(frame).apply {
                drawColor(android.graphics.Color.GREEN)
                drawRect(0f, 0f, 320f, 720f, Paint().apply { color = android.graphics.Color.BLUE })
            }
            try {
                assertTrue(kotlinx.coroutines.withContext(Dispatchers.IO) {
                    app.container.playbackThumbnails.save(boundary, entry.playbackProgressSourceSnapshot(), 42_000, frame)
                })
                compose.setContent {
                    OpenIptvTheme(dynamic = false) {
                        Column {
                            MediaBackdrop(entry, Modifier.size(240.dp, 135.dp).testTag("browse-background"))
                            TvBrowseArtwork(entry, featured = true,
                                modifier = Modifier.size(240.dp, 135.dp).testTag("browse-tile"))
                            MediaBackdrop(entry, Modifier.size(240.dp, 135.dp).testTag("details"),
                                preferPlaybackThumbnail = true)
                        }
                    }
                }
                compose.waitUntil(10_000) {
                    val background = centerColor("browse-background")
                    val tile = centerColor("browse-tile")
                    val details = centerColor("details")
                    background.blue > .8f && background.green < .2f &&
                        tile.blue > .8f && tile.green < .2f &&
                        details.green > .8f && details.blue < .2f
                }
                assertTrue(server.requests.contains("/large"))
                captureUiUxScreen("thumbnail-artwork-browse-frame-details")
            } finally { frame.recycle() }
        }
    }

    private fun centerColor(tag: String = "art"): androidx.compose.ui.graphics.Color {
        val pixels = try {
            compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        } catch (failure: AssertionError) {
            // A cold emulator can miss PixelCopy's first window draw. Retry inside
            // waitUntil; the final rendered-color assertion still has to succeed.
            if (failure.message?.contains("PixelCopy") != true) throw failure
            return androidx.compose.ui.graphics.Color.Transparent
        }
        return pixels[pixels.width / 2, pixels.height / 2]
    }
}

private class ArtworkFixture : AutoCloseable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val requests = CopyOnWriteArrayList<String>()
    fun url(path: String) = "http://127.0.0.1:${server.localPort}$path"
    private fun png(width: Int, height: Int, color: Int): ByteArray {
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try { ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
        finally { image.recycle() }
    }
    private val small = png(96, 54, android.graphics.Color.RED)
    private val large = png(1280, 720, android.graphics.Color.BLUE)
    private val worker = thread(isDaemon = true, name = "artwork-quality-fixture") {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val reader = socket.getInputStream().bufferedReader()
                    val path = reader.readLine().split(" ")[1]
                    while (!reader.readLine().isNullOrEmpty()) { }
                    requests.add(path)
                    val bytes = if (path == "/small") small else large
                    socket.getOutputStream().apply {
                        val status = if (path == "/missing") "404 Not Found" else "200 OK"
                        write("HTTP/1.1 $status\r\nContent-Type: image/png\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                }
            } catch (_: Exception) { if (server.isClosed) break }
        }
    }
    override fun close() { server.close(); worker.join(3000) }
}
