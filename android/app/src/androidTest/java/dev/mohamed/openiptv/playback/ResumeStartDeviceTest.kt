@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A resume of a Matroska file whose Cues sit after the last cluster, as the provider's episodes do,
 * through the production player and media source factory.
 */
@RunWith(AndroidJUnit4::class)
class ResumeStartDeviceTest {
    @Test
    fun anMkvResumeReadsHeaderCuesAndItsClusterOnlyAndStartsOnTheKeyframe() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // 120 s, keyframes every 3 s, Cues at the end; see assets/README.md.
        val video = instrumentation.context.assets.open("saved-resume-cues-at-end.mkv").use { it.readBytes() }
        val firstCluster = video.firstIndexOfId(CLUSTER_ID)
        // The SeekHead names the Cues ID too; the element itself is the last occurrence.
        val cues = video.lastIndexOfId(CUES_ID)
        assertTrue("the fixture must keep its Cues after the media", cues > firstCluster)

        RangeRecordingServer(video).use { server ->
            val spec = PlaybackSpec(mediaId = "test:resume-cues-at-end", title = "Resume", uri = server.uri, startPositionMs = 50_000L)
            val ready = CountDownLatch(1)
            var player: ExoPlayer? = null
            var startMs = -1L
            var offsetsAtReady = emptyList<Long>()
            try {
                instrumentation.runOnMainSync {
                    PlaybackRuntime.set(spec)
                    player = PlayerFactory.create(instrumentation.targetContext, BufferProfile.BALANCED).apply {
                        addListener(object : Player.Listener {
                            override fun onPlaybackStateChanged(state: Int) {
                                if (state != Player.STATE_READY || ready.count == 0L) return
                                startMs = currentPosition
                                offsetsAtReady = server.offsets.toList()
                                ready.countDown()
                            }
                        })
                        setMediaItem(spec.toMediaItem(), spec.startPositionMs)
                        prepare()
                    }
                }
                assertTrue("never ready; requests at ${server.offsets}", ready.await(30, TimeUnit.SECONDS))
            } finally {
                instrumentation.runOnMainSync {
                    player?.release()
                    PlaybackRuntime.clear()
                }
            }

            // Header, Cues, then straight to the saved position's cluster: no open of the first
            // cluster that the player would cancel unread.
            assertEquals("requests at $offsetsAtReady", 3, offsetsAtReady.size)
            assertEquals(listOf(0L, cues.toLong()), offsetsAtReady.take(2))
            assertTrue("the third request went to the first cluster: $offsetsAtReady", offsetsAtReady[2] > firstCluster)
            // The keyframe before the 50 s saved position, not 50 s after decoding up to it.
            assertEquals(48_000L, startMs)
        }
    }

    private fun ByteArray.firstIndexOfId(id: ByteArray): Int =
        (0..size - id.size).first { at -> id.indices.all { this[at + it] == id[it] } }

    private fun ByteArray.lastIndexOfId(id: ByteArray): Int =
        (size - id.size downTo 0).first { at -> id.indices.all { this[at + it] == id[it] } }

    private companion object {
        val CLUSTER_ID = byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75)
        val CUES_ID = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)
    }
}

/** Serves one in-memory file on loopback with byte ranges and records where each request starts. */
private class RangeRecordingServer(private val video: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val uri = "http://127.0.0.1:${server.localPort}/episode.mkv"
    val offsets = CopyOnWriteArrayList<Long>()
    private val worker = thread(isDaemon = true, name = "resume-start-video") {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    reader.readLine() ?: return@use
                    val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    val range = headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                        ?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
                    val start = range ?: 0
                    offsets += start.toLong()
                    val length = video.size - start
                    val head = buildString {
                        append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Type: video/x-matroska\r\nAccept-Ranges: bytes\r\n")
                        if (range != null) append("Content-Range: bytes $start-${video.lastIndex}/${video.size}\r\n")
                        append("Content-Length: $length\r\nConnection: close\r\n\r\n")
                    }
                    socket.getOutputStream().apply {
                        write(head.toByteArray())
                        write(video, start, length)
                        flush()
                    }
                }
            } catch (_: IOException) {
                // The player closes requests it no longer needs.
            }
        }
    }

    override fun close() {
        server.close()
        worker.join(5_000L)
    }
}
