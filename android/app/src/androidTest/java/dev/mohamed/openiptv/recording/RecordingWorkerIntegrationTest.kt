package dev.mohamed.openiptv.recording

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingPlaybackIntent
import dev.mohamed.openiptv.domain.RecordingStatus
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingWorkerIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = context.applicationContext as OpenIptvApplication
    private val database = app.container.database
    private val workManager = WorkManager.getInstance(context)

    @Test
    fun redirectedLivePlaylistUsesFinalBaseAndSkipsInitialSlidingWindowPreroll() = runBlocking {
        LocalSlidingHlsServer().use { server ->
            val run = runWorker(server.entryUrl, durationMillis = 4_000L)
            val recording = checkNotNull(run.recording)
            try {
                assertEquals(recordingDiagnostics(recording, server), RecordingStatus.COMPLETED, recording.status)
                assertTrue(recording.bytesWritten > 0L)
                assertTrue(recording.destinationUri.isNotBlank())
                assertTrue("The live tail must be captured", server.requestedSegments.contains(12))
                assertFalse("Initial pre-roll segment 10 must not be captured", server.requestedSegments.contains(10))
                assertFalse("Initial pre-roll segment 11 must not be captured", server.requestedSegments.contains(11))
                assertTrue(
                    "Relative segment paths must resolve against the redirected media playlist",
                    server.requestedPaths.any { it == "/cdn/segments/segment-12.ts" },
                )
            } finally {
                cleanup(run)
            }
        }
    }

    @Test
    fun segmentFailureAfterVerifiedTransportStreamPublishesPlayablePartial() = runBlocking {
        LocalSlidingHlsServer(failingSegment = 13).use { server ->
            val run = runWorker(server.entryUrl, durationMillis = 6_000L)
            val recording = checkNotNull(run.recording)
            try {
                assertEquals(recordingDiagnostics(recording, server), RecordingStatus.PARTIAL, recording.status)
                assertTrue(recording.bytesWritten >= TRANSPORT_SEGMENT_BYTES)
                assertTrue(recording.destinationUri.isNotBlank())
                assertTrue(recording.error.contains("only part"))
            } finally {
                cleanup(run)
            }
        }
    }

    @Test
    fun rangedAndIgnoredRangeResponsesPublishOnlyTheRequestedMediaBytes() = runBlocking {
        for (ignoreRanges in listOf(false, true)) {
            LocalSlidingHlsServer(byteRanges = true, ignoreRanges = ignoreRanges, endedPlaylist = true).use { server ->
                val run = runWorker(server.entryUrl, durationMillis = 6_000L)
                val recording = checkNotNull(run.recording)
                try {
                    // This fixture ends immediately, before the scheduled live window.
                    assertEquals(recordingDiagnostics(recording, server), RecordingStatus.PARTIAL, recording.status)
                    assertEquals(TRANSPORT_SEGMENT_BYTES, recording.bytesWritten)
                    assertArrayEquals(server.transportSegment(12), recordedBytes(recording))
                    assertTrue(server.requestedRanges.contains("bytes=1504-3007"))
                } finally {
                    cleanup(run)
                }
            }
        }
    }

    @Test
    fun mismatchedRangeAfterGoodMediaRetainsOnlyTheAlreadyVerifiedOutput() = runBlocking {
        LocalSlidingHlsServer(byteRanges = true, wrongRangeSegment = 13).use { server ->
            val run = runWorker(server.entryUrl, durationMillis = 6_000L)
            val recording = checkNotNull(run.recording)
            try {
                assertEquals(recordingDiagnostics(recording, server), RecordingStatus.PARTIAL, recording.status)
                assertEquals(TRANSPORT_SEGMENT_BYTES, recording.bytesWritten)
                assertArrayEquals(server.transportSegment(12), recordedBytes(recording))
                assertTrue("The failing segment must be requested; " + recordingDiagnostics(recording, server), server.requestedSegments.contains(13))
            } finally {
                cleanup(run)
            }
        }
    }

    @Test
    fun invalidEncryptedSegmentRetainsOnlyPriorMediaAndCleansItsStagingFile() = runBlocking {
        val existingStagingFiles = stagingFileNames()
        LocalSlidingHlsServer(byteRanges = true, aesEncryption = true, invalidPaddingSegment = 13).use { server ->
            val run = runWorker(server.entryUrl, durationMillis = 6_000L)
            val recording = checkNotNull(run.recording)
            try {
                assertEquals(recordingDiagnostics(recording, server), RecordingStatus.PARTIAL, recording.status)
                assertEquals(TRANSPORT_SEGMENT_BYTES, recording.bytesWritten)
                assertArrayEquals(server.transportSegment(12), recordedBytes(recording))
                assertTrue("The failing segment must be requested; " + recordingDiagnostics(recording, server), server.requestedSegments.contains(13))
                assertEquals(existingStagingFiles, stagingFileNames())
                assertTrue(
                    "The exact AES key must be loaded before downloading ciphertext; " + recordingDiagnostics(recording, server),
                    server.requestedPaths.indexOf("/cdn/keys/key.bin") in
                        0 until server.requestedPaths.indexOf("/cdn/segments/segment-12.ts"),
                )
            } finally {
                cleanup(run)
            }
        }
    }

    private fun recordingDiagnostics(recording: Recording, server: LocalSlidingHlsServer): String =
        "status=${recording.status}, error=${recording.error}, bytes=${recording.bytesWritten}, " +
            "paths=${server.requestedPaths}, segments=${server.requestedSegments}, ranges=${server.requestedRanges}"

    private fun stagingFileNames(): Set<String> = context.cacheDir.listFiles().orEmpty()
        .filter { it.name.startsWith("recording-hls-") }
        .map { it.name }
        .toSet()

    private fun recordedBytes(recording: Recording): ByteArray =
        checkNotNull(context.contentResolver.openInputStream(Uri.parse(recording.destinationUri))).use { it.readBytes() }

    private suspend fun runWorker(sourceUri: String, durationMillis: Long): IntegrationRun {
        val now = System.currentTimeMillis()
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Recording integration ${now}",
                type = ProviderType.M3U,
                playlistUrl = sourceUri,
            ),
        )
        val entry = MediaEntry(
            id = "$providerId:live:integration-$now",
            providerId = providerId,
            remoteId = "integration-$now",
            type = ContentType.LIVE,
            name = "Recording integration channel",
            streamUrl = sourceUri,
        )
        database.upsertMediaSnapshots(listOf(entry))
        val id = database.saveRecording(
            Recording(
                mediaId = entry.id,
                title = "Recording integration ${now}",
                sourceUri = "",
                playbackIntent = RecordingPlaybackIntent.LIVE,
                startAt = now,
                endAt = now + durationMillis,
            ),
        )
        val request = OneTimeWorkRequestBuilder<RecordingWorker>()
            .setInputData(Data.Builder().putLong(RecordingWorker.KEY_RECORDING_ID, id).build())
            .build()
        workManager.enqueueUniqueWork(RecordingWorker.workName(id), ExistingWorkPolicy.REPLACE, request)

        return try {
            withTimeout(25_000L) {
                while (true) {
                    val current = checkNotNull(database.recording(id))
                    if (current.status in TERMINAL_STATUSES) {
                        return@withTimeout IntegrationRun(current, providerId)
                    }
                    delay(100L)
                }
                error("unreachable")
            }
        } catch (error: Exception) {
            cleanup(IntegrationRun(database.recording(id), providerId))
            throw error
        }
    }

    private fun cleanup(run: IntegrationRun) {
        val recording = run.recording
        if (recording != null) cleanupRecording(recording)
        database.deleteProvider(run.providerId)
    }

    private fun cleanupRecording(recording: Recording) {
        workManager.cancelUniqueWork(RecordingWorker.workName(recording.id))
        listOf(recording.pendingDestinationUri, recording.destinationUri)
            .filter(String::isNotBlank)
            .distinct()
            .forEach { rawUri -> context.contentResolver.delete(Uri.parse(rawUri), null, null) }
        database.writableDatabase.delete("recordings", "id=?", arrayOf(recording.id.toString()))
    }

    private data class IntegrationRun(val recording: Recording?, val providerId: Long)

    companion object {
        private val TERMINAL_STATUSES = setOf(
            RecordingStatus.COMPLETED,
            RecordingStatus.PARTIAL,
            RecordingStatus.FAILED,
            RecordingStatus.CANCELLED,
        )
        private const val TRANSPORT_SEGMENT_BYTES = 188L * 8L
    }
}

private class LocalSlidingHlsServer(
    private val failingSegment: Int? = null,
    private val byteRanges: Boolean = false,
    private val ignoreRanges: Boolean = false,
    private val endedPlaylist: Boolean = false,
    private val wrongRangeSegment: Int? = null,
    private val aesEncryption: Boolean = false,
    private val invalidPaddingSegment: Int? = null,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val mediaPlaylistRequests = AtomicInteger(0)
    private val encryptionKey = ByteArray(16) { it.toByte() }
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "recording-hls-integration-server")
    val entryUrl: String = "http://127.0.0.1:${server.localPort}/entry"
    val requestedSegments: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    val requestedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val requestedRanges: MutableList<String> = Collections.synchronizedList(mutableListOf())

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        try {
            server.close()
        } catch (_: Exception) {
            // Already closed.
        }
        try {
            thread.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            try {
                socket.use(::respond)
            } catch (_: Exception) {
                // A worker cancellation may close a request socket while the test server writes.
            }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        while (true) {
            val header = reader.readLine()?.takeIf(String::isNotBlank) ?: break
            if (header.substringBefore(':').equals("Range", ignoreCase = true)) {
                requestedRanges += header.substringAfter(':').trim()
            }
        }
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val path = URI.create("http://127.0.0.1$target").path
        requestedPaths += path
        when {
            path == "/entry" -> writeRedirect(socket, "/cdn/root/master.m3u8")
            path == "/cdn/root/master.m3u8" -> writeText(
                socket,
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nvariant/live.m3u8\n",
            )
            path == "/cdn/root/variant/live.m3u8" -> writeText(socket, mediaPlaylist())
            path == "/cdn/keys/key.bin" -> writeBytes(socket, encryptionKey, "application/octet-stream")
            path.startsWith("/cdn/segments/segment-") -> {
                val sequence = path.substringAfterLast('-').substringBefore('.').toInt()
                requestedSegments += sequence
                val segment = if (aesEncryption) encryptedSegment(sequence) else transportSegment(sequence)
                if (sequence == failingSegment) {
                    writeBytes(socket, "upstream failed".toByteArray(), "text/plain", status = "503 Service Unavailable")
                } else if (byteRanges) {
                    when {
                        ignoreRanges -> writeBytes(socket, ByteArray(segment.size) + segment + ByteArray(segment.size), "video/mp2t")
                        sequence == wrongRangeSegment -> writeBytes(
                            socket,
                            transportSegment(99),
                            "video/mp2t",
                            status = "206 Partial Content",
                            contentRange = "bytes 0-${segment.size - 1}/${segment.size * 3}",
                        )
                        else -> writeBytes(
                            socket,
                            segment,
                            "video/mp2t",
                            status = "206 Partial Content",
                            contentRange = "bytes ${segment.size}-${segment.size * 2 - 1}/${segment.size * 3}",
                        )
                    }
                } else {
                    writeBytes(socket, segment, "video/mp2t")
                }
            }
            else -> writeBytes(socket, "not found".toByteArray(), "text/plain", status = "404 Not Found")
        }
    }

    private fun mediaPlaylist(): String {
        val request = mediaPlaylistRequests.getAndIncrement()
        val firstSequence = 10 + request.coerceAtMost(20)
        return buildString {
            append("#EXTM3U\n")
            append("#EXT-X-TARGETDURATION:1\n")
            append("#EXT-X-MEDIA-SEQUENCE:").append(firstSequence).append('\n')
            if (aesEncryption) append("#EXT-X-KEY:METHOD=AES-128,URI=\"../../keys/key.bin\"\n")
            repeat(3) { offset ->
                val sequence = firstSequence + offset
                append("#EXTINF:1.0,\n")
                if (byteRanges) {
                    val size = if (aesEncryption) 1520 else 1504
                    append("#EXT-X-BYTERANGE:$size@$size\n")
                }
                append("../../segments/segment-").append(sequence).append(".ts\n")
            }
            if (endedPlaylist) append("#EXT-X-ENDLIST\n")
        }
    }

    fun transportSegment(sequence: Int): ByteArray = ByteArray(188 * 8) { index ->
        if (index % 188 == 0) 0x47.toByte() else sequence.toByte()
    }

    private fun encryptedSegment(sequence: Int): ByteArray = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
        val iv = ByteBuffer.allocate(16).putLong(0L).putLong(sequence.toLong()).array()
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(encryptionKey, "AES"), IvParameterSpec(iv))
        doFinal(transportSegment(sequence)).also { encrypted ->
            if (sequence == invalidPaddingSegment) {
                encrypted[encrypted.size - 17] = (encrypted[encrypted.size - 17].toInt() xor 1).toByte()
            }
        }
    }

    private fun writeRedirect(socket: Socket, location: String) {
        val headers = (
            "HTTP/1.1 302 Found\r\n" +
                "Location: $location\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        socket.getOutputStream().apply {
            write(headers)
            flush()
        }
    }

    private fun writeText(socket: Socket, body: String) =
        writeBytes(socket, body.toByteArray(), "application/vnd.apple.mpegurl")

    private fun writeBytes(
        socket: Socket,
        body: ByteArray,
        contentType: String,
        status: String = "200 OK",
        contentRange: String? = null,
    ) {
        val headers = (
            "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                (contentRange?.let { "Content-Range: $it\r\n" } ?: "") +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        socket.getOutputStream().apply {
            write(headers)
            write(body)
            flush()
        }
    }
}
