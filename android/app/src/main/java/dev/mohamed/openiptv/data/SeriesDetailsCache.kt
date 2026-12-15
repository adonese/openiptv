package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.provider.ProviderClient

/** Episode rows and the full-catalog receipt survive process death independently of UI state. */
internal data class CachedSeriesDetails(
    val details: SeriesDetails,
    val fetchedAt: Long?,
) {
    val complete: Boolean get() = fetchedAt != null

    // Completeness and current source authority are checked by the database.
    // Time alone cannot make a successfully fetched episode collection unusable.

    /** Still shown at once, then re-read in the background; see [seriesEpisodesRevalidationDue]. */
    fun revalidationDue(nowMs: Long): Boolean = seriesEpisodesRevalidationDue(fetchedAt, nowMs)
}

/** A show still airing can gain an episode after its list was cached. */
internal const val SERIES_EPISODES_REVALIDATE_AFTER_MS = 4 * 60 * 60 * 1_000L

/**
 * A complete list fetched [SERIES_EPISODES_REVALIDATE_AFTER_MS] or more ago, or apparently in the
 * future after a clock change, is re-read from the server's stored collection in the background.
 */
internal fun seriesEpisodesRevalidationDue(fetchedAt: Long?, nowMs: Long): Boolean =
    fetchedAt != null && (nowMs - fetchedAt) !in 0L until SERIES_EPISODES_REVALIDATE_AFTER_MS

/**
 * Which collection a network episode read asks for. Either read replaces the show's locally cached
 * list, and neither consults it: Details reads [CachedSeriesDetails] first and shows a complete list
 * without waiting for any request; only an old one is then re-read in the background.
 */
internal enum class SeriesEpisodeRead {
    /** The catalog server's stored collection, which already carries its TMDB episode metadata. */
    SERVER_COLLECTION,

    /**
     * `refresh=true`: the catalog server bypasses its stored collection and re-reads the IPTV
     * provider, which can take tens of seconds per show while that provider is slow or down. Only
     * an explicit user Refresh and the repair of a failed episode playback ask for it.
     */
    PROVIDER_REFRESH,
    ;

    companion object {
        fun of(forceRefresh: Boolean): SeriesEpisodeRead = if (forceRefresh) PROVIDER_REFRESH else SERVER_COLLECTION
    }
}

/** Fetches [entry]'s episodes with [read] and hands a found list to [replaceCache], which stores it. */
internal suspend inline fun ProviderClient.readSeriesDetails(
    entry: MediaEntry,
    read: SeriesEpisodeRead,
    replaceCache: (SeriesDetails) -> SeriesDetails,
): SeriesDetails? {
    val fetched = when (read) {
        SeriesEpisodeRead.SERVER_COLLECTION -> seriesDetails(entry)
        SeriesEpisodeRead.PROVIDER_REFRESH -> refreshSeriesDetails(entry)
    }
    return fetched?.let { replaceCache(it) }
}


/** A retained child identity binds the saved target to this exact provider edition, without a URL. */
internal data class SavedSeriesEpisodeTarget(
    val series: MediaEntry,
    val snapshot: PlaybackProgressSourceSnapshot,
    val activity: WatchProgress,
    val serverSeriesId: String,
    val serverProviderId: Long,
)

internal data class RecoveredSeriesEpisode(
    val cached: CachedSeriesDetails?,
    val materialized: Boolean,
)
