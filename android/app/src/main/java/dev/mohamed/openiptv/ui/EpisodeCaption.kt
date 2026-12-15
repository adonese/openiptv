package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.domain.providerTitleForDisplay

/** The two lines of the player's top bar. */
internal data class PlayerHeading(val title: String, val subtitle: String)

/**
 * The player's top bar leads with the show: the series name, then the episode's code and its own
 * title ("S2 E4 · Hearts and Minds"), never the provider's filename-like episode name
 * ("FR - The Good Fight - S02E04"). Movies and channels keep their cleaned title.
 */
internal fun PlaybackSpec.playerHeading(): PlayerHeading {
    if (isLive) return PlayerHeading(parseProviderTitle(title).displayTitle, subtitle)
    val episode = episodeQueue.getOrNull(selectedEpisodeIndex)?.takeIf { it.id == mediaId }
    if (episode == null || seriesTitle.isBlank()) return PlayerHeading(providerTitleForDisplay(title), subtitle)
    val series = seriesDisplayTitle(seriesTitle)
    return PlayerHeading(series, episode.playerEpisodeLine(series))
}

/** The series name as the player shows it, without provider prefixes. */
internal fun seriesDisplayTitle(seriesTitle: String): String =
    parseProviderTitle(seriesTitle).displayTitle.ifBlank { providerTitleForDisplay(seriesTitle) }

/** "S2 E4 · Day 425": the episode's code and its own cleaned title, or just the code. */
internal fun Episode.playerEpisodeLine(seriesDisplayTitle: String): String {
    val code = buildList {
        when {
            seasonNumber == 0 -> add("Special")
            seasonNumber > 0 -> add("S$seasonNumber")
        }
        if (episodeNumber > 0) add("E$episodeNumber")
    }.joinToString(" ")
    val episodeTitle = detailsTitle(seriesDisplayTitle).takeUnless { it.equals(seriesDisplayTitle, ignoreCase = true) }.orEmpty()
    return listOf(code, episodeTitle).filter(String::isNotBlank).joinToString(" · ")
}

/**
 * Removes repeated filename context only when it agrees with the selected episode. Unknown
 * labels and mismatched episode numbers stay visible rather than being guessed into a title.
 * Provider prefixes are normalized by the caller's existing title-presentation pipeline.
 */
internal fun episodeContextLabel(
    seasonNumber: Int,
    episodeNumber: Int,
    displayTitle: String,
    seriesTitle: String? = null,
    compact: Boolean = true,
): String {
    val season = seasonNumber.coerceAtLeast(0)
    val episode = episodeNumber.coerceAtLeast(0)
    val context = if (compact) {
        "S${season.toString().padStart(2, '0')} E${episode.toString().padStart(2, '0')}"
    } else {
        "Season $season · Episode $episode"
    }
    val title = distinctEpisodeCaptionTitle(displayTitle, seriesTitle, season, episode)
    return if (title.isBlank()) context else "$context · $title"
}

/**
 * Details episode rows already sit under the series and season, so they show only the episode
 * number and the distinct episode name. Mismatched or unknown markers stay visible.
 */
internal fun episodeRowLabel(
    seasonNumber: Int,
    episodeNumber: Int,
    displayTitle: String,
    seriesTitle: String? = null,
): String {
    if (episodeNumber <= 0) return displayTitle
    val title = distinctEpisodeCaptionTitle(displayTitle, seriesTitle, seasonNumber.coerceAtLeast(0), episodeNumber)
    return if (title.isBlank()) "Episode $episodeNumber" else "E$episodeNumber · $title"
}

/** The provider title without the repeated series name and matching episode marker. */
internal fun distinctEpisodeTitle(
    seasonNumber: Int,
    episodeNumber: Int,
    displayTitle: String,
    seriesTitle: String? = null,
): String = distinctEpisodeCaptionTitle(displayTitle, seriesTitle, seasonNumber.coerceAtLeast(0), episodeNumber)

/**
 * True when a title only numbers the episode ("S01E05", "1x05", "Episode 5", "Ep. 5", "E05", "5",
 * "الحلقة 5"), whatever the number. Such a provider name carries no real title.
 */
internal fun String.isGenericEpisodeCode(): Boolean = genericEpisodeCodeRegex.matches(trimCaptionSeparators())

private val genericEpisodeCodeRegex = Regex(
    "^(?:S\\d{1,4}[\\s._-]*E\\d{1,5}|\\d{1,4}x\\d{1,5}|Season\\s*\\d{1,4}[\\s,._:-]*(?:Episode|Ep\\.?)\\s*\\d{1,5}|" +
        "(?:Episode|Ep\\.?|EP|E)\\s*\\d{1,5}|\\d{1,5}|" +
        "(?:الموسم\\s*[0-9٠-٩]{1,4}[\\s,._:-]*)?(?:ال)?حلق[ةه]\\s*(?:رقم\\s*)?[0-9٠-٩]{1,5})$",
    RegexOption.IGNORE_CASE,
)

private fun distinctEpisodeCaptionTitle(
    displayTitle: String,
    seriesTitle: String?,
    seasonNumber: Int,
    episodeNumber: Int,
): String {
    val title = displayTitle.trim()
    val series = seriesTitle?.trim().orEmpty()
    if (series.isNotEmpty() && title.foldedForSeriesMatch().equals(series.foldedForSeriesMatch(), ignoreCase = true)) return ""

    // A known series name alone is not enough to shorten a real episode title such as
    // "Dark Matter" in the series "Dark". Require a matching episode marker after it.
    // Providers often repeat the series as "Name (2011) (US) - S02E01 - Title"; short bracketed
    // qualifiers between the name and a matching marker are part of that repeated context.
    val withoutSeries = title.removeSeriesPrefix(series).let { remainder ->
        if (remainder == title) remainder else remainder.replace(leadingSeriesQualifiersRegex, "")
    }
    val candidate = if (withoutSeries != title && withoutSeries.matchingEpisodeMarker(seasonNumber, episodeNumber) != null) {
        withoutSeries
    } else title
    val marker = candidate.matchingEpisodeMarker(seasonNumber, episodeNumber) ?: return title
    var distinctTitle = candidate.substring(marker.range.last + 1).trimCaptionSeparators()
        .removeSeriesPrefix(series, requireDelimiter = true)
        .trimCaptionSeparators()
    distinctTitle = distinctTitle.replace(episodeFileExtensionRegex, "")
        .replace(episodeTechnicalSuffixRegex, "")
        .trimCaptionSeparators()
    // "S01E02 - Episode 2" names nothing beyond the number that the caption already shows.
    val repeatedMarker = distinctTitle.matchingEpisodeMarker(seasonNumber, episodeNumber)
    if (repeatedMarker != null && repeatedMarker.range.last == distinctTitle.lastIndex) return ""
    return distinctTitle
}

/**
 * Folds the Arabic letter forms providers spell interchangeably (أ إ آ ٱ → ا, ى → ي, ة → ه), so
 * "أم هارون - S01E01" still starts with the series "ام هارون". One character maps to one, so
 * positions in the folded text are positions in the original.
 */
private fun String.foldedForSeriesMatch(): String {
    val chars = CharArray(length)
    for (index in indices) {
        chars[index] = when (val char = this[index]) {
            'أ', 'إ', 'آ', 'ٱ' -> 'ا'
            'ى' -> 'ي'
            'ة' -> 'ه'
            else -> char
        }
    }
    return String(chars)
}

private fun String.removeSeriesPrefix(seriesTitle: String, requireDelimiter: Boolean = false): String {
    if (seriesTitle.isEmpty() || !foldedForSeriesMatch().startsWith(seriesTitle.foldedForSeriesMatch(), ignoreCase = true)) return this
    if (length == seriesTitle.length) return ""
    if (!this[seriesTitle.length].isCaptionSeparator()) return this
    val remainder = substring(seriesTitle.length)
    if (requireDelimiter && remainder.firstOrNull { !it.isWhitespace() }?.let { it in ".:_-·" } != true) return this
    return remainder.trimCaptionSeparators()
}

private fun String.matchingEpisodeMarker(season: Int, episode: Int): MatchResult? {
    val match = episodeCaptionMarkerRegex.find(this) ?: return null
    val numberedPair = when {
        match.groupValues[1].isNotEmpty() -> 1 to 2
        match.groupValues[3].isNotEmpty() -> 3 to 4
        match.groupValues[5].isNotEmpty() -> 5 to 6
        else -> null
    }
    return if (numberedPair != null) {
        match.takeIf {
            it.groupValues[numberedPair.first].toIntOrNull() == season &&
                it.groupValues[numberedPair.second].toIntOrNull() == episode
        }
    } else {
        match.takeIf { it.groupValues[7].toIntOrNull() == episode }
    }
}

private fun String.trimCaptionSeparators(): String = trim { it.isCaptionSeparator() }

private fun Char.isCaptionSeparator(): Boolean = isWhitespace() || this in ".:_-·"

// Shared patterns avoid compiling regexes for every card or recomposition.
private val episodeCaptionMarkerRegex = Regex(
    "^(?:S(\\d{1,3})[\\s._-]*E(\\d{1,4})|(\\d{1,3})x(\\d{1,4})|" +
        "Season\\s+(\\d{1,3})[\\s,._:-]*Episode\\s+(\\d{1,4})|Episode\\s+(\\d{1,4}))(?=$|[\\s._:·-])",
    RegexOption.IGNORE_CASE,
)
private val leadingSeriesQualifiersRegex = Regex("^(?:[\\(\\[][^()\\[\\]]{1,12}[\\)\\]][\\s._:·-]*)+")
private val episodeFileExtensionRegex = Regex("\\.(?:mkv|mp4|m4v|avi|ts)$", RegexOption.IGNORE_CASE)
private val episodeTechnicalSuffixRegex = Regex(
    "(?:(?:^|[\\s._-]+)\\[?(?:8K|4K|UHD|FHD|HD|SD|3840P|2160P|1080P|720P|HEVC|H265|H264|RAW)\\]?)+$",
    RegexOption.IGNORE_CASE,
)
