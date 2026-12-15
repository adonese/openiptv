package dev.mohamed.openiptv.subtitle

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Local opt-in tied to the exact series preference event that enabled it. */
internal data class SeriesOnlineSubtitlePolicy(
    val preferenceEventId: String,
    val language: String,
    val hearingImpaired: Boolean,
    /** The viewer chose a catalog translation, not a provider file, in [language] for this series. */
    val translated: Boolean = false,
)

internal data class AutomaticEpisodeSubtitleRequest(
    val mediaId: String,
    val identity: SubtitleMediaIdentity,
    val seriesPreference: SubtitlePreference,
    val policy: SeriesOnlineSubtitlePolicy,
    val embeddedFallback: Boolean = false,
) {
    val namespace: String get() = seriesPreference.namespace
    // A different language/series choice must never reuse an earlier prefetched file.
    val cacheId: String get() = "$mediaId:${seriesPreference.mediaId}:${policy.preferenceEventId}"
    internal val preparationKey: String get() = "$namespace\u0000$cacheId"
}

internal fun automaticEpisodeSubtitleRequest(
    mediaId: String,
    identity: SubtitleMediaIdentity?,
    exactPreference: SubtitlePreference?,
    seriesPreference: SubtitlePreference?,
    policy: SeriesOnlineSubtitlePolicy?,
    allowEmbeddedFallback: Boolean = false,
): AutomaticEpisodeSubtitleRequest? {
    if (identity?.type != SubtitleMediaType.EPISODE || identity.seasonNumber == null ||
        identity.episodeNumber == null || exactPreference != null ||
        seriesPreference?.kind != SubtitlePreferenceKind.EMBEDDED
    ) return null
    val onlinePolicy = policy?.takeIf { it.preferenceEventId == seriesPreference.eventId }
    val effectivePolicy = onlinePolicy ?: if (allowEmbeddedFallback) {
        SeriesOnlineSubtitlePolicy(seriesPreference.eventId, seriesPreference.track?.language.orEmpty(), false)
    } else return null
    if (!automaticSubtitleLanguage(effectivePolicy.language).matches(Regex("[a-z]{2,3}(?:-[a-z]{2})?")) ||
        automaticSubtitleLanguage(seriesPreference.track?.language.orEmpty()) != automaticSubtitleLanguage(effectivePolicy.language)
    ) return null
    return AutomaticEpisodeSubtitleRequest(mediaId, identity, seriesPreference, effectivePolicy, embeddedFallback = onlinePolicy == null)
}

/** A loading/empty manifest is not evidence that the requested embedded language is missing. */
internal fun needsEmbeddedSubtitleFallback(
    request: AutomaticEpisodeSubtitleRequest?,
    tracksReady: Boolean,
    candidates: List<SubtitleTrackDescriptor>,
): Boolean = request?.embeddedFallback == true && tracksReady &&
    preferredSubtitleTrackIndex(request.policy.language, candidates) == null

/** Automatic selection is stricter than the manual search list: never guess another episode. */
internal fun bestAutomaticEpisodeSubtitle(
    request: AutomaticEpisodeSubtitleRequest,
    results: List<SubtitleSearchResult>,
): SubtitleSearchResult? {
    val identity = request.identity
    val wantedTitle = identity.title.normalizedSubtitleText()
    val candidates = results.filter { result ->
        val parentTitle = result.parentTitle.normalizedSubtitleText()
        val sameSeries = when {
            parentTitle.isNotBlank() -> parentTitle == wantedTitle
            result.featureTitle.normalizedSubtitleText() == wantedTitle -> true
            // Searches with a canonical parent ID are already scoped by the provider.
            else -> identity.imdbId.matches(Regex("(?:tt)?[0-9]+")) || identity.tmdbId != null
        }
        result.fileId > 0L && result.featureType == SubtitleMediaType.EPISODE &&
            result.seasonNumber == identity.seasonNumber && result.episodeNumber == identity.episodeNumber &&
            automaticSubtitleLanguage(result.language) == automaticSubtitleLanguage(request.policy.language) && sameSeries
    }
    return candidates.maxWithOrNull(
        compareBy<SubtitleSearchResult> {
            SubtitleResultRanker.score(it, identity, listOf(request.policy.language)) +
                if (it.hearingImpaired == request.policy.hearingImpaired) 15.0 else 0.0
        }.thenBy { it.downloadCount }.thenByDescending { it.fileId },
    )
}

internal fun automaticSubtitleLanguage(raw: String): String {
    val tag = raw.trim().lowercase(Locale.ROOT).replace('_', '-')
    return primarySubtitleLanguage(tag) + tag.substringAfter('-', "").let { if (it.isBlank()) "" else "-$it" }
}

/** Shares prefetch and playback work; neither a stale request nor a cache hit spends a download. */
internal class AutomaticEpisodeSubtitleDownloader(
    private val isCurrent: (AutomaticEpisodeSubtitleRequest) -> Boolean,
    private val cached: suspend (AutomaticEpisodeSubtitleRequest) -> SubtitleDownloadArtifact?,
    private val search: suspend (SubtitleMediaIdentity, List<String>) -> List<SubtitleSearchResult>,
    private val download: suspend (SubtitleSearchResult) -> SubtitleDownloadArtifact,
    private val save: suspend (AutomaticEpisodeSubtitleRequest, SubtitleDownloadArtifact) -> Unit,
    /** Has the catalog translate a source file for the request's episode into the target language. */
    private val translate: suspend (AutomaticEpisodeSubtitleRequest, SubtitleDownloadArtifact, String) -> SubtitleDownloadArtifact =
        { _, _, _ ->
            throw SubtitleTranslationException(SubtitleTranslationErrorCode.UNAVAILABLE, "Subtitle translation isn't available.")
        },
    /** A translation the catalog already saved for the request's episode, when a translated choice has none here. */
    private val savedTranslation: suspend (AutomaticEpisodeSubtitleRequest) -> SubtitleDownloadArtifact? = { null },
    private val preparationWaitMs: Long = PREPARED_SUBTITLE_WAIT_MS,
    /** True while the account's OpenSubtitles downloads are kept for the viewer's own picks. */
    private val downloadsReserved: () -> Boolean = { false },
) {
    private val mutex = Mutex()
    /** Subtitles being prepared ahead of play, by [AutomaticEpisodeSubtitleRequest.preparationKey]. */
    private val preparing = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    suspend fun prepare(request: AutomaticEpisodeSubtitleRequest): SubtitleDownloadArtifact? {
        // Opening the episode whose subtitle is being prepared waits for it, within limits, instead
        // of downloading an unchecked file alongside it.
        preparing[request.preparationKey]?.let { pending -> withTimeoutOrNull(preparationWaitMs) { pending.await() } }
        return mutex.withLock {
            if (!isCurrent(request)) return@withLock null
            cached(request)?.let { return@withLock it.takeIf { isCurrent(request) } }
            if (request.policy.translated) {
                val saved = runCatching { savedTranslation(request) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                currentCoroutineContext().ensureActive()
                if (saved != null && isCurrent(request)) {
                    val artifact = saved.copy(delayMs = 0L)
                    save(request, artifact)
                    return@withLock artifact.takeIf { isCurrent(request) }
                }
            }
            val results = search(request.identity, listOf(automaticSubtitleLanguage(request.policy.language)))
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return@withLock null
            val result = bestAutomaticEpisodeSubtitle(request, results) ?: return@withLock null
            val artifact = download(result).copy(delayMs = 0L)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return@withLock null
            save(request, artifact)
            artifact.takeIf { isCurrent(request) }
        }
    }

    /**
     * Prepares the subtitle an episode will get from the viewer's series choice before it plays,
     * following [plan]: a verified [NextEpisodeSubtitlePlan.sourceLanguage] file for exactly that
     * season and episode is the reference; a provider file in the viewer's language is kept only
     * when it lines up with the reference, and otherwise the reference is translated. The result
     * is saved where opening the episode finds it. Without a confident reference nothing is
     * saved. Concurrent calls for one episode share the first.
     */
    suspend fun prepareAhead(request: AutomaticEpisodeSubtitleRequest, plan: NextEpisodeSubtitlePlan): PreparedEpisodeSubtitle {
        val key = request.preparationKey
        val done = CompletableDeferred<Unit>()
        if (preparing.putIfAbsent(key, done) != null) return PreparedEpisodeSubtitle.Skipped("already_preparing")
        try {
            val stale = PreparedEpisodeSubtitle.Skipped("stale")
            if (!isCurrent(request)) return stale
            mutex.withLock { cached(request) }?.let {
                return if (isCurrent(request)) PreparedEpisodeSubtitle.Ready(it, reused = true) else stale
            }
            val identity = request.identity
            val sources = strictEpisodeSubtitleCandidates(identity, search(identity, listOf(plan.sourceLanguage)), plan.sourceLanguage)
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return stale
            if (sources.isEmpty()) return PreparedEpisodeSubtitle.Skipped("no_matching_source")
            var reference: Pair<SubtitleDownloadArtifact, SubtitleTimeline>? = null
            for (candidate in sources.take(MAX_REFERENCE_DOWNLOADS)) {
                if (downloadsReserved()) return PreparedEpisodeSubtitle.Skipped(DOWNLOADS_RESERVED)
                val artifact = download(candidate).copy(delayMs = 0L)
                currentCoroutineContext().ensureActive()
                if (!isCurrent(request)) return stale
                val timeline = subtitleTimeline(artifact.text)
                if (artifact.format == SubtitleFormat.SRT && subtitleFitsEpisodeRuntime(timeline, identity.runtimeMs)) {
                    reference = artifact to timeline
                    break
                }
            }
            val (source, sourceTimeline) = reference ?: return PreparedEpisodeSubtitle.Skipped("runtime_mismatch")
            if (plan.acceptProviderFile) {
                val target = automaticSubtitleLanguage(plan.targetLanguage)
                val native = strictEpisodeSubtitleCandidates(identity, search(identity, listOf(target)), target).firstOrNull()
                currentCoroutineContext().ensureActive()
                if (!isCurrent(request)) return stale
                if (native != null && !downloadsReserved()) {
                    val artifact = download(native).copy(delayMs = 0L)
                    currentCoroutineContext().ensureActive()
                    if (providerFileMatchesReference(subtitleTimeline(artifact.text), sourceTimeline, identity.runtimeMs)) {
                        return saveIfCurrent(request, artifact)
                    }
                }
            }
            if (!plan.translationAvailable) return PreparedEpisodeSubtitle.Skipped("translation_unavailable")
            if (!isCurrent(request)) return stale
            val translated = translate(request, source, plan.targetLanguage).copy(delayMs = 0L)
            currentCoroutineContext().ensureActive()
            return saveIfCurrent(request, translated)
        } finally {
            preparing.remove(key, done)
            done.complete(Unit)
        }
    }

    private suspend fun saveIfCurrent(
        request: AutomaticEpisodeSubtitleRequest,
        artifact: SubtitleDownloadArtifact,
    ): PreparedEpisodeSubtitle = mutex.withLock {
        if (!isCurrent(request)) return@withLock PreparedEpisodeSubtitle.Skipped("stale")
        save(request, artifact)
        PreparedEpisodeSubtitle.Ready(artifact, reused = false)
    }
}

internal sealed interface PreparedEpisodeSubtitle {
    data class Ready(val artifact: SubtitleDownloadArtifact, val reused: Boolean) : PreparedEpisodeSubtitle {
        val translated: Boolean get() = subtitleTranslationId(artifact.resultId) != null
    }
    data class Skipped(val reason: String) : PreparedEpisodeSubtitle
}

/** A reference that fails the runtime check gets one alternative; each try spends an OpenSubtitles download. */
private const val MAX_REFERENCE_DOWNLOADS = 2
/** How long opening an episode waits for its subtitle still being prepared before the usual search. */
internal const val PREPARED_SUBTITLE_WAIT_MS = 120_000L

internal const val DOWNLOADS_RESERVED = "download_quota_reserved"

/** Downloads left at which background preparation stops, so the viewer's own picks still work. */
internal const val PREPARATION_DOWNLOAD_RESERVE = 8

/** How long a low or exhausted quota pauses preparation; the next real download reports it again. */
internal const val PREPARATION_QUOTA_PAUSE_MS = 6L * 60L * 60L * 1_000L

/**
 * The last download quota OpenSubtitles reported. A missing count (some accounts don't report one)
 * reserves nothing; an exhausted quota is recorded as zero.
 */
internal class SubtitlePreparationQuota(private val elapsedRealtimeMs: () -> Long) {
    @Volatile private var reservedUntilMs: Long = Long.MIN_VALUE

    fun record(remainingDownloads: Int?) {
        val remaining = remainingDownloads ?: return
        reservedUntilMs = if (remaining <= PREPARATION_DOWNLOAD_RESERVE) {
            elapsedRealtimeMs() + PREPARATION_QUOTA_PAUSE_MS
        } else {
            Long.MIN_VALUE
        }
    }

    fun reserved(): Boolean = elapsedRealtimeMs() < reservedUntilMs
}
