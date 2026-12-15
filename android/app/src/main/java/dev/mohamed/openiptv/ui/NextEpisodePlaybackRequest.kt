package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.PlaybackSpec

/** Next belongs to the playback attempt that requested it, including its account partition. */
internal data class NextEpisodePlaybackRequest(
    val mediaId: String,
    val playbackAttempt: Long,
    val playbackOpenRequestId: Long,
    val personalizationBoundary: PersonalizationBoundary,
)

internal fun AppUiState.matchesNextEpisodePlaybackRequest(
    request: NextEpisodePlaybackRequest,
    latestPlaybackOpenRequestId: Long,
    currentBoundary: PersonalizationBoundary,
): Boolean =
    route == AppRoute.Player &&
        request.playbackOpenRequestId == latestPlaybackOpenRequestId &&
        request.personalizationBoundary == currentBoundary &&
        currentPlayback?.let { current ->
            current.mediaId == request.mediaId &&
                current.playbackAttempt == request.playbackAttempt &&
                current.progressAccountNamespace == currentBoundary.namespace &&
                current.progressAccountEpoch == currentBoundary.epoch
        } == true

/** Resolution may outlive a newer selection, retry, or route/account change. */
internal suspend fun openNextEpisodeIfCurrent(
    resolve: suspend () -> PlaybackSpec,
    isCurrent: () -> Boolean,
    open: (PlaybackSpec) -> Unit,
): Boolean {
    if (!isCurrent()) return false
    val playback = resolve()
    if (!isCurrent()) return false
    open(playback)
    return true
}
