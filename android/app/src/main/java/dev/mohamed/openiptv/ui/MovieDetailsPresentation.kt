package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentation
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.catalogMeasuredTracks
import dev.mohamed.openiptv.domain.MediaSubtitleCapability
import dev.mohamed.openiptv.domain.MediaSubtitleCapabilityCertainty
import dev.mohamed.openiptv.domain.MediaSubtitleCapabilityKind
import dev.mohamed.openiptv.domain.VideoQualityTier
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import dev.mohamed.openiptv.domain.technicalInfoDetailLabel
import dev.mohamed.openiptv.domain.trailerYouTubeKey
import dev.mohamed.openiptv.domain.youTubeWatchUrl
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import java.util.Locale

/*
 * Presentation rules for TV movie Details, on the model of the series rework: the film's own art,
 * one facts line, one primary action, and the rare actions behind More. They are pure functions
 * so the JVM tests can pin them without a device.
 */

/** Nearly every title is SD, HD or FHD; only these tiers say something on a card or a header. */
private val STANDOUT_QUALITY_TIERS = setOf(VideoQualityTier.UHD_4K, VideoQualityTier.UHD_8K)

/**
 * The quality badge only when it stands out (4K and above), for cards and the movie header alike.
 * HDR would qualify too, but no provider or playback fact reports it yet.
 */
internal fun MediaEntry.standoutQualityBadgeLabel(): String? =
    mediaTechnicalInfo()?.qualityTier?.takeIf { it in STANDOUT_QUALITY_TIERS }?.badgeLabel

/**
 * Year · up to two genres · runtime. The rating stays in About: provider ratings carry no vote
 * counts, so a single vote reads as ★ 10.0.
 */
internal fun MediaEntry.movieFactsLine(presentation: MediaPresentation = mediaPresentation()): String = listOfNotNull(
    cardYearLabel(presentation),
    displayGenres(genre).takeIf(String::isNotBlank),
    durationMs?.takeIf { it > 0L }?.let(::formatDuration),
).joinToString(" · ")

/** "Starring A, B": the first two names the provider lists, or null when it lists none. */
internal fun MediaEntry.movieStarringLine(): String? = castNames().take(2)
    .takeIf(List<String>::isNotEmpty)
    ?.joinToString(", ", prefix = "Starring ")

private fun MediaEntry.castNames(): List<String> = cast.split(',', '،', ';', '|', '/')
    .map(String::trim)
    .filter(String::isNotEmpty)
    .distinctBy { it.lowercase(Locale.ROOT) }

/** What the action row offers for a movie in its current state. */
internal data class MovieDetailsActionState(
    /**
     * "Play"; "Resume" once a checkpoint exists, and the line under the row says how far; or
     * "Replay" once it is past the end (92%), as a watched series episode says it.
     */
    val primaryLabel: String,
    val startOver: Boolean,
    /** The bar under the row; null before the movie is started, near its end, or without a duration. */
    val progress: Float?,
    /** "42 min left" beside the bar. */
    val timeLeft: String?,
    /** Replay plays from the beginning; a checkpoint in the end credits is not worth resuming. */
    val primaryFromStart: Boolean = false,
)

internal fun MediaEntry.movieDetailsActionState(): MovieDetailsActionState = when {
    resumePositionMs <= 0L ->
        MovieDetailsActionState(primaryLabel = "Play", startOver = false, progress = null, timeLeft = null)
    // Past the completion threshold Replay already starts over; a second button would repeat it.
    !hasMeaningfulResumePosition() -> MovieDetailsActionState(
        primaryLabel = "Replay",
        startOver = false,
        progress = null,
        timeLeft = null,
        primaryFromStart = true,
    )
    else -> MovieDetailsActionState(
        primaryLabel = "Resume",
        startOver = true,
        progress = discoveryResumeFraction(),
        timeLeft = movieTimeLeftLabel(),
    )
}

/** "42 min left", or "1h 12m left" for an hour or more; null when not started, nearly done or of unknown length. */
internal fun MediaEntry.movieTimeLeftLabel(): String? {
    if (!hasMeaningfulResumePosition()) return null
    val duration = durationMs?.takeIf { it > 0L } ?: return null
    return timeLeftLabel(duration - resumePositionMs)
}

/**
 * "42 min left", or "1h 12m left" for an hour or more: whole minutes rounded down, never
 * "0 min left". Details and the Continue watching cards both say it this way.
 */
internal fun timeLeftLabel(remainingMs: Long): String {
    val minutes = (remainingMs.coerceAtLeast(0L) / 60_000).coerceAtLeast(1)
    return if (minutes < 60) "$minutes min left" else "${formatDuration(minutes * 60_000)} left"
}

/** The catalog can store a rating only for titles it knows by its own id. */
internal fun MediaEntry.canRateInCatalog(): Boolean =
    !metadata[CatalogServerProviderClient.METADATA_SERVER_ID].isNullOrBlank()

/** One action of the movie More menu, in menu order. The rating thumbs follow them. */
internal sealed interface MovieMoreItem {
    data class Trailer(val url: String) : MovieMoreItem
    data class OtherVersions(val count: Int) : MovieMoreItem
    data object About : MovieMoreItem
}

/**
 * Trailer (only with a catalog YouTube key), Other versions (only when the catalog lists other
 * copies of this film) and About this movie. Catalog titles add the rating row below them.
 */
internal fun MediaEntry.movieMoreItems(otherVersions: Int = 0): List<MovieMoreItem> = buildList {
    trailerYouTubeKey?.let { add(MovieMoreItem.Trailer(youTubeWatchUrl(it))) }
    if (otherVersions > 0) add(MovieMoreItem.OtherVersions(otherVersions))
    add(MovieMoreItem.About)
}

/** "Other versions · 3", as the series menu says it. */
internal fun otherVersionsActionLabel(count: Int): String = "Other versions · $count"

/**
 * Burned-in subtitles in plain words for a copy's row: "Likely Greek subtitles burned in", or
 * "Greek subtitles burned in" once verified. Without a language it keeps the shorter wording.
 * Null when nothing suggests text in the picture.
 */
internal fun MediaEntry.burnedInSubtitleWarning(): String? =
    mediaPresentation().subtitleCapabilities
        .filter { it.kind == MediaSubtitleCapabilityKind.BURNED_IN }
        .maxByOrNull { it.certainty == MediaSubtitleCapabilityCertainty.VERIFIED }
        ?.burnedInWarning()

private fun MediaSubtitleCapability.burnedInWarning(): String {
    val verified = certainty == MediaSubtitleCapabilityCertainty.VERIFIED
    val names = languages.take(2).map(::subtitleLanguageName)
    if (names.isEmpty()) return if (verified) "Burned-in subtitles" else "Likely burned-in subtitles"
    val subject = names.joinToString(" and ") + " subtitles burned in"
    return if (verified) subject else "Likely $subject"
}

/** "Greek" for "el"; an unknown code stays as its upper-case code. */
internal fun subtitleLanguageName(code: String): String {
    val trimmed = code.trim()
    val name = runCatching { Locale.forLanguageTag(trimmed).getDisplayLanguage(Locale.ENGLISH) }.getOrNull()
    return if (name.isNullOrBlank() || name.equals(trimmed, ignoreCase = true)) trimmed.uppercase(Locale.ROOT) else name
}

/** What a movie copy's row says under its title, each part only when known. */
internal data class MovieVersionFacts(
    /** "4K", "1080p", "720p" or "SD" from the measured width, else from the provider's declared one. */
    val quality: String?,
    /** "Likely Greek subtitles burned in", or selectable subtitles the metadata reports. */
    val subtitles: String?,
    val burnedIn: Boolean,
    /** Measured selectable subtitle tracks: "Subtitles EN, AR +12", or "No subtitle tracks". */
    val subtitleTracks: String? = null,
    /** Measured audio tracks: "Audio EN, DE". */
    val audio: String? = null,
) {
    /**
     * The row's one grey line: "4K · Subtitles EN, AR +31 · Audio EN, DE". Burned-in text is
     * not part of it; the row names that on its own line, in the warning colour.
     */
    val details: String?
        get() = listOfNotNull(quality, subtitleTracks ?: subtitles.takeUnless { burnedIn }, audio)
            .joinToString(" · ").takeIf(String::isNotBlank)
}

/**
 * Quality, burned-in text (named first, since it is why a viewer looks for another copy) and,
 * once measured, the copy's subtitle and audio tracks. Measured facts come from this session's
 * header read, else from the catalog. A title's language tags never say which tracks it carries.
 */
internal fun MediaEntry.movieVersionFacts(
    measured: MeasuredTracks? = null,
    preferredLanguage: String = "",
): MovieVersionFacts {
    val burnedIn = burnedInSubtitleWarning()
    val tracks = measured ?: catalogMeasuredTracks()
    val declared = mediaTechnicalInfo()
    val width = measured?.width?.takeIf { it > 0 } ?: observedVideoWidth?.takeIf { it > 0 }
        ?: declared?.width?.takeIf { it > 0 }
    val other = mediaPresentation().subtitleCapabilities
        .filter { it.kind != MediaSubtitleCapabilityKind.BURNED_IN }
        .map { it.detailLabel() }
    return MovieVersionFacts(
        // One short class for every copy, so declared and measured rows read alike.
        quality = width?.let(::measuredQualityClass) ?: declared?.qualityBadgeLabel,
        // Measured tracks replace the metadata's selectable-subtitle claim.
        subtitles = (listOfNotNull(burnedIn) + other.takeIf { tracks?.subtitles == null }.orEmpty())
            .distinct().joinToString(" · ").takeIf(String::isNotBlank),
        burnedIn = burnedIn != null,
        subtitleTracks = tracks?.subtitles?.let { subtitleTracksLabel(it, preferredLanguage) },
        audio = tracks?.audio?.let { audioTracksLabel(it, preferredLanguage) },
    )
}

/** The picture class from a measured width, so a wide 3840 × 1600 film still reads as 4K. */
internal fun measuredQualityClass(width: Int): String = when {
    width >= 3_800 -> "4K"
    width >= 1_900 -> "1080p"
    width >= 1_270 -> "720p"
    else -> "SD"
}

/** "Subtitles EN, AR +12": the viewer's language first, then the default, then the file's order. */
internal fun subtitleTracksLabel(tracks: List<MeasuredSubtitleTrack>, preferredLanguage: String): String {
    if (tracks.isEmpty()) return "No subtitle tracks"
    val languages = orderedTrackLanguages(tracks.map { it.language to it.default }, preferredLanguage)
    if (languages.isEmpty()) return if (tracks.size == 1) "Subtitles" else "Subtitles · ${tracks.size} tracks"
    return "Subtitles " + languages.take(2).joinToString(", ") +
        (languages.size - 2).takeIf { it > 0 }?.let { " +$it" }.orEmpty()
}

/** "Audio EN, DE"; null when no track names a language. */
internal fun audioTracksLabel(tracks: List<MeasuredAudioTrack>, preferredLanguage: String): String? {
    val languages = orderedTrackLanguages(tracks.map { it.language to it.default }, preferredLanguage)
    if (languages.isEmpty()) return null
    return "Audio " + languages.take(3).joinToString(", ") +
        (languages.size - 3).takeIf { it > 0 }?.let { " +$it" }.orEmpty()
}

/** Distinct short language codes, the viewer's own first, then default tracks, then file order. */
private fun orderedTrackLanguages(tracks: List<Pair<String, Boolean>>, preferredLanguage: String): List<String> {
    val preferred = displayTrackLanguage(preferredLanguage)
    return tracks.mapIndexedNotNull { index, (language, default) ->
        displayTrackLanguage(language).takeIf(String::isNotEmpty)?.let { Triple(it, default, index) }
    }
        .sortedWith(compareBy<Triple<String, Boolean, Int>> { if (preferred.isNotEmpty() && it.first == preferred) 0 else 1 }
            .thenBy { if (it.second) 0 else 1 }
            .thenBy { it.third })
        .map { it.first }
        .distinct()
}

/**
 * "EN" for "en" or "en-us"; Media3 writes some ISO 639-2 codes with their macrolanguage
 * ("hbs-bos", "ms-ind"), which read as the specific language ("BOS", "IND").
 */
internal fun displayTrackLanguage(tag: String): String {
    val parts = tag.trim().lowercase(Locale.ROOT).split('-').filter(String::isNotEmpty)
    val primary = parts.firstOrNull() ?: return ""
    if (primary == "und") return ""
    val extlang = parts.getOrNull(1)?.takeIf { it.length == 3 && it.all(Char::isLetter) }
    return (extlang ?: primary).uppercase(Locale.ROOT)
}

/**
 * The source line under a movie copy's title: only when the copies come from more than one
 * source, since every row would otherwise repeat the same provider name. Sources are told apart
 * by provider and catalog source, not by label: a copy refreshed from its own Details lacks the
 * source name the versions list carries.
 */
internal fun movieVersionSourceLabel(
    entry: MediaEntry,
    versions: List<MediaEntry>,
    providerLabels: Map<Long, String>,
): String? = seriesVersionProviderLabel(entry, providerLabels).takeIf {
    versions.map(MediaEntry::versionSourceKey).distinct().size > 1
}

private fun MediaEntry.versionSourceKey(): Pair<Long, String?> =
    providerId to metadata[CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID]?.trim()?.takeIf(String::isNotBlank)

/**
 * What a title's About dialog lists under its synopsis, each fact once: credits, genres, release,
 * runtime, then the rating the page leaves out.
 */
internal fun MediaEntry.aboutFacts(): List<Pair<String, String>> = buildList {
    castNames().takeIf(List<String>::isNotEmpty)?.let { add("Cast" to it.joinToString(", ")) }
    director.trim().takeIf(String::isNotEmpty)?.let { add("Director" to it) }
    displayGenres(genre, limit = Int.MAX_VALUE).takeIf(String::isNotBlank)?.let { add("Genre" to it.replace(" / ", ", ")) }
    val released = releaseDate.trim()
    when {
        released.isNotEmpty() -> add("Released" to (formatEpisodeAirDate(released) ?: released))
        else -> cardYearLabel()?.let { add("Year" to it) }
    }
    durationMs?.takeIf { it > 0L }?.let { add("Runtime" to formatDuration(it)) }
    rating?.let { add("Rating" to String.format(Locale.US, "%.1f", it)) }
}

/** A movie's About also keeps what its page no longer prints: the full quality and the subtitles. */
internal fun MediaEntry.movieAboutFacts(): List<Pair<String, String>> = aboutFacts() + listOfNotNull(
    technicalInfoDetailLabel()?.let { "Quality" to it },
    subtitleDetailBadgeLabel()?.let { "Subtitles" to it },
)
