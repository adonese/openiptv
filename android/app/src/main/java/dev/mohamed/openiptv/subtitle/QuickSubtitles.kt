package dev.mohamed.openiptv.subtitle

import kotlin.math.abs

/**
 * The subtitle the player offers for one language without asking the viewer to search: the best
 * file for this exact movie or episode, or none. Stricter than the manual list, because a wrong
 * episode or a namesake film is worse than no offer.
 */
internal fun quickSubtitleCandidate(
    identity: SubtitleMediaIdentity,
    results: List<SubtitleSearchResult>,
    languageCode: String,
): SubtitleSearchResult? {
    val wantedLanguage = primarySubtitleLanguage(languageCode)
    if (wantedLanguage.isBlank()) return null
    val wantedTitle = identity.title.normalizedSubtitleText()
    val scopedById = identity.imdbId.matches(Regex("(?:tt)?[0-9]+")) || identity.tmdbId != null
    fun titleMatches(raw: String): Boolean {
        val title = raw.normalizedSubtitleText()
        return title.isNotBlank() && (title == wantedTitle || title.contains(wantedTitle) || wantedTitle.contains(title))
    }
    val candidates = results.filter { result ->
        result.fileId > 0L && primarySubtitleLanguage(result.language) == wantedLanguage && when (identity.type) {
            SubtitleMediaType.EPISODE -> identity.seasonNumber != null && identity.episodeNumber != null &&
                result.featureType == SubtitleMediaType.EPISODE &&
                result.seasonNumber == identity.seasonNumber && result.episodeNumber == identity.episodeNumber &&
                when {
                    result.parentTitle.isNotBlank() -> result.parentTitle.normalizedSubtitleText() == wantedTitle
                    result.featureTitle.isNotBlank() && titleMatches(result.featureTitle) -> true
                    else -> scopedById
                }
            SubtitleMediaType.MOVIE -> result.featureType != SubtitleMediaType.EPISODE &&
                (scopedById || titleMatches(result.featureTitle)) &&
                (identity.year == null || result.featureYear == null || abs(identity.year - result.featureYear) <= 1)
        }
    }
    return candidates.maxWithOrNull(
        compareBy<SubtitleSearchResult> {
            // Most viewers want plain dialogue subtitles; SDH stays available through search.
            SubtitleResultRanker.score(it, identity, listOf(languageCode)) + if (it.hearingImpaired) 0.0 else 10.0
        }.thenBy { it.downloadCount }.thenByDescending { it.fileId },
    )
}
