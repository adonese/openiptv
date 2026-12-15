package dev.mohamed.openiptv.domain

/**
 * The catalog server's anime filler label for one episode (`filler` in the episode JSON): what the
 * episode is, whether the series' Skip filler switch may pass over it, and the series-wide number
 * fans use for it. It travels in [Episode.metadata] like the TMDB facts, so a cached episode list
 * keeps it. An episode without a trustworthy label has none of these keys.
 */
internal enum class EpisodeFillerKind { CANON, MIXED, FILLER, RECAP, ANIME_CANON }

internal object EpisodeFillerKeys {
    const val KIND = "openiptv:episode_filler_kind"
    /** "true" only for a FILLER or RECAP episode the sources agree on; absent otherwise. */
    const val SKIPPABLE = "openiptv:episode_filler_skippable"
    const val NUMBER = "openiptv:episode_filler_number"
}

internal val Episode.fillerKind: EpisodeFillerKind?
    get() = metadata[EpisodeFillerKeys.KIND]?.let { raw -> EpisodeFillerKind.entries.firstOrNull { it.name == raw } }

/** Skip filler passes over only an agreed FILLER or RECAP episode, never a kind on its own. */
internal val Episode.fillerSkippable: Boolean
    get() = metadata[EpisodeFillerKeys.SKIPPABLE] == "true" &&
        fillerKind.let { it == EpisodeFillerKind.FILLER || it == EpisodeFillerKind.RECAP }

/** The series-wide episode number the label belongs to ("Ep 54"), when the server gave one. */
internal val Episode.fillerNumber: Int?
    get() = metadata[EpisodeFillerKeys.NUMBER]?.toIntOrNull()?.takeIf { it > 0 }

/** True when the series' Skip filler switch, set to [skipFiller], passes over this episode. */
internal fun Episode.skippedByFillerSwitch(skipFiller: Boolean): Boolean = skipFiller && fillerSkippable

/**
 * The one rule for which queue position plays after [currentIndex] (Next, the credits card, its
 * countdown and the end of an episode): the very next one, or with [skipFiller] the next one the
 * switch does not pass over. Null at the end of the queue, including when only skippable
 * episodes are left. Mixed and unlabelled episodes are never passed over.
 */
internal fun nextEpisodeIndex(queue: List<Episode>, currentIndex: Int, skipFiller: Boolean): Int? {
    if (currentIndex < 0) return null
    return (currentIndex + 1 until queue.size).firstOrNull { !queue[it].skippedByFillerSwitch(skipFiller) }
}

/** A label comparison key: a re-read that adds, changes or drops a label is a changed list. */
internal fun episodeFillerSignature(metadata: Map<String, String>): String {
    val kind = metadata[EpisodeFillerKeys.KIND] ?: return ""
    return listOf(kind, metadata[EpisodeFillerKeys.SKIPPABLE].orEmpty(), metadata[EpisodeFillerKeys.NUMBER].orEmpty())
        .joinToString("|")
}
