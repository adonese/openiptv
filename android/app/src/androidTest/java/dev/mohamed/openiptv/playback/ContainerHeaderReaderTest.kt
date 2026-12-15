package dev.mohamed.openiptv.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Other versions reads a copy's container header with Media3's MetadataRetriever (Task 1b). The
 * fixture has the layout of "NF - Back to the Future": one 160 × 90 video, English audio and 34
 * SubRip tracks, Arabic flagged default.
 */
@RunWith(AndroidJUnit4::class)
class ContainerHeaderReaderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun aHeaderReadListsThePictureAudioAndEverySubtitleTrack() = runBlocking {
        val file = File(instrumentation.targetContext.cacheDir, FIXTURE)
        instrumentation.context.assets.open(FIXTURE).use { input -> file.outputStream().use { input.copyTo(it) } }
        try {
            val measured = ContainerHeaderReader(instrumentation.targetContext)
                .read(PlaybackSpec(mediaId = "header-read:fixture", title = "Fixture", uri = file.toURI().toString()))
            assertEquals(160, measured.width)
            assertEquals(90, measured.height)
            assertEquals(listOf(MeasuredAudioTrack("en", default = true)), measured.audio)
            val subtitles = requireNotNull(measured.subtitles)
            assertEquals(34, subtitles.size)
            assertEquals(MeasuredSubtitleTrack("ar", default = true, forced = false), subtitles.first())
            assertEquals(listOf("el", "en"), subtitles.subList(8, 10).map(MeasuredSubtitleTrack::language))
            assertEquals(1, subtitles.count(MeasuredSubtitleTrack::default))
        } finally {
            file.delete()
        }
    }

    @Test
    fun cancellingAReadClosesItsConnectionAtOnce() = runBlocking {
        // A provider allows one connection per account; Play must find it free. The server sends
        // the copy slowly, as a busy provider might, so the read is still running when cancelled.
        val bytes = instrumentation.context.assets.open(FIXTURE).use { it.readBytes() }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val running = AtomicBoolean(true)
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    accepted.countDown()
                    val input = socket.getInputStream()
                    val request = StringBuilder()
                    while (!request.endsWith("\r\n\r\n")) {
                        val next = input.read()
                        if (next < 0) break
                        request.append(next.toChar())
                    }
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: video/x-matroska\r\n" +
                        "Content-Length: ${bytes.size}\r\n\r\n").toByteArray())
                    var offset = 0
                    while (running.get() && offset < bytes.size) {
                        val count = minOf(200, bytes.size - offset)
                        output.write(bytes, offset, count)
                        output.flush()
                        offset += count
                        Thread.sleep(100L)
                    }
                }
            } catch (_: Exception) {
                // The reader closed the connection: a write fails.
            } finally {
                closed.countDown()
            }
        }.apply { isDaemon = true; start() }
        try {
            // Off the blocked test thread: runBlocking's own loop would never start it.
            val read = async(Dispatchers.IO) {
                ContainerHeaderReader(instrumentation.targetContext).read(PlaybackSpec(mediaId = "header-read:slow",
                    title = "Slow", uri = "http://127.0.0.1:${server.localPort}/movie/slow.mkv"))
            }
            assertTrue("The read never connected", accepted.await(15, TimeUnit.SECONDS))
            Thread.sleep(500L)
            assertTrue("The read finished before it could be cancelled", read.isActive)
            read.cancel()
            assertTrue("Cancelling left the provider connection open", closed.await(5, TimeUnit.SECONDS))
        } finally {
            running.set(false)
            server.close()
            thread.join(2_000L)
        }
    }

    private companion object {
        const val FIXTURE = "subtitle-34-tracks.mkv"
    }
}
