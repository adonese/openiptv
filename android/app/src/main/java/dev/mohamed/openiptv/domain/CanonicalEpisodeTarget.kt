package dev.mohamed.openiptv.domain

/** Canonical target facts, independent of the offer in which playback actually happened. */
data class CanonicalEpisodeTarget(
    val snapshot: PlaybackProgressSourceSnapshot,
    val serverMediaId: String,
    val serverSeriesId: String,
    val serverProviderId: Long,
    val exactWorkRevision: Long,
    val accountNamespace: String,
)
