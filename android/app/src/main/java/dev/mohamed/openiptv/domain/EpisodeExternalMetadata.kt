package dev.mohamed.openiptv.domain

/**
 * Optional display facts that the catalog server adds to a provider episode, currently from TMDB:
 * a real title for code-only provider names, the air date, the language of each external text
 * field and sized still URLs. They travel in [Episode.metadata], so the cached episode snapshot
 * keeps them without a schema change. Xtream, M3U and older servers simply have none of them.
 * The provider `name`, `plot` and `image_url` stay in their own fields and are never rewritten.
 */
internal object EpisodeExternalMetadataKeys {
    const val TITLE = "openiptv:episode_external_title"
    const val TITLE_LANGUAGE = "openiptv:episode_external_title_language"
    const val AIR_DATE = "openiptv:episode_air_date"
    const val SOURCE = "openiptv:episode_external_source"
    const val LANGUAGE = "openiptv:episode_external_language"
    /** Comma-separated names of the displayed fields that came from [SOURCE]. */
    const val FIELDS = "openiptv:episode_external_fields"
    const val PLOT_LANGUAGE = "openiptv:episode_plot_language"
    const val MATCH_METHOD = "openiptv:episode_match_method"
    const val MATCH_CONFIDENCE = "openiptv:episode_match_confidence"
    const val STILL_W300 = "openiptv:episode_still_w300"
    const val STILL_W780 = "openiptv:episode_still_w780"
    const val STILL_ORIGINAL = "openiptv:episode_still_original"
}

internal const val TMDB_EPISODE_METADATA_SOURCE = "tmdb"

/** The external episode title, or blank. Use it only where the provider name has no real title. */
internal val Episode.externalTitle: String
    get() = metadata[EpisodeExternalMetadataKeys.TITLE].orEmpty()

/** The external air date as `YYYY-MM-DD`, or blank. */
internal val Episode.airDate: String
    get() = metadata[EpisodeExternalMetadataKeys.AIR_DATE].orEmpty()

/** BCP 47 language of the displayed plot when it came from an external source, or blank. */
internal val Episode.externalPlotLanguage: String
    get() = metadata[EpisodeExternalMetadataKeys.PLOT_LANGUAGE].orEmpty()

internal val Episode.externalMetadataSource: String
    get() = metadata[EpisodeExternalMetadataKeys.SOURCE].orEmpty()

internal fun Episode.externalStillUrl(size: EpisodeStillRendition): String =
    metadata[size.metadataKey].orEmpty()

/** TMDB still renditions the catalog server may list in `external_metadata.still_urls`. */
internal enum class EpisodeStillRendition(val tmdbSize: String, val metadataKey: String) {
    W300("w300", EpisodeExternalMetadataKeys.STILL_W300),
    W780("w780", EpisodeExternalMetadataKeys.STILL_W780),
    ORIGINAL("original", EpisodeExternalMetadataKeys.STILL_ORIGINAL),
}
