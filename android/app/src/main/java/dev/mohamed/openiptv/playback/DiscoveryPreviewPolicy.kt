package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.isLiveOffAir
import java.net.URI
import java.util.Locale

internal const val DISCOVERY_PREVIEW_URL_METADATA = "preview_url"
// No provider resolution or player work begins until one focus token remains stable this long.
internal const val DISCOVERY_PREVIEW_DWELL_MS = 2_000L
internal const val DISCOVERY_PREVIEW_RESOLUTION_TIMEOUT_MS = 15_000L
internal const val DISCOVERY_PREVIEW_STARTUP_TIMEOUT_MS = 15_000L
// Starts at the first rendered frame, which is also the point at which audio becomes audible.
internal const val DISCOVERY_PREVIEW_WINDOW_MS = 60_000L
internal const val DISCOVERY_PREVIEW_RESUME_CONTEXT_MS = 5_000L
internal const val DISCOVERY_PREVIEW_END_GUARD_MS = DISCOVERY_PREVIEW_WINDOW_MS * 2
internal const val DISCOVERY_PREVIEW_DISCOVERY_FRACTION = 0.12
internal const val DISCOVERY_PREVIEW_DISCOVERY_MIN_START_MS = 30_000L
internal const val DISCOVERY_PREVIEW_MAX_WIDTH = 1_280
internal const val DISCOVERY_PREVIEW_MAX_HEIGHT = 720
internal const val DISCOVERY_PREVIEW_MAX_BITRATE = 4_000_000
internal const val DISCOVERY_PREVIEW_FAILURE_TTL_MS = 5 * 60_000L
internal const val DISCOVERY_PREVIEW_FAILURE_CACHE_SIZE = 32

internal enum class PreviewNetwork {
    OFFLINE,
    WIFI,
    OTHER,
}

internal fun PreviewMode.allowsPreview(network: PreviewNetwork): Boolean =
    when (this) {
        PreviewMode.OFF -> false
        PreviewMode.WIFI_ONLY -> network == PreviewNetwork.WIFI
        PreviewMode.ALWAYS -> network != PreviewNetwork.OFFLINE
    }

internal enum class PreviewSource {
    DEDICATED,
    LIVE,
    DISCOVERY_SAMPLE,
    RESUME_SAMPLE,
}

/**
 * A credential-bearing playback description which must never be logged verbatim.
 *
 * [toString] intentionally omits the URI and request headers. The key is suitable for a
 * short-lived, route-scoped negative cache; it contains no provider credentials.
 */
internal data class PreviewDescriptor(
    val key: String,
    val mediaId: String,
    val providerId: Long,
    val title: String,
    val uri: String,
    val headers: Map<String, String>,
    val isLive: Boolean,
    val startPositionMs: Long,
    val source: PreviewSource,
) {
    override fun toString(): String =
        "PreviewDescriptor(key=$key, mediaId=$mediaId, source=$source, startPositionMs=$startPositionMs)"
}

internal enum class PreviewBlockReason {
    NO_FOCUS,
    LOCKED,
    UNSUPPORTED_CONTENT,
    INVALID_PREVIEW_URL,
    NOT_IN_PROGRESS,
    MODE_OFF,
    OFFLINE,
    WIFI_REQUIRED,
    BACKGROUND,
    SURFACE_HIDDEN,
    RECENT_FAILURE,
    OFF_AIR,
}

internal sealed interface PreviewEligibility {
    data class Eligible(val descriptor: PreviewDescriptor) : PreviewEligibility
    data class Blocked(val mediaId: String?, val reason: PreviewBlockReason) : PreviewEligibility
}

internal fun discoveryPreviewEligibility(entry: MediaEntry?): PreviewEligibility {
    entry ?: return PreviewEligibility.Blocked(mediaId = null, reason = PreviewBlockReason.NO_FOCUS)
    if (entry.locked) return PreviewEligibility.Blocked(entry.id, PreviewBlockReason.LOCKED)

    val declaredPreview = entry.metadata[DISCOVERY_PREVIEW_URL_METADATA].orEmpty().trim()
    val directPreview = declaredPreview.takeIf(String::isNotBlank)?.takeIf(::isDirectPlayablePreviewUrl)
    if (directPreview != null) {
        return PreviewEligibility.Eligible(
            PreviewDescriptor(
                key = "${entry.id}:dedicated",
                mediaId = entry.id,
                providerId = entry.providerId,
                title = entry.name,
                uri = directPreview,
                headers = entry.headers,
                isLive = entry.isLive,
                startPositionMs = 0L,
                source = PreviewSource.DEDICATED,
            ),
        )
    }

    if (entry.type == ContentType.SERIES) {
        return PreviewEligibility.Blocked(
            entry.id,
            if (declaredPreview.isNotBlank()) PreviewBlockReason.INVALID_PREVIEW_URL else PreviewBlockReason.UNSUPPORTED_CONTENT,
        )
    }

    if (entry.type == ContentType.LIVE) {
        if (entry.isLiveOffAir()) return PreviewEligibility.Blocked(entry.id, PreviewBlockReason.OFF_AIR)
        return PreviewEligibility.Eligible(
            PreviewDescriptor(
                key = "${entry.id}:live",
                mediaId = entry.id,
                providerId = entry.providerId,
                title = entry.name,
                uri = "",
                headers = emptyMap(),
                isLive = true,
                startPositionMs = 0L,
                source = PreviewSource.LIVE,
            ),
        )
    }

    if (entry.type != ContentType.MOVIE && entry.type != ContentType.EPISODE) {
        return PreviewEligibility.Blocked(entry.id, PreviewBlockReason.UNSUPPORTED_CONTENT)
    }
    val durationMs = entry.durationMs?.takeIf { it > 0L }
    val resumePositionMs = entry.resumePositionMs
    if (resumePositionMs <= 0L) {
        return PreviewEligibility.Eligible(
            PreviewDescriptor(
                key = "${entry.id}:discovery:${durationMs ?: 0L}",
                mediaId = entry.id,
                providerId = entry.providerId,
                title = entry.name,
                uri = "",
                headers = emptyMap(),
                isLive = false,
                startPositionMs = durationMs?.let(::discoverySampleStartPosition) ?: 0L,
                source = PreviewSource.DISCOVERY_SAMPLE,
            ),
        )
    }
    if (durationMs != null && resumePositionMs >= durationMs) {
        return PreviewEligibility.Blocked(entry.id, PreviewBlockReason.NOT_IN_PROGRESS)
    }

    return PreviewEligibility.Eligible(
        PreviewDescriptor(
            key = "${entry.id}:resume:$resumePositionMs",
            mediaId = entry.id,
            providerId = entry.providerId,
            title = entry.name,
            uri = "",
            headers = emptyMap(),
            isLive = false,
            startPositionMs = discoveryResumePreviewStartPosition(resumePositionMs, durationMs),
            source = PreviewSource.RESUME_SAMPLE,
        ),
    )
}

internal fun discoveryResumePreviewStartPosition(
    resumePositionMs: Long,
    durationMs: Long?,
): Long {
    if (durationMs != null && durationMs - resumePositionMs <= DISCOVERY_PREVIEW_END_GUARD_MS) {
        // A near-finished resume point usually lands in credits. Use the representative discovery
        // sample so the in-card preview still shows useful program content.
        return discoverySampleStartPosition(durationMs)
    }
    return (resumePositionMs - DISCOVERY_PREVIEW_RESUME_CONTEXT_MS)
        .coerceAtLeast(0L)
        .let { position ->
            durationMs?.let { duration -> position.coerceAtMost((duration - 1L).coerceAtLeast(0L)) }
                ?: position
        }
}

internal fun discoverySampleStartPosition(durationMs: Long): Long {
    if (durationMs <= 0L) return 0L
    val ideal = maxOf(
        DISCOVERY_PREVIEW_DISCOVERY_MIN_START_MS,
        (durationMs.toDouble() * DISCOVERY_PREVIEW_DISCOVERY_FRACTION).toLong(),
    )
    val latestUsefulStart = (durationMs - DISCOVERY_PREVIEW_WINDOW_MS).coerceAtLeast(0L)
    return ideal.coerceAtMost(latestUsefulStart)
}

private fun isDirectPlayablePreviewUrl(raw: String): Boolean {
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (host.isBlank()) return false
    return host !in youtubeHosts && youtubeHosts.none { host.endsWith(".$it") }
}

private val youtubeHosts = setOf(
    "youtube.com",
    "youtube-nocookie.com",
    "youtu.be",
)

internal data class PreviewGate(
    val mode: PreviewMode,
    val network: PreviewNetwork,
    val foreground: Boolean,
    val surfaceVisible: Boolean = true,
) {
    fun blockReason(): PreviewBlockReason? = when {
        !foreground -> PreviewBlockReason.BACKGROUND
        !surfaceVisible -> PreviewBlockReason.SURFACE_HIDDEN
        mode == PreviewMode.OFF -> PreviewBlockReason.MODE_OFF
        network == PreviewNetwork.OFFLINE -> PreviewBlockReason.OFFLINE
        mode == PreviewMode.WIFI_ONLY && network != PreviewNetwork.WIFI -> PreviewBlockReason.WIFI_REQUIRED
        else -> null
    }
}

internal sealed interface DiscoveryPreviewState {
    data object Idle : DiscoveryPreviewState
    data class Blocked(val mediaId: String?, val reason: PreviewBlockReason) : DiscoveryPreviewState
    data class Dwelling(val token: Long, val descriptor: PreviewDescriptor) : DiscoveryPreviewState
    data class Loading(val token: Long, val descriptor: PreviewDescriptor) : DiscoveryPreviewState
    data class Playing(val token: Long, val descriptor: PreviewDescriptor) : DiscoveryPreviewState
    data class Finished(val descriptor: PreviewDescriptor) : DiscoveryPreviewState
    data class Failed(val descriptor: PreviewDescriptor, val kind: PreviewFailureKind) : DiscoveryPreviewState
}

internal enum class PreviewFailureKind {
    RESOLUTION,
    PLAYER_CREATION,
    PLAYBACK,
    STARTUP_TIMEOUT,
}

internal data class DiscoveryPreviewFailure(
    val mediaId: String,
    val descriptorKey: String,
    val kind: PreviewFailureKind,
    val cause: Throwable? = null,
) {
    override fun toString(): String =
        "DiscoveryPreviewFailure(mediaId=$mediaId, descriptorKey=$descriptorKey, kind=$kind, cause=${cause?.javaClass?.simpleName})"
}

/** Small route-local cache which prevents repeatedly fetching a broken preview while browsing. */
internal class PreviewFailureCache(
    private val ttlMs: Long = DISCOVERY_PREVIEW_FAILURE_TTL_MS,
    private val maxEntries: Int = DISCOVERY_PREVIEW_FAILURE_CACHE_SIZE,
) {
    init {
        require(ttlMs > 0L)
        require(maxEntries > 0)
    }

    private val expirations = LinkedHashMap<String, Long>()

    fun blocks(descriptorKey: String, nowMs: Long): Boolean {
        prune(nowMs)
        return expirations[descriptorKey]?.let { it > nowMs } == true
    }

    fun record(descriptorKey: String, nowMs: Long) {
        prune(nowMs)
        expirations.remove(descriptorKey)
        while (expirations.size >= maxEntries) {
            val oldest = expirations.entries.firstOrNull()?.key ?: break
            expirations.remove(oldest)
        }
        expirations[descriptorKey] = if (Long.MAX_VALUE - nowMs < ttlMs) Long.MAX_VALUE else nowMs + ttlMs
    }

    fun clear(descriptorKey: String) {
        expirations.remove(descriptorKey)
    }

    fun clear() {
        expirations.clear()
    }

    private fun prune(nowMs: Long) {
        val iterator = expirations.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= nowMs) iterator.remove()
        }
    }
}

internal sealed interface PreviewMachineCommand {
    data object Reset : PreviewMachineCommand
    data class ScheduleDwell(val token: Long, val descriptor: PreviewDescriptor) : PreviewMachineCommand
    data class Start(val token: Long, val descriptor: PreviewDescriptor) : PreviewMachineCommand
    data class ScheduleStartupTimeout(val token: Long) : PreviewMachineCommand
    data class ScheduleWindowStop(val token: Long) : PreviewMachineCommand
    data class ReportFailure(val failure: DiscoveryPreviewFailure) : PreviewMachineCommand
}

/** Pure, tokenized state machine. Stale dwell/player callbacks are deliberately ignored. */
internal class DiscoveryPreviewStateMachine(initialGate: PreviewGate) {
    var state: DiscoveryPreviewState = DiscoveryPreviewState.Idle
        private set

    private var gate = initialGate
    private var focused: PreviewEligibility = PreviewEligibility.Blocked(null, PreviewBlockReason.NO_FOCUS)
    private var generation = 0L

    fun focus(eligibility: PreviewEligibility): List<PreviewMachineCommand> {
        if (focused == eligibility && state !is DiscoveryPreviewState.Idle) return emptyList()
        focused = eligibility
        return resetAndPlan()
    }

    fun updateGate(updated: PreviewGate): List<PreviewMachineCommand> {
        if (gate == updated) return emptyList()
        gate = updated
        return resetAndPlan()
    }

    fun updateContext(updatedGate: PreviewGate, eligibility: PreviewEligibility): List<PreviewMachineCommand> {
        if (gate == updatedGate && focused == eligibility) return emptyList()
        gate = updatedGate
        focused = eligibility
        return resetAndPlan()
    }

    fun restart(eligibility: PreviewEligibility): List<PreviewMachineCommand> {
        focused = eligibility
        return resetAndPlan()
    }

    fun dwellElapsed(token: Long): List<PreviewMachineCommand> {
        val waiting = state as? DiscoveryPreviewState.Dwelling ?: return emptyList()
        if (waiting.token != token) return emptyList()
        state = DiscoveryPreviewState.Loading(token, waiting.descriptor)
        return listOf(PreviewMachineCommand.Start(token, waiting.descriptor))
    }

    fun acceptsResolvedPlayback(token: Long): Boolean =
        (state as? DiscoveryPreviewState.Loading)?.token == token

    fun playerCreated(token: Long): List<PreviewMachineCommand> {
        val loading = state as? DiscoveryPreviewState.Loading ?: return emptyList()
        if (loading.token != token) return emptyList()
        return listOf(PreviewMachineCommand.ScheduleStartupTimeout(token))
    }

    fun firstFrameRendered(token: Long): List<PreviewMachineCommand> {
        val loading = state as? DiscoveryPreviewState.Loading ?: return emptyList()
        if (loading.token != token) return emptyList()
        state = DiscoveryPreviewState.Playing(token, loading.descriptor)
        return listOf(PreviewMachineCommand.ScheduleWindowStop(token))
    }

    fun startupTimedOut(token: Long): List<PreviewMachineCommand> =
        failed(token, PreviewFailureKind.STARTUP_TIMEOUT, cause = null)

    fun failed(token: Long, kind: PreviewFailureKind, cause: Throwable?): List<PreviewMachineCommand> {
        val descriptor = when (val current = state) {
            is DiscoveryPreviewState.Loading -> current.takeIf { it.token == token }?.descriptor
            is DiscoveryPreviewState.Playing -> current.takeIf { it.token == token }?.descriptor
            else -> null
        } ?: return emptyList()
        state = DiscoveryPreviewState.Failed(descriptor, kind)
        return listOf(
            PreviewMachineCommand.Reset,
            PreviewMachineCommand.ReportFailure(
                DiscoveryPreviewFailure(
                    mediaId = descriptor.mediaId,
                    descriptorKey = descriptor.key,
                    kind = kind,
                    cause = cause,
                ),
            ),
        )
    }

    fun playbackEnded(token: Long): List<PreviewMachineCommand> = finish(token)

    fun windowElapsed(token: Long): List<PreviewMachineCommand> = finish(token)

    fun close(): List<PreviewMachineCommand> {
        focused = PreviewEligibility.Blocked(null, PreviewBlockReason.NO_FOCUS)
        generation += 1L
        state = DiscoveryPreviewState.Idle
        return listOf(PreviewMachineCommand.Reset)
    }

    private fun resetAndPlan(): List<PreviewMachineCommand> {
        generation += 1L
        val reset = PreviewMachineCommand.Reset
        val eligibility = focused
        if (eligibility is PreviewEligibility.Blocked) {
            state = DiscoveryPreviewState.Blocked(eligibility.mediaId, eligibility.reason)
            return listOf(reset)
        }
        eligibility as PreviewEligibility.Eligible
        val gateBlock = gate.blockReason()
        if (gateBlock != null) {
            state = DiscoveryPreviewState.Blocked(eligibility.descriptor.mediaId, gateBlock)
            return listOf(reset)
        }
        val token = generation
        state = DiscoveryPreviewState.Dwelling(token, eligibility.descriptor)
        return listOf(reset, PreviewMachineCommand.ScheduleDwell(token, eligibility.descriptor))
    }

    private fun finish(token: Long): List<PreviewMachineCommand> {
        val descriptor = when (val current = state) {
            is DiscoveryPreviewState.Loading -> current.takeIf { it.token == token }?.descriptor
            is DiscoveryPreviewState.Playing -> current.takeIf { it.token == token }?.descriptor
            else -> null
        } ?: return emptyList()
        state = DiscoveryPreviewState.Finished(descriptor)
        return listOf(PreviewMachineCommand.Reset)
    }
}

internal fun DiscoveryPreviewState.isAudibleTarget(token: Long): Boolean =
    this is DiscoveryPreviewState.Playing && this.token == token
