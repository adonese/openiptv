package dev.mohamed.openiptv.playback

internal fun updatedResumeCheckpointFloorMs(
    currentFloorMs: Long,
    observedPositionMs: Long,
    explicitBackwardSeek: Boolean,
): Long = when {
    currentFloorMs <= 0L -> 0L
    explicitBackwardSeek && observedPositionMs < currentFloorMs -> 0L
    observedPositionMs >= currentFloorMs -> 0L
    else -> currentFloorMs
}

internal fun durableCheckpointPositionMs(
    observedPositionMs: Long,
    resumeCheckpointFloorMs: Long,
): Long = maxOf(observedPositionMs.coerceAtLeast(0L), resumeCheckpointFloorMs.coerceAtLeast(0L))

internal fun checkpointObservedPositionMs(
    playerPositionMs: Long,
    pendingExplicitSeekTargetMs: Long?,
): Long = (pendingExplicitSeekTargetMs ?: playerPositionMs).coerceAtLeast(0L)

internal fun shouldReleaseResumeFloorForSeek(
    explicitSeekMatched: Boolean,
    observedPositionMs: Long,
    resumeCheckpointFloorMs: Long,
): Boolean = explicitSeekMatched && observedPositionMs < resumeCheckpointFloorMs

internal const val SERVICE_PROGRESS_CHECKPOINT_INTERVAL_MS = 10_000L
