package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys
import dev.mohamed.openiptv.domain.ProviderType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * A one-time background refresh of recently watched shows whose cached episode lists predate the
 * catalog server's episode metadata (TMDB titles, descriptions, stills).
 *
 * Details and Resume never wait for or start this work. A complete cached episode list still opens
 * from the cache regardless of its age. This job re-reads a
 * bounded set of those lists in the background, one show at a time, from the catalog server's
 * stored collection, which already carries the metadata, and replaces the cached lists. It never
 * asks the server to re-read the IPTV provider (`refresh=true`). The open screens pick up the
 * rewritten rows through the normal catalog invalidation.
 */
internal object EpisodeMetadataWarmupPolicy {
    /** Raise this to run the warm-up once more after a server metadata change. */
    const val VERSION = 1
    /** Continue watching first, then the rest of the recent history. */
    const val SERIES_LIMIT = 40
    /** Runs that stopped on errors before the warm-up gives up for this version. */
    const val MAX_FAILED_RUNS = 3
    const val MAX_CONSECUTIVE_ERRORS = 3
    const val REQUEST_PAUSE_MS = 1_500L
}

/** A provider edition captured when the warm-up was scheduled. */
internal data class EpisodeMetadataWarmupProvider(val id: Long, val configurationRevision: Long)

internal data class EpisodeMetadataWarmupProviderState(
    val type: ProviderType,
    val enabled: Boolean,
    val configurationRevision: Long,
)

/** One provider's played shows (series media ids), newest first. */
internal data class EpisodeMetadataWarmupHistory(
    val continueWatching: List<String>,
    val recentlyPlayed: List<String>,
)

internal data class EpisodeMetadataCacheSummary(
    val complete: Boolean,
    val episodes: Int,
    val anyPlot: Boolean,
    val anyExternalMetadata: Boolean,
    val fetchedAt: Long? = null,
) {
    /**
     * Only a complete cached list in which no episode has a description or any external metadata.
     * A missing or partial list is fetched by Details anyway, and an enriched one needs nothing.
     */
    val needsWarmup: Boolean get() = complete && episodes > 0 && !anyPlot && !anyExternalMetadata

    companion object {
        fun of(cached: CachedSeriesDetails?): EpisodeMetadataCacheSummary? = cached?.let {
            val episodes = it.details.seasons.values.flatten()
            EpisodeMetadataCacheSummary(
                complete = it.complete,
                episodes = episodes.size,
                anyPlot = episodes.any { episode -> episode.plot.isNotBlank() },
                anyExternalMetadata = episodes.any(Episode::hasExternalMetadata),
                fetchedAt = it.fetchedAt,
            )
        }
    }
}

private val EXTERNAL_EPISODE_METADATA_KEYS = setOf(
    EpisodeExternalMetadataKeys.TITLE,
    EpisodeExternalMetadataKeys.TITLE_LANGUAGE,
    EpisodeExternalMetadataKeys.AIR_DATE,
    EpisodeExternalMetadataKeys.SOURCE,
    EpisodeExternalMetadataKeys.LANGUAGE,
    EpisodeExternalMetadataKeys.FIELDS,
    EpisodeExternalMetadataKeys.PLOT_LANGUAGE,
    EpisodeExternalMetadataKeys.MATCH_METHOD,
    EpisodeExternalMetadataKeys.MATCH_CONFIDENCE,
    EpisodeExternalMetadataKeys.STILL_W300,
    EpisodeExternalMetadataKeys.STILL_W780,
    EpisodeExternalMetadataKeys.STILL_ORIGINAL,
)

internal fun Episode.hasExternalMetadata(): Boolean =
    metadata.any { (key, value) -> key in EXTERNAL_EPISODE_METADATA_KEYS && value.isNotBlank() }

/**
 * Continue watching shows first, then the most recently played ones, without duplicates. The bound
 * applies before the cache is read, so a run reads and refreshes at most [limit] shows.
 */
internal suspend fun selectEpisodeMetadataWarmupSeries(
    history: EpisodeMetadataWarmupHistory,
    limit: Int = EpisodeMetadataWarmupPolicy.SERIES_LIMIT,
    summary: suspend (String) -> EpisodeMetadataCacheSummary?,
): List<String> =
    (history.continueWatching + history.recentlyPlayed)
        .filter(String::isNotBlank)
        .distinct()
        .take(limit.coerceAtLeast(0))
        .filter { seriesId -> summary(seriesId)?.needsWarmup == true }

/**
 * Shows the household is following gain episodes after their lists were cached. Every run (startup
 * and app foreground, not one-time) re-reads the old complete lists of the newest Continue watching
 * shows with the warm-up's pacing, so their next-up and autoplay find newly aired episodes.
 */
internal object AiringEpisodesPolicy {
    const val SERIES_LIMIT = 12
}

/** Continue watching shows, newest first and bounded before any cache read, whose list is old. */
internal suspend fun selectAiringEpisodesSeries(
    history: EpisodeMetadataWarmupHistory,
    nowMs: Long,
    limit: Int = AiringEpisodesPolicy.SERIES_LIMIT,
    summary: suspend (String) -> EpisodeMetadataCacheSummary?,
): List<String> =
    history.continueWatching
        .filter(String::isNotBlank)
        .distinct()
        .take(limit.coerceAtLeast(0))
        .filter { seriesId -> seriesEpisodesRevalidationDue(summary(seriesId)?.fetchedAt, nowMs) }

/** The airing revalidation repeats every run: nothing completes it and failures are not charged. */
internal object AiringEpisodesMarkers : EpisodeMetadataWarmupMarkers {
    override fun completed(namespace: String, providerId: Long, version: Int) = false
    override fun failedRuns(namespace: String, providerId: Long, version: Int) = 0
    override fun markCompleted(namespace: String, providerId: Long, version: Int) = Unit
    override fun recordFailedRun(namespace: String, providerId: Long, version: Int) = Unit
}

/** Persisted per account namespace, provider and [EpisodeMetadataWarmupPolicy.VERSION]. */
internal interface EpisodeMetadataWarmupMarkers {
    fun completed(namespace: String, providerId: Long, version: Int): Boolean
    fun failedRuns(namespace: String, providerId: Long, version: Int): Int
    fun markCompleted(namespace: String, providerId: Long, version: Int)
    fun recordFailedRun(namespace: String, providerId: Long, version: Int)
}

/** True when the provider still needs a run: neither completed nor out of attempts. */
internal fun EpisodeMetadataWarmupMarkers.pending(namespace: String, providerId: Long, version: Int): Boolean =
    !completed(namespace, providerId, version) &&
        failedRuns(namespace, providerId, version) < EpisodeMetadataWarmupPolicy.MAX_FAILED_RUNS

internal interface EpisodeMetadataWarmupSource {
    /** The current personalization boundary. */
    fun boundary(): PersonalizationBoundary
    /** The provider as the current account owns it, or null. */
    fun provider(id: Long): EpisodeMetadataWarmupProviderState?
    suspend fun history(providerId: Long, limit: Int): EpisodeMetadataWarmupHistory
    suspend fun cacheSummary(seriesMediaId: String): EpisodeMetadataCacheSummary?
    /** Playback, or the preparation of playback, is running. */
    fun playbackActive(): Boolean
    /**
     * Reads one show's episodes with [read] and replaces its cached list; true when visible screens
     * should re-read it, false when the show is gone (or, for the airing revalidation, unchanged).
     */
    suspend fun refresh(seriesMediaId: String, read: SeriesEpisodeRead): Boolean
    /** Lets visible screens re-read the refreshed rows. */
    fun publishRefreshed()
}

internal enum class EpisodeMetadataWarmupOutcome {
    /** Every captured provider is completed, skipped, or out of attempts. */
    COMPLETED,
    /** Playback started; nothing was charged and the job should run again later. */
    DEFERRED,
    /** The account, session or a provider edition changed; nothing was charged. */
    ABORTED,
    /** Requests kept failing; one attempt was charged and the marker stays unset. */
    FAILED,
}

internal class EpisodeMetadataWarmupRunner(
    private val source: EpisodeMetadataWarmupSource,
    private val markers: EpisodeMetadataWarmupMarkers,
    /** Which of a provider's played shows to re-read; [selectAiringEpisodesSeries] for the airing run. */
    private val select: suspend (EpisodeMetadataWarmupHistory) -> List<String> = { history ->
        selectEpisodeMetadataWarmupSeries(history, summary = source::cacheSummary)
    },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun run(
        namespace: String,
        providers: List<EpisodeMetadataWarmupProvider>,
    ): EpisodeMetadataWarmupOutcome {
        val boundary = source.boundary().takeIf { it.namespace == namespace }
            ?: return EpisodeMetadataWarmupOutcome.ABORTED
        val version = EpisodeMetadataWarmupPolicy.VERSION
        var refreshedAny = false
        try {
            for (expected in providers.distinctBy(EpisodeMetadataWarmupProvider::id)) {
                if (!markers.pending(namespace, expected.id, version)) continue
                if (source.boundary() != boundary) return EpisodeMetadataWarmupOutcome.ABORTED
                val provider = source.provider(expected.id)
                // Only the catalog server adds episode metadata. A provider that was edited,
                // disabled or removed since scheduling is left for a later startup to capture.
                if (provider?.type != ProviderType.CATALOG_SERVER || !provider.enabled ||
                    provider.configurationRevision != expected.configurationRevision) continue
                if (source.playbackActive()) return EpisodeMetadataWarmupOutcome.DEFERRED
                val selected = select(source.history(expected.id, EpisodeMetadataWarmupPolicy.SERIES_LIMIT))
                var attempted = 0
                var failed = 0
                var consecutiveFailures = 0
                for (seriesId in selected) {
                    if (attempted > 0) pause(EpisodeMetadataWarmupPolicy.REQUEST_PAUSE_MS)
                    if (source.playbackActive()) return EpisodeMetadataWarmupOutcome.DEFERRED
                    if (!isCurrent(boundary, expected)) return EpisodeMetadataWarmupOutcome.ABORTED
                    attempted++
                    try {
                        // The stored collection already carries the metadata. A provider refresh
                        // would make the server re-read the IPTV provider for every show, which
                        // takes tens of seconds each while that provider is down.
                        if (source.refresh(seriesId, SeriesEpisodeRead.SERVER_COLLECTION)) refreshedAny = true
                        consecutiveFailures = 0
                    } catch (boundaryChanged: CancellationException) {
                        throw boundaryChanged
                    } catch (boundaryChanged: StaleAccountGenerationException) {
                        throw boundaryChanged
                    } catch (_: Exception) {
                        failed++
                        consecutiveFailures++
                        if (consecutiveFailures >= EpisodeMetadataWarmupPolicy.MAX_CONSECUTIVE_ERRORS) {
                            markers.recordFailedRun(namespace, expected.id, version)
                            return EpisodeMetadataWarmupOutcome.FAILED
                        }
                    }
                }
                if (attempted > 0 && failed == attempted) {
                    markers.recordFailedRun(namespace, expected.id, version)
                    return EpisodeMetadataWarmupOutcome.FAILED
                }
                if (!isCurrent(boundary, expected)) return EpisodeMetadataWarmupOutcome.ABORTED
                markers.markCompleted(namespace, expected.id, version)
            }
            return EpisodeMetadataWarmupOutcome.COMPLETED
        } catch (cancelled: CancellationException) {
            // The repository rejects a read or request whose account boundary went stale with a
            // CancellationException. Only a cancelled worker rethrows here.
            currentCoroutineContext().ensureActive()
            return EpisodeMetadataWarmupOutcome.ABORTED
        } catch (_: StaleAccountGenerationException) {
            return EpisodeMetadataWarmupOutcome.ABORTED
        } finally {
            if (refreshedAny) source.publishRefreshed()
        }
    }

    private fun isCurrent(boundary: PersonalizationBoundary, expected: EpisodeMetadataWarmupProvider): Boolean {
        if (source.boundary() != boundary) return false
        val provider = source.provider(expected.id) ?: return false
        return provider.type == ProviderType.CATALOG_SERVER && provider.enabled &&
            provider.configurationRevision == expected.configurationRevision
    }
}
