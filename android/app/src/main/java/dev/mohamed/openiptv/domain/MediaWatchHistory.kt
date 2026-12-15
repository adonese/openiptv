package dev.mohamed.openiptv.domain

/**
 * The latest known viewing of one exact provider edition. For a series, [mediaId] identifies
 * the episode that was played; this is not a series completion or episode-count estimate.
 */
data class MediaWatchHistory(
    val mediaId: String,
    val positionMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val playedAt: Long,
    val episode: Episode? = null,
    /** A provider may retire an episode without erasing its viewing history. */
    val available: Boolean = true,
)
