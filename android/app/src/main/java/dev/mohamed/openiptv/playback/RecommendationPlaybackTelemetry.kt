package dev.mohamed.openiptv.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.HttpTransportException
import dev.mohamed.openiptv.provider.ProviderException
import java.util.Locale

data class SafePlaybackFailure(
    val category: String,
    val code: String,
    val httpStatus: Int? = null,
)

sealed interface RecommendationPlaybackSignal {
    data class QualifiedPlay(val engagedMs: Long) : RecommendationPlaybackSignal

    data class Progress(
        val milestonePercent: Int,
        val positionMs: Long,
        val durationMs: Long,
        val engagedMs: Long,
    ) : RecommendationPlaybackSignal

    /** Cumulative watch time, periodically persisted even when position stays within a milestone. */
    data class Engagement(val positionMs: Long, val durationMs: Long, val engagedMs: Long) : RecommendationPlaybackSignal

    data class Completion(
        val positionMs: Long,
        val durationMs: Long,
        val engagedMs: Long,
    ) : RecommendationPlaybackSignal

    data class Failure(
        val failure: SafePlaybackFailure,
        /** Monotonic offset used only to order event_at; it is never serialized as engaged_ms. */
        val occurredAfterAttemptMs: Long = 0L,
    ) : RecommendationPlaybackSignal
}

/**
 * Measures recommendation engagement with a monotonic clock. Player position is sampled only for
 * bounded progress milestones, so seeking can never manufacture engaged watch time.
 */
internal class RecommendationPlaybackTelemetry(
    private val emit: (RecommendationPlaybackSignal) -> Unit,
    private val attemptStartedElapsedRealtimeMs: Long = 0L,
    private val qualifiedThresholdMs: Long = QUALIFIED_PLAY_ENGAGEMENT_MS,
    private val progressMinimumEngagementMs: Long = QUALIFIED_PLAY_ENGAGEMENT_MS,
) {
    private var playingSinceElapsedMs: Long? = null
    private var engagedMs = 0L
    private var lastCheckpointEngagedMs = 0L
    private var qualifiedEmitted = false
    private val emittedProgressMilestones = mutableSetOf<Int>()
    private var terminal = false
    private var externalHandoff = false
    private var closed = false

    fun onPlayingChanged(playing: Boolean, elapsedRealtimeMs: Long) {
        if (closed || terminal || externalHandoff) return
        accrueEngagement(elapsedRealtimeMs)
        playingSinceElapsedMs = if (playing) elapsedRealtimeMs.coerceAtLeast(0L) else null
        maybeEmitQualified()
    }

    fun observe(positionMs: Long, durationMs: Long, elapsedRealtimeMs: Long) {
        if (closed || terminal || externalHandoff) return
        accrueEngagement(elapsedRealtimeMs)
        maybeEmitQualified()
        maybeEmitProgress(positionMs, durationMs)
        checkpoint(positionMs, durationMs, force = false)
    }

    fun onEnded(positionMs: Long, durationMs: Long, elapsedRealtimeMs: Long, isVod: Boolean) {
        if (closed || terminal || externalHandoff) return
        if (isVod) observe(positionMs, durationMs, elapsedRealtimeMs) else accrueEngagement(elapsedRealtimeMs)
        playingSinceElapsedMs = null
        if (!isVod || durationMs <= 0L) {
            terminal = true
            return
        }
        val safeDuration = durationMs.coerceAtMost(MAX_RECOMMENDATION_PLAYBACK_MS)
        val safePosition = positionMs.coerceIn(0L, safeDuration)
        emit(RecommendationPlaybackSignal.Completion(safePosition, safeDuration, engagedMs))
        terminal = true
    }

    /**
     * The credits card, its countdown and the credits Next button hand off to the next episode
     * before the player reaches STATE_ENDED. This episode still finished.
     */
    fun onFinishedByNextEpisode(positionMs: Long, durationMs: Long, elapsedRealtimeMs: Long) =
        onEnded(positionMs, durationMs, elapsedRealtimeMs, isVod = true)

    fun onTerminalFailure(failure: SafePlaybackFailure, elapsedRealtimeMs: Long) {
        if (closed || terminal || externalHandoff) return
        accrueEngagement(elapsedRealtimeMs)
        playingSinceElapsedMs = null
        maybeEmitQualified()
        emit(
            RecommendationPlaybackSignal.Failure(
                failure = failure,
                occurredAfterAttemptMs = (elapsedRealtimeMs - attemptStartedElapsedRealtimeMs)
                    .coerceAtLeast(engagedMs)
                    .coerceAtMost(MAX_RECOMMENDATION_ENGAGED_MS),
            ),
        )
        terminal = true
    }

    fun onExternalHandoff(elapsedRealtimeMs: Long) {
        if (closed || terminal || externalHandoff) return
        accrueEngagement(elapsedRealtimeMs)
        playingSinceElapsedMs = null
        externalHandoff = true
    }

    fun close(positionMs: Long, durationMs: Long, elapsedRealtimeMs: Long) {
        if (closed) return
        if (!terminal && !externalHandoff) {
            observe(positionMs, durationMs, elapsedRealtimeMs)
            checkpoint(positionMs, durationMs, force = true)
            playingSinceElapsedMs = null
        }
        closed = true
    }

    private fun checkpoint(positionMs: Long, durationMs: Long, force: Boolean) {
        if (durationMs <= 0L || engagedMs < qualifiedThresholdMs || engagedMs <= lastCheckpointEngagedMs ||
            (!force && engagedMs - lastCheckpointEngagedMs < 60_000L)) return
        val duration = durationMs.coerceAtMost(MAX_RECOMMENDATION_PLAYBACK_MS)
        emit(RecommendationPlaybackSignal.Engagement(positionMs.coerceIn(0L, duration), duration, engagedMs))
        lastCheckpointEngagedMs = engagedMs
    }

    internal fun engagedForTest(): Long = engagedMs

    private fun accrueEngagement(elapsedRealtimeMs: Long) {
        val playingSince = playingSinceElapsedMs ?: return
        val now = elapsedRealtimeMs.coerceAtLeast(playingSince)
        engagedMs = (engagedMs + (now - playingSince)).coerceAtMost(MAX_RECOMMENDATION_ENGAGED_MS)
        playingSinceElapsedMs = now
    }

    private fun maybeEmitQualified() {
        if (qualifiedEmitted || engagedMs < qualifiedThresholdMs) return
        qualifiedEmitted = true
        // A fixed threshold keeps retry payloads identical while still proving meaningful play.
        emit(RecommendationPlaybackSignal.QualifiedPlay(qualifiedThresholdMs))
    }

    private fun maybeEmitProgress(positionMs: Long, durationMs: Long) {
        if (engagedMs < progressMinimumEngagementMs || durationMs <= 0L) return
        val safeDuration = durationMs.coerceAtMost(MAX_RECOMMENDATION_PLAYBACK_MS)
        val safePosition = positionMs.coerceIn(0L, safeDuration)
        val percent = (safePosition.toDouble() / safeDuration.toDouble() * 100.0).toInt()
        val reached = RECOMMENDATION_PROGRESS_MILESTONES.lastOrNull { it <= percent } ?: return
        if (reached in emittedProgressMilestones) return
        // A seek can cross several boundaries. Emit only the highest and retire lower boundaries,
        // preventing bursts and keeping the lifetime event count strictly bounded.
        RECOMMENDATION_PROGRESS_MILESTONES.filterTo(emittedProgressMilestones) { it <= reached }
        emit(RecommendationPlaybackSignal.Progress(reached, safePosition, safeDuration, engagedMs))
    }
}

internal fun classifyPlaybackFailure(error: PlaybackException): SafePlaybackFailure {
    val httpStatus = error.causeSequence()
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
        ?.responseCode
        ?.takeIf { it in 100..599 }
    return classifyPlaybackFailure(error.errorCode, error.errorCodeName, httpStatus)
}

internal fun classifyPlaybackFailure(
    errorCode: Int,
    errorCodeName: String,
    httpStatus: Int? = null,
): SafePlaybackFailure {
    val safeStatus = httpStatus?.takeIf { it in 100..599 }
    val category = when {
        safeStatus != null -> "http"
        errorCode == PlaybackException.ERROR_CODE_TIMEOUT -> "timeout"
        errorCode in 2001..2002 -> "network"
        errorCode in 2000..2999 -> "source"
        errorCode in 3000..3999 -> "container"
        errorCode in 4000..4999 -> "decoder"
        errorCode in 5000..5999 -> "output"
        errorCode in 6000..6999 -> "drm"
        else -> "player"
    }
    val code = errorCodeName
        .removePrefix("ERROR_CODE_")
        .lowercase(Locale.US)
        .replace(NON_IDENTIFIER_CHARACTER, "_")
        .trim('_')
        .take(64)
        .ifBlank { "unspecified" }
    return SafePlaybackFailure(category, code, safeStatus)
}

/** Returns null for unknown programming/configuration failures instead of leaking exception text. */
internal fun classifyPlaybackResolutionFailure(error: Throwable): SafePlaybackFailure? {
    val causes = error.causeSequence().toList()
    causes.filterIsInstance<HttpException>().firstOrNull()?.let { failure ->
        return SafePlaybackFailure("http", "resolution_http_status", failure.statusCode.takeIf { it in 100..599 })
    }
    causes.filterIsInstance<HttpTransportException>().firstOrNull()?.let { failure ->
        val category = if (failure.failureType.contains("timeout", ignoreCase = true)) "timeout" else "network"
        return SafePlaybackFailure(category, "resolution_transport")
    }
    if (causes.any { it is ProviderException }) {
        return SafePlaybackFailure("provider", "resolution_failed")
    }
    if (causes.any { it is IllegalStateException }) {
        return SafePlaybackFailure("unavailable", "resolution_unavailable")
    }
    return null
}

private fun Throwable.causeSequence(): Sequence<Throwable> = sequence {
    val visited = mutableSetOf<Throwable>()
    var next: Throwable? = this@causeSequence
    while (next != null && visited.add(next)) {
        yield(next)
        next = next.cause
    }
}

internal const val QUALIFIED_PLAY_ENGAGEMENT_MS = 30_000L
internal val RECOMMENDATION_PROGRESS_MILESTONES = listOf(25, 50, 75, 90)
private const val MAX_RECOMMENDATION_PLAYBACK_MS = 2_592_000_000L
private const val MAX_RECOMMENDATION_ENGAGED_MS = 604_800_000L
private val NON_IDENTIFIER_CHARACTER = Regex("[^a-z0-9._:~-]")
