@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException

/** How long a load may keep failing without progress before playback reports the error. */
internal const val LOAD_RETRY_BUDGET_MS = 45_000L

/** The provider answers 458/511 while it still counts the connection just dropped; give it time to let go. */
internal const val CONNECTION_IN_USE_RETRY_BUDGET_MS = 10_000L

/**
 * Delay before retrying a failed playback load, [C.TIME_UNSET] to fail now, or null for Media3's
 * default. [failures] counts the load's failures since it last made progress, [failingForMs] since
 * the first of them.
 */
internal fun playbackLoadRetryDelayMs(
    responseCode: Int?,
    connectionDropped: Boolean,
    failures: Int,
    failingForMs: Long,
): Long? = when {
    // These do not heal on retry; failing at once lets the repair and error paths appear.
    responseCode == 401 || responseCode == 403 || responseCode == 404 || responseCode == 410 -> C.TIME_UNSET
    responseCode == 458 || responseCode == 511 ->
        if (failingForMs < CONNECTION_IN_USE_RETRY_BUDGET_MS) 1_000L else C.TIME_UNSET
    failingForMs >= LOAD_RETRY_BUDGET_MS -> C.TIME_UNSET
    responseCode != null && responseCode in 500..599 -> 500L shl (failures - 1).coerceIn(0, 3)
    connectionDropped -> if (failures <= 1) 0L else 500L
    else -> null
}

/**
 * Retries shaped for a provider that allows one connection and sometimes slows to a trickle. The
 * time a load has failed without progress, not the attempt count, decides when playback gives up.
 */
internal class PlaybackLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    private class FailureStreak(val startedAtMs: Long, val bytesLoaded: Long) {
        var failures = 0
    }

    private val streaks = HashMap<Long, FailureStreak>()

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val event = loadErrorInfo.loadEventInfo
        val (failures, failingForMs) = synchronized(streaks) {
            // Bytes read since the last failure mean the retry made progress, so a new streak starts.
            // Media3's errorCount cannot tell: a progressive load resets it only on the following error.
            val streak = streaks[event.loadTaskId]?.takeIf { event.bytesLoaded <= it.bytesLoaded }
                ?: FailureStreak(event.elapsedRealtimeMs, event.bytesLoaded).also { streaks[event.loadTaskId] = it }
            streak.failures++
            streak.failures to (event.elapsedRealtimeMs - streak.startedAtMs)
        }
        val error = loadErrorInfo.exception
        return playbackLoadRetryDelayMs(error.httpResponseCode(), error.isConnectionDrop(), failures, failingForMs)
            ?: super.getRetryDelayMsFor(loadErrorInfo)
    }

    // Only the time budget above ends retrying; Media3 would surface the error after three attempts.
    override fun getMinimumLoadableRetryCount(dataType: Int): Int = Int.MAX_VALUE

    override fun onLoadTaskConcluded(loadTaskId: Long) {
        synchronized(streaks) { streaks.remove(loadTaskId) }
    }
}

private fun IOException.httpResponseCode(): Int? =
    generateSequence<Throwable>(this) { it.cause }.take(8)
        .firstNotNullOfOrNull { (it as? HttpDataSource.InvalidResponseCodeException)?.responseCode }

/** A timeout or an open connection that broke, as opposed to a server that cannot be reached. */
private fun IOException.isConnectionDrop(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(8).any {
        it is SocketTimeoutException ||
            (it is SocketException && it !is ConnectException && it !is NoRouteToHostException)
    }
