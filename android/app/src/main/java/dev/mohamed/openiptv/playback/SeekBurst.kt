package dev.mohamed.openiptv.playback

/**
 * A remote seek is presented immediately but committed only after the user finishes the burst.
 * Keeping this calculation pure makes it possible to prove that hundreds of repeated key events
 * do not require hundreds of player/network seeks.
 */
internal fun accumulatedSeekTargetMs(
    committedPositionMs: Long,
    pendingTargetMs: Long?,
    deltaMs: Long,
    durationMs: Long,
): Long {
    val anchor = (pendingTargetMs ?: committedPositionMs).coerceAtLeast(0L)
    val candidate = when {
        deltaMs > 0L && anchor > Long.MAX_VALUE - deltaMs -> Long.MAX_VALUE
        deltaMs < 0L && anchor < Long.MIN_VALUE - deltaMs -> Long.MIN_VALUE
        else -> anchor + deltaMs
    }
    return clampSeekTargetMs(candidate, durationMs)
}

internal fun clampSeekTargetMs(targetMs: Long, durationMs: Long): Long =
    if (durationMs > 0L) {
        targetMs.coerceIn(0L, durationMs)
    } else {
        targetMs.coerceAtLeast(0L)
    }

internal const val PLAYER_SEEK_BURST_IDLE_MS = 350L
