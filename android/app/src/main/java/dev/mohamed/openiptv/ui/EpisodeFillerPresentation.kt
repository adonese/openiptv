package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeFillerKind
import dev.mohamed.openiptv.domain.fillerKind
import dev.mohamed.openiptv.domain.fillerSkippable

/** An episode row's filler badge: Filler, Mixed or Recap. Canon and anime canon have none. */
internal fun Episode.fillerBadgeLabel(): String? = when (fillerKind) {
    EpisodeFillerKind.FILLER -> "Filler"
    EpisodeFillerKind.MIXED -> "Mixed"
    EpisodeFillerKind.RECAP -> "Recap"
    EpisodeFillerKind.CANON, EpisodeFillerKind.ANIME_CANON, null -> null
}

/**
 * The line under Details' Skip filler switch, "Skips 88 filler and recap episodes", or null when
 * no episode of this copy is skippable and the switch is not offered.
 */
internal fun skipFillerSummary(episodes: Collection<Episode>): String? {
    val skippable = episodes.filter(Episode::fillerSkippable)
    if (skippable.isEmpty()) return null
    val recaps = skippable.count { it.fillerKind == EpisodeFillerKind.RECAP }
    val what = when {
        recaps == 0 -> "filler"
        recaps == skippable.size -> "recap"
        else -> "filler and recap"
    }
    return "Skips ${skippable.size} $what ${if (skippable.size == 1) "episode" else "episodes"}"
}

/** What the credits card says it passes over on the way to the next episode: "Skipping 3 filler". */
internal fun fillerSkipNote(skipped: List<Episode>): String? {
    if (skipped.isEmpty()) return null
    val recapsOnly = skipped.all { it.fillerKind == EpisodeFillerKind.RECAP }
    val what = when {
        !recapsOnly -> "filler"
        skipped.size == 1 -> "recap"
        else -> "recaps"
    }
    return "Skipping ${skipped.size} $what"
}
