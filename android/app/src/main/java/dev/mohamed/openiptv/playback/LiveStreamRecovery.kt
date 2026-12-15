package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class LiveStreamRecoverySnapshot(
    val sessionKey: String,
    val catalogIsLive: Boolean,
    val correctedLiveCatalogHint: Boolean,
    val playbackState: Int,
    val playWhenReady: Boolean,
    val isPlaying: Boolean,
    val positionMs: Long = 0L,
    val playbackSuppressed: Boolean = false,
    val hasPlayerError: Boolean = false,
    val recoverableBufferStall: Boolean = false,
) {
    val isLiveStream: Boolean get() = catalogIsLive && !correctedLiveCatalogHint
    val canRecover: Boolean
        get() = isLiveStream && playWhenReady && !playbackSuppressed &&
            (!hasPlayerError || recoverableBufferStall) &&
            ((playbackState == Player.STATE_IDLE && recoverableBufferStall) ||
                playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY ||
                playbackState == Player.STATE_ENDED)
}

internal class LiveStreamRecoveryException : RuntimeException("Live playback could not recover")

/**
 * Reopen exhausted or stalled live sources without exceeding the device's buffer budget.
 * The service polls this in addition to delivering player events: a deadlocked buffer may
 * produce no new events, or oscillate between READY and BUFFERING without making progress.
 */
internal class LiveStreamRecovery(
    private val scope: CoroutineScope,
    private val snapshot: () -> LiveStreamRecoverySnapshot?,
    private val reconnect: (attempt: Int) -> Unit,
    private val nowMs: () -> Long,
    private val onExhausted: () -> Unit = {},
) {
    private var sessionKey: String? = null
    private var lastProgressPositionMs: Long? = null
    private var lastProgressAtMs: Long? = null
    private var playingSinceMs: Long? = null
    private var playingFromPositionMs: Long? = null
    private var attempts = 0
    private var exhausted = false
    private var pendingRetry: Job? = null

    fun onPlaybackChanged() {
        val current = snapshot()
        if (current == null || !current.isLiveStream) {
            reset()
            return
        }
        if (sessionKey != current.sessionKey) {
            reset()
            sessionKey = current.sessionKey
        }
        if (!current.canRecover) {
            cancelRetry()
            resetProgress()
            return
        }
        val now = nowMs()
        observeProgress(current, now)
        if (!needsRecovery(current, now)) {
            cancelRetry()
            return
        }
        if (exhausted || pendingRetry != null) return
        if (attempts >= RETRY_DELAYS_MS.size) {
            exhausted = true
            onExhausted()
            return
        }
        val delayMs = RETRY_DELAYS_MS[attempts]
        pendingRetry = scope.launch {
            delay(delayMs)
            pendingRetry = null
            // A pause, source/account change, manual retry, or recovered decoder can race the delay.
            val latest = snapshot()
            if (latest?.sessionKey != current.sessionKey || !latest.canRecover) return@launch
            val retryAt = nowMs()
            observeProgress(latest, retryAt)
            if (!needsRecovery(latest, retryAt)) return@launch
            attempts++
            resetProgress()
            reconnect(attempts)
        }
    }

    private fun observeProgress(current: LiveStreamRecoverySnapshot, now: Long) {
        val previousPosition = lastProgressPositionMs
        if (previousPosition == null || current.positionMs < previousPosition ||
            current.positionMs - previousPosition >= MIN_PROGRESS_MS
        ) {
            if (previousPosition != null && current.positionMs < previousPosition) {
                playingSinceMs = null
                playingFromPositionMs = null
            }
            lastProgressPositionMs = current.positionMs
            lastProgressAtMs = now
        }
        val startedAt = playingSinceMs
        val startedPosition = playingFromPositionMs
        // READY/isPlaying alone is not evidence of successful recovery. Require thirty seconds
        // of continuous playing state and substantial actual media-position advancement.
        if (startedAt != null && startedPosition != null && now - startedAt >= STABLE_PLAYBACK_MS &&
            current.positionMs - startedPosition >= STABLE_PROGRESS_MS
        ) attempts = 0
        if (current.isPlaying) {
            if (playingSinceMs == null) {
                playingSinceMs = now
                playingFromPositionMs = current.positionMs
            }
        } else {
            playingSinceMs = null
            playingFromPositionMs = null
        }
    }

    private fun needsRecovery(current: LiveStreamRecoverySnapshot, now: Long): Boolean =
        current.recoverableBufferStall || current.playbackState == Player.STATE_ENDED ||
            lastProgressAtMs?.let { now - it >= STALLED_PLAYBACK_MS } == true

    private fun cancelRetry() {
        pendingRetry?.cancel()
        pendingRetry = null
    }

    private fun resetProgress() {
        lastProgressPositionMs = null
        lastProgressAtMs = null
        playingSinceMs = null
        playingFromPositionMs = null
    }

    fun reset() {
        cancelRetry()
        resetProgress()
        sessionKey = null
        attempts = 0
        exhausted = false
    }

    internal companion object {
        const val STALLED_PLAYBACK_MS = 20_000L
        private const val MIN_PROGRESS_MS = 250L
        private const val STABLE_PLAYBACK_MS = 30_000L
        private const val STABLE_PROGRESS_MS = 25_000L
        private val RETRY_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)
    }
}
