package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.data.PersonalizationBoundary
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal const val DISCOVERY_PREVIEW_RESOLUTION_CACHE_TTL_MS = 30_000L
internal const val DISCOVERY_PREVIEW_RESOLUTION_CACHE_SIZE = 16

/** Credential-free identity for a short-lived, in-memory resolved playback entry. */
internal data class DiscoveryPreviewPlaybackCacheKey(
    val mediaId: String,
    val providerId: Long,
    val providerConfigurationRevision: Long,
    val accountBoundary: PersonalizationBoundary? = null,
    val mediaWorkIdentity: ExactMediaWorkIdentity? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

/**
 * Small process-local cache for provider-resolved playback specs.
 *
 * Values can contain signed URLs or headers, so they are never persisted or logged. Provider id
 * and configuration revision are part of every lookup, preventing credentials from surviving a
 * provider edit. Expired entries are removed opportunistically.
 */
internal class DiscoveryPreviewPlaybackCache(
    private val ttlMs: Long = DISCOVERY_PREVIEW_RESOLUTION_CACHE_TTL_MS,
    private val maxEntries: Int = DISCOVERY_PREVIEW_RESOLUTION_CACHE_SIZE,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Cached(val spec: PlaybackSpec, val expiresAtMs: Long)

    private val entries = LinkedHashMap<DiscoveryPreviewPlaybackCacheKey, Cached>(maxEntries, 0.75f, true)

    init {
        require(ttlMs > 0L)
        require(maxEntries > 0)
    }

    suspend fun resolve(
        key: DiscoveryPreviewPlaybackCacheKey,
        resolver: suspend () -> PlaybackSpec,
    ): PlaybackSpec {
        get(key)?.let { return it }
        return resolver().also { put(key, it) }
    }

    @Synchronized
    private fun get(key: DiscoveryPreviewPlaybackCacheKey): PlaybackSpec? {
        val now = nowMs()
        prune(now)
        return entries[key]?.takeIf { it.expiresAtMs > now }?.spec
    }

    @Synchronized
    private fun put(key: DiscoveryPreviewPlaybackCacheKey, spec: PlaybackSpec) {
        val now = nowMs()
        prune(now)
        entries.remove(key)
        while (entries.size >= maxEntries) {
            val oldest = entries.entries.firstOrNull()?.key ?: break
            entries.remove(oldest)
        }
        val expiresAt = if (now > Long.MAX_VALUE - ttlMs) Long.MAX_VALUE else now + ttlMs
        entries[key] = Cached(spec, expiresAt)
    }

    private fun prune(now: Long) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAtMs <= now) iterator.remove()
        }
    }
}

/** Converts either a dedicated preview URL or normal provider playback into an isolated preview. */
internal suspend fun PreviewDescriptor.resolveDiscoveryPreview(
    resolveProviderPlayback: suspend (String) -> PlaybackSpec,
): PlaybackSpec {
    val base = if (source == PreviewSource.DEDICATED) {
        PlaybackSpec(
            mediaId = mediaId,
            title = title,
            uri = uri,
            headers = headers,
            isLive = isLive,
        )
    } else {
        resolveProviderPlayback(mediaId)
    }
    return base.copy(
        mediaId = "preview:$mediaId",
        title = title,
        startPositionMs = startPositionMs.coerceAtLeast(0L),
        resumeCheckpointMs = 0L,
        durableProgressAllowed = false,
        favorite = false,
        favoriteSupported = false,
        channelList = emptyList(),
        selectedChannelIndex = -1,
        episodeQueue = emptyList(),
        selectedEpisodeIndex = -1,
        videoObservationServerMediaId = base.videoObservationServerMediaId
            .takeIf { base.parentSeriesMediaId == null }.orEmpty(),
        parentSeriesMediaId = null,
        playbackAttempt = 0L,
        playbackAttemptStartedAt = 0L,
        recommendationOrigin = null,
        subtitleIdentity = null,
    )
}

/** Cancellable latest-token-wins resolver used between dwell completion and player creation. */
internal class DiscoveryPreviewResolutionSession(
    private val scope: CoroutineScope,
    private val resolveProviderPlayback: suspend (String) -> PlaybackSpec,
    private val onResolved: (Long, PreviewDescriptor, PlaybackSpec) -> Unit,
    private val onFailed: (Long, Throwable) -> Unit,
) {
    private var activeToken: Long? = null
    private var job: Job? = null

    fun start(token: Long, descriptor: PreviewDescriptor) {
        cancel()
        activeToken = token
        val launched = scope.launch {
            try {
                val spec = withTimeout(DISCOVERY_PREVIEW_RESOLUTION_TIMEOUT_MS) {
                    descriptor.resolveDiscoveryPreview(resolveProviderPlayback)
                }
                currentCoroutineContext().ensureActive()
                if (activeToken == token) onResolved(token, descriptor, spec)
            } catch (error: TimeoutCancellationException) {
                if (activeToken == token) onFailed(token, error)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (activeToken == token) onFailed(token, error)
            }
        }
        job = launched
        launched.invokeOnCompletion { if (job === launched) job = null }
    }

    fun cancel() {
        activeToken = null
        job?.cancel()
        job = null
    }
}
