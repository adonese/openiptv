@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real TS samples fill the unchanged Fire TV budget while the audio queue cannot advance. */
@RunWith(AndroidJUnit4::class)
class LiveBufferDeadlockDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun serviceRecoversFullBufferErrorWithinTheOriginalFireTvMemoryBudget() = verify(persistentDamage = false)
    @Test fun repeatedFullBufferErrorsExhaustFiveRetriesAndReleaseOldSamples() = verify(persistentDamage = true)

    private fun verify(persistentDamage: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val damaged = instrumentation.context.assets.open("buffer-stall.ts").use { it.readBytes() }
        // Advertise the real AAC format but withhold its first complete frame. A short
        // playable audio prefix can leave the emulator AudioTrack ready, exercising a
        // different stall. Here the audio renderer must wait while real video samples
        // fill the unchanged allocator budget and trigger Media3's buffering watchdog.
        val videoPackets = ByteArrayOutputStream()
        val starvedPackets = ByteArrayOutputStream()
        var wroteAudioFormat = false
        for (offset in damaged.indices step 188) {
            val pid = ((damaged[offset + 1].toInt() and 0x1f) shl 8) or (damaged[offset + 2].toInt() and 0xff)
            if (pid != 257) {
                videoPackets.write(damaged, offset, 188)
                starvedPackets.write(damaged, offset, 188)
            } else if (!wroteAudioFormat) {
                val packet = damaged.copyOfRange(offset, offset + 188)
                check(packet[1].toInt() and 0x40 != 0) // First packet starts the audio PES.
                val hasAdaptation = packet[3].toInt() and 0x20 != 0
                val payloadStart = 4 + if (hasAdaptation) 1 + (packet[4].toInt() and 0xff) else 0
                val adtsStart = payloadStart + 9 + (packet[payloadStart + 8].toInt() and 0xff)
                check(packet[adtsStart].toInt() and 0xff == 0xff)
                check(packet[adtsStart + 1].toInt() and 0xf6 == 0xf0)
                val adtsHeaderSize = if (packet[adtsStart + 1].toInt() and 1 != 0) 7 else 9
                val prefixEnd = adtsStart + adtsHeaderSize
                val prefixSize = prefixEnd - payloadStart
                // Adaptation stuffing fills the TS packet without supplying AAC payload.
                val formatOnlyPacket = ByteArray(188) { 0xff.toByte() }
                packet.copyInto(formatOnlyPacket, 0, 0, 4)
                formatOnlyPacket[3] = ((packet[3].toInt() and 0xcf) or 0x30).toByte()
                formatOnlyPacket[4] = (183 - prefixSize).toByte()
                formatOnlyPacket[5] = 0
                packet.copyInto(formatOnlyPacket, 188 - prefixSize, payloadStart, prefixEnd)
                starvedPackets.write(formatOnlyPacket)
                wroteAudioFormat = true
            }
        }
        check(wroteAudioFormat)
        val videoOnly = videoPackets.toByteArray()
        val starved = starvedPackets.toByteArray()
        val healthy = instrumentation.context.assets.open("live-stall.ts").use { it.readBytes() }
        val requests = CopyOnWriteArrayList<List<String>>()
        val sockets = CopyOnWriteArrayList<Socket>()
        val responseGate = CountDownLatch(1)
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicInteger()
        val serverThread = thread(name = "buffer-deadlock-server", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    sockets += socket
                    val requestNumber = accepted.incrementAndGet()
                    thread(name = "buffer-deadlock-response", isDaemon = true) {
                        try {
                            socket.use {
                                val reader = socket.getInputStream().bufferedReader()
                                val headers = mutableListOf<String>()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                    headers += line
                                }
                                requests += headers
                                val output = socket.getOutputStream()
                                output.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                                if (persistentDamage || requestNumber == 1) {
                                    output.write(starved)
                                    while (!server.isClosed) output.write(videoOnly)
                                } else {
                                    output.write(healthy)
                                    output.flush()
                                    responseGate.await(60, TimeUnit.SECONDS)
                                }
                            }
                        } catch (_: java.io.IOException) {
                            // The production source replacement must close the old loader.
                        }
                    }
                } catch (error: java.io.IOException) {
                    if (!server.isClosed) throw error
                }
            }
        }
        val activeLoads = AtomicInteger()
        val peakLoads = AtomicInteger()
        val peakBytes = AtomicInteger()
        val bytesAfterStop = CopyOnWriteArrayList<Int>()
        val errors = CopyOnWriteArrayList<PlaybackException>()
        val bytesBeforeOpen = CopyOnWriteArrayList<Int>()
        val policy = loadControlPolicy(BufferProfile.BALANCED, constrainedStreaming = true, maxHeapBytes = 192L * 1024 * 1024)
        val targetBytes = requireNotNull(policy.targetBufferBytes)
        val realControl = PlayerFactory.loadControl(policy)
        // Media3 1.10's public allocator counters require a registered PlayerId and
        // become invalid after onStopped. Observe the factory's actual shared sample
        // allocator so pre-open and post-stop measurements include outstanding old
        // samples. This read-only test access changes neither the allocator nor policy.
        val sampleAllocator = DefaultLoadControl::class.java.getDeclaredField("allocator").run {
            isAccessible = true
            get(realControl) as DefaultAllocator
        }
        val sourceFactory = DataSource.Factory {
            val upstream = DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(mapOf("X-Recovery-Fixture" to "preserved"))
                .createDataSource()
            object : DataSource by upstream {
                var opened = false
                override fun open(dataSpec: DataSpec): Long {
                    bytesBeforeOpen += sampleAllocator.totalBytesAllocated
                    val length = upstream.open(dataSpec)
                    opened = true
                    peakLoads.accumulateAndGet(activeLoads.incrementAndGet(), ::maxOf)
                    return length
                }
                override fun close() {
                    try { upstream.close() } finally {
                        if (opened) { opened = false; activeLoads.decrementAndGet() }
                    }
                }
            }
        }
        // Forward the current Media3 API explicitly: Java default callbacks otherwise
        // reach throwing interface defaults in this Android test wrapper.
        val measuredControl = object : LoadControl {
            override fun onPrepared(playerId: PlayerId) = realControl.onPrepared(playerId)

            override fun onTracksSelected(
                parameters: LoadControl.Parameters,
                trackGroups: TrackGroupArray,
                trackSelections: Array<out ExoTrackSelection?>,
            ) = realControl.onTracksSelected(parameters, trackGroups, trackSelections)

            override fun onReleased(playerId: PlayerId) = realControl.onReleased(playerId)

            override fun getAllocator(playerId: PlayerId) = realControl.getAllocator(playerId)

            override fun getBackBufferDurationUs(playerId: PlayerId) = realControl.getBackBufferDurationUs(playerId)

            override fun retainBackBufferFromKeyframe(playerId: PlayerId) = realControl.retainBackBufferFromKeyframe(playerId)

            override fun shouldStartPlayback(parameters: LoadControl.Parameters) = realControl.shouldStartPlayback(parameters)

            override fun shouldContinuePreloading(
                playerId: PlayerId,
                timeline: Timeline,
                mediaPeriodId: MediaPeriodId,
                bufferedDurationUs: Long,
            ) = realControl.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

            override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
                peakBytes.accumulateAndGet(sampleAllocator.totalBytesAllocated, ::maxOf)
                return realControl.shouldContinueLoading(parameters)
            }
            override fun onStopped(playerId: PlayerId) {
                realControl.onStopped(playerId)
                bytesAfterStop += sampleAllocator.totalBytesAllocated
            }
        }
        val spec = PlaybackSpec(mediaId = "fixture:buffer-deadlock", title = "Buffer deadlock",
            uri = "http://127.0.0.1:${server.localPort}/live.ts", mimeType = "video/mp2t",
            headers = mapOf("X-Recovery-Fixture" to "preserved"), isLive = true,
            durableProgressAllowed = false, isOneOff = true)
        var controller: MediaController? = null
        var testPlayer: ExoPlayer? = null
        var unregister: (() -> Unit)? = null
        try {
            // Use the existing preview handoff to give the real service a player with
            // the Fire TV policy on a phone emulator. No production fault-injection hook.
            instrumentation.runOnMainSync {
                PlaybackRuntime.clear()
                val player = ExoPlayer.Builder(context).setLoadControl(measuredControl)
                    .setMediaSourceFactory(ProgressiveMediaSource.Factory(sourceFactory,
                        DefaultExtractorsFactory().setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)))
                    .build()
                testPlayer = player
                player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { errors += error }
                })
                player.setMediaItem(spec.toMediaItem())
                player.prepare()
                player.play()
                unregister = PlaybackRuntime.registerLivePreview { player }
                PlaybackRuntime.set(spec)
            }
            controller = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
                .buildAsync().get(15, TimeUnit.SECONDS)
            instrumentation.runOnMainSync { unregister?.invoke(); unregister = null }
            val deadline = SystemClock.elapsedRealtime() + if (persistentDamage) 120_000 else 45_000
            var recovered = false
            while (SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync {
                    recovered = requests.size >= 2 && controller.isPlaying && controller.currentPosition >= 1_000L
                }
                if (persistentDamage && PlaybackRuntime.liveRecoveryFailure.value != null) break
                if (!persistentDamage && recovered) break
                Thread.sleep(100)
            }
            var finalState = ""
            instrumentation.runOnMainSync {
                finalState = "state=${controller.playbackState} playing=${controller.isPlaying} " +
                    "playWhenReady=${controller.playWhenReady} suppression=${controller.playbackSuppressionReason} " +
                    "loading=${controller.isLoading} position=${controller.currentPosition} " +
                    "buffered=${controller.totalBufferedDuration}"
            }
            val measuredState = "persistent=$persistentDamage requests=${requests.size} " +
                "errors=${errors.map { it.cause }} peakAllocated=${peakBytes.get()} " +
                "allocated=${sampleAllocator.totalBytesAllocated} beforeOpen=$bytesBeforeOpen " +
                "afterStop=$bytesAfterStop peakLoads=${peakLoads.get()} $finalState"
            Log.i("OpenIPTV/BufferRegression", measuredState)
            assertTrue("The fixture must trigger the real Media3 full-buffer watchdog: $measuredState", errors.isNotEmpty())
            assertTrue("Only buffer deadlocks are expected", errors.all {
                it.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK &&
                    (it.cause as? StuckPlayerException)?.stuckType == StuckPlayerException.STUCK_BUFFERING_NOT_LOADING
            })
            assertEquals(48 * 1024 * 1024, policy.targetBufferBytes)
            assertTrue("The real allocator must reach the original cap: ${peakBytes.get()}", peakBytes.get() >= targetBytes)
            // Progressive loading checks between chunks, so permit one 1 MiB check interval.
            assertTrue("The byte budget must stay bounded: ${peakBytes.get()}", peakBytes.get() <= targetBytes + 1024 * 1024 + 65536)
            // onStopped can precede the loader's asynchronous release callback. The
            // meaningful bound is zero old samples before opening the next connection.
            assertTrue("Old sample queues must be gone before each new connection: $bytesBeforeOpen",
                bytesBeforeOpen.size == requests.size && bytesBeforeOpen.all { it == 0 })
            assertEquals("Replacement must close its previous HTTP loader", 1, peakLoads.get())
            if (persistentDamage) {
                assertEquals(spec.checkpointSessionKey(), PlaybackRuntime.liveRecoveryFailure.value)
                assertEquals("Initial connection plus five retries", 6, requests.size)
                assertEquals(6, errors.size)
                // ExoPlayer releases loader/sample queues asynchronously after stop.
                val releaseDeadline = SystemClock.elapsedRealtime() + 5_000L
                while (sampleAllocator.totalBytesAllocated != 0 && SystemClock.elapsedRealtime() < releaseDeadline) Thread.sleep(50)
                assertEquals("Exhaustion must release the final sample queues", 0, sampleAllocator.totalBytesAllocated)
            } else {
                assertTrue("Fresh source must advance after the real error", recovered)
                assertEquals(1, errors.size)
            }
            instrumentation.runOnMainSync { controller.pause() }
            val pausedRequests = requests.size
            Thread.sleep(1_500)
            assertEquals("Paused/exhausted playback must not reopen", pausedRequests, requests.size)
            requests.forEach { headers ->
                assertTrue(headers.any { it.equals("X-Recovery-Fixture: preserved", ignoreCase = true) })
                assertFalse(headers.any { it.startsWith("Range:", true) && !it.equals("Range: bytes=0-", true) })
            }
            Log.i("OpenIPTV/BufferRegression", "persistent=$persistentDamage errors=${errors.size} peakAllocated=${peakBytes.get()} afterStop=$bytesAfterStop beforeOpen=$bytesBeforeOpen peakLoads=${peakLoads.get()}")
        } finally {
            responseGate.countDown()
            server.close()
            sockets.forEach { runCatching { it.close() } }
            serverThread.join(2_000)
            instrumentation.runOnMainSync {
                unregister?.invoke()
                controller?.run { stop(); clearMediaItems(); release() }
                PlaybackRuntime.clear()
            }
            context.stopService(Intent(context, PlaybackService::class.java))
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val shutdownDeadline = SystemClock.elapsedRealtime() + 5_000
            @Suppress("DEPRECATION")
            fun serviceRunning() = manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == PlaybackService::class.java.name }
            while (serviceRunning() && SystemClock.elapsedRealtime() < shutdownDeadline) Thread.sleep(50)
            if (controller == null) instrumentation.runOnMainSync { testPlayer?.release() }
            assertFalse("Retire the session between tests", serviceRunning())
        }
    }
}
