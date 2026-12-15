package dev.mohamed.openiptv.playback

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.liveOffAirAt
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A provider answers a live channel that has nothing on by redirecting it to a fixed clip. Media3
 * must report that as one off-air failure, without retrying the provider's single connection.
 */
@RunWith(AndroidJUnit4::class)
class LiveOffAirPlaybackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var server: ServerSocket
    private lateinit var fixture: ByteArray

    @Before
    fun startProvider() {
        fixture = instrumentation.context.assets.open("live-eof.ts").use { it.readBytes() }
        server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true, name = "off-air-provider") {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine().split(" ")[1]
                        while (!reader.readLine().isNullOrEmpty()) { }
                        requests.add(path)
                        val out = socket.getOutputStream()
                        when {
                            path == "/live/u/p/77.ts" -> out.write(
                                ("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${server.localPort}/video/black.ts\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(),
                            )
                            path == "/video/black.ts" -> {
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${fixture.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(fixture)
                            }
                            // A live stream has no length: the body ends when the connection does.
                            path == "/live/u/p/78.ts" -> {
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(fixture)
                            }
                            else -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        out.flush()
                    }
                } catch (error: java.io.IOException) {
                    if (!server.isClosed) throw error
                }
            }
        }
    }

    @After
    fun stopProvider() = server.close()

    private fun play(streamId: String): Pair<PlaybackException?, Int> {
        val spec = PlaybackSpec(
            mediaId = "1:live:$streamId",
            title = "Fixture channel",
            uri = "http://127.0.0.1:${server.localPort}/live/u/p/$streamId.ts",
            mimeType = "video/mp2t",
            isLive = true,
        )
        val error = AtomicReference<PlaybackException?>(null)
        val reachedState = AtomicReference(Player.STATE_IDLE)
        val settled = CountDownLatch(1)
        val player = AtomicReference<ExoPlayer>()
        instrumentation.runOnMainSync {
            val created = PlayerFactory.createDiscoveryPreview(instrumentation.targetContext)
            created.volume = 0f
            created.addListener(object : Player.Listener {
                override fun onPlayerError(playbackError: PlaybackException) {
                    error.set(playbackError)
                    settled.countDown()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                        reachedState.set(playbackState)
                        settled.countDown()
                    }
                }
            })
            created.setMediaItem(spec.toMediaItem())
            created.prepare()
            player.set(created)
        }
        assertTrue("playback never settled", settled.await(20, TimeUnit.SECONDS))
        instrumentation.runOnMainSync { player.get().release() }
        return error.get() to reachedState.get()
    }

    @Test
    fun aRedirectToTheFixedClipFailsOnceAsOffAir() {
        val (error, _) = play("77")
        assertNotNull(error)
        assertEquals(LIVE_OFF_AIR_ERROR_CODE, error!!.errorCode)
        assertTrue(error.isLiveOffAir())
        // The clip was opened once to recognise it, then released; nothing was retried.
        assertEquals(listOf("/live/u/p/77.ts", "/video/black.ts"), requests.toList())
        val channel = MediaEntry("1:live:77", 1, "77", ContentType.LIVE, name = "Fixture channel")
        assertNotNull(LiveOffAirMarks.shared.overlay(channel).liveOffAirAt())
    }

    @Test
    fun aRealLiveStreamPlaysAndClearsAnEarlierMark() {
        LiveOffAirMarks.shared.record("1:live:78", offAir = true, at = System.currentTimeMillis() - 1_000L)
        val (error, state) = play("78")
        assertNull(error)
        assertTrue(state == Player.STATE_READY || state == Player.STATE_ENDED)
        val channel = MediaEntry("1:live:78", 1, "78", ContentType.LIVE, name = "Fixture channel")
        assertNull(LiveOffAirMarks.shared.overlay(channel).liveOffAirAt())
    }
}
