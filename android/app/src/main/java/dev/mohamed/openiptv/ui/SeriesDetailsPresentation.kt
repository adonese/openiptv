package dev.mohamed.openiptv.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeStillRendition
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.airDate
import dev.mohamed.openiptv.domain.externalPlotLanguage
import dev.mohamed.openiptv.domain.externalStillUrl
import dev.mohamed.openiptv.domain.externalTitle
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import dev.mohamed.openiptv.domain.providerTitleForDisplay
import dev.mohamed.openiptv.domain.videoQualityBadgeLabel
import java.net.URI
import java.util.Locale

/*
 * Presentation rules for the TV series Details split view. They are pure functions so the JVM
 * tests can pin the title rule, season ranges, language tag and still sizes without a device.
 */

/** Seasons longer than this are split into range items (1–30, 31–60, …) in the season list. */
internal const val SERIES_DETAILS_RANGE_SIZE = 30

internal data class SeasonRange(
    val season: Int,
    val index: Int,
    /** Position of the first episode within the season's ordered list. */
    val start: Int,
    /** Position after the last episode within the season's ordered list. */
    val endExclusive: Int,
    val label: String,
) {
    val railKey: String get() = seriesDetailsRangeKey(season, index)
    operator fun contains(position: Int): Boolean = position in start until endExclusive
}

internal fun seriesDetailsSeasonKey(season: Int): String = "season:$season"
internal fun seriesDetailsRangeKey(season: Int, index: Int): String = "range:$season:$index"

internal fun seriesDetailsSeasonLabel(season: Int): String = if (season == 0) "Specials" else "Season $season"

internal sealed interface SeasonRailItem {
    val key: String
    val season: Int

    data class Season(override val season: Int) : SeasonRailItem {
        override val key: String get() = seriesDetailsSeasonKey(season)
    }

    data class Range(val range: SeasonRange) : SeasonRailItem {
        override val key: String get() = range.railKey
        override val season: Int get() = range.season
    }
}

/**
 * The season list: every season, with the displayed season's ranges under it. A series whose
 * only season is confirmed does not list that season; its ranges, when it has any, make up the
 * whole list, and a short single season has no list at all. [seasonsConfirmed] is false while a
 * partial list (a feed's cached episodes) may still gain seasons, so the list does not appear
 * only once the full one arrives.
 */
internal fun seriesDetailsRailItems(
    seasons: List<Int>,
    displayedSeason: Int?,
    ranges: List<SeasonRange>,
    seasonsConfirmed: Boolean = true,
): List<SeasonRailItem> {
    if (seasons.isEmpty()) return emptyList()
    if (seasons.size == 1 && seasonsConfirmed) return ranges.map(SeasonRailItem::Range)
    return buildList {
        seasons.forEach { season ->
            add(SeasonRailItem.Season(season))
            if (season == displayedSeason) ranges.forEach { add(SeasonRailItem.Range(it)) }
        }
    }
}

/**
 * Positional ranges keep a long season navigable even when providers number it absolutely or
 * leave gaps. Labels use the episodes' own numbers when they increase, else their positions.
 */
internal fun seasonRanges(
    season: Int,
    episodes: List<Episode>,
    size: Int = SERIES_DETAILS_RANGE_SIZE,
): List<SeasonRange> {
    if (size <= 0 || episodes.size <= size) return emptyList()
    return (episodes.indices step size).mapIndexed { index, start ->
        val end = minOf(start + size, episodes.size)
        val first = episodes[start].episodeNumber
        val last = episodes[end - 1].episodeNumber
        val (low, high) = if (first > 0 && last >= first) first to last else start + 1 to end
        val label = if (low == high) "$low" else "$low–$high"
        SeasonRange(season, index, start, end, label)
    }
}

/**
 * Where Right from a season lands: the series' next-up episode when it is in this list, else
 * the list's own resumable episode, else the first unwatched episode after the last watched one,
 * else the first unwatched one, else the first.
 */
internal fun seriesDetailsNextUpIndex(episodes: List<Episode>, preferredEpisodeId: String?): Int {
    if (episodes.isEmpty()) return -1
    preferredEpisodeId?.let { id -> episodes.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { return it } }
    episodes.indexOfFirst(Episode::hasMeaningfulResumePosition).takeIf { it >= 0 }?.let { return it }
    val lastWatched = episodes.indexOfLast(Episode::isWatched)
    if (lastWatched >= 0) {
        (lastWatched + 1 until episodes.size).firstOrNull { !episodes[it].isWatched() }?.let { return it }
    }
    return episodes.indexOfFirst { !it.isWatched() }.takeIf { it >= 0 } ?: 0
}

/**
 * The episode's own title for Details. A provider name that is only a code ("S01E05",
 * "Episode 5", "الحلقة 5") yields to the catalog's external title; any other provider name is
 * kept. Blank means nothing names the episode beyond its number.
 */
internal fun Episode.detailsTitle(seriesTitle: String? = null): String {
    val provider = providerTitleForDisplay(name)
    val own = if (episodeNumber > 0) {
        distinctEpisodeTitle(seasonNumber, episodeNumber, provider, seriesTitle)
    } else provider.trim()
    if (own.isNotBlank() && !own.isGenericEpisodeCode()) return own
    return externalTitle.trim().takeIf { it.isNotBlank() && !it.isGenericEpisodeCode() } ?: own
}

/** "S2 · E5", "Specials · E3" or "Season 2": the code shown above the focused episode's title. */
internal fun Episode.detailsCode(): String = buildList {
    add(if (seasonNumber == 0) "Specials" else if (seasonNumber > 0) "S$seasonNumber" else null)
    if (episodeNumber > 0) add("E$episodeNumber")
}.filterNotNull().joinToString(" · ")

/**
 * How long the episode runs, or how much of it is left once it has been started: "46 min",
 * "45 min left", or "In progress" when a started episode's length is unknown.
 */
internal fun Episode.detailsTimeLabel(): String? {
    if (hasMeaningfulResumePosition()) {
        val progress = watchProgress?.takeUnless { it.removed }
        val duration = progress?.durationMs?.takeIf { it > 0L } ?: durationMs?.takeIf { it > 0L }
            ?: return "In progress"
        val position = progress?.positionMs ?: resumePositionMs
        return timeLeftLabel(duration - position)
    }
    return durationMs?.takeIf { it > 0L }?.let { "${(it / 60_000).coerceAtLeast(1)} min" }
}

/** The episode's quality badge, only when it differs from the one the series header shows. */
internal fun Episode.detailsQualityLabel(seriesQuality: String?): String? =
    videoQualityBadgeLabel()?.takeIf { it != seriesQuality }

/** A row's facts: time, then a quality that differs from the series. Air dates stay in About. */
internal fun Episode.detailsRowFacts(seriesQuality: String?): String =
    listOfNotNull(detailsTimeLabel(), detailsQualityLabel(seriesQuality)).joinToString(" · ")

/** Year and genres for the series header; blank when none is known. The rating stays in About. */
internal fun MediaEntry.seriesFactsLine(): String = listOfNotNull(
    year?.toString(),
    displayGenres(genre).takeIf(String::isNotBlank),
).joinToString(" · ")

/** The focused episode's label beside the viewer: code, duration and air date. */
internal fun Episode.detailsInfoLabel(): String = listOfNotNull(
    detailsCode().takeIf(String::isNotBlank),
    durationMs?.takeIf { it > 0L }?.let { "${(it / 60_000).coerceAtLeast(1)} min" },
    formatEpisodeAirDate(airDate)?.let { "Aired $it" },
).joinToString(" · ")

/**
 * The episode About dialog's labelled facts: runtime, air date and the picture (quality and
 * size). The frame rate and watch progress are left out; the row and Resume already say how far.
 */
internal fun Episode.episodeAboutFacts(): List<Pair<String, String>> = buildList {
    durationMs?.takeIf { it > 0L }?.let { add("Runtime" to formatDuration(it)) }
    formatEpisodeAirDate(airDate)?.let { add("Aired" to it) }
    mediaTechnicalInfo()?.let { info ->
        listOfNotNull(info.qualityDetailLabel, info.fileSizeLabel).takeIf(List<String>::isNotEmpty)
            ?.let { add("Video" to it.joinToString(" · ")) }
    }
}

/** The action whose name the line under the Details action row shows while it has focus. */
internal enum class DetailsActionCaption { StartOver, MyList, Rate, More }

/**
 * What the caption under the action row says: Rate and More are always icons, and My list may
 * be one, so the focused action is named in words, as the thumbs name the focused thumb.
 */
internal fun detailsActionCaption(action: DetailsActionCaption?, onList: Boolean, rating: DetailsRating?): String =
    when (action) {
        null -> ""
        DetailsActionCaption.StartOver -> "Start over"
        DetailsActionCaption.MyList -> if (onList) "Remove from My list" else "Add to My list"
        DetailsActionCaption.Rate -> rating?.rating?.let { "Your rating: ${it.label}" } ?: rating?.title ?: "Rate"
        DetailsActionCaption.More -> "More options"
    }

/** "21 Mar 2021" for a valid `YYYY-MM-DD`; anything else is not shown. */
internal fun formatEpisodeAirDate(raw: String): String? {
    val match = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").matchEntire(raw.trim()) ?: return null
    val (year, month, day) = match.destructured
    val monthIndex = month.toInt() - 1
    val dayNumber = day.toInt()
    if (monthIndex !in AIR_DATE_MONTHS.indices || dayNumber !in 1..31) return null
    return "$dayNumber ${AIR_DATE_MONTHS[monthIndex]} $year"
}

private val AIR_DATE_MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** A title is Arabic-titled when Arabic letters outnumber Latin ones. */
internal fun String.isArabicScriptTitle(): Boolean {
    var arabic = 0
    var latin = 0
    for (char in this) {
        // The Unicode block field requires API 26; its range also works on API 23.
        // https://www.unicode.org/charts/nameslist/c_08A0.html
        if (char.code in 0x08A0..0x08FF) {
            if (char.isLetter()) arabic++
            continue
        }
        when (Character.UnicodeBlock.of(char)) {
            Character.UnicodeBlock.ARABIC,
            Character.UnicodeBlock.ARABIC_SUPPLEMENT,
            Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A,
            Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B -> if (char.isLetter()) arabic++
            else -> if (char in 'A'..'Z' || char in 'a'..'z') latin++
        }
    }
    return arabic > 0 && arabic > latin
}

/** The small "EN" tag: an Arabic-titled series showing an English external description. */
internal fun Episode.showsEnglishDescriptionTag(seriesTitle: String): Boolean {
    if (plot.isBlank()) return false
    val language = externalPlotLanguage.lowercase(Locale.ROOT)
    return (language == "en" || language.startsWith("en-")) && seriesTitle.isArabicScriptTitle()
}

/** True when the first strong character reads right to left (Arabic, Hebrew, …). */
internal fun String.startsRightToLeft(): Boolean {
    for (char in this) {
        when (Character.getDirectionality(char)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
        }
    }
    return false
}

internal enum class EpisodeStillSize(internal val renditions: List<EpisodeStillRendition>, internal val tmdbSize: String) {
    /** A row still is about 224 px wide on a 1080p TV. */
    Row(listOf(EpisodeStillRendition.W300, EpisodeStillRendition.W780, EpisodeStillRendition.ORIGINAL), "w300"),
    /** The viewer is about 660 px wide on a 1080p TV. */
    Viewer(listOf(EpisodeStillRendition.W780, EpisodeStillRendition.ORIGINAL, EpisodeStillRendition.W300), "w780"),
}

/**
 * The still to request at [size], or blank when the episode has none. Listed renditions win,
 * then the provider image, resized when it is a TMDB still. An image equal to the series poster
 * or backdrop is the cache's "no still" stand-in, not a still.
 */
internal fun Episode.detailsStillUrl(series: MediaEntry, size: EpisodeStillSize): String {
    externalStillUrl(size.renditions.first()).takeIf(String::isNotBlank)?.let { return it }
    val image = UrlTools.cleanArtworkUrl(imageUrl)
    val seriesImages = setOf(UrlTools.cleanArtworkUrl(series.logoUrl), UrlTools.cleanArtworkUrl(series.backdropUrl)) - ""
    if (image.isNotBlank() && image !in seriesImages) return tmdbStillUrl(image, size.tmdbSize)
    return size.renditions.drop(1).firstNotNullOfOrNull { rendition ->
        externalStillUrl(rendition).takeIf(String::isNotBlank)
    }.orEmpty()
}

/** Re-sizes only the known unsigned TMDB image path; any other URL is returned unchanged. */
internal fun tmdbStillUrl(model: String, tmdbSize: String): String {
    val uri = runCatching { URI(model) }.getOrNull() ?: return model
    if (!uri.host.equals("image.tmdb.org", true) || uri.rawQuery != null || uri.rawFragment != null) return model
    val match = Regex("^/t/p/(w[0-9]+|original)/([^/]+)$").matchEntire(uri.path.orEmpty()) ?: return model
    if (match.groupValues[1] == tmdbSize) return model
    return URI(uri.scheme, uri.authority, "/t/p/$tmdbSize/${match.groupValues[2]}", null, null).toASCIIString()
}

/**
 * Large text first shrinks the series art and descriptions, then hides the art (browse rule).
 * Titles may take a second line instead; action labels wrap onto another line rather than drop.
 */
internal enum class SeriesDetailsTextTier(
    val artWidth: Dp,
    val synopsisLines: Int,
    val rowDescriptionLines: Int,
) {
    Regular(330.dp, 3, 2),
    Large(280.dp, 2, 1),
    ExtraLarge(0.dp, 2, 0);

    /** Lines for the series title and the next episode's title: one, or two once text is large. */
    val titleLines: Int get() = if (this == Regular) 1 else 2
}

internal fun seriesDetailsTextTier(fontScale: Float): SeriesDetailsTextTier = when {
    fontScale >= 1.75f -> SeriesDetailsTextTier.ExtraLarge
    fontScale >= 1.5f -> SeriesDetailsTextTier.Large
    else -> SeriesDetailsTextTier.Regular
}
