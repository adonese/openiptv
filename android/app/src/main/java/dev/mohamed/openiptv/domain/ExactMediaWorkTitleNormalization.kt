package dev.mohamed.openiptv.domain

import java.util.Locale

/**
 * Provider quality suffixes identify an offer, not its show. Keep this cleanup private to exact-work
 * matching so it never changes the displayed provider title or overrides server presentation facts.
 */
internal fun MediaEntry.exactWorkIdentityPresentation(presentation: MediaPresentation): MediaPresentation {
    if (serverExactWorkTitleKeys.any { !metadata[it].isNullOrBlank() }) return presentation

    var title = presentation.canonicalTitle
    var strippedQuality = false
    while (true) {
        val suffix = exactWorkBracketedSuffix.find(title) ?: break
        val token = suffix.groupValues[1].ifBlank { suffix.groupValues[2] }.trim().uppercase(Locale.ROOT)
        if (token !in exactWorkQualityTokens) break
        val remainder = title.removeRange(suffix.range).trimEnd()
        if (remainder.isBlank()) break
        title = remainder
        strippedQuality = true
    }
    if (!strippedQuality) return presentation

    // A bracketed quality can hide the release year from the visible-title parser. Preserve any
    // resolved server/listing year while extracting only a newly exposed, plausible title year.
    val yearSuffix = exactWorkYearSuffix.find(title)
    val exposedYear = yearSuffix?.let { match ->
        match.groupValues[1].ifBlank { match.groupValues[2] }.toIntOrNull()
    }?.takeIf { it in 1870..2200 }
    if (exposedYear != null) {
        val remainder = title.removeRange(requireNotNull(yearSuffix).range).trimEnd()
        if (remainder.isNotBlank()) title = remainder
    }

    return presentation.copy(canonicalTitle = title, year = presentation.year ?: exposedYear)
}

private val serverExactWorkTitleKeys = listOf(
    MEDIA_PRESENTATION_CANONICAL_TITLE, "presentation.canonical_title", "canonical_title",
    MEDIA_PRESENTATION_DISPLAY_TITLE, "presentation.display_title", "display_title",
)

// This controlled vocabulary matches the backend's trailing bracket quality decorations.
private val exactWorkQualityTokens = setOf(
    "8K", "4K", "UHD", "FHD", "HD", "HDR", "HDR10", "DV", "SD", "720P", "1080", "1080P", "2160P",
)
private val exactWorkBracketedSuffix = Regex("\\s*(?:\\[([^\\[\\]()]+)\\]|\\(([^\\[\\]()]+)\\))\\s*$")
private val exactWorkYearSuffix = Regex("\\s*(?:\\((\\d{4})\\)|\\[(\\d{4})\\])\\s*$")
