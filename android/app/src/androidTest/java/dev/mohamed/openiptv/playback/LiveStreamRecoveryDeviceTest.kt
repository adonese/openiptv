package dev.mohamed.openiptv.playback

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.ComponentName
import androidx.compose.ui.test.junit4.v2.createComposeRule
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveStreamRecoveryDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun serviceReopensCleanlyClosedLiveHttpStreamAndRespectsPause() = verifyRecovery(holdFirstResponse = false)

    @Test
    fun serviceRecoversAStalledLiveSocketBeforeItCloses() = verifyRecovery(holdFirstResponse = true)

    private fun verifyRecovery(holdFirstResponse: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Synthetic black video and silent audio. No Content-Length models a live MPEG-TS
        // source. The stall fixture delivers eight seconds, then keeps its first socket open.
        val fixtureName = if (holdFirstResponse) "live-stall.ts" else "live-eof.ts"
        val fixture = instrumentation.context.assets.open(fixtureName).use { it.readBytes() }
        val firstResponseGate = CountDownLatch(if (holdFirstResponse) 1 else 0)
        val acceptedRequests = AtomicInteger()
        val sockets = Collections.synchronizedList(mutableListOf<java.net.Socket>())
        val requests = Collections.synchronizedList(mutableListOf<List<String>>())
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(name = "live-recovery-fixture", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val accepted = server.accept()
                    sockets += accepted
                    val requestNumber = acceptedRequests.incrementAndGet()
                    thread(name = "live-recovery-response-$requestNumber", isDaemon = true) {
                        try {
                            accepted.use { socket ->
                                socket.soTimeout = 5_000
                                val reader = socket.getInputStream().bufferedReader()
                                val headers = mutableListOf<String>()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                    headers += line
                                }
                                requests += headers
                                socket.getOutputStream().apply {
                                    write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                                    write(fixture)
                                    flush()
                                }
                                if (requestNumber == 1) firstResponseGate.await(60, TimeUnit.SECONDS)
                            }
                        } catch (_: java.io.IOException) {
                            // Replacing a stalled source deliberately closes its old connection.
                        }
                    }
                } catch (error: java.io.IOException) {
                    if (server.isClosed) break
                    throw error
                }
            }
        }
        val spec = PlaybackSpec(
            mediaId = "fixture:live:eof",
            title = "Live EOF recovery fixture",
            uri = "http://127.0.0.1:${server.localPort}/live.ts",
            mimeType = "video/mp2t",
            headers = mapOf("X-Recovery-Fixture" to "preserved"),
            isLive = true,
            durableProgressAllowed = false,
            isOneOff = true,
        )
        val readyAfterReopen = CountDownLatch(1)
        val endedCount = AtomicInteger()
        var controller: MediaController? = null
        try {
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            controller = future.get(15, TimeUnit.SECONDS)
            val player = controller
            instrumentation.runOnMainSync {
                PlaybackRuntime.set(spec)
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) endedCount.incrementAndGet()
                        if (playbackState == Player.STATE_READY && requests.size >= 2) readyAfterReopen.countDown()
                    }
                })
                player.setMediaItem(spec.toMediaItem())
                player.prepare()
                player.play()
            }
            // READY can flap while still consuming the first connection. Require a second
            // actual HTTP request before accepting READY as evidence of reconnection.
            val recovered = readyAfterReopen.await(45, TimeUnit.SECONDS)
            var playbackStatus = ""
            instrumentation.runOnMainSync {
                playbackStatus = "state=${player.playbackState}, playing=${player.isPlaying}, " +
                    "playWhenReady=${player.playWhenReady}, suppression=${player.playbackSuppressionReason}, " +
                    "position=${player.currentPosition}, error=${player.playerError?.errorCodeName}, " +
                    "requests=${requests.size}, ended=${endedCount.get()}"
            }
            assertTrue("The service must resume live playback: $playbackStatus", recovered)
            if (holdFirstResponse) {
                assertEquals("Recovery must happen while the stalled response is still held", 1L, firstResponseGate.count)
                assertEquals("A stalled socket never sends ENDED", 0, endedCount.get())
                val progressDeadline = SystemClock.elapsedRealtime() + 5_000L
                var advanced = false
                while (!advanced && SystemClock.elapsedRealtime() < progressDeadline) {
                    instrumentation.runOnMainSync {
                        advanced = player.isPlaying && player.currentPosition >= 1_000L
                    }
                    if (!advanced) Thread.sleep(50L)
                }
                assertTrue("The reopened stalled stream must actually advance", advanced)
            } else {
                assertTrue("The fixture must reach ENDED before recovery", endedCount.get() > 0)
            }
            assertTrue("Recovery must open a fresh HTTP connection", requests.size >= 2)
            instrumentation.runOnMainSync { player.pause() }
            val requestsAtPause = requests.size
            Thread.sleep(2_000L)
            instrumentation.runOnMainSync { assertFalse(player.playWhenReady) }
            assertEquals("A deliberate pause must not reconnect", requestsAtPause, requests.size)
            if (!holdFirstResponse) {
                instrumentation.runOnMainSync { player.play() }
                // Each reconnect initializes real platform decoders. Budget for six short streams
                // on the two-CPU emulator, while asserting the exact retry count below.
                val failureDeadline = SystemClock.elapsedRealtime() + 120_000L
                while (PlaybackRuntime.liveRecoveryFailure.value == null && SystemClock.elapsedRealtime() < failureDeadline) {
                    Thread.sleep(100L)
                }
                assertEquals("Repeated EOFs must terminate with a visible failure", spec.checkpointSessionKey(), PlaybackRuntime.liveRecoveryFailure.value)
                instrumentation.runOnMainSync {
                    assertFalse(player.playWhenReady)
                    assertEquals(Player.STATE_IDLE, player.playbackState)
                }
                val requestsAtFailure = requests.size
                assertEquals("One initial connection plus exactly five retries", 6, requestsAtFailure)
                Thread.sleep(2_000L)
                assertEquals("Exhausted recovery must stop reconnecting", requestsAtFailure, requests.size)
                val manualRetryReady = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    val retry = spec.copy(playbackAttempt = spec.playbackAttempt + 1)
                    PlaybackRuntime.set(retry)
                    assertEquals(null, PlaybackRuntime.liveRecoveryFailure.value)
                    player.addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_READY) manualRetryReady.countDown()
                        }
                    })
                    player.setMediaItem(retry.toMediaItem())
                    player.prepare()
                    player.play()
                }
                assertTrue("An explicit retry must start a fresh attempt", manualRetryReady.await(30, TimeUnit.SECONDS))
                instrumentation.runOnMainSync { player.pause() }
            }
            synchronized(requests) {
                requests.forEach { headers ->
                    assertEquals("GET /live.ts HTTP/1.1", headers.first())
                    assertTrue("Provider headers must survive reconnection", headers.any {
                        it.equals("X-Recovery-Fixture: preserved", ignoreCase = true)
                    })
                    assertFalse("A new live connection must not resume an old byte offset", headers.any {
                        it.startsWith("Range:", ignoreCase = true) && !it.equals("Range: bytes=0-", ignoreCase = true)
                    })
                }
            }
        } finally {
            firstResponseGate.countDown()
            synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
            instrumentation.runOnMainSync {
                controller?.run { stop(); clearMediaItems(); release() }
                PlaybackRuntime.clear()
            }
            server.close()
            serverThread.join(2_000L)
            // A released controller can leave a started service and its media notification alive.
            // Retire that session before another test opens a stream; late System UI stop commands
            // from the old notification must not stop the following test's connection.
            context.stopService(Intent(context, PlaybackService::class.java))
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val shutdownDeadline = SystemClock.elapsedRealtime() + 5_000L
            @Suppress("DEPRECATION")
            fun serviceRunning() = manager.getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == PlaybackService::class.java.name }
            while (serviceRunning() && SystemClock.elapsedRealtime() < shutdownDeadline) Thread.sleep(50L)
            assertFalse("The playback session must be retired between cases", serviceRunning())
        }
    }
}
