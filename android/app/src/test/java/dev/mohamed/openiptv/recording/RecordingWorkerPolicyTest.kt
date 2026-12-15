package dev.mohamed.openiptv.recording

import dev.mohamed.openiptv.core.HlsParser
import dev.mohamed.openiptv.data.resolveRecordingPlaybackFresh
import dev.mohamed.openiptv.data.requireSchedulableRecordingProgram
import dev.mohamed.openiptv.data.scheduledRecordingPlaybackIntent
import dev.mohamed.openiptv.data.scheduledRecordingProgramSnapshot
import dev.mohamed.openiptv.data.scheduledRecordingWindow
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingPlaybackIntent
import dev.mohamed.openiptv.domain.RecordingStatus
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class RecordingWorkerPolicyTest {
    @Test
    fun cancelledRecordingCannotCompleteEvenWhenBytesWereCaptured() {
        assertEquals(
            RecordingCaptureDisposition.CANCELLED,
            recordingCaptureDisposition(
                bytesWritten = 8_192,
                workerStopped = false,
                currentStatus = RecordingStatus.CANCELLED,
            ),
        )
    }

    @Test
    fun stoppedWorkerCannotCompleteEvenWhenBytesWereCaptured() {
        assertEquals(
            RecordingCaptureDisposition.STOPPED,
            recordingCaptureDisposition(
                bytesWritten = 8_192,
                workerStopped = true,
                currentStatus = RecordingStatus.RECORDING,
            ),
        )
    }

    @Test
    fun zeroByteCaptureIsRejected() {
        assertEquals(
            RecordingCaptureDisposition.EMPTY_OUTPUT,
            recordingCaptureDisposition(
                bytesWritten = 0,
                workerStopped = false,
                currentStatus = RecordingStatus.RECORDING,
            ),
        )
    }

    @Test
    fun onlyOwnedPositiveCaptureCanComplete() {
        assertEquals(
            RecordingCaptureDisposition.COMPLETE,
            recordingCaptureDisposition(
                bytesWritten = 1,
                workerStopped = false,
                currentStatus = RecordingStatus.RECORDING,
            ),
        )
        assertEquals(
            RecordingCaptureDisposition.STALE,
            recordingCaptureDisposition(
                bytesWritten = 1,
                workerStopped = false,
                currentStatus = RecordingStatus.SCHEDULED,
            ),
        )
    }

    @Test
    fun positiveCaptureThatEndsEarlyIsReportedAsPlayablePartialOutput() {
        assertTrue(recordingEndedBeforeWindow(nowMillis = 10_000L, endAtMillis = 20_000L))
        assertEquals(
            RecordingCaptureDisposition.PARTIAL,
            recordingCaptureDisposition(
                bytesWritten = 8_192L,
                workerStopped = false,
                currentStatus = RecordingStatus.RECORDING,
                sourceEndedBeforeWindow = true,
            ),
        )
        assertFalse(recordingEndedBeforeWindow(nowMillis = 19_000L, endAtMillis = 20_000L))
    }

    @Test
    fun elapsedRecordingWindowIncludesBoundary() {
        assertFalse(recordingWindowElapsed(nowMillis = 999, endAtMillis = 1_000))
        assertTrue(recordingWindowElapsed(nowMillis = 1_000, endAtMillis = 1_000))
        assertTrue(recordingWindowElapsed(nowMillis = 1_001, endAtMillis = 1_000))
    }

    @Test
    fun retryRequiresAttemptsAndTimeRemaining() {
        assertTrue(recordingShouldRetry(runAttemptCount = 0, nowMillis = 999, endAtMillis = 1_000))
        assertTrue(recordingShouldRetry(runAttemptCount = 1, nowMillis = 999, endAtMillis = 1_000))
        assertFalse(recordingShouldRetry(runAttemptCount = 2, nowMillis = 999, endAtMillis = 1_000))
        assertFalse(recordingShouldRetry(runAttemptCount = 0, nowMillis = 1_000, endAtMillis = 1_000))
    }

    @Test
    fun onlyScheduledAndExplicitRetryStatesCanStart() {
        assertTrue(recordingMayStart(RecordingStatus.SCHEDULED, runAttemptCount = 0))
        assertFalse(recordingMayStart(RecordingStatus.RECORDING, runAttemptCount = 0))
        assertFalse(recordingMayStart(RecordingStatus.RECORDING, runAttemptCount = 1))
        assertFalse(recordingMayStart(RecordingStatus.FINALIZING, runAttemptCount = 1))
        assertFalse(recordingMayStart(RecordingStatus.FAILED, runAttemptCount = 0))
        assertTrue(recordingMayStart(RecordingStatus.FAILED, runAttemptCount = 1))
        assertFalse(recordingMayStart(RecordingStatus.COMPLETED, runAttemptCount = 1))
        assertFalse(recordingMayStart(RecordingStatus.PARTIAL, runAttemptCount = 1))
        assertFalse(recordingMayStart(RecordingStatus.CANCELLED, runAttemptCount = 1))
    }

    @Test
    fun durableFinalizationAndPlayableTerminalStatesPreserveOutput() {
        assertTrue(
            shouldPreserveRecordingOutput(RecordingStatus.COMPLETED),
        )
        assertTrue(shouldPreserveRecordingOutput(RecordingStatus.PARTIAL))
        assertTrue(shouldPreserveRecordingOutput(RecordingStatus.FINALIZING))
        assertFalse(shouldPreserveRecordingOutput(RecordingStatus.CANCELLED))
    }

    @Test
    fun futureProgramUsesLiveIntentWhileStartedCatchupKeepsSnapshotIntent() {
        val program = program()
        assertEquals(
            RecordingPlaybackIntent.LIVE,
            scheduledRecordingPlaybackIntent(hasCatchup = true, programStartAt = 20_000L, nowMillis = 10_000L),
        )
        assertEquals(
            RecordingPlaybackIntent.PROGRAM_CATCHUP,
            scheduledRecordingPlaybackIntent(hasCatchup = true, programStartAt = 9_000L, nowMillis = 10_000L),
        )
        assertEquals(
            RecordingPlaybackIntent.LIVE,
            scheduledRecordingPlaybackIntent(hasCatchup = false, programStartAt = 9_000L, nowMillis = 10_000L),
        )
        assertEquals(program, scheduledRecordingProgramSnapshot(archiveSupported = true, program = program))
        assertNull(scheduledRecordingProgramSnapshot(archiveSupported = false, program = program))
        assertEquals(
            20_000L to 40_000L,
            scheduledRecordingWindow(RecordingPlaybackIntent.LIVE, program, nowMillis = 30_000L)
                .let { it.startAt to it.endAt },
        )
        assertEquals(
            30_000L to 90_000L,
            scheduledRecordingWindow(RecordingPlaybackIntent.PROGRAM_CATCHUP, program, nowMillis = 30_000L)
                .let { it.startAt to it.endAt },
        )
    }

    @Test
    fun elapsedArchiveEligibleLiveAttemptSwitchesToCatchupWithFreshWindow() {
        val snapshot = program()
        val scheduled = recording(
            playbackIntent = RecordingPlaybackIntent.LIVE,
            program = snapshot,
        ).copy(startAt = snapshot.startAt, endAt = snapshot.endAt)

        assertEquals(scheduled, recordingForAttempt(scheduled, nowMillis = 39_999L))
        val attempt = recordingForAttempt(scheduled, nowMillis = 50_000L)

        assertEquals(RecordingPlaybackIntent.PROGRAM_CATCHUP, attempt.playbackIntent)
        assertEquals(snapshot, attempt.program)
        assertEquals(50_000L, attempt.startAt)
        assertEquals(110_000L, attempt.endAt)
    }

    @Test
    fun elapsedLiveAttemptWithoutArchiveSnapshotRemainsElapsedLive() {
        val scheduled = recording(
            playbackIntent = RecordingPlaybackIntent.LIVE,
            program = null,
        ).copy(startAt = 20_000L, endAt = 40_000L)

        assertEquals(scheduled, recordingForAttempt(scheduled, nowMillis = 50_000L))
    }

    @Test
    fun liveIntentResolvesFreshUriForExecutionAndEveryRetry() = runBlocking {
        val calls = AtomicInteger()
        val recording = recording(playbackIntent = RecordingPlaybackIntent.LIVE, sourceUri = "https://old.invalid/token-A.ts")
        val resolver: suspend (String, Program?) -> PlaybackSpec = { mediaId, program ->
            assertEquals("provider:live:7", mediaId)
            assertEquals(null, program)
            val token = if (calls.incrementAndGet() == 1) "B" else "C"
            PlaybackSpec(mediaId = mediaId, title = "Channel", uri = "https://fresh.invalid/token-$token.ts")
        }

        assertEquals("https://fresh.invalid/token-B.ts", resolveRecordingPlaybackFresh(recording, resolver).uri)
        assertEquals("https://fresh.invalid/token-C.ts", resolveRecordingPlaybackFresh(recording, resolver).uri)
        assertEquals(2, calls.get())
    }

    @Test
    fun legacyIntentRetainsFrozenSourceWithoutCallingProvider() = runBlocking {
        val calls = AtomicInteger()
        val recording = recording(
            playbackIntent = RecordingPlaybackIntent.LEGACY_SOURCE,
            sourceUri = "https://legacy.invalid/token-A.ts",
        )
        val spec = resolveRecordingPlaybackFresh(recording) { _, _ ->
            calls.incrementAndGet()
            error("must not resolve")
        }

        assertEquals("https://legacy.invalid/token-A.ts", spec.uri)
        assertEquals(0, calls.get())
    }

    @Test
    fun catchupIntentResolvesWithExactPersistedProgramSnapshot() = runBlocking {
        val snapshot = program()
        val recording = recording(playbackIntent = RecordingPlaybackIntent.PROGRAM_CATCHUP, program = snapshot)
        val spec = resolveRecordingPlaybackFresh(recording) { _, resolvedProgram ->
            assertEquals(snapshot, resolvedProgram)
            PlaybackSpec(mediaId = recording.mediaId, title = recording.title, uri = "https://fresh.invalid/catchup-B.m3u8")
        }

        assertEquals("https://fresh.invalid/catchup-B.m3u8", spec.uri)
    }

    @Test
    fun queryContentTypeAndSignatureAllClassifyHlsBeforeOutputCreation() {
        assertTrue(recordingLooksLikeHls("https://example.invalid/stream?format=hls", null, byteArrayOf()))
        assertTrue(recordingLooksLikeHls("https://example.invalid/stream", "application/vnd.apple.mpegurl; charset=utf-8", byteArrayOf()))
        assertTrue(recordingLooksLikeHls("https://example.invalid/stream", "application/octet-stream", "\uFEFF  #EXTM3U\n".toByteArray()))
        assertFalse(recordingLooksLikeHls("https://example.invalid/stream", "video/mp2t", byteArrayOf(0x47)))
    }

    @Test
    fun fmp4PlaylistUsesMp4WhileMpegTsPlaylistUsesTransportStream() {
        val parser = HlsParser()
        val fmp4 = parser.parse(
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\npart.m4s\n#EXT-X-ENDLIST",
            "https://example.invalid/index.m3u8",
        )
        val mpegTs = parser.parse(
            "#EXTM3U\n#EXTINF:4,\nsegment.ts\n#EXT-X-ENDLIST",
            "https://example.invalid/index.m3u8",
        )

        assertTrue(recordingHlsUsesFragmentedMp4(fmp4))
        assertFalse(recordingHlsUsesFragmentedMp4(mpegTs))
        assertEquals(
            RecordingOutputFormat("mp4", "video/mp4"),
            if (recordingHlsUsesFragmentedMp4(fmp4)) {
                RecordingOutputFormat("mp4", "video/mp4")
            } else {
                RecordingOutputFormat("ts", "video/mp2t")
            },
        )
        assertEquals(RecordingOutputFormat("ts", "video/mp2t"), recordingDirectOutputFormat("https://example.invalid/live", "video/mp2t"))
    }

    @Test
    fun lateLiveCaptureIsPartialButCatchupSnapshotIsNot() {
        assertTrue(recordingStartedLate(40_001L, 0L, 600_000L, RecordingPlaybackIntent.LIVE))
        assertFalse(recordingStartedLate(400_000L, 0L, 600_000L, RecordingPlaybackIntent.PROGRAM_CATCHUP))
    }

    @Test
    fun pastProgramRequiresAnExplicitArchiveCapability() {
        val failure = assertThrows(dev.mohamed.openiptv.provider.ProviderException::class.java) {
            requireSchedulableRecordingProgram(
                archiveSupported = false,
                programEndAt = 9_999L,
                nowMillis = 10_000L,
            )
        }
        assertTrue(failure.message.orEmpty().contains("already ended"))

        requireSchedulableRecordingProgram(true, programEndAt = 9_999L, nowMillis = 10_000L)
        requireSchedulableRecordingProgram(false, programEndAt = 10_001L, nowMillis = 10_000L)
    }

    @Test
    fun liveHlsStartsAtTheInitialTailWhileCatchupKeepsTheFinitePlaylist() {
        val playlist = HlsParser().parse(
            """
                #EXTM3U
                #EXT-X-MEDIA-SEQUENCE:80
                #EXT-X-TARGETDURATION:4
                #EXTINF:4,
                old-80.ts
                #EXTINF:4,
                old-81.ts
                #EXTINF:4,
                tail-82.ts
            """.trimIndent(),
            "https://example.invalid/live/index.m3u8",
        )

        assertEquals(listOf(82L), recordingInitialHlsSegments(playlist, RecordingPlaybackIntent.LIVE).map { it.mediaSequence })
        assertEquals(3, recordingInitialHlsSegments(playlist, RecordingPlaybackIntent.PROGRAM_CATCHUP).size)
    }

    @Test
    fun hlsTimingAndCoverageAreBoundedAndConservative() {
        assertEquals(2_000L, recordingHlsFinalSegmentGraceMillis(0))
        assertEquals(10_000L, recordingHlsFinalSegmentGraceMillis(60))
        assertEquals(500L, recordingHlsPollDelayMillis(1))
        assertEquals(3_000L, recordingHlsPollDelayMillis(30))
        assertTrue(recordingHlsCoverageSufficient(51_000L, 60_000L, playlistEnded = false))
        assertFalse(recordingHlsCoverageSufficient(50_000L, 60_000L, playlistEnded = false))
        assertTrue(recordingHlsCoverageSufficient(45_000L, 60_000L, playlistEnded = true))
        assertFalse(recordingHlsCoverageSufficient(0L, 60_000L, playlistEnded = true))
        assertEquals(
            RecordingCaptureDisposition.PARTIAL,
            recordingCaptureDisposition(
                bytesWritten = 8_192L,
                workerStopped = false,
                currentStatus = RecordingStatus.RECORDING,
                coverageSufficient = false,
            ),
        )
    }

    @Test
    fun mixedHlsContainersAndExternalAudioAreDetectedBeforePublication() {
        val parser = HlsParser()
        val mixed = parser.parse(
            "#EXTM3U\n#EXTINF:4,\nfirst.ts\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\nsecond.m4s",
            "https://example.invalid/live/index.m3u8",
        )
        val externalAudio = parser.parse(
            "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",URI=\"audio/index.m3u8\"\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=\"audio\"\nvideo/index.m3u8",
            "https://example.invalid/master.m3u8",
        )

        assertTrue(recordingHlsHasMixedContainers(mixed))
        assertTrue(externalAudio.hasExternalAudioRenditions)
    }

    @Test
    fun obviousTextResponsesCannotBecomePositiveByteRecordings() {
        val ts = RecordingOutputFormat("ts", "video/mp2t")
        val transportStream = ByteArray(377).apply {
            this[0] = 0x47
            this[188] = 0x47
            this[376] = 0x47
        }
        val mp4 = ByteArray(32).apply {
            this[3] = 24
            "ftyp".toByteArray().copyInto(this, destinationOffset = 4)
        }

        assertTrue(recordingCapturedContentLooksMedia(ts, transportStream))
        assertTrue(recordingCapturedContentLooksMedia(RecordingOutputFormat("mp4", "video/mp4"), mp4))
        assertFalse(recordingCapturedContentLooksMedia(ts, "<!doctype html><html>login</html>".toByteArray()))
        assertFalse(recordingCapturedContentLooksMedia(ts, "{\"error\":\"expired\"}".toByteArray()))
    }

    private fun recording(
        playbackIntent: RecordingPlaybackIntent,
        sourceUri: String = "",
        program: Program? = null,
    ) = Recording(
        mediaId = "provider:live:7",
        title = "Channel",
        sourceUri = sourceUri,
        playbackIntent = playbackIntent,
        program = program,
        startAt = 100_000L,
        endAt = 120_000L,
    )

    private fun program() = Program(
        id = "program-7",
        providerId = 4L,
        channelId = "channel-7",
        title = "News",
        description = "Snapshot",
        startAt = 20_000L,
        endAt = 40_000L,
        iconUrl = "https://example.invalid/icon.png",
        category = "News",
        episodeNumber = "",
        rating = "",
    )
}
