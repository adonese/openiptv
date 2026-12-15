package dev.mohamed.openiptv.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dev.mohamed.openiptv.BuildConfig
import dev.mohamed.openiptv.account.AccountAuthConfig
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.MANAGED_PROVIDER_HEADER
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.playback.PlaybackSessionSummary
import dev.mohamed.openiptv.playback.StreamTransferSample
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import dev.mohamed.openiptv.sync.StreamObservationSyncWorker
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class StreamObservationProtocolException : IllegalStateException("Invalid stream observation acknowledgement")

internal fun decodeStreamObservationAcknowledgement(raw: String, requested: List<String>): List<String> {
    val response = JSONObject(raw)
    if (response.getInt("schema_version") != 1) throw StreamObservationProtocolException()
    val array = response.getJSONArray("accepted_event_ids")
    val ids = (0 until array.length()).map { array.getString(it) }
    if (ids.size != requested.size || ids.toSet().size != ids.size || ids.toSet() != requested.toSet()) {
        throw StreamObservationProtocolException()
    }
    return ids
}

private val telemetryAppVersion = "${BuildConfig.VERSION_NAME.take(43)}+${BuildConfig.TELEMETRY_REVISION}"

// Both the service's compact media tag and the UI's summary carry these attempt clocks.
internal fun PlaybackSpec.telemetrySessionId(kind: String, installation: String): String {
    if (kind != "playback" || playbackAttempt <= 0L) return UUID.randomUUID().toString()
    val key = "$installation\u0000$mediaId\u0000$playbackAttempt\u0000$playbackAttemptStartedAt"
    return UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8)).toString()
}

/** Playback threads only enqueue bounded in-memory samples; database/network work uses IO. */
internal class StreamTelemetry(
    private val context: Context,
    private val repository: IptvRepository,
    private val identity: PersonalizationIdentityStore,
    private val access: () -> AccountCatalogAccess,
) {
    private val outbox = StreamObservationOutbox(context)
    private val sessionOutbox = StreamObservationOutbox(context, "playback_sessions.db")
    // An attempt's record so far, kept while the app is in the background; sent only if the process
    // ends before the attempt does (Fire OS ends cached processes, and then nothing reports).
    private val heldSessions = StreamObservationOutbox(context, "playback_sessions_held.db")
    private val sessionLock = Mutex()
    private val finishedSessionEvents = LinkedHashSet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<Pair<Source, StreamTransferSample>>(128, BufferOverflow.DROP_OLDEST)
    private val syncLock = Mutex()
    private val base = AccountAuthConfig.from(context).catalogBaseUrl
    private val workManager = WorkManager.getInstance(context)
    private var lastScheduledAt = 0L

    private class Source(val spec: PlaybackSpec, val boundary: PersonalizationBoundary, val kind: String, val network: String, val sessionId: String) {
        var providerId = "unknown"
        var providerName = ""
        var mediaId = spec.mediaId
        var contentType = if (spec.isLive) "LIVE" else "UNKNOWN"
        var loaded = false
    }

    init {
        // Held records found by a new process belong to attempts the old one never finished.
        scope.launch { promoteHeldPlaybackSessions() }
        scope.launch {
            for ((source, sample) in pending) {
                try {
                    if (repository.personalizationBoundary.value != source.boundary) continue
                    if (!validStreamObservationUrl(source.spec.uri) || !validStreamObservationUrl(sample.requestUrl) ||
                        sample.resolvedUrl.isNotEmpty() && !validStreamObservationUrl(sample.resolvedUrl)) continue
                    loadSource(source)
                    val payload = JSONObject()
                        .put("event_id", UUID.randomUUID().toString())
                        .put("session_id", source.sessionId)
                        .put("request_id", sample.requestId)
                        .put("installation_id", identity.installationId)
                        .put("provider_id", source.providerId)
                        .put("provider_name", source.providerName)
                        .put("media_id", source.mediaId.safeStreamObservationLabel(512))
                        .put("title", source.spec.title.safeStreamObservationLabel(2048))
                        .put("content_type", source.contentType)
                        .put("playback_kind", source.kind)
                        .put("network_type", source.network)
                        .put("request_kind", streamRequestKind(sample.requestUrl))
                        .put("stream_url", source.spec.uri)
                        .put("request_url", sample.requestUrl)
                        .put("resolved_url", sample.resolvedUrl)
                        .put("observed_at", sample.observedAt)
                        .put("duration_ms", sample.durationMs)
                        .put("ttfb_ms", sample.ttfbMs ?: JSONObject.NULL)
                        .put("bytes_read", sample.bytesRead)
                        .put("read_duration_us", sample.readDurationUs)
                        .put("http_status", sample.httpStatus)
                        .put("outcome", sample.outcome)
                        .put("error_code", sample.errorCode)
                        .put("app_version", telemetryAppVersion)
                    if (repository.personalizationBoundary.value != source.boundary) continue
                    outbox.enqueue(QueuedStreamObservation(payload.getString("event_id"), source.boundary.namespace, payload.toString()))
                    val now = System.currentTimeMillis()
                    if (now - lastScheduledAt >= 60_000) {
                        schedule(source.boundary.namespace)
                        lastScheduledAt = now
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Neither raw payloads nor exception messages may reach diagnostics.
                    Log.w("stream-observations", "Unable to queue stream observation")
                }
            }
        }
    }

    /** Catalog identity of the playing title; loaded once per source. */
    private suspend fun loadSource(source: Source) {
        if (source.loaded) return
        val lookupId = if (source.kind == "preview") source.spec.mediaId.removePrefix("preview:") else source.spec.mediaId
        val media = repository.database.mediaById(lookupId)
            ?: source.spec.parentSeriesMediaId?.let(repository.database::mediaById)
        val provider = media?.let { repository.database.provider(it.providerId) }
        val managedProviderId = provider?.takeIf { it.type == ProviderType.CATALOG_SERVER }?.let {
            repository.managedProviderConfiguration(it.id, source.boundary.namespace)
                ?.secrets?.customHeaders?.entries
                ?.firstOrNull { (name, _) -> name.equals(MANAGED_PROVIDER_HEADER, ignoreCase = true) }?.value
        }
        source.providerId = streamObservationProviderId(media, provider, identity.installationId, managedProviderId)
        source.providerName = provider?.name.orEmpty().safeStreamObservationLabel(512)
        source.mediaId = media?.takeIf { it.id == lookupId }?.metadata
            ?.get(CatalogServerProviderClient.METADATA_SERVER_ID) ?: lookupId
        source.contentType = when {
            source.spec.isLive -> "LIVE"
            source.spec.parentSeriesMediaId != null || source.spec.selectedEpisodeIndex >= 0 ||
                media?.type in setOf(ContentType.SERIES, ContentType.EPISODE) -> "EPISODE"
            media?.type == ContentType.MOVIE -> "MOVIE"
            else -> "UNKNOWN"
        }
        source.loaded = true
    }

    fun sink(spec: PlaybackSpec, kind: String): ((StreamTransferSample) -> Unit)? {
        val boundary = repository.personalizationBoundary.value
        if (!boundary.namespace.isAccountPersonalizationNamespace() ||
            spec.progressAccountNamespace.isNotEmpty() && spec.progressAccountNamespace != boundary.namespace ||
            spec.progressAccountEpoch >= 0 && spec.progressAccountEpoch != boundary.epoch) return null
        val source = Source(spec, boundary, kind, networkType(), spec.telemetrySessionId(kind, identity.installationId))
        return { sample -> pending.trySend(source to sample); Unit }
    }

    /**
     * Queues one attempt's time to picture and stalls; the catalog drops records from another account.
     * [held]: the attempt is still open and the app is going to the background. The record is kept
     * aside and replaced by the final one, or sent by the next process if this one ends first.
     */
    fun recordPlaybackSession(spec: PlaybackSpec, summary: PlaybackSessionSummary, held: Boolean = false) {
        val boundary = repository.personalizationBoundary.value
        if (!boundary.namespace.isAccountPersonalizationNamespace() ||
            spec.progressAccountNamespace.isNotEmpty() && spec.progressAccountNamespace != boundary.namespace ||
            spec.progressAccountEpoch >= 0 && spec.progressAccountEpoch != boundary.epoch) return
        // Only an attempt's own stable event ID lets its final record replace a held one.
        if (held && spec.playbackAttempt <= 0L) return
        val network = networkType()
        scope.launch {
            try {
                val source = Source(spec, boundary, "playback", network, spec.telemetrySessionId("playback", identity.installationId))
                loadSource(source)
                if (repository.personalizationBoundary.value != boundary) return@launch
                val eventId = if (spec.playbackAttempt > 0L) playbackSessionEventId(source.sessionId) else UUID.randomUUID().toString()
                val payload = playbackSessionPayload(
                    summary = summary,
                    eventId = eventId,
                    sessionId = source.sessionId,
                    installationId = identity.installationId,
                    mediaId = source.mediaId,
                    contentType = source.contentType,
                    networkType = network,
                    appVersion = telemetryAppVersion,
                )
                val queued = QueuedStreamObservation(eventId, boundary.namespace, payload.toString())
                sessionLock.withLock {
                    // The final record may be written first; a late held copy must not outlive it.
                    if (held && eventId in finishedSessionEvents) return@withLock
                    heldSessions.acknowledge(boundary.namespace, listOf(eventId))
                    if (held) {
                        heldSessions.enqueue(queued)
                    } else {
                        finishedSessionEvents += eventId
                        if (finishedSessionEvents.size > 64) finishedSessionEvents.remove(finishedSessionEvents.first())
                        sessionOutbox.enqueue(queued)
                        schedule(boundary.namespace)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Log.w("stream-observations", "Unable to queue playback session")
            }
        }
    }

    private suspend fun promoteHeldPlaybackSessions() {
        try {
            sessionLock.withLock {
                heldSessions.namespaces().forEach { namespace ->
                    while (true) {
                        val held = heldSessions.batch(namespace).takeIf { it.isNotEmpty() } ?: break
                        // A record the outbox already holds is the same event; drop the copy.
                        held.forEach { record -> runCatching { sessionOutbox.enqueue(record) } }
                        heldSessions.acknowledge(namespace, held.map { it.id })
                    }
                    schedule(namespace)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("stream-observations", "Unable to send held playback sessions")
        }
    }

    fun schedule(namespace: String) {
        if (!namespace.isAccountPersonalizationNamespace()) return
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val data = androidx.work.Data.Builder().putString(StreamObservationSyncWorker.KEY_NAMESPACE, namespace).build()
        val once = OneTimeWorkRequestBuilder<StreamObservationSyncWorker>()
            .setInputData(data).setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(StreamObservationSyncWorker.accountTag(namespace)).build()
        workManager.enqueueUniqueWork("stream-observations-$namespace", ExistingWorkPolicy.KEEP, once)
        val periodic = PeriodicWorkRequestBuilder<StreamObservationSyncWorker>(15, TimeUnit.MINUTES)
            .setInputData(data).setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(StreamObservationSyncWorker.accountTag(namespace)).build()
        workManager.enqueueUniquePeriodicWork("stream-observations-periodic-$namespace", ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    /** Returns false when another bounded pass is needed. Retry until acknowledged; isolate permanently rejected events. */
    suspend fun sync(namespace: String): Boolean = withContext(Dispatchers.IO) {
        syncLock.withLock {
            val observations = runCatching {
                StreamObservationUploader(
                    base, access(), { outbox.batch(it) }, outbox::acknowledge,
                    discard = { owner, ids ->
                        outbox.acknowledge(owner, ids)
                        Log.w("stream-observations", "Discarded rejected stream observation")
                    },
                ).drain(namespace)
            }
            // Sessions drain even when observations fail, so one stuck queue cannot hold back the other.
            val sessions = runCatching {
                StreamObservationUploader(
                    base, access(), { sessionOutbox.batch(it) }, sessionOutbox::acknowledge,
                    discard = { owner, ids ->
                        sessionOutbox.acknowledge(owner, ids)
                        Log.w("stream-observations", "Discarded rejected playback session")
                    },
                    path = "/v1/me/playback-sessions",
                    arrayKey = "sessions",
                ).drain(namespace)
            }
            observations.getOrThrow() and sessions.getOrThrow()
        }
    }

    private fun networkType(): String = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork ?: return@runCatching "offline"
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching "unknown"
        when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }.getOrDefault("unknown")
}

/** One event ID per attempt, so a record held in the background and the final one are the same event. */
internal fun playbackSessionEventId(sessionId: String): String =
    UUID.nameUUIDFromBytes("playback-session\u0000$sessionId".toByteArray(Charsets.UTF_8)).toString()

internal fun playbackSessionPayload(
    summary: PlaybackSessionSummary,
    eventId: String,
    sessionId: String,
    installationId: String,
    mediaId: String,
    contentType: String,
    networkType: String,
    appVersion: String,
): JSONObject = JSONObject()
    .put("event_id", eventId)
    .put("session_id", sessionId)
    .put("installation_id", installationId)
    .put("media_id", mediaId.safeStreamObservationLabel(512))
    .put("content_type", contentType)
    .put("start_kind", summary.startKind)
    .put("container", summary.container)
    .put("network_type", networkType)
    .put("outcome", summary.outcome)
    .put("error_code", summary.errorCode)
    .put("requested_at", summary.requestedAtMs)
    .put("ended_at", summary.endedAtMs)
    .put("prepare_ms", summary.prepareMs ?: JSONObject.NULL)
    .put("first_frame_ms", summary.firstFrameMs ?: JSONObject.NULL)
    .put("played_ms", summary.playedMs)
    .put("stall_count", summary.stallCount)
    .put("stall_ms", summary.stallMs)
    .put("longest_stall_ms", summary.longestStallMs)
    .put("seek_wait_count", summary.seekWaitCount)
    .put("seek_wait_ms", summary.seekWaitMs)
    .put("app_version", appVersion.safeStreamObservationLabel(64))

internal fun streamRequestKind(url: String): String =
    if (runCatching { URI(url).path.lowercase().let { it.endsWith(".m3u8") || it.endsWith(".mpd") || it.endsWith(".ism") } }.getOrDefault(false)) "manifest" else "media"

internal fun String.safeStreamObservationLabel(limit: Int): String {
    val clean = take(limit).map { if (it < ' ') ' ' else it }.joinToString("")
    val bytes = clean.toByteArray(Charsets.UTF_8)
    if (bytes.size <= limit) return clean
    var end = limit
    while (end > 0 && (bytes[end].toInt() and 0xc0) == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8)
}
