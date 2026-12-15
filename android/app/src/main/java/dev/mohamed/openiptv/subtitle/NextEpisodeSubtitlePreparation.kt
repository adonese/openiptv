package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.domain.MediaSubtitleCapabilityKind
import dev.mohamed.openiptv.domain.ProviderTitleTagKind
import dev.mohamed.openiptv.domain.parseProviderTitle
import java.util.Locale
import kotlin.math.abs

/*
 * "Ready before Play": while a viewer who reads a series in another language watches one episode,
 * the next episode's subtitle in that language is found, checked and, when needed, translated in
 * the background, so it shows the moment that episode opens. Everything here decides whether to
 * do that and from which file. Doing nothing is always a safe answer.
 */

/** Translations start from English, the language with the most complete OpenSubtitles files. */
internal const val NEXT_EPISODE_SOURCE_LANGUAGE = "en"

/** Watching this long is interest in the series, not a zap through it. */
internal const val NEXT_EPISODE_DEMAND_PLAYED_MS = 5L * 60_000L

/** Near the end, a shorter stretch still counts: the viewer resumed to finish the episode. */
internal const val NEXT_EPISODE_DEMAND_NEAR_END_PLAYED_MS = 90_000L
internal const val NEXT_EPISODE_DEMAND_NEAR_END_REMAINING_MS = 10L * 60_000L

/**
 * How the next episode's subtitle is made: an English file for exactly that episode is the
 * reference. A viewer who picked provider files keeps one in [targetLanguage] when its lines start
 * where the reference's do; otherwise, and always for a viewer who picked a translation, the
 * reference is translated.
 */
internal data class NextEpisodeSubtitlePlan(
    val sourceLanguage: String,
    val targetLanguage: String,
    val acceptProviderFile: Boolean,
    val translationAvailable: Boolean = true,
)

internal sealed interface NextEpisodeSubtitleDecision {
    data class Prepare(val plan: NextEpisodeSubtitlePlan) : NextEpisodeSubtitleDecision
    data class Skip(val reason: String) : NextEpisodeSubtitleDecision
}

/**
 * Whether to prepare [request], the automatic subtitle the next episode would get from the
 * viewer's series choice. Only a language the episode neither speaks nor already shows counts:
 * [copyTitles] are the provider's names for the copy (an "AR-SUBS" or "4K-AR" copy already carries
 * Arabic) and [audioLanguage] is what the player is playing, when the stream says.
 */
internal fun nextEpisodeSubtitleDecision(
    request: AutomaticEpisodeSubtitleRequest,
    copyTitles: List<String>,
    audioLanguage: String?,
): NextEpisodeSubtitleDecision {
    if (request.embeddedFallback) return NextEpisodeSubtitleDecision.Skip("no_online_series_choice")
    val target = automaticSubtitleLanguage(request.policy.language)
    val targetPrimary = primarySubtitleLanguage(target)
    val source = NEXT_EPISODE_SOURCE_LANGUAGE
    if (!target.matches(Regex("[a-z]{2,3}(?:-[a-z]{2})?")) || targetPrimary == source) {
        return NextEpisodeSubtitleDecision.Skip("target_is_source_language")
    }
    val audio = audioLanguage?.let(::primarySubtitleLanguage)?.takeUnless { it.isBlank() || it in UNKNOWN_LANGUAGE_CODES }
    if (audio == targetPrimary) return NextEpisodeSubtitleDecision.Skip("audio_in_target_language")
    if (copyTitles.any { copyCarriesLanguage(it, targetPrimary) }) {
        return NextEpisodeSubtitleDecision.Skip("copy_carries_target_language")
    }
    if (request.identity.type != SubtitleMediaType.EPISODE || request.identity.seasonNumber == null ||
        request.identity.episodeNumber == null
    ) return NextEpisodeSubtitleDecision.Skip("no_episode_numbers")
    return NextEpisodeSubtitleDecision.Prepare(
        NextEpisodeSubtitlePlan(source, target, acceptProviderFile = !request.policy.translated),
    )
}

/**
 * True when a provider copy is labelled for [language]'s market: burned-in subtitles ("AR-SUBS"),
 * or a market section such as "4K-AR" or "AR" whose copies carry that language in the picture or
 * the audio. Overlaying a second track in that language would only double the text.
 */
internal fun copyCarriesLanguage(title: String, language: String): Boolean {
    val wanted = primarySubtitleLanguage(language)
    if (wanted.isBlank() || title.isBlank()) return false
    val presentation = parseProviderTitle(title)
    val tagged = presentation.tags
        .filter { it.kind == ProviderTitleTagKind.LANGUAGE }
        .map { providerLanguageTagCode(it.value) }
    val burnedIn = presentation.subtitleCapabilities
        .filter { it.kind == MediaSubtitleCapabilityKind.BURNED_IN }
        .flatMap { it.languages }
        .map(::providerLanguageTagCode)
    return wanted in tagged || wanted in burnedIn
}

private fun providerLanguageTagCode(tag: String): String {
    val upper = tag.trim().uppercase(Locale.ROOT)
    return PROVIDER_LANGUAGE_TAG_CODES[upper] ?: primarySubtitleLanguage(upper)
}

/** [playedMs] counts only time the episode was actually playing in this attempt. */
internal fun nextEpisodeSubtitleDemandReached(playedMs: Long, positionMs: Long, durationMs: Long): Boolean {
    if (playedMs >= NEXT_EPISODE_DEMAND_PLAYED_MS) return true
    return playedMs >= NEXT_EPISODE_DEMAND_NEAR_END_PLAYED_MS && durationMs > 0L && positionMs in 0L..durationMs &&
        durationMs - positionMs <= NEXT_EPISODE_DEMAND_NEAR_END_REMAINING_MS
}

/**
 * Files in [language] for exactly this series, season and episode, best first. The season and
 * episode come from OpenSubtitles' metadata; a release or file name that names another episode
 * overrules it, since such a file was most likely filed under the wrong one. Machine- and
 * AI-translated files never count. Plain dialogue is preferred over SDH. A regional [language]
 * ("pt-br") must match exactly; a plain one accepts any region.
 */
internal fun strictEpisodeSubtitleCandidates(
    identity: SubtitleMediaIdentity,
    results: List<SubtitleSearchResult>,
    language: String,
): List<SubtitleSearchResult> {
    val season = identity.seasonNumber ?: return emptyList()
    val episode = identity.episodeNumber ?: return emptyList()
    if (identity.type != SubtitleMediaType.EPISODE) return emptyList()
    val wanted = automaticSubtitleLanguage(language).takeIf { primarySubtitleLanguage(it).isNotBlank() } ?: return emptyList()
    fun languageMatches(raw: String): Boolean =
        if ('-' in wanted) automaticSubtitleLanguage(raw) == wanted else primarySubtitleLanguage(raw) == primarySubtitleLanguage(wanted)
    val wantedTitle = identity.title.normalizedSubtitleText()
    val scopedById = identity.imdbId.matches(Regex("(?:tt)?[0-9]+")) || identity.tmdbId != null
    return results.filter { result ->
        val parentTitle = result.parentTitle.normalizedSubtitleText()
        val sameSeries = when {
            parentTitle.isNotBlank() -> parentTitle == wantedTitle
            result.featureTitle.normalizedSubtitleText() == wantedTitle -> true
            // Searches with a canonical parent ID are already scoped by the provider.
            else -> scopedById
        }
        result.fileId > 0L && result.featureType == SubtitleMediaType.EPISODE &&
            result.seasonNumber == season && result.episodeNumber == episode &&
            languageMatches(result.language) && sameSeries &&
            !result.machineTranslated && !result.aiTranslated &&
            !namesAnotherEpisode(result, season, episode)
    }.sortedWith(
        compareByDescending<SubtitleSearchResult> {
            SubtitleResultRanker.score(it, identity, listOf(language)) + if (it.hearingImpaired) 0.0 else 15.0
        }.thenByDescending { it.downloadCount }.thenBy { it.fileId },
    )
}

/** True when the release or file name carries an episode tag (S01E02, 1x02) and none is this episode. */
internal fun namesAnotherEpisode(result: SubtitleSearchResult, season: Int, episode: Int): Boolean =
    listOf(result.releaseName, result.fileName).any { name ->
        val tags = episodeTagPatterns.flatMap { pattern ->
            pattern.findAll(name).mapNotNull { match ->
                val s = match.groupValues[1].toIntOrNull()
                val e = match.groupValues[2].toIntOrNull()
                if (s == null || e == null) null else s to e
            }.toList()
        }
        tags.isNotEmpty() && tags.none { it == season to episode }
    }

/** When each dialogue line starts, ascending, and when the last one ends. */
internal data class SubtitleTimeline(val starts: List<Long>, val lastCueEndMs: Long) {
    val cueCount: Int get() = starts.size
}

/** Dialogue cues only: the advertisement OpenSubtitles adds can sit after the last line. */
internal fun subtitleTimeline(text: String): SubtitleTimeline {
    val cues = runCatching { SubtitleTextParser.parse(text, SubtitleFormat.SRT) }.getOrDefault(emptyList())
        .filterNot { cue -> ADVERTISEMENT_MARKERS.any { cue.text.contains(it, ignoreCase = true) } }
    return SubtitleTimeline(cues.map(SubtitleCue::startTimeMs).sorted(), cues.maxOfOrNull(SubtitleCue::endTimeMs) ?: 0L)
}

/**
 * A full-dialogue file whose last line falls where this episode's dialogue can end. Nothing may be
 * spoken after the episode ends (beyond a small rounding allowance), and the last line comes within
 * the closing credits and a final silent scene of the end. Another episode's file usually ends
 * minutes away; so does one timed for a different cut. Unknown runtime leaves only the cue count.
 */
internal fun subtitleFitsEpisodeRuntime(timeline: SubtitleTimeline, runtimeMs: Long?): Boolean {
    val runtime = runtimeMs?.takeIf { it >= MIN_KNOWN_RUNTIME_MS }
    val minimumCues = maxOf(MIN_SOURCE_CUES, ((runtime ?: 0L) / 60_000L * MIN_CUES_PER_MINUTE).toInt())
    if (timeline.cueCount < minimumCues) return false
    if (runtime == null) return true
    val allowedOverrun = maxOf(60_000L, runtime / 50)
    val allowedSilence = maxOf(4L * 60_000L, runtime * 7 / 100)
    return timeline.lastCueEndMs <= runtime + allowedOverrun && timeline.lastCueEndMs >= runtime - allowedSilence
}

/**
 * The share of [candidate]'s lines that start within a moment of one of [reference]'s, after the
 * one constant shift that lines them up best. The same episode, timed for the same picture, scores
 * well above half even when lines were merged or split; another episode's lines land near the
 * reference's only by chance (around one in six).
 */
internal fun cueStartAgreement(candidate: List<Long>, reference: List<Long>): Double {
    if (candidate.isEmpty() || reference.isEmpty()) return 0.0
    val sorted = reference.sorted().toLongArray()
    fun near(time: Long): Boolean {
        val index = sorted.binarySearch(time).let { if (it >= 0) return true else -it - 1 }
        return (index < sorted.size && sorted[index] - time <= CUE_START_TOLERANCE_MS) ||
            (index > 0 && time - sorted[index - 1] <= CUE_START_TOLERANCE_MS)
    }
    var best = 0
    var shift = -MAX_CUE_SHIFT_MS
    while (shift <= MAX_CUE_SHIFT_MS) {
        val matches = candidate.count { near(it + shift) }
        if (matches > best) best = matches
        shift += CUE_SHIFT_STEP_MS
    }
    return best.toDouble() / candidate.size
}

/**
 * A provider file in the viewer's language is trusted for this episode only when it fits the
 * runtime, ends where the verified [reference] ends, and its lines start where the reference's do.
 */
internal fun providerFileMatchesReference(candidate: SubtitleTimeline, reference: SubtitleTimeline, runtimeMs: Long?): Boolean =
    subtitleFitsEpisodeRuntime(candidate, runtimeMs) &&
        abs(candidate.lastCueEndMs - reference.lastCueEndMs) <= MAX_LAST_LINE_DIFFERENCE_MS &&
        cueStartAgreement(candidate.starts, reference.starts) >= MIN_CUE_START_AGREEMENT

private const val MIN_SOURCE_CUES = 40
/** Dialogue runs at roughly eight to fifteen lines a minute; a forced-only file has a handful. */
private const val MIN_CUES_PER_MINUTE = 2
/** Shorter "runtimes" are placeholders, not an episode's length. */
private const val MIN_KNOWN_RUNTIME_MS = 3L * 60_000L
private const val CUE_START_TOLERANCE_MS = 300L
private const val MAX_CUE_SHIFT_MS = 5_000L
private const val CUE_SHIFT_STEP_MS = 100L
private const val MIN_CUE_START_AGREEMENT = 0.5
private const val MAX_LAST_LINE_DIFFERENCE_MS = 90_000L
private val ADVERTISEMENT_MARKERS = listOf("opensubtitles", "osdb.link")
private val UNKNOWN_LANGUAGE_CODES = setOf("und", "unk", "mis", "mul", "zxx", "qaa")
private val PROVIDER_LANGUAGE_TAG_CODES = mapOf("GR" to "el", "IR" to "fa", "QC" to "fr")
private val episodeTagPatterns = listOf(
    Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})(?![0-9])"),
    Regex("(?i)(?<![a-z0-9])(\\d{1,2})x(\\d{2,3})(?![0-9])"),
)
