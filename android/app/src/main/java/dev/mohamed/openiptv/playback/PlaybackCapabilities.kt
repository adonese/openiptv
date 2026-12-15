package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import dev.mohamed.openiptv.domain.PlaybackSpec

/** Runtime facts reported by the player for its current timeline window. */
internal data class PlaybackTimelineObservation(
    val hasTimeline: Boolean,
    val isLive: Boolean,
    val isDynamic: Boolean,
    val isSeekable: Boolean,
    val durationMs: Long?,
)

internal enum class PlaybackTimelineKind {
    UNKNOWN,
    STATIC,
    LIVE,
}

/**
 * Capabilities derived from the current timeline, rather than solely from catalog metadata.
 *
 * A seekable live or dynamic window is useful for in-session DVR controls, but its positions
 * are not stable identifiers and must not be restored in a later playback session. The catalog
 * live flag is retained only to report a correction; it never grants or denies a capability.
 */
internal data class PlaybackCapabilities(
    val timelineKind: PlaybackTimelineKind,
    val canSeekWithinSession: Boolean,
    val supportsDurableProgress: Boolean,
    val correctedLiveCatalogHint: Boolean,
)

internal fun PlaybackSpec.classifyPlaybackCapabilities(
    observation: PlaybackTimelineObservation,
): PlaybackCapabilities {
    if (!observation.hasTimeline) {
        return PlaybackCapabilities(
            timelineKind = PlaybackTimelineKind.UNKNOWN,
            canSeekWithinSession = false,
            supportsDurableProgress = false,
            correctedLiveCatalogHint = false,
        )
    }

    val isRollingTimeline = observation.isLive || observation.isDynamic
    val timelineKind = if (isRollingTimeline) PlaybackTimelineKind.LIVE else PlaybackTimelineKind.STATIC
    val hasFiniteDuration = observation.durationMs.isFinitePlaybackDuration()
    val supportsDurableProgress =
        !isRollingTimeline && observation.isSeekable && hasFiniteDuration

    return PlaybackCapabilities(
        timelineKind = timelineKind,
        canSeekWithinSession = observation.isSeekable,
        supportsDurableProgress = supportsDurableProgress,
        correctedLiveCatalogHint = isLive && supportsDurableProgress,
    )
}

internal fun Player.observePlaybackTimeline(spec: PlaybackSpec): PlaybackTimelineObservation {
    val currentItem = currentMediaItem
    val ownsCurrentTimeline = currentItem != null && spec.matchesPlaybackMediaItem(currentItem)
    val windowIndex = currentMediaItemIndex
    val hasConcreteWindow = ownsCurrentTimeline &&
        !currentTimeline.isEmpty &&
        windowIndex in 0 until currentTimeline.windowCount &&
        !currentTimeline.getWindow(windowIndex, Timeline.Window()).isPlaceholder
    return PlaybackTimelineObservation(
        hasTimeline = hasConcreteWindow,
        isLive = hasConcreteWindow && isCurrentMediaItemLive,
        isDynamic = hasConcreteWindow && isCurrentMediaItemDynamic,
        isSeekable = hasConcreteWindow &&
            isCurrentMediaItemSeekable &&
            isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM),
        durationMs = duration.takeIf { hasConcreteWindow && it != C.TIME_UNSET && it > 0L },
    )
}

private fun Long?.isFinitePlaybackDuration(): Boolean =
    this != null && this > 0L && this < Long.MAX_VALUE
