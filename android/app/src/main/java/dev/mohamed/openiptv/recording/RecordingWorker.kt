package dev.mohamed.openiptv.recording

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.mohamed.openiptv.MainActivity
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.R
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.core.HlsParser
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.data.scheduledRecordingWindow
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingPlaybackIntent
import dev.mohamed.openiptv.domain.RecordingStatus
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Response

class RecordingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val container = (context.applicationContext as OpenIptvApplication).container
    private val parser = HlsParser()
    // Capture durable ownership once. An active recording can finish after an account switch.
    private val accountNamespace = inputData.getString(KEY_ACCOUNT_NAMESPACE) ?: LEGACY_PERSONALIZATION_NAMESPACE

    override suspend fun doWork(): Result {
        val id = inputData.getLong(KEY_RECORDING_ID, 0L)
        var recording: Recording? = null
        var output: RecordingOutput? = null
        var claimed = false

        return try {
            withContext(Dispatchers.IO) {
                val current = container.database.recording(id, accountNamespace) ?: return@withContext Result.failure()
                recording = current

                if (
                    current.pendingDestinationUri.isNotBlank() &&
                    current.status != RecordingStatus.RECORDING &&
                    current.status != RecordingStatus.FINALIZING
                ) {
                    try {
                        reconcileDetachedOutputCheckpoint(current)
                    } catch (error: Exception) {
                        Log.w(TAG, "Unable to reconcile detached recording output", error)
                        return@withContext Result.retry()
                    }
                    if (!recordingMayStart(current.status, runAttemptCount)) return@withContext Result.success()
                }

                if (current.status == RecordingStatus.FINALIZING) {
                    return@withContext recoverFinalizingAttempt(current)
                }
                if (current.status == RecordingStatus.RECORDING) {
                    return@withContext recoverInterruptedAttempt(id, current)
                }
                if (!recordingMayStart(current.status, runAttemptCount)) return@withContext Result.success()

                // Resolving a new stream requires this owner to be signed in. Cleanup/finalization
                // above and an already resolved capture retain their original owner independently.
                if (accountNamespace != container.database.activeProviderOwnerNamespace()) {
                    return@withContext Result.retry()
                }

                ensureWorkerActive()
                val attempt = recordingForAttempt(current, System.currentTimeMillis())
                recording = attempt
                check(!recordingWindowElapsed(System.currentTimeMillis(), attempt.endAt)) {
                    "Recording window ended before capture started"
                }
                setForeground(foregroundInfo(attempt, "Starting"))
                ensureWorkerActive()

                claimed = transitionRecording(
                    id = id,
                    expected = setOf(current.status),
                    status = RecordingStatus.RECORDING,
                    attemptPlaybackIntent = attempt.playbackIntent,
                    attemptStartAt = attempt.startAt,
                    attemptEndAt = attempt.endAt,
                )
                if (!claimed) return@withContext Result.success()
                container.repository.notifyDatabaseChanged()

                // Resolve only after this attempt owns the row. Signed URIs and auth headers are
                // attempt-local and are never written back to the database.
                val playback = container.repository.resolveRecordingPlayback(attempt)
                ensureWorkerActive()
                val resolvedAttempt = attempt.copy(sourceUri = playback.uri, headers = playback.headers)
                val streamPlan = inspectStream(resolvedAttempt)
                ensureWorkerActive()
                val destination = createOutput(resolvedAttempt, streamPlan.outputFormat)
                output = destination
                val captureStartedAt = System.currentTimeMillis()
                val capture = when (streamPlan) {
                    is RecordingStreamPlan.Hls -> recordHls(resolvedAttempt, streamPlan, destination.stream)
                    is RecordingStreamPlan.Direct -> recordDirect(resolvedAttempt, streamPlan, destination.stream)
                }
                ensureWorkerActive()
                check(capture.contentVerified) { "Recording response was not recognisable media" }

                val endedBeforeWindow = recordingEndedBeforeWindow(
                    nowMillis = System.currentTimeMillis(),
                    endAtMillis = resolvedAttempt.endAt,
                )
                val disposition = recordingCaptureDisposition(
                    bytesWritten = capture.bytesWritten,
                    workerStopped = isStopped,
                    currentStatus = container.database.recording(id, accountNamespace)?.status,
                    captureStartedLate = recordingStartedLate(
                        captureStartedAt = captureStartedAt,
                        startAt = resolvedAttempt.startAt,
                        endAt = resolvedAttempt.endAt,
                        playbackIntent = resolvedAttempt.playbackIntent,
                    ),
                    sourceEndedBeforeWindow = capture.sourceEnded &&
                        endedBeforeWindow &&
                        resolvedAttempt.playbackIntent != RecordingPlaybackIntent.PROGRAM_CATCHUP,
                    coverageSufficient = capture.coverageSufficient,
                    captureInterrupted = capture.interrupted,
                )
                when (disposition) {
                    RecordingCaptureDisposition.COMPLETE,
                    RecordingCaptureDisposition.PARTIAL -> {
                        val terminalStatus = if (disposition == RecordingCaptureDisposition.PARTIAL) {
                            RecordingStatus.PARTIAL
                        } else {
                            RecordingStatus.COMPLETED
                        }
                        val note = if (terminalStatus == RecordingStatus.PARTIAL) {
                            "Playable output contains only part of the scheduled recording window"
                        } else {
                            ""
                        }
                        destination.seal()
                        val finalizing = transitionRecording(
                            id = id,
                            expected = setOf(RecordingStatus.RECORDING),
                            status = RecordingStatus.FINALIZING,
                            pendingDestination = destination.uri.toString(),
                            finalizationStatus = terminalStatus,
                            bytes = capture.bytesWritten,
                            error = note,
                        )
                        if (!finalizing) {
                            discardAttemptOutput(id, destination)
                            container.repository.notifyDatabaseChanged()
                            return@withContext Result.success()
                        }
                        container.repository.notifyDatabaseChanged()
                        ensureWorkerActive()
                        destination.publish()
                        check(
                            transitionRecording(
                                id = id,
                                expected = setOf(RecordingStatus.FINALIZING),
                                status = terminalStatus,
                                destination = destination.uri.toString(),
                                finalizationStatus = terminalStatus,
                                bytes = capture.bytesWritten,
                                error = note,
                            ),
                        ) { "Recording finalization state changed unexpectedly" }
                        container.repository.notifyDatabaseChanged()
                        ensureWorkerActive()
                        Result.success()
                    }
                    RecordingCaptureDisposition.EMPTY_OUTPUT -> error("Recording produced no data")
                    RecordingCaptureDisposition.STOPPED -> throw CancellationException("Recording worker stopped")
                    RecordingCaptureDisposition.CANCELLED,
                    RecordingCaptureDisposition.STALE -> {
                        discardAttemptOutput(id, destination)
                        container.repository.notifyDatabaseChanged()
                        Result.success()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    val persisted = container.database.recording(id, accountNamespace)
                    val currentStatus = persisted?.status
                    val preserve = shouldPreserveRecordingOutput(currentStatus)
                    val cleanupError = if (preserve) {
                        null
                    } else {
                        try {
                            discardAttemptOrCheckpoint(id, output, persisted)
                            null
                        } catch (error: Exception) {
                            error
                        }
                    }
                    cleanupError?.let {
                        Log.e(TAG, "Unable to discard interrupted recording: ${recordingFailureMessage(it)}")
                    }
                    val resetForReschedule = cleanupError == null && claimed && transitionRecording(
                        id = id,
                        expected = setOf(RecordingStatus.RECORDING),
                        status = RecordingStatus.SCHEDULED,
                        error = "Recording interrupted",
                    )
                    val retainedForCleanup = cleanupError != null && transitionRecording(
                        id = id,
                        expected = setOf(RecordingStatus.RECORDING),
                        status = RecordingStatus.RECORDING,
                        error = buildFailureMessage("Recording interrupted", cleanupError),
                        preservePendingDestination = true,
                    )
                    if (
                        resetForReschedule ||
                        retainedForCleanup ||
                        currentStatus == RecordingStatus.CANCELLED ||
                        currentStatus == RecordingStatus.COMPLETED ||
                        currentStatus == RecordingStatus.PARTIAL ||
                        currentStatus == RecordingStatus.FINALIZING
                    ) {
                        container.repository.notifyDatabaseChanged()
                    }
                }
            } catch (cleanupFailure: Exception) {
                Log.e(TAG, "Unable to persist interrupted recording: ${recordingFailureMessage(cleanupFailure)}")
            }
            throw cancelled
        } catch (error: Exception) {
            withContext(Dispatchers.IO) {
                val current = recording ?: return@withContext Result.failure()
                val persisted = container.database.recording(id, accountNamespace)
                if (shouldPreserveRecordingOutput(persisted?.status)) {
                    container.repository.notifyDatabaseChanged()
                    return@withContext when (persisted?.status) {
                        RecordingStatus.FINALIZING -> Result.retry()
                        else -> Result.success()
                    }
                }
                val cleanupError = try {
                    discardAttemptOrCheckpoint(id, output, persisted)
                    null
                } catch (cleanup: Exception) {
                    cleanup
                }
                if (cleanupError != null) {
                    transitionRecording(
                        id = id,
                        expected = setOf(RecordingStatus.RECORDING),
                        status = RecordingStatus.RECORDING,
                        error = buildFailureMessage(recordingFailureMessage(error), cleanupError),
                        preservePendingDestination = true,
                    )
                    container.repository.notifyDatabaseChanged()
                    return@withContext Result.retry()
                }
                val retry = recordingShouldRetry(runAttemptCount, System.currentTimeMillis(), current.endAt)
                val expected = if (claimed) {
                    setOf(RecordingStatus.RECORDING)
                } else {
                    setOf(current.status)
                }
                val updated = transitionRecording(
                    id = id,
                    expected = expected,
                    status = if (retry) RecordingStatus.SCHEDULED else RecordingStatus.FAILED,
                    error = recordingFailureMessage(error),
                )
                if (updated) container.repository.notifyDatabaseChanged()

                when {
                    container.database.recording(id, accountNamespace)?.status == RecordingStatus.CANCELLED -> Result.success()
                    !updated -> Result.failure()
                    retry -> Result.retry()
                    else -> Result.failure()
                }
            }
        }
    }

    private fun recoverInterruptedAttempt(id: Long, recording: Recording): Result {
        val cleanupError = discardPersistedOutput(recording).exceptionOrNull()
        if (cleanupError != null) {
            transitionRecording(
                id = id,
                expected = setOf(RecordingStatus.RECORDING),
                status = RecordingStatus.RECORDING,
                error = buildFailureMessage("Previous recording attempt ended unexpectedly", cleanupError),
                preservePendingDestination = true,
            )
            container.repository.notifyDatabaseChanged()
            return Result.retry()
        }
        val retry = recordingShouldRetry(runAttemptCount, System.currentTimeMillis(), recording.endAt)
        val updated = transitionRecording(
            id = id,
            expected = setOf(RecordingStatus.RECORDING),
            status = if (retry) RecordingStatus.SCHEDULED else RecordingStatus.FAILED,
            error = "Previous recording attempt ended unexpectedly",
        )
        if (updated) container.repository.notifyDatabaseChanged()

        // Never capture from a RECORDING row in the same invocation: a replaced worker may still
        // be unwinding. WorkManager's backoff provides a clean hand-off before a retry claims it.
        return when {
            container.database.recording(id, accountNamespace)?.status == RecordingStatus.CANCELLED -> Result.success()
            !updated -> Result.failure()
            retry -> Result.retry()
            else -> Result.failure()
        }
    }

    private fun recoverFinalizingAttempt(recording: Recording): Result {
        return try {
            val destination = recording.pendingDestinationUri
            if (destination.isBlank() || !recordingOutputExists(destination)) {
                val retry = recordingShouldRetry(runAttemptCount, System.currentTimeMillis(), recording.endAt)
                val updated = transitionRecording(
                    id = recording.id,
                    expected = setOf(RecordingStatus.FINALIZING),
                    status = if (retry) RecordingStatus.SCHEDULED else RecordingStatus.FAILED,
                    error = "Recording output was unavailable during finalization",
                )
                if (updated) container.repository.notifyDatabaseChanged()
                return if (updated && retry) Result.retry() else Result.failure()
            }

            val terminalStatus = recording.finalizationStatus.takeIf {
                it == RecordingStatus.COMPLETED || it == RecordingStatus.PARTIAL
            } ?: RecordingStatus.COMPLETED
            publishPersistedOutput(destination)
            val completed = transitionRecording(
                id = recording.id,
                expected = setOf(RecordingStatus.FINALIZING),
                status = terminalStatus,
                destination = destination,
                finalizationStatus = terminalStatus,
                bytes = recording.bytesWritten,
                error = recording.error,
            )
            val current = container.database.recording(recording.id, accountNamespace)
            if (completed || (current?.status == terminalStatus && current.destinationUri == destination)) {
                container.repository.notifyDatabaseChanged()
                Result.success()
            } else {
                Result.retry()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to reconcile recording finalization (${error.javaClass.simpleName})")
            Result.retry()
        }
    }

    private fun reconcileDetachedOutputCheckpoint(recording: Recording) {
        val destination = recording.pendingDestinationUri
        if (
            (recording.status == RecordingStatus.COMPLETED || recording.status == RecordingStatus.PARTIAL) &&
            recording.destinationUri == destination
        ) {
            check(recordingOutputExists(destination)) { "Completed recording output is missing" }
            publishPersistedOutput(destination)
        } else {
            deletePersistedOutput(destination)
        }
        check(container.database.clearRecordingOutputCheckpoint(recording.id, destination, accountNamespace)) {
            "Recording output checkpoint changed during cleanup"
        }
        container.repository.notifyDatabaseChanged()
    }

    private suspend fun inspectStream(recording: Recording): RecordingStreamPlan {
        val hintedMimeType = UrlTools.playbackMimeType(recording.sourceUri)
        if (recordingMimeTypeIsHls(hintedMimeType)) return prepareHls(recording)
        if (hintedMimeType != null) {
            return RecordingStreamPlan.Direct(recordingDirectOutputFormat(recording.sourceUri, hintedMimeType))
        }

        val probe = probeSource(recording)
        return if (recordingLooksLikeHls(recording.sourceUri, probe.contentType, probe.prefix)) {
            prepareHls(recording)
        } else {
            RecordingStreamPlan.Direct(recordingDirectOutputFormat(recording.sourceUri, probe.contentType))
        }
    }

    private suspend fun probeSource(recording: Recording): SourceProbe =
        withCancellableResponse(
            recording.sourceUri,
            recording.headers,
            deadlineAtMillis = minOf(recording.endAt, System.currentTimeMillis() + SOURCE_PROBE_TIMEOUT_MS),
        ) { response, _ ->
            SourceProbe(
                contentType = response.header("Content-Type").orEmpty(),
                prefix = response.body?.byteStream()?.readPrefix(SOURCE_PROBE_BYTES) ?: byteArrayOf(),
            )
        }

    private suspend fun prepareHls(recording: Recording): RecordingStreamPlan.Hls {
        var fetched = fetchPlaylist(recording.sourceUri, recording.headers, recording.endAt)
        var playlistUrl = fetched.finalUrl
        var playlist = parser.parse(fetched.text, playlistUrl)
        var depth = 0
        while (playlist.variants.isNotEmpty()) {
            ensureRecordableHls(playlist)
            check(depth++ < MAX_MASTER_PLAYLIST_DEPTH) { "HLS master playlist nesting is too deep" }
            playlistUrl = playlist.variants.maxByOrNull(HlsParser.Variant::bandwidth)?.uri ?: playlistUrl
            fetched = fetchPlaylist(playlistUrl, recording.headers, recording.endAt)
            playlistUrl = fetched.finalUrl
            playlist = parser.parse(fetched.text, playlistUrl)
        }
        check(playlist.segments.isNotEmpty()) { "HLS media playlist contained no segments" }
        ensureRecordableHls(playlist)
        val outputFormat = if (recordingHlsUsesFragmentedMp4(playlist)) {
            RecordingOutputFormat("mp4", "video/mp4")
        } else {
            RecordingOutputFormat("ts", "video/mp2t")
        }
        ensureRecordableHls(playlist, outputFormat)
        val graceDeadline = recording.endAt + recordingHlsFinalSegmentGraceMillis(playlist.targetDurationSeconds)
        return RecordingStreamPlan.Hls(playlistUrl, playlist, outputFormat, graceDeadline)
    }

    private suspend fun recordDirect(
        recording: Recording,
        plan: RecordingStreamPlan.Direct,
        output: OutputStream,
    ): CaptureResult {
        var written = 0L
        var sourceEnded = false
        var interrupted = false
        val evidence = CaptureEvidence()
        try {
            withCancellableResponse(
                recording.sourceUri,
                recording.headers,
                deadlineAtMillis = recording.endAt,
            ) { response, isActive ->
                val input = response.body?.byteStream() ?: error("Stream returned no data")
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 4)
                while (isActive() && System.currentTimeMillis() < recording.endAt) {
                    val count = input.read(buffer)
                    if (count < 0) {
                        sourceEnded = true
                        break
                    }
                    if (count == 0) continue
                    if (!isActive()) break
                    output.write(buffer, 0, count)
                    evidence.accept(buffer, 0, count)
                    written += count
                }
            }
        } catch (_: RecordingDeadlineReachedException) {
            // Expected for a live response blocked in read() when the recording window closes.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!recordingUsefulPartial(written, plan.outputFormat, evidence.bytes(), requireContainerSignature = true)) {
                throw error
            }
            interrupted = true
        }
        output.flush()
        return CaptureResult(
            bytesWritten = written,
            sourceEnded = sourceEnded,
            contentVerified = recordingUsefulPartial(
                written,
                plan.outputFormat,
                evidence.bytes(),
                requireContainerSignature = true,
            ),
            interrupted = interrupted,
        )
    }

    private suspend fun recordHls(
        recording: Recording,
        plan: RecordingStreamPlan.Hls,
        output: OutputStream,
    ): CaptureResult {
        var playlistUrl = plan.playlistUrl
        val seen = linkedSetOf<String>()
        val initMaps = linkedSetOf<String>()
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        val writeProgress = HlsWriteProgress()
        var coveredDurationMillis = 0L
        var playlist = plan.initialPlaylist
        var initialPlaylist = true
        var minimumMediaSequence: Long? = null
        var lastSequence: Long? = null
        var continuityIntact = true
        var interrupted = false
        val evidence = CaptureEvidence()

        try {
            while (System.currentTimeMillis() < plan.captureDeadlineAt) {
                ensureWorkerActive()
                ensureRecordableHls(playlist, plan.outputFormat)
                val segments = if (initialPlaylist) {
                    recordingInitialHlsSegments(playlist, recording.playbackIntent).also { selected ->
                        minimumMediaSequence = selected.firstOrNull()?.mediaSequence
                    }
                } else {
                    playlist.segments
                }
                initialPlaylist = false
                for (segment in segments) {
                    ensureWorkerActive()
                    if (System.currentTimeMillis() >= plan.captureDeadlineAt) break
                    if (minimumMediaSequence?.let { segment.mediaSequence < it } == true) continue
                    if (!seen.add(segment.identity())) continue
                    lastSequence?.let { previous ->
                        if (segment.mediaSequence > previous + 1L) continuityIntact = false
                    }
                    if (lastSequence == null || segment.mediaSequence > checkNotNull(lastSequence)) {
                        lastSequence = segment.mediaSequence
                    }
                    segment.initMap
                        ?.takeIf { initMaps.add(it.identity(segment.discontinuitySequence)) }
                        ?.let { initMap ->
                            writeHlsResource(
                                label = "EXT-X-MAP",
                                uri = initMap.uri,
                                headers = recording.headers,
                                byteRange = initMap.byteRange,
                                key = initMap.key,
                                sequence = segment.mediaSequence,
                                keyCache = keyCache,
                                output = output,
                                evidence = evidence,
                                deadlineAtMillis = plan.captureDeadlineAt,
                                progress = writeProgress,
                                requireExplicitIvForAes128 = true,
                            )
                        }
                    writeHlsResource(
                        label = "segment",
                        uri = segment.uri,
                        headers = recording.headers,
                        byteRange = segment.byteRange,
                        key = segment.key,
                        sequence = segment.mediaSequence,
                        keyCache = keyCache,
                        output = output,
                        evidence = evidence,
                        deadlineAtMillis = plan.captureDeadlineAt,
                        progress = writeProgress,
                    )
                    coveredDurationMillis += (segment.durationSeconds * 1_000.0).toLong().coerceAtLeast(0L)
                }
                output.flush()
                if (playlist.ended) break
                val remaining = plan.captureDeadlineAt - System.currentTimeMillis()
                if (remaining <= 0L) break
                delay(minOf(recordingHlsPollDelayMillis(playlist.targetDurationSeconds), remaining))
                ensureWorkerActive()
                if (System.currentTimeMillis() >= plan.captureDeadlineAt) break
                val fetched = fetchPlaylist(playlistUrl, recording.headers, plan.captureDeadlineAt)
                playlistUrl = fetched.finalUrl
                playlist = parser.parse(fetched.text, playlistUrl)
            }
        } catch (_: RecordingDeadlineReachedException) {
            // The bounded grace window elapsed while waiting for the final playlist/resource.
        } catch (unsupported: UnsupportedHlsRecordingException) {
            throw unsupported
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!recordingUsefulPartial(writeProgress.bytesWritten, plan.outputFormat, evidence.bytes(), requireContainerSignature = true)) {
                throw error
            }
            interrupted = true
        }
        val expectedDurationMillis = (recording.endAt - recording.startAt).coerceAtLeast(1L)
        return CaptureResult(
            bytesWritten = writeProgress.bytesWritten,
            sourceEnded = playlist.ended,
            contentVerified = recordingUsefulPartial(
                writeProgress.bytesWritten,
                plan.outputFormat,
                evidence.bytes(),
                requireContainerSignature = true,
            ),
            coverageSufficient = recordingHlsCoverageSufficient(
                coveredDurationMillis = coveredDurationMillis,
                expectedDurationMillis = expectedDurationMillis,
                playlistEnded = playlist.ended,
            ) && continuityIntact,
            interrupted = interrupted || !continuityIntact,
        )
    }

    private fun ensureRecordableHls(
        playlist: HlsParser.Playlist,
        expectedFormat: RecordingOutputFormat? = null,
    ) {
        if (playlist.hasDeltaUpdates) {
            throw UnsupportedHlsRecordingException(
                "Unsupported HLS delta update playlist (#EXT-X-SKIP); recording requires a full media playlist",
            )
        }
        if (playlist.hasExternalAudioRenditions) {
            throw UnsupportedHlsRecordingException(
                "This HLS stream uses a separate audio rendition. Recording it requires muxing audio and video.",
            )
        }
        if (recordingHlsHasMixedContainers(playlist)) {
            throw UnsupportedHlsRecordingException(
                "This HLS stream switches between MPEG-TS and fragmented MP4; mixed-container recording is unsupported.",
            )
        }
        if (recordingHlsUsesFragmentedMp4(playlist) && playlist.segments.none { it.initMap != null }) {
            throw UnsupportedHlsRecordingException(
                "Fragmented MP4 HLS recording requires an EXT-X-MAP initialization segment.",
            )
        }
        if (expectedFormat != null && playlist.segments.isNotEmpty()) {
            val currentFormat = if (recordingHlsUsesFragmentedMp4(playlist)) "mp4" else "ts"
            if (currentFormat != expectedFormat.extension) {
                throw UnsupportedHlsRecordingException(
                    "The HLS stream changed container while recording; the partial output was discarded.",
                )
            }
        }
    }

    private fun HlsParser.Segment.identity(): String = "${mediaSequence}|${discontinuitySequence}|${uri}|${byteRange.identity()}"
    private fun HlsParser.InitMap.identity(discontinuitySequence: Long): String =
        "${discontinuitySequence}|${uri}|${byteRange.identity()}|${key?.method.orEmpty()}|${key?.uri.orEmpty()}|${key?.iv.orEmpty()}"
    private fun HlsParser.ByteRange?.identity(): String = this?.let { "${it.offset}:${it.length}" }.orEmpty()

    private suspend fun writeHlsResource(
        label: String,
        uri: String,
        headers: Map<String, String>,
        byteRange: HlsParser.ByteRange?,
        key: HlsParser.Key?,
        sequence: Long,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        output: OutputStream,
        evidence: CaptureEvidence,
        deadlineAtMillis: Long,
        progress: HlsWriteProgress,
        requireExplicitIvForAes128: Boolean = false,
    ) {
        val captureContext = currentCoroutineContext()
        val checkActive: () -> Unit = {
            captureContext.ensureActive()
            if (isStopped) throw CancellationException("Recording worker stopped")
            if (System.currentTimeMillis() >= deadlineAtMillis) throw RecordingDeadlineReachedException
        }
        val media = RecordingMediaPrefixWriter(label, checkActive) { buffer, offset, count ->
            output.write(buffer, offset, count)
            evidence.accept(buffer, offset, count)
            progress.bytesWritten += count
        }
        if (key == null) {
            copyToOutput(uri, headers, byteRange, deadlineAtMillis, media::write)
            media.finish()
            return
        }
        if (!key.method.equals("AES-128", ignoreCase = true)) {
            throw UnsupportedHlsRecordingException(
                "Unsupported HLS encryption method ${key.method.ifBlank { "<missing>" }} for $label",
            )
        }
        if (key.uri.isBlank()) {
            throw UnsupportedHlsRecordingException("AES-128 HLS key URI missing for $label")
        }
        if (requireExplicitIvForAes128 && key.iv.isBlank()) {
            throw UnsupportedHlsRecordingException("AES-128 encrypted EXT-X-MAP requires an explicit IV")
        }
        val keyBytes = keyCache[key.uri] ?: fetchAes128Key(key.uri, headers, deadlineAtMillis).let { fetched ->
            keyCache.putIfAbsent(key.uri, fetched) ?: fetched
        }
        copyRecordingAes128Resource(
            key = keyBytes,
            ivText = key.iv,
            sequence = sequence,
            temporaryDirectory = applicationContext.cacheDir,
            checkActive = checkActive,
            readEncrypted = { consume ->
                val requestHeaders = if (byteRange != null) recordingByteRangeHeaders(headers, byteRange) else headers
                withCancellableResponse(uri, requestHeaders, deadlineAtMillis) { response, isActive ->
                    if (byteRange != null) {
                        copyRecordingByteRange(response, byteRange, isActive, consume)
                    } else {
                        copyRecordingResponseBody(response, isActive, consume)
                    }
                }
            },
            consume = media::write,
        )
        media.finish()
    }

    private suspend fun copyToOutput(
        uri: String,
        headers: Map<String, String>,
        byteRange: HlsParser.ByteRange?,
        deadlineAtMillis: Long,
        consume: (ByteArray, Int) -> Unit,
    ) {
        val requestHeaders = if (byteRange != null) recordingByteRangeHeaders(headers, byteRange) else headers
        withCancellableResponse(uri, requestHeaders, deadlineAtMillis) { response, isActive ->
            if (byteRange != null) {
                copyRecordingByteRange(response, byteRange, isActive, consume)
            } else {
                copyRecordingResponseBody(response, isActive, consume)
            }
        }
    }

    private suspend fun fetchAes128Key(uri: String, headers: Map<String, String>, deadlineAtMillis: Long): ByteArray =
        withCancellableResponse(uri, recordingIdentityHeaders(headers), deadlineAtMillis) { response, isActive ->
            readRecordingAes128Key(response, isActive)
        }

    private suspend fun fetchPlaylist(uri: String, headers: Map<String, String>, endAt: Long): FetchedPlaylist =
        withCancellableResponse(
            uri,
            headers,
            deadlineAtMillis = minOf(endAt, System.currentTimeMillis() + PLAYLIST_FETCH_TIMEOUT_MS),
        ) { response, _ ->
            FetchedPlaylist(
                text = response.body?.byteStream()?.readLimitedText(MAX_PLAYLIST_BYTES) ?: error("Empty response"),
                finalUrl = response.request.url.toString(),
            )
        }

    /**
     * OkHttp is deliberately executed on this worker's Dispatchers.IO thread. This keeps the
     * recording path simple, but it still occupies a blocking thread. Registering Call.cancel()
     * makes cancellation close a pending response/read instead of waiting for the HTTP timeout.
     */
    private suspend fun <T> withCancellableResponse(
        uri: String,
        headers: Map<String, String>,
        deadlineAtMillis: Long? = null,
        block: (Response, isActive: () -> Boolean) -> T,
    ): T {
        ensureWorkerActive()
        val call = container.http.newCall(uri, headers)
        deadlineAtMillis?.let { deadline ->
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            call.timeout().timeout(remaining, TimeUnit.MILLISECONDS)
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            try {
                val value = call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw HttpException(
                            response.code,
                            HttpClient.httpErrorMessage(response.code, response.request),
                        )
                    }
                    block(response) {
                        if (deadlineAtMillis != null && System.currentTimeMillis() >= deadlineAtMillis) {
                            throw RecordingDeadlineReachedException
                        }
                        continuation.isActive && !isStopped
                    }
                }
                when {
                    !continuation.isActive -> Unit
                    isStopped -> continuation.cancel(CancellationException("Recording worker stopped"))
                    else -> continuation.resume(value)
                }
            } catch (error: Exception) {
                if (continuation.isActive) {
                    val reported = if (deadlineAtMillis != null && System.currentTimeMillis() >= deadlineAtMillis) {
                        RecordingDeadlineReachedException
                    } else {
                        error
                    }
                    continuation.resumeWithException(reported)
                }
            }
        }
    }

    private suspend fun ensureWorkerActive() {
        currentCoroutineContext().ensureActive()
        if (isStopped) throw CancellationException("Recording worker stopped")
    }

    private fun transitionRecording(
        id: Long,
        expected: Set<RecordingStatus>,
        status: RecordingStatus,
        destination: String = "",
        pendingDestination: String = "",
        finalizationStatus: RecordingStatus? = null,
        bytes: Long = 0,
        error: String = "",
        preservePendingDestination: Boolean = false,
        attemptPlaybackIntent: RecordingPlaybackIntent? = null,
        attemptStartAt: Long? = null,
        attemptEndAt: Long? = null,
    ): Boolean = container.database.transitionRecording(
        id = id,
        expected = expected,
        status = status,
        destination = destination,
        pendingDestination = pendingDestination,
        finalizationStatus = finalizationStatus,
        bytes = bytes,
        error = error,
        preservePendingDestination = preservePendingDestination,
        attemptPlaybackIntent = attemptPlaybackIntent,
        attemptStartAt = attemptStartAt,
        attemptEndAt = attemptEndAt,
        accountNamespace = accountNamespace,
    )

    private fun createOutput(recording: Recording, format: RecordingOutputFormat): RecordingOutput {
        val safeName = recording.title.replace(Regex("[^A-Za-z0-9._ -]+"), "_").take(100).ifBlank { "Recording" }
        // Attempts use distinct destinations so a superseded worker can never delete a newer
        // worker's committed file while it unwinds.
        val fileName = "$safeName-r${recording.id}-${recording.startAt}-${id.toString().take(8)}.${format.extension}"
        discardStalePendingOutputs(recording)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, format.mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/${container.settings.settings.value.recordingsFolderName}")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = applicationContext.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Unable to create recording in MediaStore")
            checkpointOutput(recording, uri)
            val stream = try {
                applicationContext.contentResolver.openOutputStream(uri, "w")
                    ?: error("Unable to open recording output")
            } catch (error: Exception) {
                cleanupFailedOutputCreation(recording, uri, error)
            }
            RecordingOutput(
                uri = uri,
                stream = stream,
                publisher = {
                    check(
                        applicationContext.contentResolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                            null,
                            null,
                        ) == 1,
                    ) { "Unable to publish recording output" }
                },
                deleter = { deletePersistedOutput(uri.toString()) },
            )
        } else {
            val folder = recordingsFolder()
            check(folder.isDirectory || folder.mkdirs()) { "Unable to create the recordings folder" }
            val file = File(folder, fileName)
            val uri = file.toUri()
            checkpointOutput(recording, uri)
            val stream = try {
                FileOutputStream(file)
            } catch (error: Exception) {
                cleanupFailedOutputCreation(recording, uri, error)
            }
            RecordingOutput(
                uri = uri,
                stream = stream,
                publisher = {},
                deleter = { deletePersistedOutput(uri.toString()) },
            )
        }
    }

    private fun checkpointOutput(recording: Recording, uri: Uri) {
        if (container.database.attachRecordingOutput(recording.id, uri.toString(), accountNamespace)) return
        try {
            deletePersistedOutput(uri.toString())
        } catch (cleanup: Exception) {
            throw IllegalStateException("Recording attempt no longer owns its output", cleanup)
        }
        error("Recording attempt no longer owns its output")
    }

    private fun cleanupFailedOutputCreation(recording: Recording, uri: Uri, failure: Exception): Nothing {
        val cleanupFailure = try {
            deletePersistedOutput(uri.toString())
            check(container.database.clearRecordingOutputCheckpoint(recording.id, uri.toString(), accountNamespace)) {
                "Unable to clear failed recording output checkpoint"
            }
            null
        } catch (cleanup: Exception) {
            cleanup
        }
        cleanupFailure?.let(failure::addSuppressed)
        throw failure
    }

    private fun discardStalePendingOutputs(recording: Recording) {
        val removed = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                applicationContext.contentResolver.delete(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Video.Media.IS_PENDING}=1 AND ${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?",
                    arrayOf("%-r${recording.id}-${recording.startAt}-%"),
                )
            } else {
                val marker = "-r${recording.id}-${recording.startAt}-"
                recordingsFolder().listFiles().orEmpty().count { file ->
                    file.isFile && marker in file.name && file.delete()
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to clean stale pending recording output (${error.javaClass.simpleName})")
            0
        }
        if (removed > 0) Log.i(TAG, "Removed $removed stale pending recording output(s)")
    }

    private fun recordingsFolder(): File = File(
        checkNotNull(applicationContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)) {
            "External movies storage is unavailable"
        },
        container.settings.settings.value.recordingsFolderName,
    )

    private fun discardPersistedOutput(recording: Recording): kotlin.Result<Unit> = try {
        recording.pendingDestinationUri.takeIf(String::isNotBlank)?.let { destination ->
            deletePersistedOutput(destination)
            check(container.database.clearRecordingOutputCheckpoint(recording.id, destination, accountNamespace)) {
                "Recording output checkpoint changed during cleanup"
            }
        }
        discardStalePendingOutputs(recording)
        kotlin.Result.success(Unit)
    } catch (error: Exception) {
        kotlin.Result.failure(error)
    }

    private fun discardAttemptOutput(recordingId: Long, output: RecordingOutput) {
        output.discard()
        check(container.database.clearRecordingOutputCheckpoint(recordingId, output.uri.toString(), accountNamespace)) {
            "Recording output checkpoint changed during cleanup"
        }
    }

    private fun discardAttemptOrCheckpoint(
        recordingId: Long,
        output: RecordingOutput?,
        recording: Recording?,
    ) {
        when {
            output != null -> discardAttemptOutput(recordingId, output)
            recording?.pendingDestinationUri?.isNotBlank() == true ->
                discardPersistedOutput(recording).getOrThrow()
        }
    }

    private fun deletePersistedOutput(rawUri: String) {
        val uri = rawUri.toUri()
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val file = recordingOutputFile(uri)
            check(!file.exists() || file.delete()) { "Unable to delete recording output" }
            check(!file.exists()) { "Recording output still exists after deletion" }
        } else {
            applicationContext.contentResolver.delete(uri, null, null)
            check(!recordingOutputExists(rawUri)) { "Recording output still exists after deletion" }
        }
    }

    private fun recordingOutputExists(rawUri: String): Boolean {
        val uri = rawUri.toUri()
        return if (uri.scheme.equals("file", ignoreCase = true)) {
            recordingOutputFile(uri).isFile
        } else {
            val cursor = checkNotNull(
                applicationContext.contentResolver.query(
                    uri,
                    arrayOf(MediaStore.Video.Media._ID),
                    null,
                    null,
                    null,
                ),
            ) { "Unable to query recording output" }
            cursor.use { it.moveToFirst() }
        }
    }

    private fun publishPersistedOutput(rawUri: String) {
        val uri = rawUri.toUri()
        if (uri.scheme.equals("file", ignoreCase = true) || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val changed = applicationContext.contentResolver.update(
            uri,
            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
            null,
            null,
        )
        check(changed == 1 || recordingOutputPublished(rawUri)) {
            "Unable to publish recovered recording output"
        }
    }

    private fun recordingOutputPublished(rawUri: String): Boolean {
        val uri = rawUri.toUri()
        val cursor = checkNotNull(
            applicationContext.contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media.IS_PENDING),
                null,
                null,
                null,
            ),
        ) { "Unable to query recording publication state" }
        return cursor.use { row ->
            row.moveToFirst() && row.getInt(row.getColumnIndexOrThrow(MediaStore.Video.Media.IS_PENDING)) == 0
        }
    }

    private fun recordingOutputFile(uri: Uri): File {
        val root = recordingsFolder().canonicalFile
        val file = File(checkNotNull(uri.path) { "Recording file path is unavailable" }).canonicalFile
        val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separator
        check(file.path.startsWith(rootPrefix)) { "Recording file is outside the configured output folder" }
        return file
    }

    private fun foregroundInfo(recording: Recording, state: String): ForegroundInfo {
        val intent = Intent(applicationContext, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            applicationContext,
            recording.id.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(applicationContext, NotificationChannels.RECORDINGS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            // Android notifications outlive an in-app account switch. Keep this mandatory
            // device-level indicator free of the recording owner's private program title.
            .setContentTitle("Recording in progress")
            .setContentText(state)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
        val notificationId = (10_000 + recording.id).toInt()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private data class RecordingOutput(
        val uri: Uri,
        val stream: OutputStream,
        val publisher: () -> Unit,
        val deleter: () -> Unit,
    ) {
        private var state = State.OPEN

        fun seal() {
            if (state != State.OPEN) return
            stream.close()
            state = State.SEALED
        }

        fun publish() {
            if (state == State.PUBLISHED) return
            check(state != State.DISCARDED) { "Recording output was already discarded" }
            seal()
            publisher()
            state = State.PUBLISHED
        }

        fun discard() {
            if (state == State.DISCARDED || state == State.PUBLISHED) return
            try {
                seal()
            } catch (error: Exception) {
                Log.w(TAG, "Unable to close discarded recording output", error)
            }
            deleter()
            state = State.DISCARDED
        }

        private enum class State { OPEN, SEALED, PUBLISHED, DISCARDED }
    }

    companion object {
        const val KEY_RECORDING_ID = "recording_id"
        const val KEY_ACCOUNT_NAMESPACE = "account_namespace"
        const val TAG = "iptv-recording"
        fun workName(recordingId: Long) = "recording-$recordingId"
    }
}

internal fun recordingFailureMessage(error: Throwable): String =
    HttpClient.redact(error.message ?: error.javaClass.simpleName)

private fun buildFailureMessage(primary: String, cleanupError: Throwable?): String = buildString {
    append(primary)
    cleanupError?.let { append("; output cleanup failed: ").append(recordingFailureMessage(it)) }
}

private sealed interface RecordingStreamPlan {
    val outputFormat: RecordingOutputFormat

    data class Direct(override val outputFormat: RecordingOutputFormat) : RecordingStreamPlan

    data class Hls(
        val playlistUrl: String,
        val initialPlaylist: HlsParser.Playlist,
        override val outputFormat: RecordingOutputFormat,
        val captureDeadlineAt: Long,
    ) : RecordingStreamPlan
}

internal data class RecordingOutputFormat(val extension: String, val mimeType: String)

private data class SourceProbe(val contentType: String, val prefix: ByteArray)
private data class FetchedPlaylist(val text: String, val finalUrl: String)
private data class CaptureResult(
    val bytesWritten: Long,
    val sourceEnded: Boolean,
    val contentVerified: Boolean,
    val coverageSufficient: Boolean = true,
    val interrupted: Boolean = false,
)

private class CaptureEvidence {
    private val sink = java.io.ByteArrayOutputStream(CAPTURE_EVIDENCE_BYTES)

    fun accept(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (sink.size() >= CAPTURE_EVIDENCE_BYTES || length <= 0) return
        sink.write(bytes, offset, minOf(length, CAPTURE_EVIDENCE_BYTES - sink.size()))
    }

    fun bytes(): ByteArray = sink.toByteArray()
}

private class HlsWriteProgress(var bytesWritten: Long = 0L)

private object RecordingDeadlineReachedException : RuntimeException()
private class UnsupportedHlsRecordingException(message: String) : RuntimeException(message)

internal enum class RecordingCaptureDisposition { COMPLETE, PARTIAL, EMPTY_OUTPUT, STOPPED, CANCELLED, STALE }

internal fun recordingMayStart(status: RecordingStatus, runAttemptCount: Int): Boolean = when (status) {
    RecordingStatus.SCHEDULED -> true
    RecordingStatus.FAILED -> runAttemptCount > 0
    RecordingStatus.RECORDING,
    RecordingStatus.FINALIZING,
    RecordingStatus.COMPLETED,
    RecordingStatus.PARTIAL,
    RecordingStatus.CANCELLED -> false
}

internal fun recordingWindowElapsed(nowMillis: Long, endAtMillis: Long): Boolean = nowMillis >= endAtMillis

internal fun recordingForAttempt(recording: Recording, nowMillis: Long): Recording {
    val program = recording.program
    if (
        recording.playbackIntent != RecordingPlaybackIntent.LIVE ||
        program == null ||
        !recordingWindowElapsed(nowMillis, recording.endAt)
    ) {
        return recording
    }
    val window = scheduledRecordingWindow(
        intent = RecordingPlaybackIntent.PROGRAM_CATCHUP,
        program = program,
        nowMillis = nowMillis,
    )
    return recording.copy(
        playbackIntent = RecordingPlaybackIntent.PROGRAM_CATCHUP,
        startAt = window.startAt,
        endAt = window.endAt,
    )
}

internal fun recordingEndedBeforeWindow(nowMillis: Long, endAtMillis: Long): Boolean =
    nowMillis + RECORDING_END_TOLERANCE_MS < endAtMillis

internal fun recordingShouldRetry(runAttemptCount: Int, nowMillis: Long, endAtMillis: Long): Boolean =
    runAttemptCount < 2 && !recordingWindowElapsed(nowMillis, endAtMillis)

internal fun shouldPreserveRecordingOutput(currentStatus: RecordingStatus?): Boolean =
    currentStatus == RecordingStatus.FINALIZING ||
        currentStatus == RecordingStatus.COMPLETED ||
        currentStatus == RecordingStatus.PARTIAL

internal fun recordingStartedLate(
    captureStartedAt: Long,
    startAt: Long,
    endAt: Long,
    playbackIntent: RecordingPlaybackIntent,
): Boolean {
    if (playbackIntent == RecordingPlaybackIntent.PROGRAM_CATCHUP) return false
    val duration = (endAt - startAt).coerceAtLeast(0L)
    val tolerance = (duration / 20L).coerceIn(MIN_LATE_START_TOLERANCE_MS, MAX_LATE_START_TOLERANCE_MS)
    return captureStartedAt > startAt + tolerance
}

internal fun recordingCaptureDisposition(
    bytesWritten: Long,
    workerStopped: Boolean,
    currentStatus: RecordingStatus?,
    captureStartedLate: Boolean = false,
    sourceEndedBeforeWindow: Boolean = false,
    coverageSufficient: Boolean = true,
    captureInterrupted: Boolean = false,
): RecordingCaptureDisposition = when {
    currentStatus == RecordingStatus.CANCELLED -> RecordingCaptureDisposition.CANCELLED
    workerStopped -> RecordingCaptureDisposition.STOPPED
    currentStatus != RecordingStatus.RECORDING -> RecordingCaptureDisposition.STALE
    bytesWritten <= 0 -> RecordingCaptureDisposition.EMPTY_OUTPUT
    captureStartedLate || sourceEndedBeforeWindow || !coverageSufficient || captureInterrupted ->
        RecordingCaptureDisposition.PARTIAL
    else -> RecordingCaptureDisposition.COMPLETE
}

internal fun recordingMimeTypeIsHls(raw: String?): Boolean = when (raw.normalizedMimeType()) {
    "application/vnd.apple.mpegurl",
    "application/x-mpegurl",
    "audio/mpegurl",
    "audio/x-mpegurl" -> true
    else -> false
}

internal fun recordingLooksLikeHls(uri: String, contentType: String?, prefix: ByteArray): Boolean =
    recordingMimeTypeIsHls(UrlTools.playbackMimeType(uri)) ||
        recordingMimeTypeIsHls(contentType) ||
        recordingPrefixLooksLikeHls(prefix)

private fun recordingPrefixLooksLikeHls(prefix: ByteArray): Boolean = prefix
    .toString(Charsets.UTF_8)
    .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    .startsWith("#EXTM3U")

internal fun recordingDirectOutputFormat(uri: String, contentType: String?): RecordingOutputFormat {
    val mimeType = contentType.normalizedMimeType().ifBlank { UrlTools.playbackMimeType(uri).orEmpty().normalizedMimeType() }
    return when (mimeType) {
        "video/mp4" -> RecordingOutputFormat("mp4", "video/mp4")
        "video/x-matroska" -> RecordingOutputFormat("mkv", "video/x-matroska")
        "video/webm" -> RecordingOutputFormat("webm", "video/webm")
        "video/mpeg" -> RecordingOutputFormat("mpeg", "video/mpeg")
        "video/quicktime" -> RecordingOutputFormat("mov", "video/quicktime")
        "video/x-msvideo" -> RecordingOutputFormat("avi", "video/x-msvideo")
        "video/x-flv" -> RecordingOutputFormat("flv", "video/x-flv")
        "video/mp2t", "video/mpegts" -> RecordingOutputFormat("ts", "video/mp2t")
        else -> when (UrlTools.extension(uri)) {
            "mp4", "m4v" -> RecordingOutputFormat(UrlTools.extension(uri), "video/mp4")
            "mov" -> RecordingOutputFormat("mov", "video/quicktime")
            "avi" -> RecordingOutputFormat("avi", "video/x-msvideo")
            "flv" -> RecordingOutputFormat("flv", "video/x-flv")
            "mkv" -> RecordingOutputFormat("mkv", "video/x-matroska")
            "webm" -> RecordingOutputFormat("webm", "video/webm")
            "mpeg", "mpg" -> RecordingOutputFormat("mpeg", "video/mpeg")
            else -> RecordingOutputFormat("ts", "video/mp2t")
        }
    }
}

internal fun recordingHlsUsesFragmentedMp4(playlist: HlsParser.Playlist): Boolean =
    playlist.segments.any { segment ->
        segment.initMap != null || recordingResourceExtension(segment.uri) in FRAGMENTED_MP4_EXTENSIONS
    }

internal fun recordingHlsHasMixedContainers(playlist: HlsParser.Playlist): Boolean {
    var hasTransportStream = false
    var hasFragmentedMp4 = false
    playlist.segments.forEach { segment ->
        val extension = recordingResourceExtension(segment.uri)
        val isFragmentedMp4 = segment.initMap != null || extension in FRAGMENTED_MP4_EXTENSIONS
        if (isFragmentedMp4) hasFragmentedMp4 = true
        if (!isFragmentedMp4 || extension == "ts") hasTransportStream = true
    }
    return hasTransportStream && hasFragmentedMp4
}

internal fun recordingInitialHlsSegments(
    playlist: HlsParser.Playlist,
    playbackIntent: RecordingPlaybackIntent,
): List<HlsParser.Segment> = if (
    playbackIntent == RecordingPlaybackIntent.LIVE
) {
    playlist.segments.takeLast(1)
} else {
    playlist.segments
}

internal fun recordingHlsFinalSegmentGraceMillis(targetDurationSeconds: Int): Long =
    targetDurationSeconds.coerceIn(MIN_HLS_GRACE_SECONDS, MAX_HLS_GRACE_SECONDS) * 1_000L

internal fun recordingHlsPollDelayMillis(targetDurationSeconds: Int): Long =
    (targetDurationSeconds.coerceAtLeast(1) * 500L).coerceIn(MIN_HLS_POLL_MS, MAX_HLS_POLL_MS)

internal fun recordingHlsCoverageSufficient(
    coveredDurationMillis: Long,
    expectedDurationMillis: Long,
    playlistEnded: Boolean,
): Boolean {
    if (coveredDurationMillis <= 0L || expectedDurationMillis <= 0L) return false
    val ratio = coveredDurationMillis.toDouble() / expectedDurationMillis.toDouble()
    return ratio >= MIN_HLS_COVERAGE_RATIO || (playlistEnded && ratio >= MIN_ENDED_HLS_COVERAGE_RATIO)
}

internal fun recordingCapturedContentLooksMedia(
    format: RecordingOutputFormat,
    prefix: ByteArray,
    requireContainerSignature: Boolean = true,
): Boolean {
    if (prefix.isEmpty() || recordingPrefixLooksLikeMarkupOrJson(prefix)) return false
    return when (format.extension.lowercase()) {
        "ts" -> recordingPrefixHasTransportStreamSync(prefix)
        "mp4", "m4v" -> !requireContainerSignature || recordingPrefixHasMp4Box(prefix)
        else -> true
    }
}

private fun recordingUsefulPartial(
    bytesWritten: Long,
    format: RecordingOutputFormat,
    prefix: ByteArray,
    requireContainerSignature: Boolean,
): Boolean = bytesWritten >= MIN_USEFUL_PARTIAL_BYTES &&
    recordingCapturedContentLooksMedia(format, prefix, requireContainerSignature)

private fun recordingPrefixHasTransportStreamSync(prefix: ByteArray): Boolean {
    val searchEnd = minOf(prefix.size, 188)
    for (offset in 0 until searchEnd) {
        if (prefix[offset] != 0x47.toByte()) continue
        if (offset + 188 >= prefix.size || prefix[offset + 188] == 0x47.toByte()) return true
    }
    return false
}

private fun recordingPrefixHasMp4Box(prefix: ByteArray): Boolean {
    val text = prefix.take(minOf(prefix.size, 128)).toByteArray().toString(Charsets.ISO_8859_1)
    return MP4_BOX_TYPES.any(text::contains)
}

private fun recordingResourceExtension(uri: String): String = uri
    .substringBefore('#')
    .substringBefore('?')
    .substringAfterLast('/')
    .substringAfterLast('.', "")
    .lowercase()

private fun String?.normalizedMimeType(): String = this.orEmpty().substringBefore(';').trim().lowercase()

private fun InputStream.readPrefix(maxBytes: Int): ByteArray {
    val sink = java.io.ByteArrayOutputStream(minOf(maxBytes, MAX_NON_HLS_PROBE_BYTES))
    val buffer = ByteArray(minOf(DEFAULT_BUFFER_SIZE, maxBytes))
    while (sink.size() < maxBytes) {
        val count = read(buffer, 0, minOf(buffer.size, maxBytes - sink.size()))
        if (count < 0) break
        sink.write(buffer, 0, count)
        val bytes = sink.toByteArray()
        if (recordingPrefixLooksLikeHls(bytes) || sink.size() >= MAX_NON_HLS_PROBE_BYTES) break
    }
    return sink.toByteArray()
}

private fun InputStream.readLimitedText(maxBytes: Int): String {
    val sink = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        total += count
        check(total <= maxBytes) { "HLS playlist exceeded the supported size" }
        sink.write(buffer, 0, count)
    }
    return sink.toString(Charsets.UTF_8.name())
}

private const val RECORDING_END_TOLERANCE_MS = 1_500L
private const val MIN_LATE_START_TOLERANCE_MS = 5_000L
private const val MAX_LATE_START_TOLERANCE_MS = 30_000L
private const val SOURCE_PROBE_TIMEOUT_MS = 10_000L
private const val PLAYLIST_FETCH_TIMEOUT_MS = 20_000L
private const val SOURCE_PROBE_BYTES = 8 * 1024
private const val MAX_NON_HLS_PROBE_BYTES = 512
private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
private const val MAX_MASTER_PLAYLIST_DEPTH = 3
private const val CAPTURE_EVIDENCE_BYTES = 4 * 1024
private const val MIN_USEFUL_PARTIAL_BYTES = 188L
private const val MIN_HLS_GRACE_SECONDS = 2
private const val MAX_HLS_GRACE_SECONDS = 10
private const val MIN_HLS_POLL_MS = 500L
private const val MAX_HLS_POLL_MS = 3_000L
private const val MIN_HLS_COVERAGE_RATIO = 0.85
private const val MIN_ENDED_HLS_COVERAGE_RATIO = 0.75
private val FRAGMENTED_MP4_EXTENSIONS = setOf("m4s", "mp4", "m4v", "cmfv", "cmfa")
private val MP4_BOX_TYPES = setOf("ftyp", "styp", "moov", "moof")
