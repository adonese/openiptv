package dev.mohamed.openiptv.subtitle

import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln

enum class SubtitleMediaType(val apiValue: String) {
    MOVIE("movie"),
    EPISODE("episode"),
}

/**
 * Structured playback metadata used to find subtitles without parsing player display text.
 * For [SubtitleMediaType.EPISODE], [imdbId] and [tmdbId] identify the parent series.
 */
data class SubtitleMediaIdentity(
    val title: String,
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val type: SubtitleMediaType,
    val imdbId: String = "",
    val tmdbId: Long? = null,
    val runtimeMs: Long? = null,
) {
    init {
        require(title.isNotBlank()) { "A title is required to search for subtitles" }
        require(year == null || year in 1870..2200) { "Subtitle search year is outside the supported range" }
        require(seasonNumber == null || seasonNumber >= 0) { "Season number cannot be negative" }
        require(episodeNumber == null || episodeNumber >= 0) { "Episode number cannot be negative" }
        require(tmdbId == null || tmdbId > 0L) { "TMDb id must be positive" }
        require(runtimeMs == null || runtimeMs > 0L) { "Runtime must be positive" }
    }
}

enum class SubtitleFormat(
    val extension: String,
    val mimeType: String,
) {
    SRT("srt", "application/x-subrip"),
    WEBVTT("vtt", "text/vtt"),
}

data class SubtitleSearchResult(
    val id: String,
    val fileId: Long,
    val fileName: String,
    val language: String,
    val releaseName: String = "",
    val featureTitle: String = "",
    val parentTitle: String = "",
    val featureYear: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val featureType: SubtitleMediaType? = null,
    val imdbId: String = "",
    val tmdbId: Long? = null,
    val downloadCount: Long = 0L,
    val rating: Double? = null,
    val hearingImpaired: Boolean = false,
    val trusted: Boolean = false,
    val machineTranslated: Boolean = false,
    val aiTranslated: Boolean = false,
    val movieHashMatch: Boolean = false,
    val fps: Double? = null,
) {
    val provider: String get() = OPEN_SUBTITLES_PROVIDER_NAME

    val displayLabel: String
        get() = buildList {
            add(language.ifBlank { "Unknown language" })
            releaseName.ifBlank { fileName }.takeIf(String::isNotBlank)?.let(::add)
            if (hearingImpaired) add("SDH")
        }.joinToString(" · ")
}

data class SubtitleCue(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val text: String,
    val identifier: String? = null,
    val settings: String = "",
)

/** A bounded, normalized UTF-8 subtitle file and its decoded text for player/UI integration. */
data class SubtitleDownloadArtifact(
    val resultId: String,
    val fileId: Long,
    val language: String,
    val label: String,
    val format: SubtitleFormat,
    val localFile: File,
    val text: String,
    val delayMs: Long = 0L,
)

data class SubtitleConfigurationStatus(
    val configured: Boolean,
    val username: String,
    val accountConfigured: Boolean,
)

data class SubtitleSelection(
    val mediaId: String,
    val resultId: String,
    val fileId: Long,
    val language: String,
    val label: String,
    val format: SubtitleFormat,
    val localFile: File,
    val delayMs: Long,
)

enum class SubtitleProviderErrorCode {
    NOT_CONFIGURED,
    AUTHENTICATION,
    RATE_LIMITED,
    QUOTA_EXCEEDED,
    NOT_FOUND,
    INVALID_RESPONSE,
    DOWNLOAD_TOO_LARGE,
    UNSUPPORTED_FORMAT,
    NETWORK,
    STORAGE,
}

class SubtitleProviderException(
    val code: SubtitleProviderErrorCode,
    override val message: String,
) : RuntimeException(message)

internal const val OPEN_SUBTITLES_PROVIDER_NAME = "OpenSubtitles"
internal const val MAX_SUBTITLE_DELAY_MS = 10L * 60L * 1_000L

internal fun normalizeSubtitleDelayMs(delayMs: Long): Long =
    delayMs.coerceIn(-MAX_SUBTITLE_DELAY_MS, MAX_SUBTITLE_DELAY_MS)

internal fun buildOpenSubtitlesSearchParameters(
    identity: SubtitleMediaIdentity,
    languages: List<String>,
): Map<String, String> = buildMap {
    val imdbId = identity.imdbId.normalizedNumericId()
    val tmdbId = identity.tmdbId
    // OpenSubtitles accepts direct title ids. Avoid sending a provider-decorated or localized query
    // alongside a reliable id because it can unnecessarily narrow an otherwise exact match.
    if (imdbId == null && tmdbId == null) {
        put("query", identity.title.trim().take(MAX_SEARCH_QUERY_LENGTH))
    }
    put("type", identity.type.apiValue)
    identity.year?.let { put("year", it.toString()) }
    if (identity.type == SubtitleMediaType.EPISODE) {
        identity.seasonNumber?.let { put("season_number", it.toString()) }
        identity.episodeNumber?.let { put("episode_number", it.toString()) }
    }
    val imdbParameter = if (identity.type == SubtitleMediaType.EPISODE) "parent_imdb_id" else "imdb_id"
    val tmdbParameter = if (identity.type == SubtitleMediaType.EPISODE) "parent_tmdb_id" else "tmdb_id"
    imdbId?.let { put(imdbParameter, it) }
    tmdbId?.let { put(tmdbParameter, it.toString()) }
    languages.normalizedSubtitleLanguages().takeIf(String::isNotBlank)?.let { put("languages", it) }
}

internal object SubtitleResultRanker {
    fun rank(
        results: List<SubtitleSearchResult>,
        identity: SubtitleMediaIdentity,
        preferredLanguages: List<String>,
    ): List<SubtitleSearchResult> = results.sortedWith(
        compareByDescending<SubtitleSearchResult> { score(it, identity, preferredLanguages) }
            .thenByDescending(SubtitleSearchResult::downloadCount)
            .thenBy(SubtitleSearchResult::fileId),
    )

    internal fun score(
        result: SubtitleSearchResult,
        identity: SubtitleMediaIdentity,
        preferredLanguages: List<String>,
    ): Double {
        var score = 0.0
        val wantedTitle = identity.title.normalizedSubtitleText()
        val candidateTitles = listOf(result.featureTitle, result.parentTitle)
            .map(String::normalizedSubtitleText)
            .filter(String::isNotBlank)
        if (wantedTitle in candidateTitles) score += 60.0
        else if (candidateTitles.any { it.contains(wantedTitle) || wantedTitle.contains(it) }) score += 25.0

        if (identity.type == result.featureType) score += 18.0
        if (identity.year != null && identity.year == result.featureYear) score += 12.0
        if (identity.type == SubtitleMediaType.EPISODE) {
            score += when (identity.seasonNumber) {
                null -> 0.0
                result.seasonNumber -> 30.0
                else -> -45.0
            }
            score += when (identity.episodeNumber) {
                null -> 0.0
                result.episodeNumber -> 40.0
                else -> -65.0
            }
        }

        val languageIndex = preferredLanguages
            .map(String::normalizedSubtitleLanguage)
            .indexOf(result.language.normalizedSubtitleLanguage())
        if (languageIndex >= 0) score += (20 - languageIndex.coerceAtMost(10) * 2).toDouble()
        if (result.movieHashMatch) score += 80.0
        if (result.trusted) score += 8.0
        if (result.machineTranslated) score -= 8.0
        if (result.aiTranslated) score -= 4.0
        score += result.rating?.coerceIn(0.0, 10.0)?.times(0.8) ?: 0.0
        score += ln(result.downloadCount.coerceAtLeast(0L).toDouble() + 1.0).coerceAtMost(12.0)
        return score
    }
}

internal fun String.normalizedSubtitleText(): String = Normalizer
    .normalize(this, Normalizer.Form.NFKD)
    .replace(combiningMarkRegex, "")
    .lowercase(Locale.ROOT)
    .replace(nonAlphaNumericRegex, " ")
    .trim()
    .replace(repeatedWhitespaceRegex, " ")

private fun String.normalizedNumericId(): String? = trim()
    .removePrefix("tt")
    .takeIf { it.isNotBlank() && it.all(Char::isDigit) }
    ?.trimStart('0')
    ?.ifBlank { "0" }

private fun List<String>.normalizedSubtitleLanguages(): String = asSequence()
    .map(String::normalizedSubtitleLanguage)
    .filter { subtitleLanguageRegex.matches(it) }
    .distinct()
    .take(MAX_SEARCH_LANGUAGES)
    .joinToString(",")

private fun String.normalizedSubtitleLanguage(): String = trim().lowercase(Locale.ROOT).replace('_', '-')

private const val MAX_SEARCH_QUERY_LENGTH = 200
private const val MAX_SEARCH_LANGUAGES = 10
private val subtitleLanguageRegex = Regex("[a-z]{2,3}(?:-[a-z]{2})?")
private val combiningMarkRegex = Regex("\\p{M}+")
private val nonAlphaNumericRegex = Regex("[^\\p{L}\\p{N}]+")
private val repeatedWhitespaceRegex = Regex("\\s+")
