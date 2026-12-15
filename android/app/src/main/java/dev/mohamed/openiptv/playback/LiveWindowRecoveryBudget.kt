package dev.mohamed.openiptv.playback

/** Bounds error-driven live-window resets, which the stalled-source watchdog cannot observe. */
internal class LiveWindowRecoveryBudget {
    private var attempts = 0
    private var playingSinceMs: Long? = null
    private var playingFromPositionMs: Long? = null
    private var previousPositionMs: Long? = null

    fun tryAcquire(): Boolean {
        if (attempts >= MAX_AUTOMATIC_RECOVERIES) return false
        attempts++
        resetProgress()
        return true
    }

    fun observePlayback(isPlaying: Boolean, positionMs: Long, nowMs: Long) {
        val previous = previousPositionMs
        if (!isPlaying || (previous != null && positionMs < previous)) resetProgress()
        previousPositionMs = positionMs
        if (!isPlaying) return
        val startedAt = playingSinceMs
        val startedPosition = playingFromPositionMs
        if (startedAt == null || startedPosition == null || nowMs < startedAt) {
            playingSinceMs = nowMs
            playingFromPositionMs = positionMs
        } else if (nowMs - startedAt >= STABLE_PLAYBACK_MS && positionMs - startedPosition >= STABLE_PROGRESS_MS) {
            // Match the existing stalled-stream recovery standard: state changes or a frozen
            // READY player do not count as success. A later genuine window loss can recover.
            attempts = 0
        }
    }

    fun reset() {
        attempts = 0
        resetProgress()
    }

    private fun resetProgress() {
        playingSinceMs = null
        playingFromPositionMs = null
        previousPositionMs = null
    }

    private companion object {
        const val MAX_AUTOMATIC_RECOVERIES = 3
        const val STABLE_PLAYBACK_MS = 30_000L
        const val STABLE_PROGRESS_MS = 25_000L
    }
}
