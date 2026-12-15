package dev.mohamed.openiptv.ui

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import dev.mohamed.openiptv.playback.EmbeddedSubtitleCues
import dev.mohamed.openiptv.playback.capturedSubtitleTrackFor
import dev.mohamed.openiptv.playback.normalizedSubtitleCueText
import dev.mohamed.openiptv.subtitle.LiveCueKey
import dev.mohamed.openiptv.subtitle.LiveTranslationMarker
import dev.mohamed.openiptv.subtitle.SUBTITLE_TRANSLATION_RESULT_PREFIX
import dev.mohamed.openiptv.subtitle.SubtitleCueAligner
import dev.mohamed.openiptv.subtitle.SubtitleCueAlignmentResult
import dev.mohamed.openiptv.subtitle.SubtitleCueTranslationRequest
import dev.mohamed.openiptv.subtitle.SubtitleTimingAlignment
import dev.mohamed.openiptv.subtitle.capturedCuesToTimeSpans
import dev.mohamed.openiptv.subtitle.rankReferenceSubtitleTracks
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.embeddedSubtitleTrackKey
import dev.mohamed.openiptv.subtitle.inheritedSubtitleTrackIndex
import dev.mohamed.openiptv.subtitle.liveDisplayCues
import dev.mohamed.openiptv.subtitle.liveKey
import dev.mohamed.openiptv.subtitle.liveSubtitleSrt
import dev.mohamed.openiptv.subtitle.liveTranslationBatch
import dev.mohamed.openiptv.subtitle.subtitleTranslationLabel
import java.io.File
import android.util.Log
import android.view.KeyEvent as NativeKeyEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.core.isDirectM3uSeries
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.withoutStaleSportsReminders
import dev.mohamed.openiptv.data.librarySort
import dev.mohamed.openiptv.data.BROWSE_SAVED_ROWS_FRESH_MS
import dev.mohamed.openiptv.data.BROWSE_STALE_SAVED_ROWS_WAIT_MS
import dev.mohamed.openiptv.data.BrowseFeedRead
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.LibraryMediaPage
import dev.mohamed.openiptv.data.LibrarySnapshotChangedException
import dev.mohamed.openiptv.data.LibrarySnapshotPage
import dev.mohamed.openiptv.data.RecommendationSnapshotChangedException
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.data.PersonalizationInteractionType
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.data.ProviderDeleteOutcome
import dev.mohamed.openiptv.data.PlaybackProgressSourceChangedException
import dev.mohamed.openiptv.data.ProviderSaveOutcome
import dev.mohamed.openiptv.data.SeriesEpisodeRead
import dev.mohamed.openiptv.data.contextualResumePositionMs
import dev.mohamed.openiptv.data.recommendationPlaybackOrigin
import dev.mohamed.openiptv.data.StartupScreen
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.data.SUBTITLE_SCOPE_MEDIA
import dev.mohamed.openiptv.data.SUBTITLE_SCOPE_OBSERVED_EPISODE
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.quickSubtitleLanguages
import dev.mohamed.openiptv.subtitle.normalizeSubtitleDelayMs
import dev.mohamed.openiptv.subtitle.MAX_SUBTITLE_DELAY_MS
import dev.mohamed.openiptv.subtitle.quickSubtitleCandidate
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.SubtitleTranslation
import dev.mohamed.openiptv.subtitle.SubtitleTranslationStatus
import dev.mohamed.openiptv.subtitle.primarySubtitleLanguage
import dev.mohamed.openiptv.subtitle.subtitleTranslationErrorMessage
import dev.mohamed.openiptv.subtitle.toSearchResult
import dev.mohamed.openiptv.data.VideoTrackObservation
import dev.mohamed.openiptv.data.withChangedObservedVideoTrack
import dev.mohamed.openiptv.data.withVerifiedSelectableSubtitleTracks
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.CatchupContext
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.VERSIONED_MEDIA_TYPES
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.hasCurrentMeasuredTracks
import dev.mohamed.openiptv.playback.ContainerHeaderReader
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.fillerSkippable
import dev.mohamed.openiptv.domain.nextEpisodeIndex
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.SportsEvent
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ExactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.archiveCovers
import dev.mohamed.openiptv.domain.exactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.compatibleExactMediaWorkSnapshot
import dev.mohamed.openiptv.domain.exactMediaWorkVersions
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.selectContinuationItems
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.compatiblePlaybackProgressSnapshots
import dev.mohamed.openiptv.playback.PreviewVideoQuality
import dev.mohamed.openiptv.playback.LiveOffAirMarks
import dev.mohamed.openiptv.playback.LiveOffAirObservation
import dev.mohamed.openiptv.playback.withLiveOffAirObservation
import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveChannels
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.isLiveOffAir
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.WatchProgressRestore
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.playback.AudioTrackPreference
import dev.mohamed.openiptv.playback.PlaybackActivity
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.reopenStartAt
import dev.mohamed.openiptv.playback.streamOffsetMs
import dev.mohamed.openiptv.playback.PlaybackSessionSummary
import dev.mohamed.openiptv.playback.PlaybackTiming
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import dev.mohamed.openiptv.playback.audioPreferenceMediaId
import dev.mohamed.openiptv.playback.classifyPlaybackResolutionFailure
import dev.mohamed.openiptv.playback.launchExternalPlayer
import dev.mohamed.openiptv.playback.playsAsHls
import dev.mohamed.openiptv.playback.prewarmsRedirectAtOpen
import dev.mohamed.openiptv.playback.toMediaItem
import dev.mohamed.openiptv.subtitle.Media3SubtitleParser
import dev.mohamed.openiptv.subtitle.ParsedMedia3Subtitle
import dev.mohamed.openiptv.subtitle.SubtitleConfigurationStatus
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleMediaIdentity
import dev.mohamed.openiptv.subtitle.SubtitleMediaType
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.AutomaticEpisodeSubtitleRequest
import dev.mohamed.openiptv.subtitle.NextEpisodeSubtitleDecision
import dev.mohamed.openiptv.subtitle.NextEpisodeSubtitlePlan
import dev.mohamed.openiptv.subtitle.PreparedEpisodeSubtitle
import dev.mohamed.openiptv.subtitle.nextEpisodeSubtitleDecision
import dev.mohamed.openiptv.subtitle.nextEpisodeSubtitleDemandReached
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import dev.mohamed.openiptv.subtitle.resolvedSubtitlePreference
import dev.mohamed.openiptv.subtitle.isVersionCopy
import dev.mohamed.openiptv.subtitle.subtitleTranslationId
import dev.mohamed.openiptv.subtitle.SubtitleTimingOrigin
import dev.mohamed.openiptv.subtitle.openSubtitlesRestoreResult
import dev.mohamed.openiptv.subtitle.needsEmbeddedSubtitleFallback
import dev.mohamed.openiptv.subtitle.preferredSubtitleTrackIndex
import kotlin.math.max
import dev.mohamed.openiptv.network.HttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface AppRoute {
    data object Home : AppRoute
    data class Library(val type: ContentType) : AppRoute
    data object Sports : AppRoute
    data object Guide : AppRoute
    data object Search : AppRoute
    data class SearchEditions(val mediaId: String) : AppRoute
    data object Favorites : AppRoute
    data object Recordings : AppRoute
    data object Providers : AppRoute
    data class ProviderEditor(val providerId: Long? = null) : AppRoute
    data object Settings : AppRoute
    data class Details(val mediaId: String) : AppRoute
    data object Player : AppRoute
    data object MultiView : AppRoute
}

/** Route kind for developer timing logs; never includes media or provider identifiers. */
internal fun AppRoute.timingLabel(): String =
    when (this) {
        is AppRoute.Library -> "Library-${type.name}"
        else -> toString().substringBefore('(')
    }

internal fun AppRoute.supportsPersonalizedFeed(): Boolean =
    this == AppRoute.Home ||
        (this is AppRoute.Library && (type == ContentType.MOVIE || type == ContentType.SERIES))

data class HomeRow(
    val title: String,
    val items: List<MediaEntry>,
    val type: ContentType? = null,
    val directPlay: Boolean = false,
)

data class ContinuationFeedState(
    val sections: List<FeedSection> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val loadedProviderId: Long? = null,
    val nextCursor: String? = null,
    val loadingMore: Boolean = false,
    val loadMoreError: String? = null,
    /** Newer recommendation rows held back while [sections] are on screen; see [heldFeedRefresh]. */
    val pendingSections: List<FeedSection>? = null,
    val pendingNextCursor: String? = null,
)

data class FootballFixturesState(
    val items: List<FootballFixture> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val loadedProviderId: Long? = null,
    val anchorAt: Long = 0L,
    val pageIndex: Int = 0,
    val windowStartAt: Long = 0L,
    val windowEndAt: Long = 0L,
)

internal fun FootballFixturesState.beginLoad(
    providerId: Long?,
    anchorAt: Long = this.anchorAt,
    pageIndex: Int = this.pageIndex,
    windowStartAt: Long = this.windowStartAt,
    windowEndAt: Long = this.windowEndAt,
): FootballFixturesState {
    val keepPublishedWindow = loadedProviderId == providerId &&
        this.windowStartAt == windowStartAt && this.windowEndAt == windowEndAt
    return copy(
        items = items.takeIf { keepPublishedWindow }.orEmpty(),
        loading = true,
        error = null,
        anchorAt = anchorAt,
        pageIndex = pageIndex,
        windowStartAt = windowStartAt,
        windowEndAt = windowEndAt,
    )
}

internal fun FootballFixturesState.finishLoad(
    providerId: Long?,
    fixtures: List<FootballFixture>,
): FootballFixturesState = copy(
    items = fixtures,
    loading = false,
    error = null,
    loadedProviderId = providerId,
)

internal fun FootballFixturesState.failLoad(providerId: Long?, message: String): FootballFixturesState = copy(
    items = items.takeIf { loadedProviderId == providerId }.orEmpty(),
    loading = false,
    error = message,
    loadedProviderId = providerId,
)

internal const val LIVE_PROGRAM_CONTEXT_LIMIT = 240
private const val QUICK_SUBTITLE_SEARCH_DELAY_MS = 1_500L
/** A Play request older than this no longer describes the playback that opens. */
private const val PLAYBACK_REQUEST_STAMP_MAX_AGE_MS = 120_000L
internal const val LIVE_TRANSLATION_RESULT_PREFIX = "live-translation:"
private const val LIVE_TRANSLATION_TICK_MS = 500L
private const val STREAM_SYNC_POLL_UNLOCKED_MS = 500L
private const val STREAM_SYNC_POLL_LOCKED_MS = 1_000L
private const val STREAM_SYNC_RECHECK_INTERVAL_MS = 8_000L
private const val STREAM_SYNC_SEEK_THRESHOLD_MS = 12_000L
private const val STREAM_SYNC_FAIL_MIN_CUES = 12
private const val STREAM_SYNC_FAIL_MIN_SPAN_MS = 45_000L
private const val STREAM_SYNC_WAIT_FAIL_MS = 20_000L
/** How long an automatic sync waits for the stream to declare a built-in text subtitle track. */
private const val STREAM_SYNC_AUTO_TRACK_WAIT_MS = 30_000L
/** An automatic sync that has not locked by then gives up and leaves the subtitle as it is. */
private const val STREAM_SYNC_AUTO_GIVE_UP_MS = 180_000L
private const val LIVE_TRANSLATION_RENDER_INTERVAL_MS = 2_000L
internal const val LIBRARY_LIVE_PROGRAM_CONTEXT_LIMIT = 8
internal const val LIVE_LIBRARY_ITEM_LIMIT = 1_000

/** For you holds the viewer's saved channels and this many ranked picks. */
internal const val LIVE_TV_FOR_YOU_LIMIT = 40

/** A Live TV list older than this reads again while on screen: its now and next have moved on. */
internal const val LIVE_TV_LIST_STALE_MS = 3L * 60L * 1_000L

/** The viewer's own lists change only with their own actions, which update them in place. */
internal const val LIVE_TV_PERSONAL_STALE_MS = 2L * 60L * 1_000L

/** Countries and genres change with a catalog publish, a few times a day. */
internal const val LIVE_TV_DIRECTORY_STALE_MS = 15L * 60L * 1_000L
/** A provider's reported stream limit is asked again after this long; an unanswered ask sooner. */
private const val CONNECTION_LIMIT_REFRESH_MS = 6L * 60L * 60L * 1_000L
private const val CONNECTION_LIMIT_RETRY_MS = 10L * 60L * 1_000L
/** The player's Now/Next window around a tune. */
private const val LIVE_PLAYER_PROGRAM_LOOKBACK_MS = 3L * 60L * 60L * 1_000L
private const val LIVE_PLAYER_PROGRAM_LOOKAHEAD_MS = 6L * 60L * 60L * 1_000L
internal const val VOD_LIBRARY_ITEM_LIMIT = 5_000
internal const val REMOTE_LIBRARY_PAGE_SIZE = 500
internal const val LIBRARY_CACHED_BOOTSTRAP_LIMIT = 60
internal const val LIBRARY_ROUTE_PREWARM_LIMIT = 500
internal const val LIBRARY_FAVORITES_LIMIT = 30
internal const val PARENTAL_UNLOCK_DURATION_MS = 30 * 60_000L
internal const val PROGRAM_CONTEXT_ENRICHMENT_TIMEOUT_MS = 6_000L
internal const val FOOTBALL_FIXTURE_WINDOW_MS = 7 * 24 * 3_600_000L
// A request window, not an estimate of match duration: include yesterday's late matches/results.
internal const val FOOTBALL_FIXTURE_LOOKBACK_MS = 24 * 3_600_000L
// Start over finds the programme on air now; a long film or match may have begun hours ago.
internal const val START_OVER_LOOKBACK_MS = 12 * 3_600_000L

/** The guide window read around a catch-up programme's end to find what follows it. */
internal const val CATCHUP_NEXT_PROGRAM_LOOKBEHIND_MS = 5 * 60_000L
internal const val CATCHUP_NEXT_PROGRAM_LOOKAHEAD_MS = 6 * 3_600_000L

internal fun footballFixtureRequestStart(windowStartAt: Long, pageIndex: Int): Long =
    if (pageIndex <= 0) {
        (windowStartAt - FOOTBALL_FIXTURE_LOOKBACK_MS).coerceAtLeast(0L)
    } else {
        windowStartAt
    }

internal fun parentalLeaseActive(nowElapsedRealtime: Long, expiresAtElapsedRealtime: Long): Boolean =
    expiresAtElapsedRealtime > 0L && nowElapsedRealtime < expiresAtElapsedRealtime

internal fun liveProgramContextChannels(entries: Iterable<MediaEntry>, limit: Int = LIVE_PROGRAM_CONTEXT_LIMIT): List<MediaEntry> =
    entries.asSequence()
        .filter(MediaEntry::isLive)
        .distinctBy(MediaEntry::id)
        .take(limit)
        .toList()

internal fun liveProgramChannels(rows: List<HomeRow>, limit: Int = LIVE_PROGRAM_CONTEXT_LIMIT): List<MediaEntry> =
    liveProgramContextChannels(rows.flatMap(HomeRow::items), limit)

internal fun libraryLiveProgramContextChannels(
    state: LibraryState,
    limit: Int = LIBRARY_LIVE_PROGRAM_CONTEXT_LIMIT,
): List<MediaEntry> = liveProgramContextChannels(
    liveLibraryRecommendations(state, System.currentTimeMillis()) + state.favoriteItems + state.items, limit,
)

internal fun libraryMediaLoadLimit(type: ContentType): Int =
    if (type == ContentType.LIVE) LIVE_LIBRARY_ITEM_LIMIT else VOD_LIBRARY_ITEM_LIMIT

internal fun libraryCachedBootstrapLimit(type: ContentType): Int =
    minOf(libraryMediaLoadLimit(type), LIBRARY_CACHED_BOOTSTRAP_LIMIT)

internal fun continueWatchingItems(
    movies: List<MediaEntry>,
    episodes: List<MediaEntry>,
    live: List<MediaEntry> = emptyList(),
    limit: Int = 30,
): List<MediaEntry> =
    (movies + episodes + live)
        .asSequence()
        .filter(MediaEntry::hasMeaningfulResumePosition)
        .distinctBy(MediaEntry::id)
        .sortedWith(
            compareByDescending<MediaEntry> { it.lastPlayedAt ?: 0L }
                .thenBy { it.name.lowercase() },
        )
        .take(limit)
        .toList()

internal fun MediaEntry.hasMeaningfulResumePosition(): Boolean {
    if (resumePositionMs <= 0L) return false
    val duration = durationMs?.takeIf { it > 0L } ?: return true
    return resumePositionMs.toDouble() < duration.toDouble() * RESUME_COMPLETION_THRESHOLD
}

private const val RESUME_COMPLETION_THRESHOLD = 0.92

internal fun providerSaveMessage(outcome: ProviderSaveOutcome, enabled: Boolean): String = when {
    outcome.credentialFinalizationPending && outcome.backgroundWorkSchedulingFailed ->
        "Provider saved. It will finish setting up in the background. Sync it from Providers to load its channels."
    outcome.credentialFinalizationPending ->
        "Provider saved. It will finish setting up in the background."
    outcome.backgroundWorkSchedulingFailed ->
        "Provider saved. Sync it from Providers to load its channels."
    enabled -> "Provider saved. Its channels and titles will load shortly."
    else -> "Provider saved"
}

internal fun providerDeleteMessage(outcome: ProviderDeleteOutcome): String = when {
    outcome.providerRemoved && outcome.credentialCleanupPending ->
        "Provider removed. Encrypted credential cleanup will retry automatically."
    outcome.providerRemoved -> "Provider removed"
    outcome.credentialCleanupPending ->
        "Provider was already removed. Encrypted credential cleanup will retry automatically."
    else -> "Provider was already removed"
}

private suspend fun <T> bestEffort(block: suspend () -> T): T? = try {
    block()
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    null
}

internal suspend fun loadHomeSlicesIndependently(
    feedLoad: suspend CoroutineScope.() -> Unit,
    genericRowsLoad: suspend CoroutineScope.() -> Unit,
) = coroutineScope {
    val feedJob = launch(block = feedLoad)
    val rowsJob = launch(block = genericRowsLoad)
    feedJob.join()
    rowsJob.join()
}

/** Saved shelves are useful before unrelated cached catalog queries complete. */
internal suspend fun loadSavedHomeRowsFirst(
    savedRowsLoad: suspend () -> List<HomeRow>,
    catalogRowsLoad: suspend () -> List<HomeRow>,
    onRows: (List<HomeRow>) -> Unit,
) = coroutineScope {
    val catalogRows = async { catalogRowsLoad() }
    val savedRows = savedRowsLoad()
    if (savedRows.isNotEmpty()) onRows(savedRows)
    val combined = savedRows + catalogRows.await()
    if (combined.isNotEmpty() && combined != savedRows) onRows(combined)
}

internal fun List<FeedSection>.visibleContinuationSections(
    providerId: Long?,
    includeLocked: Boolean = false,
    preserveEmptySections: Boolean = false,
    preferAuthoritativeRecommendations: Boolean = false,
): List<FeedSection> {
    val primaryIdentityKeys = mutableSetOf<String>()
    val grouped = groupBy(FeedSection::id)
    val sectionIds = buildList {
        if (CONTINUE_WATCHING_SECTION_ID in grouped) add(CONTINUE_WATCHING_SECTION_ID)
        grouped.keys.filterTo(this) { it != CONTINUE_WATCHING_SECTION_ID }
    }
    val claimOrder = if (preferAuthoritativeRecommendations) {
        sectionIds.sortedBy { it == "personalized" }
    } else sectionIds
    return claimOrder.mapNotNull { sectionId ->
        val sameSection = grouped.getValue(sectionId)
        val semantic = if (preferAuthoritativeRecommendations) {
            sameSection.any { it.semantic != null }
        } else sameSection.first().isSemanticDiscoverySection()
        val displayedIdentityKeys = if (semantic) {
            mutableSetOf()
        } else {
            primaryIdentityKeys
        }
        fun claim(item: FeedItem): Boolean {
            val keys = item.feedIdentityKeys()
            if (keys.any(displayedIdentityKeys::contains)) return false
            displayedIdentityKeys += keys
            return true
        }
        val eligibleItems = sameSection.flatMap(FeedSection::items)
            .asSequence()
            .filter { item -> providerId == null || item.media.providerId == providerId }
            .filterNot { item ->
                item.media.hidden || item.media.userHidden ||
                    item.parentSeries?.hidden == true || item.parentSeries?.userHidden == true
            }
            .filter { item -> includeLocked || !(item.media.locked || item.parentSeries?.locked == true) }
            .toList()
        val visibleItems = if (sectionId == CONTINUE_WATCHING_SECTION_ID) {
            // Repository, phone and TV all use the same exact-work/event/source policy.
            // Broad discovery keys must not suppress contradictory works in this rail.
            selectContinuationItems(eligibleItems, PERSONALIZED_SECTION_LIMIT).also { selected ->
                selected.flatMapTo(primaryIdentityKeys) { it.feedIdentityKeys() }
            }
        } else {
            val ranked = if (providerId == null) {
                eligibleItems.fairlyInterleavedByProvider(eligibleItems.size)
            } else {
                eligibleItems
            }
            ranked.filter(::claim)
        }
        val nextCursor = sameSection.firstNotNullOfOrNull(FeedSection::nextCursor)
        FeedSection(
            id = sectionId,
            title = sameSection.firstNotNullOfOrNull { it.title.takeIf(String::isNotBlank) }.orEmpty(),
            items = visibleItems,
            nextCursor = nextCursor,
            semantic = sameSection.firstNotNullOfOrNull(FeedSection::semantic),
        ).takeIf { visibleItems.isNotEmpty() || preserveEmptySections }
    }.let { sections ->
        if (preferAuthoritativeRecommendations) sections.sortedBy { sectionIds.indexOf(it.id) } else sections
    }
}

internal fun List<FeedSection>.forLibraryType(type: ContentType): List<FeedSection> {
    if (type != ContentType.MOVIE && type != ContentType.SERIES) return emptyList()
    return mapNotNull { section ->
        section.copy(
            items = section.items.filter { item ->
                when (type) {
                    ContentType.MOVIE -> item.parentSeries == null && item.media.type == ContentType.MOVIE
                    ContentType.SERIES -> item.parentSeries != null ||
                        item.media.type == ContentType.SERIES ||
                        item.media.type == ContentType.EPISODE
                }
            },
        ).takeIf { it.items.isNotEmpty() }
    }
}

internal const val CONTINUE_WATCHING_SECTION_ID = "continue_watching"
/** Rare row-update decisions, kept in optimized builds (which strip debug logs). */
private const val FEED_ROWS_LOG_TAG = "OpenIPTV/Feed"

/**
 * Logs when Continue watching appears or disappears, and which read did it. On 2026-11-14 the Stick
 * showed Home's ranked rows with no Continue watching for a while after a return from the
 * screensaver; the benchmark build kept no line that said why.
 */
private fun logContinueWatchingChange(source: String, before: List<FeedSection>, after: List<FeedSection>) {
    fun List<FeedSection>.continueWatchingCount() =
        firstOrNull { it.id == CONTINUE_WATCHING_SECTION_ID }?.items?.size ?: 0
    val shown = before.continueWatchingCount()
    val now = after.continueWatchingCount()
    if ((shown == 0) == (now == 0)) return
    Log.i(FEED_ROWS_LOG_TAG, "event=continue_watching source=$source items=$now shown=$shown " +
        "rows=${after.count { it.id != CONTINUE_WATCHING_SECTION_ID && it.items.isNotEmpty() }}")
}
/** Browse rows change at most with a coalesced server rebuild; revisits within this reuse them. */
private const val LIBRARY_BROWSE_FRESH_MS = 5 * 60_000L
/** Genres and a genre's titles change only with a catalog refresh; a session reads them about once. */
private const val LIBRARY_GENRES_FRESH_MS = 30 * 60_000L
/** A failed genre read is not repeated by every route refresh. */
private const val LIBRARY_GENRES_RETRY_MS = 60_000L
private const val LIBRARY_GENRE_PAGE_SIZE = 60
private const val PERSONALIZED_SECTION_LIMIT = 30

internal enum class PersonalizedSectionKind { PRIMARY, GENRE, LANGUAGE, ORIGIN }

internal fun FeedSection.personalizedSectionKind(): PersonalizedSectionKind =
    when (semantic?.dimension?.uppercase()) {
        "GENRE" -> PersonalizedSectionKind.GENRE
        "ORIGINAL_LANGUAGE" -> PersonalizedSectionKind.LANGUAGE
        "ORIGIN_COUNTRY" -> PersonalizedSectionKind.ORIGIN
        else -> PersonalizedSectionKind.PRIMARY
    }

internal fun FeedSection.isSemanticDiscoverySection(): Boolean =
    personalizedSectionKind() != PersonalizedSectionKind.PRIMARY

internal fun List<FeedSection>.primaryPersonalizedSections(): List<FeedSection> =
    filterNot(FeedSection::isSemanticDiscoverySection)

internal fun List<FeedSection>.nextPrimaryRecommendationCursor(): String? =
    asSequence()
        // TV omits all taxonomy copies, including dimensions introduced by newer servers.
        // Their cursors must not consume Load More without adding a visible ranked card.
        .filter { section -> section.semantic == null }
        .filterNot { section -> section.id in setOf("personalized", CONTINUE_WATCHING_SECTION_ID) }
        .mapNotNull(FeedSection::nextCursor)
        .firstOrNull()

internal fun FeedItem.feedIdentityKeys(): List<String> =
    feedIdentityKeys((parentSeries ?: media).mediaPresentation().displayTitle)

internal fun FeedItem.feedIdentityKeys(displayTitle: String): List<String> = buildList(5) {
    canonicalWorkId.takeIf(String::isNotBlank)?.let { add("work:$it") }
    val entry = parentSeries ?: media
    entry.metadata["imdb_id"]?.takeIf(String::isNotBlank)?.let { add("imdb:${it.lowercase()}") }
    entry.metadata["tmdb_id"]?.takeIf(String::isNotBlank)?.let { add("tmdb:${entry.type}:$it") }
    add("media:${entry.id}")
    val normalizedTitle = displayTitle
        .lowercase()
        .replace(feedIdentityTitleSeparator, " ")
        .trim()
    if (normalizedTitle.isNotBlank()) {
        add("title:${entry.type}:$normalizedTitle:${entry.year ?: entry.releaseDate.take(4)}")
    }
}

private val feedIdentityTitleSeparator = Regex("[^a-z0-9]+")

/**
 * Preserves each provider's server-ranked order while giving every provider with eligible items
 * a chance to appear before any provider receives its next card.
 */
internal fun List<FeedItem>.fairlyInterleavedByProvider(limit: Int): List<FeedItem> {
    if (limit <= 0 || isEmpty()) return emptyList()
    val queues = groupBy { item -> item.media.providerId }
        .entries
        .map { (_, items) -> ArrayDeque(items) }
        .toMutableList()
    val result = ArrayList<FeedItem>(minOf(limit, size))
    while (result.size < limit && queues.isNotEmpty()) {
        val iterator = queues.iterator()
        while (iterator.hasNext() && result.size < limit) {
            val queue = iterator.next()
            result += queue.removeFirst()
            if (queue.isEmpty()) iterator.remove()
        }
    }
    return result
}

internal fun ContinuationFeedState.beginLoad(providerId: Long?): ContinuationFeedState =
    copy(
        sections = if (loadedProviderId == providerId) sections else emptyList(),
        loading = true,
        error = null,
        nextCursor = nextCursor.takeIf { loadedProviderId == providerId },
        loadingMore = false,
        loadMoreError = null,
        pendingSections = pendingSections.takeIf { loadedProviderId == providerId },
        pendingNextCursor = pendingNextCursor.takeIf { loadedProviderId == providerId },
    )

internal fun ContinuationFeedState.finishLoad(
    providerId: Long?,
    sections: List<FeedSection>,
    nextCursor: String? = null,
): ContinuationFeedState = copy(
    sections = sections,
    loading = false,
    error = null,
    loadedProviderId = providerId,
    nextCursor = nextCursor,
    loadingMore = false,
    loadMoreError = null,
    pendingSections = null,
    pendingNextCursor = null,
)

/**
 * Finishes a background refresh without moving recommendation cards on screen. When [sections]
 * would move them, the shown rows stay (cards take fresh data in place, Continue watching is
 * current) and [sections] wait until the screen is next opened from the menu.
 */
internal fun ContinuationFeedState.finishHeldLoad(
    providerId: Long?,
    sections: List<FeedSection>,
    nextCursor: String? = null,
    /** What the screen shows when opened again; the server's order by default. */
    pending: List<FeedSection> = sections,
): ContinuationFeedState {
    val shown = this.sections
    if (loadedProviderId != providerId || !shown.hasRankedItems() || sameRankedLayout(shown, sections)) {
        return finishLoad(providerId, sections, nextCursor)
    }
    return copy(
        sections = heldFeedRefresh(shown, sections),
        loading = false,
        error = null,
        loadingMore = false,
        loadMoreError = null,
        pendingSections = pending,
        pendingNextCursor = nextCursor,
    )
}

/** The held rows, for a screen opened again from the menu. */
internal fun ContinuationFeedState.releasePending(): ContinuationFeedState {
    val pending = pendingSections ?: return this
    return copy(
        sections = releasedFeedRefresh(sections, pending),
        nextCursor = pendingNextCursor,
        pendingSections = null,
        pendingNextCursor = null,
    )
}

internal fun ContinuationFeedState.publishLocal(providerId: Long?, sections: List<FeedSection>): ContinuationFeedState {
    val keepPublishedSnapshot = loadedProviderId == providerId && this.sections.isNotEmpty()
    val publishedSections = if (keepPublishedSnapshot) {
        // The owned local feed already reconciles current progress with cached provider feeds.
        // Its continuation (including absence after completion/removal) is current. Keep ranked
        // shelves and their stable card keys visible while the independent remote refresh waits.
        val continuation = sections.firstOrNull { it.id == CONTINUE_WATCHING_SECTION_ID }
        val hadContinuation = this.sections.any { it.id == CONTINUE_WATCHING_SECTION_ID }
        val retained = this.sections.mapNotNull { section ->
            if (section.id == CONTINUE_WATCHING_SECTION_ID) continuation else section
        }
        when {
            !hadContinuation && continuation != null -> listOf(continuation) + retained
            retained.hasSameElementsAs(this.sections) -> this.sections
            else -> retained
        }
    } else sections
    return copy(
        sections = publishedSections,
        loading = true,
        error = null,
        loadedProviderId = providerId,
        nextCursor = nextCursor.takeIf { keepPublishedSnapshot },
        loadingMore = false,
        loadMoreError = null,
        pendingSections = pendingSections.takeIf { keepPublishedSnapshot },
        pendingNextCursor = pendingNextCursor.takeIf { keepPublishedSnapshot },
    )
}

internal fun ContinuationFeedState.failLoad(providerId: Long?, message: String): ContinuationFeedState =
    if (loadedProviderId == providerId) {
        copy(loading = false, error = message)
    } else {
        copy(
            sections = emptyList(),
            loading = false,
            error = message,
            loadedProviderId = providerId,
            nextCursor = null,
            loadingMore = false,
            loadMoreError = null,
            pendingSections = null,
            pendingNextCursor = null,
        )
    }

internal fun ContinuationFeedState.beginLoadMore(): ContinuationFeedState =
    copy(loadingMore = true, loadMoreError = null)

internal fun ContinuationFeedState.interruptLoadMore(): ContinuationFeedState =
    if (loadingMore) copy(loadingMore = false) else this

internal fun ContinuationFeedState.appendPage(
    providerId: Long?,
    pageSections: List<FeedSection>,
): ContinuationFeedState {
    if (loadedProviderId != providerId) return this
    val incomingById = pageSections.associateBy(FeedSection::id).toMutableMap()
    val merged = sections.map { section ->
        val incoming = incomingById.remove(section.id) ?: return@map section
        val seen = section.items.flatMapTo(mutableSetOf(), FeedItem::feedIdentityKeys)
        section.copy(
            items = section.items + incoming.items.filter { item ->
                val keys = item.feedIdentityKeys()
                if (keys.any(seen::contains)) false else true.also { seen += keys }
            },
            nextCursor = incoming.nextCursor,
            semantic = incoming.semantic ?: section.semantic,
        )
    } + incomingById.values
    return copy(
        sections = merged,
        nextCursor = merged.nextPrimaryRecommendationCursor(),
        loadingMore = false,
        loadMoreError = null,
    )
}

internal fun ContinuationFeedState.failLoadMore(message: String): ContinuationFeedState =
    copy(loadingMore = false, loadMoreError = message)

private fun ContinuationFeedState.withoutFeedItems(remove: (FeedItem) -> Boolean): ContinuationFeedState {
    fun List<FeedSection>.removing() = mapNotNull { section ->
        section.copy(items = section.items.filterNot(remove)).takeIf { it.items.isNotEmpty() }
    }
    return copy(sections = sections.removing(), pendingSections = pendingSections?.removing())
}

internal fun ContinuationFeedState.without(mediaId: String): ContinuationFeedState =
    withoutFeedItems { it.media.id == mediaId }

internal fun ContinuationFeedState.withoutItem(itemId: String): ContinuationFeedState =
    withoutFeedItems { it.id == itemId }

internal fun ContinuationFeedState.withoutCanonicalWork(canonicalWorkId: String): ContinuationFeedState =
    if (canonicalWorkId.isBlank()) this else withoutFeedItems { item -> item.canonicalWorkId == canonicalWorkId }

internal fun FeedItem.isRecommendation(): Boolean =
    canonicalWorkId.isNotBlank() && deliveryId.isNotBlank()

internal enum class ContinuationPrimaryAction { PLAY, DETAILS }

/** An episode being watched (or the next one) resumes in one press; "View series" stays in the menu. */
internal fun FeedItem.primaryAction(): ContinuationPrimaryAction =
    if (media.type == ContentType.SERIES ||
        (episode != null && parentSeries != null &&
            continuationType != FeedContinuationType.CONTINUE && continuationType != FeedContinuationType.NEXT) ||
        (continuationType == FeedContinuationType.START &&
            (!isRecommendation() || RecommendationAction.PLAY !in allowedActions))
    ) {
        ContinuationPrimaryAction.DETAILS
    } else {
        ContinuationPrimaryAction.PLAY
    }

data class RowScreenLoadRequest(val route: AppRoute, val providerId: Long?)

internal data class RowProgramEnrichmentRequest(
    val load: RowScreenLoadRequest,
    val channelIds: List<String>,
)

internal fun AppUiState.prepareRowScreenLoad(request: RowScreenLoadRequest): AppUiState =
    if (route == request.route && selectedProviderId == request.providerId) {
        val retainCurrentRows = loadedRowScreenRequest == request
        copy(
            homeRows = if (retainCurrentRows) homeRows else emptyList(),
            homePrograms = if (retainCurrentRows) homePrograms else emptyMap(),
            rowScreenError = null,
            busy = true,
        )
    } else {
        this
    }

internal fun AppUiState.applyRowScreenResult(
    request: RowScreenLoadRequest,
    rows: List<HomeRow>,
    programs: Map<String, List<Program>> = emptyMap(),
): AppUiState? =
    if (route == request.route && selectedProviderId == request.providerId) {
        copy(
            homeRows = rows,
            homePrograms = programs,
            rowScreenError = null,
            loadedRowScreenRequest = request,
            busy = false,
        )
    } else {
        null
    }

internal fun AppUiState.applyRowScreenCachedBootstrap(
    request: RowScreenLoadRequest,
    rows: List<HomeRow>,
    expectedRows: List<HomeRow> = emptyList(),
): AppUiState? =
    if (
        route == request.route &&
        selectedProviderId == request.providerId &&
        busy &&
        loadedRowScreenRequest != request &&
        homeRows == expectedRows
    ) {
        copy(
            homeRows = rows,
            homePrograms = emptyMap(),
            rowScreenError = null,
            loadedRowScreenRequest = null,
            busy = true,
        )
    } else {
        null
    }

internal fun AppUiState.applyRowProgramEnrichment(
    request: RowProgramEnrichmentRequest,
    programs: Map<String, List<Program>>,
): AppUiState? =
    if (
        route == request.load.route &&
        selectedProviderId == request.load.providerId &&
        liveProgramChannels(homeRows).map(MediaEntry::id) == request.channelIds
    ) {
        copy(homePrograms = programs)
    } else {
        null
    }

internal fun AppUiState.applyRowScreenFailure(request: RowScreenLoadRequest, message: String): AppUiState? =
    if (route == request.route && selectedProviderId == request.providerId) {
        copy(
            rowScreenError = message,
            busy = false,
            message = UiMessage(text = message),
        )
    } else {
        null
    }

internal fun AppUiState.withFavorite(mediaId: String, favorite: Boolean): AppUiState {
    fun MediaEntry.updated(): MediaEntry = if (id == mediaId) copy(favorite = favorite) else this
    val visibleEntry = sequence {
        yieldAll(library.favoriteItems)
        yieldAll(library.liveRecommendationItems)
        yieldAll(library.items)
        yieldAll(homeRows.flatMap(HomeRow::items))
        yieldAll(searchResults)
        details.entry?.let { yield(it) }
        previousLiveChannel?.let { yield(it) }
    }.firstOrNull { it.id == mediaId }
    val updatedLibraryFavorites = when {
        !favorite -> library.favoriteItems.filterNot { it.id == mediaId }
        visibleEntry == null || visibleEntry.type != library.type || library.loadedRequest == null ->
            library.favoriteItems.map(MediaEntry::updated)
        library.filter.providerId != null &&
            (catalogProviderAliases[visibleEntry.providerId] ?: visibleEntry.providerId) !=
            (catalogProviderAliases[library.filter.providerId] ?: library.filter.providerId) ->
            library.favoriteItems.map(MediaEntry::updated)
        else -> (listOf(visibleEntry.updated()) + library.favoriteItems.map(MediaEntry::updated))
            .distinctBy(MediaEntry::id)
            .sortedWith(compareBy<MediaEntry> { it.name.lowercase() }.thenBy(MediaEntry::id))
            .take(LIBRARY_FAVORITES_LIMIT)
    }
    return copy(
        homeRows = homeRows.map { row -> row.copy(items = row.items.map(MediaEntry::updated)) },
        library = library.copy(
            items = library.items.map(MediaEntry::updated),
            favoriteItems = updatedLibraryFavorites,
            liveRecommendationItems = library.liveRecommendationItems.map(MediaEntry::updated),
        ),
        liveTv = liveTv.withStreamFavorite(mediaId, favorite),
        guide = guide.copy(channels = guide.channels.map(MediaEntry::updated)),
        searchResults = searchResults.map(MediaEntry::updated),
        details = details.copy(entry = details.entry?.updated()),
        currentPlayback = currentPlayback?.let { playback ->
            if (playback.mediaId == mediaId) playback.copy(favorite = favorite) else playback
        },
    )
}

internal fun AppUiState.withVerifiedSelectableSubtitleTracks(
    mediaId: String,
    languages: Set<String>,
    verificationScope: String = SUBTITLE_SCOPE_MEDIA,
): AppUiState = withVisibleMediaUpdated(
    entry = { media ->
        if (media.id == mediaId) media.withVerifiedSelectableSubtitleTracks(languages, verificationScope) else media
    },
)

/** Live rows mostly come from category fills, which the shared visible-media update does not cover. */
internal fun LibraryState.withLiveOffAirObservation(observation: LiveOffAirObservation): LibraryState {
    fun MediaEntry.updated() = if (id == observation.mediaId) withLiveOffAirObservation(observation) else this
    val items = items.mapPreservingIdentity { it.updated() }
    val favoriteItems = favoriteItems.mapPreservingIdentity { it.updated() }
    val livePicks = liveRecommendationItems.mapPreservingIdentity { it.updated() }
    val fills = categoryFills.entries.mapValuesPreservingIdentity { fill -> fill.mapPreservingIdentity { it.updated() } }
    if (items === this.items && favoriteItems === this.favoriteItems && livePicks === liveRecommendationItems &&
        fills === categoryFills.entries
    ) return this
    return copy(
        items = items,
        favoriteItems = favoriteItems,
        liveRecommendationItems = livePicks,
        categoryFills = if (fills === categoryFills.entries) categoryFills else categoryFills.copy(entries = fills),
    )
}

internal fun AppUiState.withLiveOffAirObservation(observation: LiveOffAirObservation): AppUiState {
    val updated = withVisibleMediaUpdated(
        entry = { media -> if (media.id == observation.mediaId) media.withLiveOffAirObservation(observation) else media },
    )
    val library = updated.library.withLiveOffAirObservation(observation)
    return if (library === updated.library) updated else updated.copy(library = library)
}

/**
 * Other copies of a live channel, best first. Copies merge as in browse, within one collection; a
 * channel whose collection is unknown only matches copies from its own category.
 */
internal fun AppUiState.liveChannelCopies(mediaId: String, now: Long = System.currentTimeMillis()): List<MediaEntry> {
    // The catalog already grouped a directory channel's copies, across packages and qualities.
    liveTv.channelOf(mediaId)?.let { channel ->
        return channel.streams.filter { copy ->
            copy.id != mediaId && !copy.hidden && !copy.userHidden && !copy.locked && !copy.isLiveOffAir(now)
        }
    }
    val pool = buildList {
        currentPlayback?.channelList?.let(::addAll)
        addAll(library.items)
        addAll(library.favoriteItems)
        addAll(library.liveRecommendationItems)
        library.categoryFills.entries.values.forEach(::addAll)
        homeRows.forEach { row -> addAll(row.items) }
        addAll(searchResults)
        previousLiveChannel?.let(::add)
    }.filter { it.isLive && (it.id == mediaId || !it.hidden && !it.userHidden && !it.locked) }.distinctBy(MediaEntry::id)
    if (pool.none { it.id == mediaId }) return emptyList()
    val prefixes = library.categories.associate { (it.providerId to it.remoteId) to it.prefix }
    val group = LiveChannels.collapse(pool) { entry ->
        prefixes[entry.providerId to entry.categoryRemoteId]?.takeIf(String::isNotBlank)
            ?: "category:${entry.categoryRemoteId}"
    }.firstOrNull { candidate -> candidate.versions.any { it.id == mediaId } } ?: return emptyList()
    return group.versions.filter { it.id != mediaId && !it.isLiveOffAir(now) }
}

/** Runs once per discovery-preview quality report, so unrelated containers must keep identity. */
internal fun AppUiState.withObservedVideoTrack(observation: VideoTrackObservation): AppUiState =
    withVisibleMediaUpdated(
        entry = { media -> if (media.id == observation.mediaId) media.withChangedObservedVideoTrack(observation) else media },
        episode = { episode ->
            if (episode.id == observation.mediaId) episode.withChangedObservedVideoTrack(observation) else episode
        },
    )

data class LibraryState(
    val type: ContentType = ContentType.LIVE,
    val filter: LibraryFilter = LibraryFilter(),
    val categoryPrefix: LibraryCategoryPrefix? = null,
    val categories: List<Category> = emptyList(),
    val items: List<MediaEntry> = emptyList(),
    val favoriteItems: List<MediaEntry> = emptyList(),
    val liveRecommendationItems: List<MediaEntry> = emptyList(),
    val programs: Map<String, List<Program>> = emptyMap(),
    val loading: Boolean = false,
    val error: String? = null,
    val nextCursor: String? = null,
    val loadingMore: Boolean = false,
    val loadMoreError: String? = null,
    val loadedRequest: LibraryLoadRequest? = null,
    internal val pendingRefreshItemIds: Set<String> = emptySet(),
    internal val categoryFills: LibraryCategoryFills = LibraryCategoryFills(),
)

data class LibraryLoadRequest(val type: ContentType, val providerId: Long?, val filter: LibraryFilter)

/**
 * Category shelves show only part of their categories: the catalog has more pages, or a Live TV
 * collection opened on a per-category sample. Visible shelves then fill from their own category.
 */
internal val LibraryState.categoryShelvesPartial: Boolean
    get() = nextCursor != null ||
        (type == ContentType.LIVE && !filter.categoryPrefix.isNullOrBlank() && filter.query.isBlank())

/** Extra titles for TV category shelves that the loaded catalog page shows only partially. */
data class LibraryCategoryFills(
    val request: LibraryLoadRequest? = null,
    val entries: Map<TvLibraryCategoryKey, List<MediaEntry>> = emptyMap(),
    /** Requested or loaded for [request]; a failed fill is not retried until the request changes. */
    val requested: Set<TvLibraryCategoryKey> = emptySet(),
)

internal fun LibraryState.currentCategoryFills(): LibraryCategoryFills =
    categoryFills.takeIf { it.request != null && it.request == loadedRequest } ?: LibraryCategoryFills(loadedRequest)

internal data class LibraryProgramEnrichmentRequest(
    val load: LibraryLoadRequest,
    val channelIds: List<String>,
)

internal data class LibraryMoreLoadRequest(
    val type: ContentType,
    val providerId: Long?,
    val filter: LibraryFilter,
    val cursor: String,
)

internal fun libraryLoadBaseState(
    current: LibraryState,
    cached: LibraryState?,
    type: ContentType,
    providerId: Long?,
): LibraryState = when {
    // A failed or invalidated page loses its receipt, not the user's current controls.
    // Route entry already restores cached controls in libraryStateForRoute().
    current.type == type && current.filter.providerId == providerId -> current
    cached != null && cached.type == type && cached.filter.providerId == providerId -> cached
    else -> LibraryState(type = type)
}

internal fun LibraryState.prepareLoad(
    type: ContentType,
    providerId: Long?,
    defaultSort: SortMode,
    savedLivePrefix: LibraryCategoryPrefix? = null,
): Pair<LibraryState, LibraryLoadRequest> {
    // A Live TV library that has not loaded yet opens on the viewer's saved collection.
    val freshLivePrefix = savedLivePrefix.takeIf {
        type == ContentType.LIVE && (this.type != type || (loadedRequest == null && categoryPrefix == null))
    }
    val filter = if (this.type == type) {
        this.filter.copy(providerId = providerId, categoryPrefix = freshLivePrefix?.value ?: this.filter.categoryPrefix)
    } else {
        LibraryFilter(providerId = providerId, sortMode = defaultSort, categoryPrefix = freshLivePrefix?.value)
    }
    val request = LibraryLoadRequest(type, providerId, filter)
    val retainCurrentContent = this.type == type && loadedRequest != null
    return copy(
        type = type,
        filter = filter,
        categoryPrefix = freshLivePrefix ?: categoryPrefix.takeIf { this.type == type && type == ContentType.LIVE },
        categories = if (retainCurrentContent) categories else emptyList(),
        items = if (retainCurrentContent) items else emptyList(),
        favoriteItems = if (retainCurrentContent) favoriteItems else emptyList(),
        liveRecommendationItems = if (retainCurrentContent) liveRecommendationItems else emptyList(),
        programs = if (retainCurrentContent) programs else emptyMap(),
        loading = true,
        error = null,
        nextCursor = if (retainCurrentContent) nextCursor else null,
        loadingMore = false,
        loadMoreError = null,
        loadedRequest = if (retainCurrentContent) loadedRequest else null,
        pendingRefreshItemIds = pendingRefreshItemIds.takeIf { loadedRequest == request }.orEmpty(),
    ) to request
}

internal fun LibraryState.applyLoadResult(
    request: LibraryLoadRequest,
    currentProviderId: Long?,
    categories: List<Category>,
    items: List<MediaEntry>,
    programs: Map<String, List<Program>>,
    favoriteItems: List<MediaEntry> = emptyList(),
    nextCursor: String? = null,
): LibraryState? =
    if (type == request.type && currentProviderId == request.providerId && filter == request.filter) {
        copy(
            categories = categories,
            items = if (loadedRequest == request && request.filter.query.isBlank()) {
                stableLibraryRefresh(this.items, items, hasMore = nextCursor != null)
            } else {
                items
            },
            favoriteItems = favoriteItems,
            programs = programs,
            loading = false,
            error = null,
            nextCursor = nextCursor,
            loadingMore = false,
            loadMoreError = null,
            loadedRequest = request,
            pendingRefreshItemIds = if (loadedRequest == request && request.filter.query.isBlank() && nextCursor != null) {
                this.items.mapTo(HashSet(), MediaEntry::id) - items.mapTo(HashSet(), MediaEntry::id)
            } else {
                emptySet()
            },
        )
    } else {
        null
    }

/** A first page cannot tell us whether titles on an already loaded later page were removed. */
internal fun stableLibraryRefresh(
    published: List<MediaEntry>,
    refreshed: List<MediaEntry>,
    hasMore: Boolean,
): List<MediaEntry> {
    if (published.isEmpty()) return refreshed
    val refreshedById = refreshed.associateBy(MediaEntry::id)
    val retained = published.mapNotNull { previous ->
        refreshedById[previous.id] ?: previous.takeIf { hasMore }
    }
    val retainedIds = retained.mapTo(HashSet(), MediaEntry::id)
    return retained + refreshed.filterNot { it.id in retainedIds }
}

internal fun LibraryState.applyCachedBootstrap(
    request: LibraryLoadRequest,
    currentProviderId: Long?,
    cachedCategories: List<Category>,
    cachedItems: List<MediaEntry>,
    cachedFavoriteItems: List<MediaEntry> = emptyList(),
): LibraryState? =
    if (
        type == request.type &&
        currentProviderId == request.providerId &&
        filter == request.filter &&
        loading &&
        loadedRequest == null &&
        items.isEmpty() &&
        favoriteItems.isEmpty()
    ) {
        copy(
            categories = cachedCategories,
            items = cachedItems,
            favoriteItems = cachedFavoriteItems,
            programs = emptyMap(),
            loading = true,
            error = null,
            nextCursor = null,
            loadingMore = false,
            loadMoreError = null,
            loadedRequest = null,
        )
    } else {
        null
    }

internal fun LibraryState.applyLoadFailure(
    request: LibraryLoadRequest,
    currentProviderId: Long?,
    message: String,
): LibraryState? =
    if (type == request.type && currentProviderId == request.providerId && filter == request.filter) {
        copy(
            loading = false,
            error = message,
            loadingMore = false,
            loadMoreError = null,
        )
    } else {
        null
    }

internal fun LibraryState.prepareMoreLoad(providerId: Long?): Pair<LibraryState, LibraryMoreLoadRequest>? {
    val cursor = nextCursor ?: return null
    if (loading || loadingMore) return null
    val request = LibraryMoreLoadRequest(type, providerId, filter, cursor)
    return copy(loadingMore = true, loadMoreError = null) to request
}

internal fun LibraryState.applyMoreLoadResult(
    request: LibraryMoreLoadRequest,
    currentProviderId: Long?,
    loadedItems: List<MediaEntry>,
    newCursor: String?,
): LibraryState? =
    if (
        type == request.type &&
        currentProviderId == request.providerId &&
        filter == request.filter &&
        nextCursor == request.cursor
    ) {
        val loadedById = loadedItems.associateBy(MediaEntry::id)
        val remainingRefreshIds = pendingRefreshItemIds - loadedById.keys
        copy(
            items = (items.map { loadedById[it.id] ?: it } + loadedItems)
                .distinctBy(MediaEntry::id)
                .filterNot { newCursor == null && it.id in remainingRefreshIds },
            nextCursor = newCursor,
            loadingMore = false,
            loadMoreError = null,
            pendingRefreshItemIds = remainingRefreshIds.takeIf { newCursor != null }.orEmpty(),
        )
    } else {
        null
    }

internal fun LibraryState.applyMoreLoadFailure(
    request: LibraryMoreLoadRequest,
    currentProviderId: Long?,
    message: String,
): LibraryState? =
    if (
        type == request.type &&
        currentProviderId == request.providerId &&
        filter == request.filter &&
        nextCursor == request.cursor
    ) {
        copy(loadingMore = false, loadMoreError = message)
    } else {
        null
    }

/**
 * The catalog was republished after the shown pages loaded, so their cursor expired. Keep the
 * shown rows (and Load more, which holds focus) while the first page reloads in place; the
 * ordinary stable refresh then replaces them, and later pages drop titles that disappeared.
 */
internal fun LibraryState.retainThroughChangedSnapshot(
    request: LibraryMoreLoadRequest,
    currentProviderId: Long?,
): LibraryState? =
    if (
        type == request.type &&
        currentProviderId == request.providerId &&
        filter == request.filter &&
        nextCursor == request.cursor
    ) {
        copy(loadingMore = false, loadMoreError = null)
    } else {
        null
    }

internal fun AppUiState.applyLibraryLoadResult(
    request: LibraryLoadRequest,
    categories: List<Category>,
    items: List<MediaEntry>,
    programs: Map<String, List<Program>>,
    favoriteItems: List<MediaEntry> = emptyList(),
    nextCursor: String? = null,
): AppUiState? {
    if (route != AppRoute.Library(request.type)) return null
    val loadedLibrary = library.applyLoadResult(
        request = request,
        currentProviderId = selectedProviderId,
        categories = categories,
        items = items,
        programs = programs,
        favoriteItems = favoriteItems,
        nextCursor = nextCursor,
    ) ?: return null
    return copy(library = loadedLibrary)
}

internal fun AppUiState.applyLibraryCachedBootstrap(
    request: LibraryLoadRequest,
    categories: List<Category>,
    items: List<MediaEntry>,
    favoriteItems: List<MediaEntry> = emptyList(),
): AppUiState? {
    if (route != AppRoute.Library(request.type)) return null
    val bootstrappedLibrary = library.applyCachedBootstrap(
        request = request,
        currentProviderId = selectedProviderId,
        cachedCategories = categories,
        cachedItems = items,
        cachedFavoriteItems = favoriteItems,
    ) ?: return null
    return copy(library = bootstrappedLibrary)
}

internal fun AppUiState.applyLibraryLoadFailure(request: LibraryLoadRequest, message: String): AppUiState? {
    if (route != AppRoute.Library(request.type)) return null
    val failedLibrary = library.applyLoadFailure(request, selectedProviderId, message) ?: return null
    return copy(library = failedLibrary, message = UiMessage(text = message))
}

internal fun AppUiState.applyLibraryLiveRecommendations(
    request: LibraryLoadRequest,
    incoming: List<MediaEntry>,
): AppUiState? {
    if (route != AppRoute.Library(ContentType.LIVE) || library.type != ContentType.LIVE ||
        selectedProviderId != request.providerId || library.filter != request.filter ||
        library.loadedRequest != request) return null
    return copy(library = library.copy(liveRecommendationItems = incoming))
}

internal fun AppUiState.applyLibraryProgramEnrichment(
    request: LibraryProgramEnrichmentRequest,
    programs: Map<String, List<Program>>,
): AppUiState? {
    if (route != AppRoute.Library(request.load.type)) return null
    if (
        selectedProviderId != request.load.providerId ||
        library.type != request.load.type ||
        library.filter != request.load.filter ||
        libraryLiveProgramContextChannels(library).map(MediaEntry::id) != request.channelIds
    ) {
        return null
    }
    return copy(library = library.copy(programs = programs))
}

data class GuideState(
    val channels: List<MediaEntry> = emptyList(),
    val programs: Map<String, List<Program>> = emptyMap(),
    val loadingProgramChannelIds: Set<String> = emptySet(),
    val loadedProgramChannelIds: Set<String> = emptySet(),
    val programLoadErrors: Map<String, String> = emptyMap(),
    val programRetryGeneration: Int = 0,
    /** The schedules held: a week of archive before now and four days ahead, loaded once. */
    val windowStartAt: Long = guideWindowStart(System.currentTimeMillis()),
    val windowHours: Int = GUIDE_WINDOW_HOURS,
    val loading: Boolean = false,
    val error: String? = null,
    /** An empty or failed channel request is a usable presentation, unlike an unattempted load. */
    val channelLoadCompleted: Boolean = false,
    /** The Live TV collection (country) the guide lists, when the viewer chose one. */
    val collectionLabel: String? = null,
    /** Whether only channels with a catalog guide were asked for. */
    val guideOnly: Boolean = false,
    /** The country and provider the listed channels belong to. */
    val collectionPrefix: LibraryCategoryPrefix? = null,
    val collectionProviderId: Long? = null,
    /** The time the TV rows start at after Earlier, Later, a day or opening a programme; null follows now. */
    val viewStartAt: Long? = null,
    /** The time Up and Down keep to in that view; null is now. */
    val viewAnchorAt: Long? = null,
    /** Counts Earlier, Now, Later and day jumps, so the rows move even when a view's time repeats. */
    val viewMoves: Int = 0,
)

internal fun GuideState.retryFailedPrograms(): GuideState = copy(
    programLoadErrors = emptyMap(),
    programRetryGeneration = programRetryGeneration + 1,
)

/**
 * A guide opened hours after the app started still reaches a week back from now. The window moves
 * only when the half hour changes, so the rows reload no more often than that; the viewer's view
 * is a time of its own and stays where it was.
 */
internal fun GuideState.anchoredToNow(now: Long): GuideState {
    val start = guideWindowStart(now)
    return if (windowStartAt != start || windowHours != GUIDE_WINDOW_HOURS) {
        copy(windowStartAt = start, windowHours = GUIDE_WINDOW_HOURS)
    } else {
        this
    }
}

internal data class GuideLoadRequest(val providerId: Long?, val windowStartAt: Long, val windowHours: Int)

internal data class GuideProgramLoadRequest(
    val providerId: Long?,
    val mediaId: String,
    val windowStartAt: Long,
    val windowHours: Int,
)

internal fun GuideState.loadRequest(providerId: Long?): GuideLoadRequest = GuideLoadRequest(providerId, windowStartAt, windowHours)

internal fun GuideState.applyLoadResult(
    request: GuideLoadRequest,
    currentProviderId: Long?,
    channels: List<MediaEntry>,
    programs: Map<String, List<Program>>,
): GuideState? =
    if (currentProviderId == request.providerId && windowStartAt == request.windowStartAt && windowHours == request.windowHours) {
        copy(
            channels = channels,
            programs = programs,
            loadingProgramChannelIds = emptySet(),
            loadedProgramChannelIds = programs.keys,
            programLoadErrors = emptyMap(),
            loading = false,
            error = null,
            channelLoadCompleted = true,
        )
    } else {
        null
    }

internal fun GuideState.applyLoadFailure(
    request: GuideLoadRequest,
    currentProviderId: Long?,
    message: String,
): GuideState? =
    if (currentProviderId == request.providerId && windowStartAt == request.windowStartAt && windowHours == request.windowHours) {
        copy(
            channels = emptyList(),
            programs = emptyMap(),
            loadingProgramChannelIds = emptySet(),
            loadedProgramChannelIds = emptySet(),
            programLoadErrors = emptyMap(),
            loading = false,
            error = message,
            channelLoadCompleted = true,
        )
    } else {
        null
    }

internal fun GuideState.beginProgramLoad(request: GuideProgramLoadRequest): GuideState? =
    if (
        windowStartAt == request.windowStartAt &&
        windowHours == request.windowHours &&
        channels.any { it.id == request.mediaId } &&
        request.mediaId !in loadingProgramChannelIds &&
        request.mediaId !in loadedProgramChannelIds
    ) {
        copy(
            loadingProgramChannelIds = loadingProgramChannelIds + request.mediaId,
            programLoadErrors = programLoadErrors - request.mediaId,
        )
    } else {
        null
    }

internal fun GuideState.applyProgramLoadResult(
    request: GuideProgramLoadRequest,
    currentProviderId: Long?,
    channelPrograms: List<Program>,
): GuideState? =
    if (
        currentProviderId == request.providerId &&
        windowStartAt == request.windowStartAt &&
        windowHours == request.windowHours &&
        channels.any { it.id == request.mediaId }
    ) {
        copy(
            programs = programs + (request.mediaId to channelPrograms),
            loadingProgramChannelIds = loadingProgramChannelIds - request.mediaId,
            loadedProgramChannelIds = loadedProgramChannelIds + request.mediaId,
            programLoadErrors = programLoadErrors - request.mediaId,
        )
    } else {
        null
    }

internal fun GuideState.applyProgramLoadFailure(
    request: GuideProgramLoadRequest,
    currentProviderId: Long?,
    message: String,
): GuideState? =
    if (
        currentProviderId == request.providerId &&
        windowStartAt == request.windowStartAt &&
        windowHours == request.windowHours &&
        channels.any { it.id == request.mediaId }
    ) {
        copy(
            loadingProgramChannelIds = loadingProgramChannelIds - request.mediaId,
            loadedProgramChannelIds = loadedProgramChannelIds - request.mediaId,
            programLoadErrors = programLoadErrors + (request.mediaId to message),
        )
    } else {
        null
    }

internal fun GuideState.applyProgramLoadCancellation(
    request: GuideProgramLoadRequest,
    currentProviderId: Long?,
): GuideState? =
    if (
        currentProviderId == request.providerId &&
        windowStartAt == request.windowStartAt &&
        windowHours == request.windowHours &&
        request.mediaId in loadingProgramChannelIds
    ) {
        copy(loadingProgramChannelIds = loadingProgramChannelIds - request.mediaId)
    } else {
        null
    }

internal fun AppUiState.applyGuideLoadResult(
    request: GuideLoadRequest,
    channels: List<MediaEntry>,
    programs: Map<String, List<Program>>,
): AppUiState? {
    if (route != AppRoute.Guide) return null
    val loadedGuide = guide.applyLoadResult(request, selectedProviderId, channels, programs) ?: return null
    return copy(guide = loadedGuide)
}

internal fun AppUiState.applyGuideLoadFailure(request: GuideLoadRequest, message: String): AppUiState? {
    if (route != AppRoute.Guide) return null
    val failedGuide = guide.applyLoadFailure(request, selectedProviderId, message) ?: return null
    return copy(guide = failedGuide, message = UiMessage(text = message))
}

data class DetailsState(
    val contentRating: ContentRating? = null,
    val ratingSaving: Boolean = false,
    val entry: MediaEntry? = null,
    /** A live channel's guide, from the start of its archive to two days ahead. */
    val programs: List<Program> = emptyList(),
    /** True once that guide read has answered, even with nothing or an error. */
    val programsLoaded: Boolean = false,
    val series: SeriesDetails? = null,
    /** True for a full response or its durable receipt; feed-hydrated rows alone are partial. */
    val seriesQueueComplete: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val seriesLoading: Boolean = false,
    val seriesError: String? = null,
    /** Other exact copies of the selected series or movie; a movie's arrive best first. */
    val seriesVersions: List<MediaEntry> = emptyList(),
    val seriesVersionsLoading: Boolean = false,
    val seriesVersionsError: String? = null,
    val seriesVersionsRequestId: Long = 0L,
    val recommendationOrigin: RecommendationPlaybackOrigin? = null,
)

internal fun AppUiState.applyEpisodePlaybackProgress(
    mediaId: String,
    positionMs: Long,
    durationMs: Long,
    ended: Boolean,
    playedAt: Long,
    expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
): AppUiState {
    val detailsSeries = details.series ?: return this
    val currentEpisode = detailsSeries.seasons.values
        .asSequence()
        .flatten()
        .firstOrNull { it.id == mediaId }
        ?: return this
    if (expectedSnapshot != null) {
        val renderedSnapshot = runCatching {
            detailsSeries.series.playbackProgressSourceSnapshot(
                currentEpisode,
                providers.firstOrNull { it.id == detailsSeries.series.providerId }?.configurationRevision,
            )
        }.getOrNull() ?: return this
        if (!compatiblePlaybackProgressSnapshots(expectedSnapshot, renderedSnapshot)) return this
    }
    val existingPlayedAt = maxOf(
        currentEpisode.watchProgress?.playedAt ?: Long.MIN_VALUE,
        currentEpisode.lastPlayedAt ?: Long.MIN_VALUE,
    )
    if (playedAt < existingPlayedAt) return this

    val normalizedDuration = durationMs
        .coerceAtLeast(0L)
        .takeIf { it > 0L }
        ?: currentEpisode.watchProgress?.durationMs?.takeIf { it > 0L }
        ?: currentEpisode.durationMs?.takeIf { it > 0L }
        ?: 0L
    val normalizedPosition = positionMs.coerceIn(
        minimumValue = 0L,
        maximumValue = normalizedDuration.takeIf { it > 0L } ?: Long.MAX_VALUE,
    )
    // Do not optimistically convert a near-end seek/buffering sample into watched state. Callers
    // set `ended` only for natural completion or an explicit watched action; resume-card
    // visibility may still use the separate near-end presentation threshold.
    val completed = ended
    val updatedEpisode = currentEpisode.copy(
        durationMs = normalizedDuration.takeIf { it > 0L } ?: currentEpisode.durationMs,
        resumePositionMs = if (completed) 0L else normalizedPosition,
        lastPlayedAt = playedAt,
        watchProgress = WatchProgress(
            mediaId = mediaId,
            positionMs = normalizedPosition,
            durationMs = normalizedDuration,
            completed = completed,
            playedAt = playedAt,
            eventId = currentEpisode.watchProgress?.eventId.orEmpty(),
        ),
    )
    fun List<Episode>.withUpdatedEpisode(): List<Episode> =
        map { episode -> if (episode.id == mediaId) updatedEpisode else episode }

    return copy(
        details = details.copy(
            series = detailsSeries.copy(
                seasons = detailsSeries.seasons.mapValues { (_, episodes) -> episodes.withUpdatedEpisode() },
            ),
        ),
        currentPlayback = currentPlayback?.let { playback ->
            val currentProof = playback.progressSourceSnapshot
            val canUpdateQueue = expectedSnapshot == null || currentProof == null ||
                (currentProof.mediaType == ContentType.EPISODE &&
                    compatiblePlaybackProgressSnapshots(expectedSnapshot, currentProof.copy(
                        mediaId = mediaId, seasonNumber = currentEpisode.seasonNumber,
                        episodeNumber = currentEpisode.episodeNumber,
                    )))
            if (canUpdateQueue) playback.copy(episodeQueue = playback.episodeQueue.withUpdatedEpisode()) else playback
        },
    )
}

/** Shows a reversed episode as not watched and not resumable, keeping its known duration. */
internal fun AppUiState.applyEpisodeUnwatched(
    mediaId: String,
    playedAt: Long,
    expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
): AppUiState = applyEpisodePlaybackProgress(
    mediaId = mediaId,
    positionMs = 0L,
    durationMs = 0L,
    ended = false,
    playedAt = playedAt,
    expectedSnapshot = expectedSnapshot,
)

internal data class DetailsLoadRequest(
    val mediaId: String,
    val recommendationOrigin: RecommendationPlaybackOrigin? = null,
    val accountBoundaryEpoch: Long? = null,
    val seriesVersionsRequestId: Long? = null,
    val seriesVersionsMatchContext: ExactMediaWorkMatchContext? = null,
)

internal fun AppUiState.isDetailsLoadActive(request: DetailsLoadRequest): Boolean =
    route == AppRoute.Details(request.mediaId) &&
        (request.accountBoundaryEpoch == null || accountBoundaryEpoch == request.accountBoundaryEpoch)

/** Paint the selected card immediately; detail/episode enrichment can arrive independently. */
internal fun AppUiState.prepareDetailsNavigation(
    mediaId: String,
    origin: RecommendationPlaybackOrigin? = null,
): AppUiState {
    val retained = details.takeIf { it.entry?.id == mediaId }
    val entry = retained?.entry ?: sequenceOf(
        library.items.asSequence(), library.favoriteItems.asSequence(), library.liveRecommendationItems.asSequence(),
        homeRows.asSequence().flatMap { it.items.asSequence() }, searchResults.asSequence(), details.seriesVersions.asSequence(),
        continuationFeed.sections.asSequence().flatMap { section ->
            section.items.asSequence().flatMap { sequenceOf(it.media, it.parentSeries).filterNotNull() }
        },
    ).flatten().firstOrNull { it.id == mediaId }
    // The feed already exposes this owned episode as playable. Keep that same target usable
    // while the coherent database snapshot waits behind a background sync writer.
    val knownSeries = if (retained?.seriesQueueComplete == true || retained?.series != null) retained?.series
        else entry?.let { selected -> knownContinuationEpisode(selected)?.let { episode ->
            SeriesDetails(selected, mapOf(episode.seasonNumber to listOf(episode)))
        } }
    return copy(details = (retained ?: DetailsState()).copy(
        entry = entry,
        series = knownSeries,
        loading = entry == null,
        error = null,
        seriesLoading = entry?.type == ContentType.SERIES && !entry.isDirectM3uSeries() &&
            retained?.seriesQueueComplete != true,
        seriesError = null,
        seriesVersionsLoading = entry?.type in VERSIONED_MEDIA_TYPES,
        seriesVersionsError = null,
        recommendationOrigin = origin,
    ))
}

/** Reuse only an exact current offer, never an inferred episode or a grouped alternate. */
private fun AppUiState.knownContinuationEpisode(entry: MediaEntry): Episode? {
    if (entry.type != ContentType.SERIES || entry.isDirectM3uSeries() || entry.hidden || entry.userHidden) return null
    val profile = providers.singleOrNull { it.id == entry.providerId && it.enabled } ?: return null
    val includeLocked = !settings.adultContentHidden || parentalUnlocked
    if (entry.locked && !includeLocked) return null
    fun currentConfiguration(media: MediaEntry): Boolean =
        media.metadata[CATALOG_EXACT_WORK_CONFIGURATION_REVISION]?.let {
            it.toLongOrNull() == profile.configurationRevision
        } ?: true
    if (!currentConfiguration(entry)) return null
    val context = entry.exactMediaWorkMatchContext()
    val candidates = continuationFeed.sections.asSequence()
        .filter { it.id == CONTINUE_WATCHING_SECTION_ID }
        .flatMap { it.items.asSequence() }
        .filter { item ->
            val parent = item.parentSeries
            val episode = item.episode
            val parentContext = parent?.exactMediaWorkMatchContext()
            val feedRoots = item.exactWorkRootIds ?: parentContext?.localRootIds
            (item.continuationType == FeedContinuationType.CONTINUE || item.continuationType == FeedContinuationType.NEXT) &&
                // A household viewer's feed is stamped with that viewer's own namespace while the
                // provider stays account-owned. Only the captured viewer's items qualify; Main, a
                // sibling viewer or another account never does.
                item.personalizationNamespace == (viewerPersonalizationNamespace ?: profile.ownerNamespace) &&
                parent != null && parent.type == ContentType.SERIES && parent.id == entry.id &&
                parent.providerId == entry.providerId && parent.remoteId == entry.remoteId &&
                !parent.hidden && !parent.userHidden && (!parent.locked || includeLocked) &&
                currentConfiguration(parent) && parentContext != null && parentContext.identity == context.identity &&
                parentContext.catalogContext == context.catalogContext &&
                (context.localRootIds == null || feedRoots == null || context.localRootIds == feedRoots) &&
                episode != null && episode.id == item.media.id && item.media.type == ContentType.EPISODE &&
                item.media.providerId == entry.providerId && currentConfiguration(item.media) &&
                !item.media.hidden && !item.media.userHidden &&
                (!item.media.locked || includeLocked) && episode.providerId == entry.providerId &&
                episode.seriesRemoteId == entry.remoteId && episode.seasonNumber >= 0 && episode.episodeNumber > 0 &&
                episode.streamUrl.isNotBlank() && episode.watchProgress?.removed != true &&
                episode.watchProgress?.completed != true && item.progress?.removed != true &&
                episode.watchProgress?.mediaId?.let { it == episode.id } != false &&
                item.progress?.mediaId?.let { it == episode.id } != false &&
                (item.continuationType == FeedContinuationType.NEXT || episode.hasMeaningfulResumePosition())
        }.toList()
    return selectContinuationItems(candidates).firstOrNull()?.episode
}

/** Never publish a restored Details route with the departing version's card or queue. */
internal fun AppUiState.prepareDetailsRouteTransition(route: AppRoute): AppUiState =
    (if (route is AppRoute.Details && details.entry?.id != route.mediaId) {
        prepareDetailsNavigation(route.mediaId)
    } else {
        this
    }).copy(route = route)

internal fun AppUiState.canResumeDetailsAfterPlayer(route: AppRoute): Boolean =
    route is AppRoute.Details && details.hasCompleteSnapshot(route.mediaId)

/** A full queue is optional enrichment: it must never gate opening the current episode. */
internal fun AppUiState.applyPlaybackSeriesDetails(opened: PlaybackSpec, series: SeriesDetails): AppUiState {
    val current = currentPlayback?.takeIf {
        it.mediaId == opened.mediaId && it.playbackAttempt == opened.playbackAttempt &&
            it.progressAccountEpoch == opened.progressAccountEpoch &&
            it.progressAccountNamespace == opened.progressAccountNamespace
    } ?: return this
    val priorEpisodes = current.episodeQueue.associateBy(Episode::id)
    val episodes = series.seasons.toSortedMap().values.flatten().map { incoming ->
        val prior = priorEpisodes[incoming.id]
        if (prior != null && (prior.watchProgress?.playedAt ?: prior.lastPlayedAt ?: 0L) >
            (incoming.watchProgress?.playedAt ?: incoming.lastPlayedAt ?: 0L)
        ) incoming.copy(
            watchProgress = prior.watchProgress,
            resumePositionMs = prior.resumePositionMs,
            lastPlayedAt = prior.lastPlayedAt,
        ) else incoming
    }
    val index = episodes.indexOfFirst { it.id == current.mediaId }
    if (index < 0) return this
    return copy(
        currentPlayback = current.copy(episodeQueue = episodes, selectedEpisodeIndex = index, episodeQueueComplete = true),
        details = if (details.entry?.id == series.series.id) details.copy(
            series = series.copy(seasons = episodes.groupBy(Episode::seasonNumber)),
            seriesQueueComplete = true, seriesLoading = false, seriesError = null,
        ) else details,
    )
}

private fun DetailsState.hasCompleteSnapshot(mediaId: String): Boolean =
    entry?.id == mediaId && !loading && error == null && !seriesVersionsLoading &&
        // A channel left before its schedule answered reads it again on the way back.
        (!entry.isLive || programsLoaded) &&
        (entry.type != ContentType.SERIES || entry.isDirectM3uSeries() ||
            (!seriesLoading && seriesError == null && seriesQueueComplete))

internal fun AppUiState.applyDetailsResult(
    request: DetailsLoadRequest,
    entry: MediaEntry,
    programs: List<Program>,
    series: SeriesDetails?,
): AppUiState? =
    if (isDetailsLoadActive(request)) {
        copy(
            details = DetailsState(
                entry = entry,
                programs = programs,
                programsLoaded = true,
                series = series,
                loading = false,
                recommendationOrigin = request.recommendationOrigin,
            ),
        )
    } else {
        null
    }

internal fun AppUiState.applyDetailsEntryResult(
    request: DetailsLoadRequest,
    entry: MediaEntry,
): AppUiState? {
    if (!isDetailsLoadActive(request)) return null
    val retained = details.takeIf { it.entry?.id == entry.id } ?: DetailsState()
    val versionsContextChanged = entry.type in VERSIONED_MEDIA_TYPES &&
        retained.entry?.type == entry.type &&
        retained.entry.exactMediaWorkMatchContext() != entry.exactMediaWorkMatchContext()
    return copy(details = retained.copy(
        entry = entry,
        loading = false,
        seriesLoading = entry.type == ContentType.SERIES && !entry.isDirectM3uSeries() &&
            (details.entry?.id != entry.id || details.seriesLoading ||
                (details.series == null && details.seriesError == null)),
        // Discovery facts can change without changing this show's own IDs/title. Drop
        // invalid offers immediately; keep the selected season and hydrated episode queue.
        seriesVersions = if (versionsContextChanged) exactMediaWorkVersions(entry, retained.seriesVersions)
            else retained.seriesVersions,
        // The child discovery coroutine starts later. Pending Back focus must survive
        // this first card publication even when neither cache has returned yet.
        seriesVersionsLoading = entry.type in VERSIONED_MEDIA_TYPES &&
            (details.entry?.id != entry.id || details.entry?.type != entry.type ||
                details.seriesVersionsLoading || versionsContextChanged),
        seriesVersionsError = if (versionsContextChanged) null else retained.seriesVersionsError,
        error = null,
        recommendationOrigin = request.recommendationOrigin,
    ))
}

internal fun AppUiState.applyDetailsLoadFailure(
    request: DetailsLoadRequest,
    message: String,
): AppUiState? =
    if (isDetailsLoadActive(request)) {
        copy(
            details = DetailsState(
                loading = false,
                error = message,
                recommendationOrigin = request.recommendationOrigin,
            ),
        )
    } else {
        null
    }

/** Publishes the whole guide read, untrimmed; a failed read (null) keeps what was already shown. */
internal fun AppUiState.applyDetailsPrograms(
    request: DetailsLoadRequest,
    programs: List<Program>?,
): AppUiState? =
    if (isDetailsLoadActive(request) && details.entry?.id == request.mediaId) {
        copy(details = details.copy(programs = programs ?: details.programs, programsLoaded = true))
    } else {
        null
    }

internal fun AppUiState.applySeriesDetailsResult(
    request: DetailsLoadRequest,
    series: SeriesDetails?,
    completeSnapshot: Boolean = false,
    refreshing: Boolean = series != null && !completeSnapshot,
): AppUiState? =
    if (isDetailsLoadActive(request) && details.entry?.id == request.mediaId) {
        copy(details = details.copy(
            series = series,
            seriesQueueComplete = series != null && completeSnapshot,
            // Continuation feeds may cache just one episode. Keep the full-catalog request
            // pending until its response arrives, even while those cached episodes are visible.
            seriesLoading = refreshing,
            seriesError = null,
        ))
    } else {
        null
    }

internal fun AppUiState.applySeriesDetailsFailure(
    request: DetailsLoadRequest,
    message: String,
): AppUiState? =
    if (isDetailsLoadActive(request) && details.entry?.id == request.mediaId) {
        copy(details = details.copy(seriesLoading = false, seriesError = message))
    } else {
        null
    }

internal fun AppUiState.applySeriesVersionsResult(
    request: DetailsLoadRequest,
    versions: List<MediaEntry>,
    refreshing: Boolean = false,
    currentEntry: MediaEntry? = null,
): AppUiState? {
    val selected = details.entry ?: return null
    if (!isDetailsLoadActive(request) || selected.id != request.mediaId ||
        (request.seriesVersionsRequestId != null && details.seriesVersionsRequestId != request.seriesVersionsRequestId) ||
        (request.seriesVersionsMatchContext != null &&
            selected.exactMediaWorkMatchContext() != request.seriesVersionsMatchContext)) return null
    if (currentEntry != null && (currentEntry.id != request.mediaId || currentEntry.type != selected.type ||
        currentEntry.type !in VERSIONED_MEDIA_TYPES ||
        !compatibleExactMediaWorkSnapshot(selected.exactMediaWorkIdentity(), currentEntry.exactMediaWorkIdentity()))) return null
    // Discovery can import its anchor even with no alternatives or changed checkpoints.
    // Publish current facts and offers together, without a second provider request.
    val published = if (currentEntry == null) this else applyDetailsEntryResult(request, currentEntry) ?: return null
    return published.copy(details = published.details.copy(
        seriesVersions = if (currentEntry == null) versions else exactMediaWorkVersions(currentEntry, versions),
        seriesVersionsLoading = refreshing,
        seriesVersionsError = null,
    ))
}

/** A header read stops after this long; the next copy is tried instead. */
private const val VERSION_HEADER_READ_TIMEOUT_MS = 20_000L

/** Movies only, once per session, and not when the catalog measured the copy within 30 days. */
internal fun shouldReadVersionHeader(
    entry: MediaEntry,
    measured: Map<String, MeasuredTracks>,
    attempted: Set<String>,
    nowMs: Long,
): Boolean = entry.type == ContentType.MOVIE && !entry.isLive && entry.id !in measured && entry.id !in attempted &&
    !entry.hasCurrentMeasuredTracks(nowMs)

private fun MediaEntry.noLongerAvailableMessage(): String =
    if (type == ContentType.MOVIE) "This movie is no longer available." else "This series is no longer available."

internal fun AppUiState.applySeriesVersionsFailure(
    request: DetailsLoadRequest,
    message: String,
): AppUiState? =
    if (isDetailsLoadActive(request) && details.entry?.id == request.mediaId &&
        (request.seriesVersionsRequestId == null || details.seriesVersionsRequestId == request.seriesVersionsRequestId) &&
        (request.seriesVersionsMatchContext == null ||
            details.entry.exactMediaWorkMatchContext() == request.seriesVersionsMatchContext)) {
        copy(details = details.copy(seriesVersionsLoading = false, seriesVersionsError = message))
    } else null

data class ProviderEditorState(
    val profile: ProviderProfile? = null,
    val secrets: ProviderSecrets = ProviderSecrets(),
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
)

internal data class ProviderEditorLoadRequest(val providerId: Long?)

internal fun AppUiState.isProviderEditorLoadActive(request: ProviderEditorLoadRequest): Boolean =
    route == AppRoute.ProviderEditor(request.providerId)

internal fun AppUiState.prepareProviderEditorLoad(request: ProviderEditorLoadRequest): AppUiState? =
    if (isProviderEditorLoadActive(request)) {
        copy(providerEditor = ProviderEditorState(loading = true))
    } else {
        null
    }

internal fun AppUiState.applyProviderEditorResult(
    request: ProviderEditorLoadRequest,
    profile: ProviderProfile?,
    secrets: ProviderSecrets,
): AppUiState? =
    if (isProviderEditorLoadActive(request)) {
        copy(providerEditor = ProviderEditorState(profile = profile, secrets = secrets))
    } else {
        null
    }

internal fun AppUiState.applyProviderEditorLoadFailure(
    request: ProviderEditorLoadRequest,
    message: String,
): AppUiState? =
    if (isProviderEditorLoadActive(request)) {
        copy(providerEditor = ProviderEditorState(error = message))
    } else {
        null
    }

internal data class ProviderEditorSaveRequest(val id: Long, val providerId: Long?)

internal fun ProviderEditorSaveRequest.accepts(profile: ProviderProfile): Boolean =
    profile.id == (providerId ?: 0L)

internal fun AppUiState.isProviderEditorSaveActive(request: ProviderEditorSaveRequest): Boolean =
    route == AppRoute.ProviderEditor(request.providerId)

internal fun AppUiState.prepareProviderEditorSave(request: ProviderEditorSaveRequest): AppUiState? =
    if (isProviderEditorSaveActive(request)) {
        copy(providerEditor = providerEditor.copy(saving = true, error = null))
    } else {
        null
    }

internal fun AppUiState.applyProviderEditorSaveSuccess(request: ProviderEditorSaveRequest): AppUiState? =
    if (isProviderEditorSaveActive(request)) {
        copy(providerEditor = ProviderEditorState())
    } else {
        null
    }

internal fun AppUiState.applyProviderEditorSaveFailure(request: ProviderEditorSaveRequest, message: String): AppUiState? =
    if (isProviderEditorSaveActive(request)) {
        copy(providerEditor = providerEditor.copy(saving = false, error = message))
    } else {
        null
    }

data class UiMessage(
    val id: Long = System.nanoTime(),
    val text: String,
    val actionLabel: String? = null,
    val actionToken: FeedUndoAction? = null,
)

sealed interface FeedUndoAction {
    data class WatchProgress(val restore: WatchProgressRestore) : FeedUndoAction
    data class Recommendation(val item: FeedItem, val feedbackEventId: String) : FeedUndoAction
    /** Not for me from a card's menu: Undo puts back the title's earlier rating and the card. */
    data class Rating(val item: FeedItem, val target: MediaEntry, val previous: ContentRating?) : FeedUndoAction
}

data class SearchLoadRequest(
    val query: String,
    val providerId: Long?,
    val id: Long = 0L,
)

internal data class SearchProgramEnrichmentRequest(
    val search: SearchLoadRequest,
    val channelIds: List<String>,
)

internal data class PreparedSearchLoad(val state: AppUiState, val request: SearchLoadRequest?)

internal fun AppUiState.prepareSearchLoad(query: String, requestId: Long = 0L): PreparedSearchLoad {
    if (query.isBlank()) {
        return PreparedSearchLoad(
            state = copy(
                searchQuery = query,
                searchResults = emptyList(),
                searchPrograms = emptyMap(),
                searchLoading = false,
                searchResultsComplete = true,
                searchError = null,
                loadedSearchRequest = null,
                activeSearchRequest = null,
            ),
            request = null,
        )
    }
    val request = SearchLoadRequest(query, selectedProviderId, requestId)
    val retainCurrentResults = loadedSearchRequest?.matches(query, selectedProviderId) == true
    return PreparedSearchLoad(
        state = copy(
            searchQuery = query,
            searchResults = if (retainCurrentResults) searchResults else emptyList(),
            searchPrograms = if (retainCurrentResults) searchPrograms else emptyMap(),
            searchLoading = true,
            searchResultsComplete = false,
            searchError = null,
            loadedSearchRequest = if (retainCurrentResults) loadedSearchRequest else null,
            activeSearchRequest = request,
        ),
        request = request,
    )
}

internal fun SearchLoadRequest.matches(query: String, providerId: Long?): Boolean =
    this.query == query && this.providerId == providerId

internal fun AppUiState.shouldStartSearchLoad(query: String, force: Boolean = false): Boolean {
    if (force) return true
    if (query.isBlank()) {
        return searchQuery.isNotBlank() ||
            searchResults.isNotEmpty() ||
            searchPrograms.isNotEmpty() ||
            searchLoading ||
            searchError != null ||
            loadedSearchRequest != null
    }
    if (searchQuery != query) return true
    if (loadedSearchRequest?.matches(query, selectedProviderId) == true &&
        (searchResultsComplete || searchError != null)
    ) return false
    if (searchLoading && activeSearchRequest != null) return false
    return true
}

internal fun AppUiState.interruptActiveSearchLoad(): AppUiState =
    if (searchLoading || activeSearchRequest != null) {
        copy(searchLoading = false, activeSearchRequest = null)
    } else {
        this
    }

internal fun AppUiState.withSelectedProvider(providerId: Long?): AppUiState {
    val providerChanged = providerId != selectedProviderId
    val clearRows = providerChanged && (route == AppRoute.Home || route == AppRoute.Favorites)
    val clearFeed = providerChanged && route.supportsPersonalizedFeed()
    val clearLibrary = providerChanged && route is AppRoute.Library
    val clearFixtures = providerChanged && (
        route == AppRoute.Home || route == AppRoute.Sports ||
            (route is AppRoute.Library && route.type == ContentType.LIVE)
        )
    val clearGuide = providerChanged && route == AppRoute.Guide
    val clearSearch = providerChanged && (
        searchResults.isNotEmpty() ||
            searchLoading ||
            searchError != null ||
            loadedSearchRequest != null ||
            activeSearchRequest != null
        )
    return copy(
        selectedProviderId = providerId,
        homeRows = if (clearRows) emptyList() else homeRows,
        continuationFeed = if (clearFeed) ContinuationFeedState(loading = true) else continuationFeed,
        footballFixtures = if (clearFixtures) FootballFixturesState(loading = true) else footballFixtures,
        homePrograms = if (clearRows) emptyMap() else homePrograms,
        rowScreenError = if (clearRows) null else rowScreenError,
        loadedRowScreenRequest = if (clearRows) null else loadedRowScreenRequest,
        busy = if (clearRows) true else busy,
        library = if (clearLibrary) {
            library.copy(
                filter = library.filter.copy(
                    providerId = providerId, categoryRemoteId = null, categoryProviderId = null, categoryPrefix = null,
                ),
                categoryPrefix = null,
                categories = emptyList(),
                items = emptyList(),
                favoriteItems = emptyList(),
                liveRecommendationItems = emptyList(),
                programs = emptyMap(),
                loading = true,
                error = null,
                nextCursor = null,
                loadingMore = false,
                loadMoreError = null,
                loadedRequest = null,
                pendingRefreshItemIds = emptySet(),
            )
        } else {
            library
        },
        guide = if (clearGuide) {
            guide.copy(
                channels = emptyList(),
                programs = emptyMap(),
                loadingProgramChannelIds = emptySet(),
                loadedProgramChannelIds = emptySet(),
                programLoadErrors = emptyMap(),
                loading = true,
                error = null,
                channelLoadCompleted = false,
            )
        } else {
            guide
        },
        searchResults = if (clearSearch) emptyList() else searchResults,
        searchPrograms = if (clearSearch) emptyMap() else searchPrograms,
        searchResultsComplete = if (clearSearch) true else searchResultsComplete,
        searchError = if (clearSearch) null else searchError,
        loadedSearchRequest = if (clearSearch) null else loadedSearchRequest,
        activeSearchRequest = if (clearSearch) null else activeSearchRequest,
        searchLoading = when {
            providerChanged && route == AppRoute.Search && searchQuery.isNotBlank() -> true
            providerChanged -> false
            else -> searchLoading
        },
    )
}

internal data class ProviderListUpdate(val state: AppUiState, val selectedProviderChanged: Boolean)

internal fun AppUiState.withAvailableProviders(
    providers: List<ProviderProfile>,
    catalogProviderAliases: Map<Long, Long> = emptyMap(),
): ProviderListUpdate {
    val selected = selectedProviderId?.takeIf { selectedId -> providers.any { it.id == selectedId && it.enabled } }
    val changed = selected != selectedProviderId
    val updated = if (changed) withSelectedProvider(selected) else this
    return ProviderListUpdate(
        updated.copy(
            providers = providers,
            catalogProviderAliases = catalogProviderAliases,
            completedLocalRouteLoads = updated.completedLocalRouteLoads + AppRoute.Providers,
        ),
        selectedProviderChanged = changed,
    )
}

internal fun AppUiState.applySearchResult(
    request: SearchLoadRequest,
    results: List<MediaEntry>,
    programs: Map<String, List<Program>> = emptyMap(),
    isComplete: Boolean = true,
): AppUiState? =
    if (
        route == AppRoute.Search &&
        searchQuery == request.query &&
        selectedProviderId == request.providerId &&
        (activeSearchRequest == request || activeSearchRequest == null && request.id == 0L && searchLoading)
    ) {
        val visibleIds = results.mapTo(mutableSetOf(), MediaEntry::id)
        copy(
            searchResults = results,
            searchPrograms = searchPrograms.filterKeys(visibleIds::contains) + programs,
            searchLoading = !isComplete,
            searchResultsComplete = isComplete,
            searchError = null,
            loadedSearchRequest = request,
            activeSearchRequest = request.takeUnless { isComplete },
        )
    } else {
        null
    }

internal fun AppUiState.applySearchFailure(request: SearchLoadRequest, message: String): AppUiState? =
    if (
        route == AppRoute.Search &&
        searchQuery == request.query &&
        selectedProviderId == request.providerId &&
        (activeSearchRequest == request || activeSearchRequest == null && request.id == 0L && searchLoading)
    ) {
        copy(
            searchLoading = false,
            searchError = message,
            loadedSearchRequest = loadedSearchRequest ?: request,
            activeSearchRequest = null,
            message = UiMessage(text = message),
        )
    } else {
        null
    }

internal fun AppUiState.applySearchProgramEnrichment(
    request: SearchProgramEnrichmentRequest,
    programs: Map<String, List<Program>>,
): AppUiState? =
    if (
        route == AppRoute.Search &&
        searchQuery == request.search.query &&
        selectedProviderId == request.search.providerId &&
        loadedSearchRequest == request.search &&
        liveProgramContextChannels(searchResults).map(MediaEntry::id) == request.channelIds
    ) {
        copy(searchPrograms = programs)
    } else {
        null
    }

internal const val SEARCH_RESULT_LIMIT = 300

internal fun List<MediaEntry>.visibleItems(settings: AppSettings, parentalUnlocked: Boolean): List<MediaEntry> =
    visibleItems(settings, parentalUnlocked, showUserHidden = false)

internal fun List<MediaEntry>.visibleItems(
    settings: AppSettings,
    parentalUnlocked: Boolean,
    showUserHidden: Boolean,
): List<MediaEntry> =
    filterNot {
        it.hidden || it.isProviderDecoration() || (!showUserHidden && it.userHidden) ||
            settings.adultContentHidden && it.locked && !parentalUnlocked
    }

internal fun MediaEntry.isProviderDecoration(): Boolean =
    PROVIDER_DECORATION_TITLE.matches(name.trim())

private val PROVIDER_DECORATION_TITLE = Regex("^#{3,}.*#{3,}$")

internal fun List<Category>.visibleCategories(includeLocked: Boolean): List<Category> =
    filterNot { it.hidden || it.locked && !includeLocked }

internal fun LibraryState.clearSelectedLockedCategory(): LibraryState {
    val selectedCategory = categories.firstOrNull {
        it.remoteId == filter.categoryRemoteId &&
            it.providerId == filter.categoryProviderId
    }
    return if (selectedCategory?.locked == true) {
        copy(
            filter = filter.copy(
                categoryRemoteId = null,
                categoryProviderId = null,
            ),
        )
    } else {
        this
    }
}

internal fun List<MediaEntry>.visibleSearchResults(
    settings: AppSettings,
    parentalUnlocked: Boolean,
    limit: Int = SEARCH_RESULT_LIMIT,
): List<MediaEntry> =
    visibleItems(settings, parentalUnlocked).take(limit)

internal data class ChannelSwitchTarget(val entry: MediaEntry, val index: Int)

internal data class PlaybackOpenRequest(
    val id: Long,
    val mediaId: String,
    val personalizationBoundary: PersonalizationBoundary? = null,
)

internal fun PlaybackOpenRequest.isCurrent(latestId: Long): Boolean =
    id == latestId

internal data class PlaybackRetryRequest(
    val id: Long,
    val mediaId: String,
    val playbackAttempt: Long,
    val personalizationBoundary: PersonalizationBoundary? = null,
)

/**
 * A live source may need a fresh URI. So does catch-up: its retry opens the programme's archive
 * again where the viewer was ([AppViewModel.retryCurrentPlayback]), never the channel's live stream.
 */
internal fun PlaybackSpec.shouldRefreshOnRetry(): Boolean =
    catchup != null || isLive && !mediaId.startsWith("recording:") && !mediaId.contains(":episode:")

internal fun PlaybackSpec.asOneOff(): PlaybackSpec = copy(
    favoriteSupported = false,
    durableProgressAllowed = false,
    recommendationOrigin = null,
    isOneOff = true,
)

internal fun PlaybackSpec.inheritOneOffPolicy(source: PlaybackSpec): PlaybackSpec =
    if (source.isOneOff) asOneOff() else this

internal fun PlaybackSpec.withRetryAttempt(
    attempt: Long,
    refreshed: PlaybackSpec? = null,
    sessionStartPositionMs: Long? = null,
    attemptStartedAt: Long = System.currentTimeMillis(),
): PlaybackSpec {
    val base = if (shouldRefreshOnRetry() && refreshed != null) {
        refreshed.copy(
            channelList = channelList,
            selectedChannelIndex = selectedChannelIndex,
            recommendationOrigin = recommendationOrigin,
            zapReturnChannel = zapReturnChannel,
        ).inheritOneOffPolicy(this)
    } else {
        this
    }
    return base.copy(
        startPositionMs = sessionStartPositionMs ?: base.startPositionMs,
        playbackAttempt = attempt,
        playbackAttemptStartedAt = attemptStartedAt,
    )
}

internal fun RecommendationPlaybackOrigin.appliesToDetails(mediaId: String): Boolean =
    localMediaId == mediaId || parentSeriesMediaId == mediaId

internal fun RecommendationPlaybackOrigin.appliesToDirectPlayback(mediaId: String): Boolean =
    localMediaId == mediaId

internal fun RecommendationPlaybackOrigin.appliesToEpisode(episodeId: String, seriesId: String): Boolean =
    localMediaId == episodeId || (localMediaId == seriesId && parentSeriesMediaId == null)

internal data class ChannelSwitchRequest(
    val id: Long,
    val fromMediaId: String,
    val personalizationBoundary: PersonalizationBoundary? = null,
)

/** The next channel in the zap order, stepping over channels for which [skip] holds (known off air). */
internal fun PlaybackSpec.channelSwitchTarget(
    direction: Int,
    skip: (MediaEntry) -> Boolean = { false },
): ChannelSwitchTarget? {
    if (!isLive || channelList.isEmpty()) return null
    val old = selectedChannelIndex.takeIf { it in channelList.indices && channelList[it].id == mediaId }
        ?: channelList.indexOfFirst { it.id == mediaId }.takeIf { it >= 0 }
        ?: selectedChannelIndex.takeIf { it in channelList.indices }
        ?: 0
    val next = nextLiveZapIndex(channelList, old, direction) { it.id == mediaId || skip(it) } ?: return null
    return ChannelSwitchTarget(channelList[next], next)
}

internal fun PlaybackSpec.withLiveLineup(entry: MediaEntry, channels: List<MediaEntry>): PlaybackSpec {
    val enriched = (channels + entry).distinctBy(MediaEntry::id)
    return copy(
        channelList = enriched,
        selectedChannelIndex = enriched.indexOfFirst { it.id == entry.id }.coerceAtLeast(0),
    )
}

internal fun PlaybackSpec.withPendingChannelSwitchTarget(target: ChannelSwitchTarget): PlaybackSpec =
    copy(
        mediaId = target.entry.id,
        title = target.entry.name,
        channelList = channelList,
        selectedChannelIndex = target.index,
        recommendationOrigin = null,
    )

internal fun channelSwitchBase(current: PlaybackSpec, pending: PlaybackSpec?): PlaybackSpec =
    pending?.takeIf { candidate ->
        current.isLive &&
            candidate.isLive &&
            candidate.channelList.any { it.id == current.mediaId } &&
            candidate.channelList.any { it.id == candidate.mediaId }
    } ?: current

internal fun PlaybackSpec.withEnrichedLiveLineup(
    requested: PlaybackSpec,
    entry: MediaEntry,
    channels: List<MediaEntry>,
): PlaybackSpec? {
    if (!isLive || mediaId != requested.mediaId || playbackAttempt != requested.playbackAttempt) return null
    return withLiveLineup(entry, channels)
}

internal fun previousLiveChannelFor(current: PlaybackSpec?, next: PlaybackSpec, fallback: MediaEntry?): MediaEntry? {
    if (!next.isLive) {
        return fallback ?: current
            ?.takeIf { it.isLive }
            ?.channelList
            ?.firstOrNull { it.id == current.mediaId }
    }
    if (current?.isLive == true && current.mediaId != next.mediaId) {
        val channel = (current.channelList + next.channelList).firstOrNull { it.id == current.mediaId }
        if (channel != null) return channel
    }
    return fallback?.takeIf { it.id != next.mediaId }
}

internal data class MultiViewOpenRequest(
    val id: Long,
    val personalizationBoundary: PersonalizationBoundary? = null,
)

internal fun MultiViewOpenRequest.isCurrent(latestId: Long): Boolean =
    id == latestId

internal fun multiViewSeedMediaId(seed: MediaEntry?, current: PlaybackSpec?): String? =
    seed?.id ?: current?.mediaId?.takeIf { current.isLive }

internal fun multiViewCandidateChannels(
    libraryItems: List<MediaEntry>,
    seed: MediaEntry?,
    fallbackItems: List<MediaEntry>,
    limit: Int = 4,
): List<MediaEntry> =
    buildList {
        seed?.takeIf(MediaEntry::isLive)?.let(::add)
        addAll(libraryItems.filter(MediaEntry::isLive))
        addAll(fallbackItems.filter(MediaEntry::isLive))
    }.distinctBy(MediaEntry::id).take(limit)

internal fun AppUiState.matchesChannelSwitch(request: ChannelSwitchRequest): Boolean =
    currentPlayback?.mediaId == request.fromMediaId

internal fun AppUiState.matchesPlaybackRetry(request: PlaybackRetryRequest): Boolean =
    currentPlayback?.mediaId == request.mediaId && currentPlayback.playbackAttempt == request.playbackAttempt

internal fun AppUiState.shouldIgnorePlaybackRetryInput(activeRequest: PlaybackRetryRequest?, retryActive: Boolean): Boolean =
    retryActive && activeRequest != null && matchesPlaybackRetry(activeRequest)

/**
 * The zap order of the Live TV library on screen, when [entry] is one of the channels it shows. A
 * library over every provider counts; one narrowed to another provider does not.
 */
internal fun LibraryState.contextualLiveLineup(entry: MediaEntry, providerId: Long?): List<MediaEntry>? =
    takeIf { library ->
        library.type == ContentType.LIVE && (library.filter.providerId == null || library.filter.providerId == providerId)
    }?.liveBrowseZapOrder(entry)

internal enum class LivePlayerHardwareAction {
    ChannelUp,
    ChannelDown,
    PreviousChannel,
}

internal fun AppUiState.livePlayerHardwareActionFor(keyCode: Int, action: Int, repeatCount: Int): LivePlayerHardwareAction? {
    if (action != NativeKeyEvent.ACTION_DOWN || repeatCount > 0) return null
    if (route != AppRoute.Player || currentPlayback?.isLive != true || livePlayerHardwareKeysBlocked) return null
    return when (keyCode) {
        NativeKeyEvent.KEYCODE_CHANNEL_UP -> LivePlayerHardwareAction.ChannelUp
        NativeKeyEvent.KEYCODE_CHANNEL_DOWN -> LivePlayerHardwareAction.ChannelDown
        NativeKeyEvent.KEYCODE_LAST_CHANNEL,
        NativeKeyEvent.KEYCODE_MEDIA_PREVIOUS -> LivePlayerHardwareAction.PreviousChannel
        else -> null
    }
}

/** The provider whose account plays this live channel. */
internal fun PlaybackSpec.liveProviderId(): Long? =
    channelList.firstOrNull { it.id == mediaId }?.providerId ?: mediaId.substringBefore(':').toLongOrNull()

/**
 * Multiview opens four players and recording a channel opens a second stream; on an account that
 * plays one stream at a time neither can work, so the player hides both. An unknown limit keeps them.
 */
internal fun AppUiState.allowsSecondStream(providerId: Long?): Boolean =
    providerId?.let(providerConnectionLimits::get)?.let { it >= 2 } ?: true

/**
 * Multiview and Record outside the player, where any of several accounts may stream: hidden only
 * when each one is known to play a single stream. No account, or an unknown limit, keeps them.
 */
internal fun AppUiState.allowsSecondStreamOnAny(providerIds: Collection<Long>): Boolean =
    providerIds.isEmpty() || providerIds.any { providerId -> allowsSecondStream(providerId) }

/**
 * The programme a live channel's Start over replays: the one on air now, inside the channel's
 * catch-up archive, and not marked by the catalog's `has_archive` as missing from it. Null when
 * the guide names none; Start over could then only fail.
 */
internal fun MediaEntry.startOverProgram(programs: List<Program>, now: Long): Program? =
    programs.firstOrNull { program -> program.isNow(now) && program.hasArchive != false && archiveCovers(program, now) }

/** Whether the player offers Start over: a catch-up channel whose current programme is known and archived. */
internal fun AppUiState.liveStartOverAvailable(spec: PlaybackSpec, now: Long): Boolean {
    if (!spec.isLive || !spec.startOverAvailable) return false
    val channel = spec.channelList.firstOrNull { it.id == spec.mediaId } ?: return false
    return channel.startOverProgram(liveProgramsFor(spec.mediaId), now) != null
}

/** The accounts Live TV streams from: the chosen provider, or every enabled one. */
internal fun AppUiState.liveLibraryProviderIds(): List<Long> =
    selectedProviderId?.let(::listOf) ?: providers.filter(ProviderProfile::enabled).map(ProviderProfile::id)

/** Programmes for a live channel from whatever already loaded them: the player, browse, Home, search, guide. */
internal fun AppUiState.liveProgramsFor(mediaId: String): List<Program> =
    sequenceOf(livePlayerPrograms, library.programs, homePrograms, searchPrograms, guide.programs)
        .firstNotNullOfOrNull { programs -> programs[mediaId]?.takeIf(List<Program>::isNotEmpty) }
        .orEmpty()

/** Keeps the player's own guide cache to the channels tuned most recently. */
internal fun Map<String, List<Program>>.withLivePlayerPrograms(
    mediaId: String,
    programs: List<Program>,
    limit: Int = LIVE_PLAYER_PROGRAM_CHANNELS,
): Map<String, List<Program>> = (this - mediaId + (mediaId to programs)).entries.toList().takeLast(limit)
    .associate { it.key to it.value }

internal const val LIVE_PLAYER_PROGRAM_CHANNELS = 32

internal val AppUiState.livePlayerHardwareKeysBlocked: Boolean
    get() = playerModalVisible || parentalPromptVisible

internal fun liveLineupProviderId(selectedProviderId: Long?, entry: MediaEntry): Long =
    selectedProviderId ?: entry.providerId

internal fun AppSettings.restoredProviderId(providers: List<ProviderProfile>): Long? =
    lastSelectedProviderId?.takeIf { savedId -> providers.any { it.id == savedId && it.enabled } }

internal fun StartupScreen.toAppRoute(): AppRoute = when (this) {
    StartupScreen.HOME -> AppRoute.Home
    StartupScreen.LIVE -> AppRoute.Library(ContentType.LIVE)
    StartupScreen.GUIDE -> AppRoute.Guide
    StartupScreen.MOVIES -> AppRoute.Library(ContentType.MOVIE)
    StartupScreen.SERIES -> AppRoute.Library(ContentType.SERIES)
    StartupScreen.SEARCH -> AppRoute.Search
    StartupScreen.FAVORITES -> AppRoute.Favorites
    StartupScreen.RECORDINGS -> AppRoute.Recordings
    StartupScreen.PROVIDERS -> AppRoute.Providers
    StartupScreen.SETTINGS -> AppRoute.Settings
}

internal fun StartupScreenPreference.toAppRoute(lastRootScreen: StartupScreen): AppRoute = when (this) {
    StartupScreenPreference.LAST_OPENED -> lastRootScreen.toAppRoute()
    StartupScreenPreference.HOME -> AppRoute.Home
    StartupScreenPreference.LIVE -> AppRoute.Library(ContentType.LIVE)
    StartupScreenPreference.GUIDE -> AppRoute.Guide
    StartupScreenPreference.MOVIES -> AppRoute.Library(ContentType.MOVIE)
    StartupScreenPreference.SERIES -> AppRoute.Library(ContentType.SERIES)
    StartupScreenPreference.SEARCH -> AppRoute.Search
    StartupScreenPreference.FAVORITES -> AppRoute.Favorites
    StartupScreenPreference.RECORDINGS -> AppRoute.Recordings
    StartupScreenPreference.PROVIDERS -> AppRoute.Providers
    StartupScreenPreference.SETTINGS -> AppRoute.Settings
}

internal fun AppSettings.startupRoute(): AppRoute =
    startupPreference.toAppRoute(lastRootScreen)

internal fun AppRoute.toStartupScreen(): StartupScreen? = when (this) {
    AppRoute.Home -> StartupScreen.HOME
    is AppRoute.Library -> when (type) {
        ContentType.LIVE -> StartupScreen.LIVE
        ContentType.MOVIE -> StartupScreen.MOVIES
        ContentType.SERIES -> StartupScreen.SERIES
        ContentType.EPISODE -> null
    }
    AppRoute.Sports -> null
    AppRoute.Guide -> StartupScreen.GUIDE
    AppRoute.Search -> StartupScreen.SEARCH
    AppRoute.Favorites -> StartupScreen.FAVORITES
    AppRoute.Recordings -> StartupScreen.RECORDINGS
    AppRoute.Providers -> StartupScreen.PROVIDERS
    AppRoute.Settings -> StartupScreen.SETTINGS
    is AppRoute.ProviderEditor, is AppRoute.Details, is AppRoute.SearchEditions,
    AppRoute.Player, AppRoute.MultiView -> null
}

internal fun shouldRefreshRouteForRepositoryRevision(route: AppRoute): Boolean =
    route !is AppRoute.ProviderEditor

internal fun List<AppRoute>.withTopRouteReplaced(route: AppRoute): List<AppRoute> =
    if (isEmpty()) listOf(route) else dropLast(1) + route

sealed interface StartupState {
    data object Loading : StartupState
    data object Ready : StartupState
    data class Failed(val message: String) : StartupState
}

internal sealed interface StartupAttempt<out T> {
    data class Succeeded<T>(val value: T) : StartupAttempt<T>
    data class Failed(val message: String) : StartupAttempt<Nothing>
}

internal suspend fun <T> runStartupAttempt(block: suspend () -> T): StartupAttempt<T> = try {
    StartupAttempt.Succeeded(block())
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    StartupAttempt.Failed("The library could not be opened. Your providers and recordings were not changed.")
}

private data class StartupSnapshot(
    val settings: AppSettings,
    val providers: List<ProviderProfile>,
    val catalogProviderAliases: Map<Long, Long>,
    val route: AppRoute,
    val boundary: PersonalizationBoundary,
)

data class AppUiState(
    val accountBoundaryEpoch: Long = 0L,
    val initialized: Boolean = false,
    val startup: StartupState = if (initialized) StartupState.Ready else StartupState.Loading,
    val route: AppRoute = AppRoute.Home,
    val canGoBack: Boolean = false,
    val providers: List<ProviderProfile> = emptyList(),
    val catalogProviderAliases: Map<Long, Long> = emptyMap(),
    val selectedProviderId: Long? = null,
    val homeRows: List<HomeRow> = emptyList(),
    val continuationFeed: ContinuationFeedState = ContinuationFeedState(),
    /** TV Movies and Series tab recommendation rows by tab (no catalog shelves); see [browseFeed]. */
    val libraryBrowse: Map<ContentType, BrowseFeedState> = emptyMap(),
    /** The genre rail beside those rows, by tab; see [LibraryGenresState]. */
    val libraryGenres: Map<ContentType, LibraryGenresState> = emptyMap(),
    val footballFixtures: FootballFixturesState = FootballFixturesState(),
    val sportsEvents: SportsEventsState = SportsEventsState(),
    /** Event ids the viewer asked to be told about when they start. */
    val sportsReminders: Set<String> = emptySet(),
    /** The "starting now" prompt on screen, if any. */
    val sportsAlert: SportsAlert? = null,
    /** The football match centre open over the current screen, if any. */
    val matchCenter: MatchCenterState? = null,
    val homePrograms: Map<String, List<Program>> = emptyMap(),
    val rowScreenError: String? = null,
    val loadedRowScreenRequest: RowScreenLoadRequest? = null,
    val library: LibraryState = LibraryState(),
    /** The TV Live TV tab's channel directory (one entry per channel); see [LiveTvState]. */
    val liveTv: LiveTvState = LiveTvState(),
    val guide: GuideState = GuideState(),
    val searchQuery: String = "",
    /** Explicit fixture entry; never inferred from a partial all-LIVE result batch. */
    val searchLiveFixtureIntent: Long? = null,
    /** The captured boundary belongs to a Kids viewer; live picks never fall back to generic cards. */
    val kidsViewer: Boolean = false,
    /** The captured viewer's personalization namespace; null keeps provider-owner matching. */
    val viewerPersonalizationNamespace: String? = null,
    val searchResults: List<MediaEntry> = emptyList(),
    /** A stable source snapshot for the Search -> versions -> details/playback journey. */
    val searchEditions: List<MediaEntry> = emptyList(),
    /** Viewing history belongs to an exact provider version, never the grouped title. */
    val searchEditionsWatchHistory: Map<String, MediaWatchHistory> = emptyMap(),
    val searchPrograms: Map<String, List<Program>> = emptyMap(),
    val searchLoading: Boolean = false,
    /** Partial pages stay usable; an interrupted request resumes when Search is revisited. */
    val searchResultsComplete: Boolean = true,
    val searchError: String? = null,
    val loadedSearchRequest: SearchLoadRequest? = null,
    val activeSearchRequest: SearchLoadRequest? = null,
    val details: DetailsState = DetailsState(),
    val providerEditor: ProviderEditorState = ProviderEditorState(),
    val recordings: List<Recording> = emptyList(),
    val stats: Map<String, Long> = emptyMap(),
    /** Account-scoped receipts distinguish rendered empty/error local screens from first load. */
    val completedLocalRouteLoads: Set<AppRoute> = emptySet(),
    val currentPlayback: PlaybackSpec? = null,
    val previousLiveChannel: MediaEntry? = null,
    /** The channel a zap is opening; the player names it before its stream resolves. */
    val pendingChannelSwitch: MediaEntry? = null,
    /** Simultaneous streams each provider account allows, by provider id, where reported. */
    val providerConnectionLimits: Map<Long, Int> = emptyMap(),
    /** Guide data fetched for channels tuned in the player that browse had not loaded. */
    val livePlayerPrograms: Map<String, List<Program>> = emptyMap(),
    val playerModalVisible: Boolean = false,
    val playerRating: PlayerRatingState = PlayerRatingState(),
    val multiViewSpecs: List<PlaybackSpec> = emptyList(),
    val parentalPromptVisible: Boolean = false,
    val parentalPromptRequestId: Long = 0L,
    val parentalPromptSubmitting: Boolean = false,
    val parentalPromptError: String? = null,
    val parentalUnlocked: Boolean = false,
    val busy: Boolean = false,
    val message: UiMessage? = null,
    val settings: AppSettings = AppSettings(),
    val onlineSubtitles: OnlineSubtitleUiState = OnlineSubtitleUiState(),
    /** Header-read track facts for copies listed in Other versions, by media id, for this account. */
    val versionTrackFacts: Map<String, MeasuredTracks> = emptyMap(),
)

/** Removes every rendered/cacheable user-state slice at an account boundary. */
internal fun AppUiState.resetForPersonalizationBoundary(
    targetRoute: AppRoute = route,
): AppUiState = copy(
    accountBoundaryEpoch = accountBoundaryEpoch + 1L,
    kidsViewer = false,
    viewerPersonalizationNamespace = null,
    route = targetRoute,
    canGoBack = false,
    providers = emptyList(),
    catalogProviderAliases = emptyMap(),
    selectedProviderId = null,
    stats = emptyMap(),
    completedLocalRouteLoads = emptySet(),
    homeRows = emptyList(),
    continuationFeed = ContinuationFeedState(),
    libraryBrowse = emptyMap(),
    libraryGenres = emptyMap(),
    footballFixtures = FootballFixturesState(),
    sportsEvents = SportsEventsState(),
    // Reminders belong to the TV, not a viewer: a match someone asked about still prompts after a switch.
    sportsReminders = settings.sportsReminders.keys,
    sportsAlert = null,
    matchCenter = null,
    homePrograms = emptyMap(),
    rowScreenError = null,
    loadedRowScreenRequest = null,
    library = LibraryState(type = library.type, filter = library.filter.copy(providerId = null)),
    liveTv = LiveTvState(),
    guide = GuideState(),
    searchQuery = "",
    searchLiveFixtureIntent = null,
    searchResults = emptyList(),
    searchEditions = emptyList(),
    searchEditionsWatchHistory = emptyMap(),
    searchPrograms = emptyMap(),
    searchLoading = false,
    searchResultsComplete = true,
    searchError = null,
    loadedSearchRequest = null,
    activeSearchRequest = null,
    details = DetailsState(),
    providerEditor = ProviderEditorState(),
    currentPlayback = null,
    playerRating = PlayerRatingState(),
    previousLiveChannel = null,
    pendingChannelSwitch = null,
    providerConnectionLimits = emptyMap(),
    livePlayerPrograms = emptyMap(),
    playerModalVisible = false,
    multiViewSpecs = emptyList(),
    parentalPromptVisible = false,
    parentalPromptRequestId = 0L,
    parentalPromptSubmitting = false,
    parentalPromptError = null,
    message = null,
    onlineSubtitles = OnlineSubtitleUiState(),
    recordings = emptyList(),
)

data class OnlineSubtitleUiState(
    val mediaId: String? = null,
    val query: String = "",
    /** The viewer's pick for online searches; null follows the preferred subtitle language setting. */
    val language: SubtitleLanguage? = null,
    /** The language [results] were searched in, which can trail [language] while a new search runs. */
    val resultsLanguage: SubtitleLanguage? = null,
    val results: List<SubtitleSearchResult> = emptyList(),
    /** The result whose download is in progress, so its row can show it. */
    val pendingResultId: String? = null,
    /** The best file per one-press player language, found in the background when playback opens. */
    val quickCandidates: Map<SubtitleLanguage, SubtitleSearchResult> = emptyMap(),
    val quickSearching: Boolean = false,
    val activeResultId: String? = null,
    val activeArtifact: SubtitleDownloadArtifact? = null,
    val parsedSubtitle: ParsedMedia3Subtitle? = null,
    val delayMs: Long = 0L,
    /**
     * [delayMs] is the viewer's timing from another version of this title, which may be cut
     * differently: the player checks it against the stream and the timing controls say so.
     */
    val timingFromOtherVersion: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    /** This title came from a signed-in OpenIPTV catalog, which can translate its subtitles. */
    val translationAvailable: Boolean = false,
    /** The translation running, or the one that just failed; null when none was asked for. */
    val translation: SubtitleTranslationUiState? = null,
    /** A built-in track being translated as the player reads it; shown like an applied file. */
    val liveTranslation: LiveSubtitleTranslationUiState? = null,
    /** Timing of the active online subtitle synced to the stream's own embedded subtitle cues. */
    val streamTimingSync: StreamSubtitleSyncUiState? = null,
) {
    val active: Boolean get() = activeArtifact != null && parsedSubtitle != null
}

enum class StreamSubtitleSyncStatus { SYNCING, WAITING_FOR_CUES, SYNCED, FAILED }

/** Live timing alignment of an active online subtitle against the stream's embedded cues. */
data class StreamSubtitleSyncUiState(
    /** The applied online subtitle this alignment belongs to. */
    val sourceResultId: String,
    val status: StreamSubtitleSyncStatus = StreamSubtitleSyncStatus.SYNCING,
    val referenceTrackId: String = "",
    val referenceTrackLabel: String = "",
    val alignment: SubtitleTimingAlignment? = null,
    val error: String? = null,
    /**
     * The viewer's own offset when syncing began. It stays saved, so a sync that fails or ends
     * leaves the subtitle as the viewer had it; while synced, only changes from it fine-tune.
     */
    val baseDelayMs: Long = 0L,
)

/**
 * The delay to apply on top of the stream-synced clock: while an alignment is locked, the saved
 * offset counts only by how far the viewer moved it after syncing began. Otherwise it is the
 * subtitle's own offset.
 */
internal fun StreamSubtitleSyncUiState?.fineTuneDelayMs(savedDelayMs: Long): Long =
    if (this?.alignment != null) savedDelayMs - baseDelayMs else savedDelayMs

/**
 * Whether playback jumped since the last check. Only time spent playing moves the position, so a
 * pause, a stall or a buffering wait is not a jump.
 */
/**
 * The offset to remember once the stream sync locks: the synced shift plus the viewer's fine-tune.
 * Only a plain shift is one offset; a speed change (23.976 to 25 fps) is detected again on the next
 * play instead. Null when nothing should be saved.
 */
internal fun rememberedStreamSyncDelayMs(
    alignment: SubtitleTimingAlignment,
    playbackPositionMs: Long,
    fineTuneMs: Long,
): Long? {
    if (alignment.rate != 1.0) return null
    return (alignment.effectiveDelayMsAt(playbackPositionMs) + fineTuneMs)
        .takeIf { it in -MAX_SUBTITLE_DELAY_MS..MAX_SUBTITLE_DELAY_MS }
}

/**
 * Whether a downloaded subtitle syncs to the stream by itself: one with no saved timing, or with
 * timing from another version of the title, that the viewer has not turned sync off for. This
 * version's own offset, the viewer's or a remembered sync, already times it.
 */
internal fun shouldAutoSyncStream(
    savedDelayMs: Long,
    declinedByViewer: Boolean,
    timingFromOtherVersion: Boolean = false,
): Boolean = (savedDelayMs == 0L || timingFromOtherVersion) && !declinedByViewer

internal fun streamSyncSeekDetected(positionMs: Long, lastCheckedPositionMs: Long, playedSinceCheckMs: Long): Boolean =
    lastCheckedPositionMs >= 0L &&
        kotlin.math.abs((positionMs - lastCheckedPositionMs) - playedSinceCheckMs) >= STREAM_SYNC_SEEK_THRESHOLD_MS

/** A built-in subtitle track translated line by line, ahead of the picture. */
data class LiveSubtitleTranslationUiState(
    val targetLanguage: SubtitleLanguage,
    val trackId: String,
    val trackKey: String,
    val sourceLanguage: String,
    val translatedLines: Int = 0,
    val error: String? = null,
)

/**
 * The language the Subtitles dialog offers to translate the selected built-in [track] into: the
 * viewer's preferred language, when the track is text (not pictures) in another known language
 * that this device's player has been reading. Null hides it.
 */
internal fun OnlineSubtitleUiState.embeddedTranslationOffer(
    preferred: SubtitleLanguage,
    track: CapturedSubtitleTrack?,
): SubtitleLanguage? {
    if (active || !translationAvailable || preferred == SubtitleLanguage.ALL || preferred.apiCode.isBlank()) return null
    val captured = track?.takeIf { it.isText } ?: return null
    val source = primarySubtitleLanguage(captured.language)
    if (source.isBlank() || source == primarySubtitleLanguage(preferred.apiCode)) return null
    return preferred
}

/** One request to translate the playing subtitle, shown on the Subtitles dialog's translate action. */
data class SubtitleTranslationUiState(
    val targetLanguage: SubtitleLanguage,
    /** The applied subtitle being translated; progress shows only while it is still the applied one. */
    val sourceResultId: String,
    val running: Boolean = true,
    val translatedBatches: Int = 0,
    val totalBatches: Int = 0,
    val error: String? = null,
)

/**
 * The language the Subtitles dialog offers to translate the applied subtitle into: the viewer's
 * preferred language, when the applied file is an SRT in another known language. Null hides it.
 */
internal fun OnlineSubtitleUiState.translationOffer(preferred: SubtitleLanguage): SubtitleLanguage? {
    val artifact = activeArtifact?.takeIf { active } ?: return null
    if (!translationAvailable || preferred == SubtitleLanguage.ALL || preferred.apiCode.isBlank()) return null
    if (artifact.format != SubtitleFormat.SRT || artifact.fileId <= 0L) return null
    // A translation is never the source of another: translate the original instead.
    if (artifact.resultId.startsWith(SUBTITLE_TRANSLATION_RESULT_PREFIX)) return null
    val source = primarySubtitleLanguage(artifact.language)
    if (source.isBlank() || source == primarySubtitleLanguage(preferred.apiCode)) return null
    return preferred
}

/** The languages from [languages] (the player's subtitle languages) the applied subtitle can be translated into. */
internal fun OnlineSubtitleUiState.translationTargets(languages: List<SubtitleLanguage>): List<SubtitleLanguage> =
    languages.mapNotNull(::translationOffer).distinct()

/** The languages from [languages] the selected built-in [track] can be translated into. */
internal fun OnlineSubtitleUiState.embeddedTranslationTargets(
    languages: List<SubtitleLanguage>,
    track: CapturedSubtitleTrack?,
): List<SubtitleLanguage> = languages.mapNotNull { embeddedTranslationOffer(it, track) }.distinct()

/** The translation state that belongs to the applied subtitle, if any. */
internal fun OnlineSubtitleUiState.currentTranslation(): SubtitleTranslationUiState? =
    translation?.takeIf { it.sourceResultId == activeResultId }

/** The stream-timing sync that belongs to the applied online subtitle, if any. */
internal fun OnlineSubtitleUiState.currentStreamTimingSync(): StreamSubtitleSyncUiState? =
    streamTimingSync?.takeIf { it.sourceResultId == activeResultId && liveTranslation == null }

/** True when an online subtitle is playing and the stream carries at least one embedded text track. */
internal fun OnlineSubtitleUiState.canSyncTimingToStream(tracks: List<CapturedSubtitleTrack>): Boolean =
    active && liveTranslation == null && tracks.any { it.isText }

internal fun streamSyncTrackDisplayName(track: CapturedSubtitleTrack): String =
    track.language.takeIf(String::isNotBlank)?.let(::subtitleLanguageName)?.takeIf(String::isNotBlank)
        ?: track.label.trim().ifBlank { "stream" }

internal fun streamTimingSyncButtonLabel(
    state: StreamSubtitleSyncUiState?,
    tracks: List<CapturedSubtitleTrack>,
    playbackPositionMs: Long = 0L,
): String {
    val targetName = tracks.asSequence()
        .filter { it.isText }
        .map(::streamSyncTrackDisplayName)
        .filter { it.isNotBlank() && !it.equals("stream", ignoreCase = true) }
        .distinct()
        .singleOrNull()
    val defaultAction = if (targetName != null) "Sync timing to $targetName" else "Sync timing to stream"
    return when (state?.status) {
        null -> defaultAction
        StreamSubtitleSyncStatus.SYNCING -> "Syncing timing…"
        StreamSubtitleSyncStatus.WAITING_FOR_CUES -> "Waiting for stream dialogue…"
        StreamSubtitleSyncStatus.SYNCED -> streamTimingSyncSummary(state, playbackPositionMs, fineTuneMs = 0L)
        StreamSubtitleSyncStatus.FAILED -> "Try again: ${defaultAction.replaceFirstChar(Char::lowercaseChar)}"
    }
}

internal fun streamTimingSyncDetailLabel(
    state: StreamSubtitleSyncUiState?,
    playbackPositionMs: Long = 0L,
): String? = when (state?.status) {
    StreamSubtitleSyncStatus.WAITING_FOR_CUES -> "Will lock automatically once dialogue plays · Press to cancel"
    StreamSubtitleSyncStatus.SYNCED -> {
        val alignment = state.alignment ?: return null
        val track = state.referenceTrackLabel.ifBlank { "stream" }
        val offsetMs = alignment.effectiveDelayMsAt(playbackPositionMs)
        buildList {
            if (alignment.rateLabel.isNotBlank()) add(formatSubtitleSyncOffset(offsetMs))
            add("Following $track timing")
            add("Press to turn off")
        }.joinToString(" · ")
    }
    else -> null
}

internal fun streamTimingSyncSummary(
    state: StreamSubtitleSyncUiState?,
    playbackPositionMs: Long = 0L,
    fineTuneMs: Long = 0L,
): String {
    val alignment = state?.alignment ?: return "Syncing to stream…"
    val track = state.referenceTrackLabel.ifBlank { "stream" }
    val effectiveOffsetMs = alignment.effectiveDelayMsAt(playbackPositionMs) + fineTuneMs
    val roundedOffsetMs = (kotlin.math.round(effectiveOffsetMs / 100.0).toLong() * 100L)
    val detail = when {
        alignment.rateLabel.isNotBlank() && fineTuneMs != 0L ->
            "${alignment.rateLabel} · ${formatSubtitleSyncOffset(fineTuneMs)}"
        alignment.rateLabel.isNotBlank() -> alignment.rateLabel
        kotlin.math.abs(roundedOffsetMs) <= 100L -> "in sync"
        else -> formatSubtitleSyncOffset(roundedOffsetMs)
    }
    return "Synced to $track · $detail"
}

/** "Translate to Arabic", "Translating to Arabic… 3 of 15", or "Try again" after a failure. */
internal fun subtitleTranslationActionLabel(target: SubtitleLanguage, state: SubtitleTranslationUiState?): String = when {
    state?.running == true && state.totalBatches > 0 ->
        "Translating to ${target.label}… ${state.translatedBatches.coerceAtMost(state.totalBatches)} of ${state.totalBatches}"
    state?.running == true -> "Translating to ${target.label}…"
    state?.error != null -> "Try again: translate to ${target.label}"
    else -> "Translate to ${target.label}"
}

/** The applied translation as a result the quick bar and series memory understand. */
internal fun SubtitleDownloadArtifact.toTranslationResult(): SubtitleSearchResult = SubtitleSearchResult(
    id = resultId,
    fileId = fileId,
    fileName = localFile.name,
    language = language,
    releaseName = label.substringAfter(" · ", label),
    aiTranslated = true,
)

internal fun OnlineSubtitleUiState.withoutActiveSubtitle(): OnlineSubtitleUiState = copy(
    pendingResultId = null,
    activeResultId = null,
    activeArtifact = null,
    parsedSubtitle = null,
    liveTranslation = null,
    streamTimingSync = null,
    delayMs = 0L,
    timingFromOtherVersion = false,
    loading = false,
    error = null,
)

private sealed interface RecommendationTelemetryDispatch {
    val spec: PlaybackSpec
    val boundary: PersonalizationBoundary

    data class Started(
        override val spec: PlaybackSpec,
        override val boundary: PersonalizationBoundary,
    ) : RecommendationTelemetryDispatch

    data class Signal(
        override val spec: PlaybackSpec,
        val signal: RecommendationPlaybackSignal,
        override val boundary: PersonalizationBoundary,
    ) : RecommendationTelemetryDispatch
}

private data class LibraryCacheKey(val type: ContentType, val providerId: Long?, val boundaryEpoch: Long)
private data class PersonalizedFeedCacheKey(
    val providerId: Long?,
    val includeLocked: Boolean,
    val boundaryEpoch: Long,
)

internal fun personalizationBoundaryIsCurrent(
    expected: PersonalizationBoundary,
    uiBoundary: PersonalizationBoundary,
    repositoryBoundary: PersonalizationBoundary,
): Boolean = expected == uiBoundary && expected == repositoryBoundary

private const val MAX_LIBRARY_STATE_CACHE_ENTRIES = 8
internal const val PERSONALIZED_FEED_FRESHNESS_MS = 60_000L
internal const val ROUTE_SNAPSHOT_FRESHNESS_MS = 60_000L

/**
 * Back from Details or the player restores the tab the viewer left. Its catalog changes at most
 * with the hourly provider sync, so reuse it for longer and refresh only personal rows; a full
 * catalog reload on every return after watching was the visible "reload everything" step.
 */
internal const val RESTORED_ROUTE_SNAPSHOT_FRESHNESS_MS = 5 * 60_000L
internal const val STARTUP_MAINTENANCE_RENDER_GRACE_MS = 750L

internal enum class RestoredRouteLoadDecision {
    USE_FRESH_SNAPSHOT,
    REFRESH_STALE_SNAPSHOT,
    LOAD_MISSING_SNAPSHOT,
}

internal fun restoredRouteLoadDecision(
    hasSnapshot: Boolean,
    refreshedAtElapsedRealtime: Long?,
    nowElapsedRealtime: Long,
    freshnessMs: Long = ROUTE_SNAPSHOT_FRESHNESS_MS,
): RestoredRouteLoadDecision {
    if (!hasSnapshot) return RestoredRouteLoadDecision.LOAD_MISSING_SNAPSHOT
    val refreshedAt = refreshedAtElapsedRealtime
        ?: return RestoredRouteLoadDecision.REFRESH_STALE_SNAPSHOT
    val age = nowElapsedRealtime - refreshedAt
    return if (age in 0..freshnessMs) {
        RestoredRouteLoadDecision.USE_FRESH_SNAPSHOT
    } else {
        RestoredRouteLoadDecision.REFRESH_STALE_SNAPSHOT
    }
}

private enum class RouteLoadReason {
    INITIAL_OR_NAVIGATION,
    RESTORED_STALE,
    REPOSITORY_INVALIDATION,
}

private data class RouteSnapshotKey(
    val route: AppRoute,
    val providerId: Long?,
    val libraryFilter: LibraryFilter? = null,
    val boundaryEpoch: Long,
)

private fun AppUiState.routeSnapshotKey(boundaryEpoch: Long): RouteSnapshotKey = RouteSnapshotKey(
    route = route,
    providerId = selectedProviderId,
    libraryFilter = (route as? AppRoute.Library)?.let { library.filter },
    boundaryEpoch = boundaryEpoch,
)

private fun AppUiState.hasCompletedRouteSnapshot(): Boolean = when (val currentRoute = route) {
    AppRoute.Home, AppRoute.Favorites ->
        loadedRowScreenRequest == RowScreenLoadRequest(currentRoute, selectedProviderId) &&
            !busy && rowScreenError == null
    is AppRoute.Library ->
        library.loadedRequest == LibraryLoadRequest(currentRoute.type, selectedProviderId, library.filter) &&
            !library.loading && library.error == null
    AppRoute.Sports ->
        footballFixtures.loadedProviderId == selectedProviderId &&
            footballFixtures.windowStartAt > 0L && !footballFixtures.loading && footballFixtures.error == null
    is AppRoute.Details ->
        details.hasCompleteSnapshot(currentRoute.mediaId)
    else -> false
}

internal fun AppUiState.hasFirstUsefulRouteContent(): Boolean = when (val currentRoute = route) {
    AppRoute.Home ->
        homeRows.any { it.items.isNotEmpty() } ||
            continuationFeed.sections.any { it.items.isNotEmpty() } ||
            loadedRowScreenRequest == RowScreenLoadRequest(AppRoute.Home, selectedProviderId)
    AppRoute.Favorites ->
        homeRows.any { it.items.isNotEmpty() } ||
            loadedRowScreenRequest == RowScreenLoadRequest(AppRoute.Favorites, selectedProviderId)
    is AppRoute.Library ->
        library.items.isNotEmpty() ||
            (
                !library.loading &&
                    library.loadedRequest == LibraryLoadRequest(currentRoute.type, selectedProviderId, library.filter)
                )
    AppRoute.Sports ->
        footballFixtures.items.isNotEmpty() ||
            (footballFixtures.loadedProviderId == selectedProviderId && !footballFixtures.loading)
    is AppRoute.Details -> details.entry?.id == currentRoute.mediaId
    AppRoute.Search -> searchQuery.isBlank() || searchResults.isNotEmpty() || loadedSearchRequest != null
    is AppRoute.SearchEditions -> searchEditions.any { it.id == currentRoute.mediaId }
    AppRoute.Guide -> guide.channels.isNotEmpty() || (!guide.loading && guide.channelLoadCompleted)
    AppRoute.Providers -> providers.isNotEmpty() || AppRoute.Providers in completedLocalRouteLoads
    AppRoute.Settings -> stats.isNotEmpty() || AppRoute.Settings in completedLocalRouteLoads
    AppRoute.Recordings -> recordings.isNotEmpty() || AppRoute.Recordings in completedLocalRouteLoads
    is AppRoute.ProviderEditor -> providerEditor.profile != null || currentRoute.providerId == null
    AppRoute.Player, AppRoute.MultiView -> false
}

private fun AppRoute.telemetryName(): String = when (this) {
    AppRoute.Home -> "home"
    is AppRoute.Library -> "library_${type.name.lowercase()}"
    AppRoute.Sports -> "sports"
    AppRoute.Guide -> "guide"
    AppRoute.Search -> "search"
    is AppRoute.SearchEditions -> "search_editions"
    AppRoute.Favorites -> "favorites"
    AppRoute.Recordings -> "recordings"
    AppRoute.Providers -> "providers"
    is AppRoute.ProviderEditor -> "provider_editor"
    AppRoute.Settings -> "settings"
    is AppRoute.Details -> "details"
    AppRoute.Player -> "player"
    AppRoute.MultiView -> "multi_view"
}

internal fun personalizedFeedSnapshotIsFresh(
    state: ContinuationFeedState,
    providerId: Long?,
    refreshedAtElapsedRealtime: Long?,
    nowElapsedRealtime: Long,
    freshnessMs: Long = PERSONALIZED_FEED_FRESHNESS_MS,
): Boolean {
    val refreshedAt = refreshedAtElapsedRealtime ?: return false
    val age = nowElapsedRealtime - refreshedAt
    return state.loadedProviderId == providerId && !state.loading && state.error == null && age in 0..freshnessMs
}

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val libraryCategoryFillPermits = Semaphore(2)
    private val preferAuthoritativeRecommendations =
        (application.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) ==
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            application.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    /** TV Movies and Series show recommendation rows only, so their catalog page is never fetched there. */
    private val tvBrowseRecommendationsOnly = preferAuthoritativeRecommendations
    /** TV Live TV shows the catalog's channel directory where the catalog serves one. */
    private val liveTvDirectoryEnabled = preferAuthoritativeRecommendations
    private val liveTvListJobs = HashMap<LiveTvListKey, Job>()
    private val app = application as OpenIptvApplication
    private val repository: IptvRepository = app.container.repository
    private val subtitleRepository = app.container.subtitleRepository
    private val audioTrackPreferences = app.container.audioTrackPreferences
    private val seriesFillerSkips = app.container.seriesFillerSkips
    private val mainHandler = Handler(Looper.getMainLooper())
    internal val playbackController = PlaybackControllerOwner(app)

    override fun onCleared() {
        stopVersionHeaderReads()
        unregisterPlaybackProbe()
        app.container.cancelStreamRedirectPrewarm()
        playbackController.close()
        super.onCleared()
    }

    private val _state = MutableStateFlow(
        repository.personalizationBoundary.value.namespace.let { namespace ->
            AppUiState(
                settings = repository.settings.settings.value,
                sportsReminders = repository.settings.settings.value.sportsReminders.keys,
                kidsViewer = repository.isKidsViewerNamespace(namespace),
                viewerPersonalizationNamespace = namespace,
            )
        },
    )
    val state: StateFlow<AppUiState> = _state.asStateFlow()
    // Background warm-up work waits while a player or multi-view screen is open.
    private val unregisterPlaybackProbe = PlaybackActivity.registerProbe {
        _state.value.route.let { it == AppRoute.Player || it == AppRoute.MultiView }
    }
    private val backStack = mutableListOf<AppRoute>(AppRoute.Home)
    private val libraryStateCache = LinkedHashMap<LibraryCacheKey, LibraryState>(
        MAX_LIBRARY_STATE_CACHE_ENTRIES,
        0.75f,
        true,
    )
    private val personalizedFeedRefreshedAt = mutableMapOf<PersonalizedFeedCacheKey, Long>()
    private val routeSnapshotRefreshedAt = mutableMapOf<RouteSnapshotKey, Long>()
    private val pendingRouteInvalidations = linkedSetOf<RepositoryRouteInvalidation>()
    private var personalizationUiBoundary = repository.personalizationBoundary.value
    internal val searchAssistance = SearchAssistanceController(
        scope = viewModelScope,
        initialOwner = personalizationUiBoundary,
        fetch = repository::searchAssistance,
        record = repository::recordSearchQuery,
        remove = repository::deleteSearchQuery,
        onRemoveFailed = { recent ->
            showMessage(if (recent == null) "Couldn't clear recent searches. Try again." else "Couldn't remove that search. Try again.")
        },
    )
    private val previewObservationMutex = Mutex()
    private var routeLoadJob: Job? = null
    private var footballFixtureRequestEpoch = 0L
    private var sportsEventsRequestEpoch = 0L
    /** Events already announced this session, so each prompt appears once. */
    private val sportsAlertsShown = mutableSetOf<String>()
    private var lastMajorSportsAlertAt = 0L
    private var seriesVersionsRequestSequence: Long = 0L
    private val containerHeaderReader by lazy { ContainerHeaderReader(app) }
    private var versionHeaderReadJob: Job? = null
    private val versionHeaderReadsAttempted = mutableSetOf<String>()
    private var seriesVersionsRetryJob: Job? = null
    private var libraryJob: Job? = null
    private var personalizedFeedJob: Job? = null
    private val browseFeedJobs = HashMap<ContentType, Job>()
    private val libraryGenreJobs = HashMap<ContentType, Job>()
    private val libraryGenreTitleJobs = HashMap<Pair<ContentType, String>, Job>()
    private var personalizedFeedJobKey: PersonalizedFeedCacheKey? = null
    private var personalizedFeedRequestSerial = 0L
    private var searchJob: Job? = null
    private var fixtureSearchJourneyActive = false
    private var fixtureSearchIntentSequence = 0L
    private var matchCenterJob: Job? = null
    private var fixtureDetailsMediaId: String? = null
    private var guideJob: Job? = null
    private var channelSwitchJob: Job? = null
    private var playbackOpenJob: Job? = null
    /** When the viewer asked for the playback that [playbackOpenJob] resolves; 0 when none. */
    private var pendingPlaybackRequestedElapsedMs = 0L
    private var playbackSegmentsJob: Job? = null
    private var playbackEpisodeQueueJob: Job? = null
    private var nextEpisodePlaybackJob: Job? = null
    private var playbackRetryJob: Job? = null
    private var playbackRetryRequest: PlaybackRetryRequest? = null
    private var multiViewOpenJob: Job? = null
    private var providerSaveJob: Job? = null
    private var providerSaveCommitting = false
    private val personalizationActionJobs = linkedSetOf<Job>()
    private var feedActionJob: Job? = null
    private var startupJob: Job? = null
    private var startupMaintenanceJob: Job? = null
    private var parentalPromptJob: Job? = null
    private var parentalSettingsJob: Job? = null
    private var parentalRelockJob: Job? = null
    private var subtitleSearchJob: Job? = null
    private var quickSubtitleJob: Job? = null
    private var quickSubtitleGeneration = 0L
    private var subtitleTranslationJob: Job? = null
    private var liveTranslationJob: Job? = null
    private var streamSubtitleSyncJob: Job? = null
    /** Subtitles (media and result) the viewer turned stream sync off for; never synced automatically. */
    private val streamSyncDeclined = mutableSetOf<String>()
    /** The playback attempt whose remembered live translation was already looked at. */
    private var liveTranslationResumeAttempt: Pair<String, Long>? = null
    private var subtitleDownloadJob: Job? = null
    private var subtitleRestoreJob: Job? = null
    /** The playback attempt the viewer has really been watching, as the player reported it. */
    private var episodeSubtitleDemand: EpisodeSubtitleDemand? = null
    /**
     * Next-episode subtitles being prepared ahead of play. They outlive the player on purpose: a
     * viewer who stops partway through still finds the next episode ready when they come back.
     */
    private val nextEpisodeSubtitleJobs = mutableMapOf<String, Job>()
    /** Episodes already prepared or tried in this process; once each is enough. */
    private val nextEpisodeSubtitleAttempts = mutableSetOf<String>()
    /** Set when the catalog says the account's daily translations are used up. */
    private var nextEpisodeTranslationPausedUntil = 0L
    private var embeddedSubtitleFallbackAttempt: Pair<Long, AutomaticEpisodeSubtitleRequest>? = null
    private var contentRatingRequestSequence = 0L
    private var subtitleOperationId = 0L
    private var channelSwitchRequestId = 0L
    private var playbackOpenRequestId = 0L
    private var playbackRetryRequestId = 0L
    private var multiViewOpenRequestId = 0L
    private var providerSaveRequestId = 0L
    private var searchRequestId = 0L
    private var pendingChannelSwitchSpec: PlaybackSpec? = null
    /** The live channel attempt last seen playing, by media id and attempt. */
    private var livePlayedAttempt: Pair<String, Long>? = null
    /** When each provider's stream limit may be asked again (elapsed realtime). */
    private val connectionLimitNextCheck = mutableMapOf<Long, Long>()
    /** Live channels whose Now/Next the player is fetching. */
    private val livePlayerProgramRequests = mutableSetOf<String>()
    private var pendingLockedAction: (suspend () -> Unit)? = null
    private var unlockedUntilElapsedRealtime = 0L
    private val recommendationTelemetryDispatches = Channel<RecommendationTelemetryDispatch>(Channel.UNLIMITED)

    init {
        viewModelScope.launch {
            repository.personalizationBoundary.collectLatest(::handlePersonalizationBoundary)
        }
        viewModelScope.launch {
            // What a live channel actually served reaches its cards and picks without a reload.
            LiveOffAirMarks.shared.changes.collect(::applyLiveOffAirObservation)
        }
        viewModelScope.launch {
            for (dispatch in recommendationTelemetryDispatches) {
                if (!isPersonalizationBoundaryCurrent(dispatch.boundary)) continue
                val spec = dispatch.spec
                val origin = spec.interactionOrigin ?: continue
                val attemptStartedAt = spec.playbackAttemptStartedAt.takeIf { it > 0L } ?: continue
                // trySend can resume this ordered consumer inline from a player callback.
                // Account sync owns the same lock during database publication, so suspend
                // before checking activity and recheck the boundary after returning to Main.
                val namespaceActive = withContext(Dispatchers.IO) {
                    repository.isActivePersonalizationNamespace(origin.profileId)
                }
                if (!namespaceActive || !isPersonalizationBoundaryCurrent(dispatch.boundary)) continue
                bestEffort {
                    when (dispatch) {
                        is RecommendationTelemetryDispatch.Started -> repository.recordRecommendationPlaybackStart(
                            origin = origin,
                            attemptKey = spec.playbackAttempt.toString(),
                            occurredAt = attemptStartedAt,
                            expectedBoundary = dispatch.boundary,
                        )
                        is RecommendationTelemetryDispatch.Signal -> repository.recordRecommendationPlaybackSignal(
                            origin = origin,
                            attemptKey = spec.playbackAttempt.toString(),
                            attemptStartedAt = attemptStartedAt,
                            signal = dispatch.signal,
                            expectedBoundary = dispatch.boundary,
                        )
                    }
                }
            }
        }
        retryStartup()
        viewModelScope.launch {
            repository.providers.collectLatest {
                val boundary = capturePersonalizationBoundary()
                val providers = repository.providersSnapshot()
                val aliases = repository.catalogProviderAliases(providers)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@collectLatest
                val update = _state.value.withAvailableProviders(providers, aliases)
                if (update.selectedProviderChanged) searchJob?.cancel()
                _state.value = update.state
                if (update.selectedProviderChanged) {
                    rememberSelectedProvider(update.state.selectedProviderId)
                    if (update.state.initialized) launchRouteLoad(forceSearchRefresh = true)
                }
            }
        }
        viewModelScope.launch {
            repository.settings.settings.collectLatest { settings ->
                val previous = _state.value.settings
                _state.value = _state.value.copy(settings = settings, sportsReminders = settings.sportsReminders.keys).let { updated ->
                    if (previous.adultContentHidden != settings.adultContentHidden) {
                        updated.filterHomeRowsForVisibility()
                    } else updated
                }
                if (_state.value.initialized && previous.adultContentHidden != settings.adultContentHidden) {
                    libraryStateCache.clear()
                    personalizedFeedRefreshedAt.clear()
                    routeSnapshotRefreshedAt.clear()
                    launchRouteLoad(forceSearchRefresh = true)
                }
            }
        }
        viewModelScope.launch {
            repository.catalogRevision.drop(1).collectLatest {
                refreshRouteForRepositoryInvalidation(RepositoryRouteInvalidation.CATALOG)
            }
        }
        viewModelScope.launch {
            repository.personalizationRevision.drop(1).collectLatest {
                refreshRouteForRepositoryInvalidation(RepositoryRouteInvalidation.PERSONALIZATION)
            }
        }
        viewModelScope.launch {
            repository.recordingRevision.drop(1).collectLatest {
                refreshRouteForRepositoryInvalidation(RepositoryRouteInvalidation.RECORDINGS)
            }
        }
        viewModelScope.launch {
            repository.warnings.collectLatest { warning -> showMessage(warning.message) }
        }
    }

    private fun refreshRouteForRepositoryInvalidation(invalidation: RepositoryRouteInvalidation) {
        val current = _state.value
        if (!current.initialized) return
        // Changes during Player/Details must also expire the feed we'll return to.
        invalidateRouteSnapshots(setOf(invalidation))
        if (!shouldRefreshRouteForRepositoryInvalidation(current.route, invalidation)) return
        if (routeLoadJob?.isActive == true) {
            pendingRouteInvalidations += invalidation
            Log.d(
                "RouteLoad",
                "route=${current.route.telemetryName()} reason=repository_${invalidation.name.lowercase()} " +
                    "action=coalesce_active",
            )
            return
        }
        launchRouteLoad(
            debounceMs = 250,
            reason = RouteLoadReason.REPOSITORY_INVALIDATION,
            allowRepositoryFollowup = invalidation == RepositoryRouteInvalidation.PERSONALIZATION &&
                (current.route is AppRoute.Details || current.route is AppRoute.SearchEditions),
            refreshPersonalizationOnly = invalidation == RepositoryRouteInvalidation.PERSONALIZATION,
        )
    }

    private fun invalidateRouteSnapshots(invalidations: Set<RepositoryRouteInvalidation>) {
        // A catalog invalidation makes a snapshot stale, not unusable. Retaining it lets the next
        // tab paint atomically from local state while its refresh runs in the background. Hard
        // ownership changes (provider/account/parental boundary) still clear this cache explicitly.
        if (invalidations.any { it != RepositoryRouteInvalidation.RECORDINGS }) {
            personalizedFeedRefreshedAt.clear()
        }
        routeSnapshotRefreshedAt.keys.removeAll { key ->
            invalidations.any { invalidation ->
                invalidation != RepositoryRouteInvalidation.PERSONALIZATION &&
                    shouldRefreshRouteForRepositoryInvalidation(key.route, invalidation)
            }
        }
    }

    fun retryStartup() {
        if (startupJob?.isActive == true || _state.value.startup == StartupState.Ready) return
        _state.value = _state.value.copy(initialized = false, startup = StartupState.Loading)
        startupJob = viewModelScope.launch {
            when (val attempt = runStartupAttempt {
                repository.initialize()
                val boundary = repository.personalizationBoundary.value
                val settings = repository.settings.settings.value
                val providers = repository.providersSnapshot()
                val aliases = repository.catalogProviderAliases(providers)
                StartupSnapshot(settings, providers, aliases, settings.startupRoute(), boundary)
            }) {
                is StartupAttempt.Failed -> {
                    _state.value = _state.value.copy(
                        initialized = false,
                        startup = StartupState.Failed(attempt.message),
                    )
                }
                is StartupAttempt.Succeeded -> {
                    val snapshot = attempt.value
                    if (repository.personalizationBoundary.value != snapshot.boundary) {
                        startupJob = null
                        retryStartup()
                        return@launch
                    }
                    backStack.clear()
                    if (snapshot.route == AppRoute.Guide) backStack += AppRoute.Home
                    backStack += snapshot.route
                    _state.value = _state.value.copy(
                        initialized = true,
                        startup = StartupState.Ready,
                        providers = snapshot.providers,
                        catalogProviderAliases = snapshot.catalogProviderAliases,
                        completedLocalRouteLoads = _state.value.completedLocalRouteLoads + AppRoute.Providers,
                        selectedProviderId = snapshot.settings.restoredProviderId(snapshot.providers),
                        route = snapshot.route,
                        canGoBack = backStack.size > 1,
                        settings = snapshot.settings,
                    )
                    launchRouteLoad()
                    launchStartupMaintenanceAfterFirstUsefulContent()
                }
            }
        }
    }

    private fun launchStartupMaintenanceAfterFirstUsefulContent() {
        if (startupMaintenanceJob?.isActive == true) return
        startupMaintenanceJob = viewModelScope.launch {
            state.first { current ->
                current.startup == StartupState.Ready && current.hasFirstUsefulRouteContent()
            }
            prewarmLibraryRouteSnapshots()
            delay(STARTUP_MAINTENANCE_RENDER_GRACE_MS)
            Log.d("StartupMaintenance", "trigger=first_useful_content")
            try {
                repository.runStartupMaintenance()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("StartupMaintenance", "Background recovery failed; it will retry next process", error)
            }
        }
    }

    private suspend fun prewarmLibraryRouteSnapshots() {
        // The genre rail is ready before Movies or Series first opens, so their rows never narrow under focus.
        if (tvBrowseRecommendationsOnly) TV_RECOMMENDATION_ROW_TYPES.forEach(::ensureLibraryGenres)
        val initial = _state.value
        val providerId = initial.selectedProviderId
        val boundaryEpoch = personalizationUiBoundary.epoch
        val includeLocked = lockedContentVisible()
        val settings = repository.settings.settings.value
        ContentType.entries
            .filter { type ->
                type != ContentType.EPISODE && !(tvBrowseRecommendationsOnly && type in TV_RECOMMENDATION_ROW_TYPES)
            }
            .forEach { type ->
                if (
                    _state.value.selectedProviderId != providerId ||
                    personalizationUiBoundary.epoch != boundaryEpoch
                ) return
                val key = LibraryCacheKey(type, providerId, boundaryEpoch)
                if (libraryStateCache.containsKey(key)) return@forEach
                val filter = LibraryFilter(providerId = providerId, sortMode = settings.librarySort(type))
                val cached = bestEffort {
                    repository.cachedLibraryBootstrapPage(
                        type = type,
                        filter = filter,
                        pageSize = LIBRARY_ROUTE_PREWARM_LIMIT,
                        includeLocked = includeLocked,
                    )
                } ?: return@forEach
                val items = cached.media.items.visibleItems()
                if (items.isEmpty()) return@forEach
                val request = LibraryLoadRequest(type, providerId, filter)
                libraryStateCache[key] = LibraryState(
                    type = type,
                    filter = filter,
                    categories = cached.categories.visibleCategories(includeLocked),
                    items = items,
                    loading = false,
                    loadedRequest = request,
                )
                while (libraryStateCache.size > MAX_LIBRARY_STATE_CACHE_ENTRIES) {
                    val eldestKey = libraryStateCache.entries.firstOrNull()?.key ?: break
                    libraryStateCache.remove(eldestKey)
                }
                Log.d(
                    "RouteLoad",
                    "route=library_${type.name.lowercase()} action=prewarm_cached items=${items.size}",
                )
            }
    }

    fun navigateRoot(route: AppRoute) {
        // The guide is opened from the utility menu or a remote shortcut. It is a
        // destination in the current journey, so Back returns to the screen that
        // opened it instead of handing Back to the TV launcher.
        if (route == AppRoute.Guide) {
            // A guide opened afresh starts on what is on now, not where it was last left.
            if (_state.value.route != AppRoute.Guide) {
                _state.value = _state.value.copy(guide = _state.value.guide.openedAfresh())
            }
            navigate(route)
            return
        }
        fixtureDetailsMediaId = null
        if (route == AppRoute.Search) {
            fixtureSearchJourneyActive = false
            _state.value = _state.value.copy(searchLiveFixtureIntent = null)
        }
        if (_state.value.route == route && backStack.size == 1) return
        cancelRouteLoad()
        pendingRouteInvalidations.clear()
        if (route == AppRoute.Sports) {
            _state.value = _state.value.copy(footballFixtures = FootballFixturesState(loading = true))
        }
        backStack.clear(); backStack += route
        releaseHeldRows(route)
        rememberStartupRoute(route)
        updateRoute(route)
        val navigatedState = _state.value
        val snapshotKey = navigatedState.routeSnapshotKey(personalizationUiBoundary.epoch)
        when (
            restoredRouteLoadDecision(
                hasSnapshot = navigatedState.hasCompletedRouteSnapshot(),
                refreshedAtElapsedRealtime = routeSnapshotRefreshedAt[snapshotKey],
                nowElapsedRealtime = SystemClock.elapsedRealtime(),
            )
        ) {
            RestoredRouteLoadDecision.USE_FRESH_SNAPSHOT -> {
                Log.d("RouteLoad", "route=${route.telemetryName()} reason=navigation_fresh action=reuse")
                launchRouteLoad(refreshPersonalizationOnly = true)
            }
            RestoredRouteLoadDecision.REFRESH_STALE_SNAPSHOT -> {
                launchRouteLoad(debounceMs = 250, reason = RouteLoadReason.RESTORED_STALE)
            }
            RestoredRouteLoadDecision.LOAD_MISSING_SNAPSHOT -> launchRouteLoad()
        }
    }

    /**
     * A screen opened from the menu shows the rows that waited while it was last on screen. Going
     * back from a title or the player keeps the rows the viewer left.
     */
    private fun releaseHeldRows(route: AppRoute) {
        if (!route.supportsPersonalizedFeed()) return
        val current = _state.value
        val browseType = (route as? AppRoute.Library)?.type
        val browse = browseType?.let(current.libraryBrowse::get)?.takeIf { it.pending != null }
        if (current.continuationFeed.pendingSections == null && browse == null) return
        Log.i(FEED_ROWS_LOG_TAG, "event=release_held_rows route=${route.telemetryName()}")
        _state.value = current.copy(
            continuationFeed = current.continuationFeed.releasePending(),
            libraryBrowse = if (browseType != null && browse != null) {
                current.libraryBrowse + (browseType to browse.releasePending())
            } else current.libraryBrowse,
        )
    }

    fun navigate(route: AppRoute) {
        if (backStack.lastOrNull() == route) return
        backStack += route
        updateRoute(route)
        launchRouteLoad()
    }

    private fun replaceCurrentRoute(route: AppRoute) {
        if (backStack.lastOrNull() == route) return
        val updated = backStack.withTopRouteReplaced(route)
        backStack.clear()
        backStack += updated
        updateRoute(route)
        launchRouteLoad()
    }

    fun back(): Boolean {
        if (backStack.size <= 1) return false
        cancelRouteLoad()
        pendingRouteInvalidations.clear()
        val previousRoute = backStack.removeAt(backStack.lastIndex)
        val restoredRoute = backStack.last()
        updateRoute(restoredRoute)
        if (previousRoute == AppRoute.Player && _state.value.canResumeDetailsAfterPlayer(restoredRoute)) {
            // Account sync may have changed matching evidence while playback was visible.
            // Reconcile from cache while retaining the hydrated queue and restored focus.
            launchRouteLoad(refreshPersonalizationOnly = true)
            return true
        }
        val restoredState = _state.value
        val snapshotKey = restoredState.routeSnapshotKey(personalizationUiBoundary.epoch)
        when (
            restoredRouteLoadDecision(
                hasSnapshot = restoredState.hasCompletedRouteSnapshot(),
                refreshedAtElapsedRealtime = routeSnapshotRefreshedAt[snapshotKey],
                nowElapsedRealtime = SystemClock.elapsedRealtime(),
                freshnessMs = RESTORED_ROUTE_SNAPSHOT_FRESHNESS_MS,
            )
        ) {
            RestoredRouteLoadDecision.USE_FRESH_SNAPSHOT -> {
                Log.d("RouteLoad", "route=${restoredRoute.telemetryName()} reason=restored_fresh action=reuse")
                launchRouteLoad(refreshPersonalizationOnly = true)
            }
            RestoredRouteLoadDecision.REFRESH_STALE_SNAPSHOT -> {
                launchRouteLoad(debounceMs = 500, reason = RouteLoadReason.RESTORED_STALE)
            }
            RestoredRouteLoadDecision.LOAD_MISSING_SNAPSHOT -> launchRouteLoad()
        }
        return true
    }

    fun closePlayer() {
        val closingPlaybackGeneration = PlaybackRuntime.currentGeneration()
        app.container.cancelStreamRedirectPrewarm()
        playbackController.cancelStart()
        cancelPendingChannelSwitch()
        cancelPendingPlaybackOpens()
        playbackSegmentsJob?.cancel()
        playbackSegmentsJob = null
        playbackEpisodeQueueJob?.cancel()
        playbackEpisodeQueueJob = null
        cancelPendingNextEpisodePlayback()
        cancelPendingPlaybackRetries()
        cancelPendingMultiViewOpens()
        subtitleSearchJob?.cancel()
        quickSubtitleJob?.cancel()
        subtitleTranslationJob?.cancel()
        liveTranslationJob?.cancel()
        streamSubtitleSyncJob?.cancel()
        streamSubtitleSyncJob = null
        subtitleDownloadJob?.cancel()
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        subtitleOperationId++
        _state.value = _state.value.copy(
            currentPlayback = null,
            playerRating = PlayerRatingState(),
            onlineSubtitles = OnlineSubtitleUiState(language = _state.value.onlineSubtitles.language),
        )
        if (!back()) navigateRoot(AppRoute.Home)
        mainHandler.post {
            PlaybackRuntime.stopAndClearIfCurrent(closingPlaybackGeneration)
            playbackController.closeIfCurrent(closingPlaybackGeneration)
        }
    }

    fun selectProvider(providerId: Long?) {
        val current = _state.value
        if (providerId != current.selectedProviderId) searchJob?.cancel()
        if (providerId != current.selectedProviderId) rememberCurrentLibraryState()
        _state.value = current.withSelectedProvider(providerId)
        rememberSelectedProvider(providerId)
        launchRouteLoad(forceSearchRefresh = providerId != current.selectedProviderId)
    }

    internal fun detailsMediaIdsInBackStack(): Set<String> =
        backStack.filterIsInstance<AppRoute.Details>().map { it.mediaId }.toSet()

    /** Called after useful details are visible; optional local reads cannot gate navigation. */
    fun onDetailsVisible(entry: MediaEntry) {
        if (fixtureDetailsMediaId == entry.id || entry.isLive) return
        val boundary = capturePersonalizationBoundary()
        val sequence = ++contentRatingRequestSequence
        launchPersonalizationAction(boundary) {
            val rating = bestEffort { repository.contentRating(entry, boundary) }
            if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
            val current = _state.value
            if (sequence == contentRatingRequestSequence && current.details.entry?.id == entry.id &&
                current.route == AppRoute.Details(entry.id)) {
                _state.value = current.copy(details = current.details.copy(contentRating = rating))
            }
            if (current.details.recommendationOrigin == null) {
                bestEffort { repository.recordCatalogDetailsOpen(entry, boundary) }
            }
        }
    }

    /** The series' Skip filler switch for the current viewer; off until they turn it on. */
    internal fun seriesSkipsFiller(seriesId: String): Boolean =
        seriesFillerSkips.enabled(personalizationUiBoundary.namespace, seriesId)

    /** Saves the series' Skip filler switch and returns what is now saved. */
    internal fun setSeriesSkipsFiller(seriesId: String, enabled: Boolean): Boolean {
        val namespace = personalizationUiBoundary.namespace
        try {
            seriesFillerSkips.set(namespace, seriesId, enabled)
        } catch (error: Exception) {
            showMessage(userFacingErrorMessage(error, "Unable to save Skip filler"))
            return seriesFillerSkips.enabled(namespace, seriesId)
        }
        // An episode of this series still in the player takes the switch for its next episode.
        val playback = _state.value.currentPlayback
        if (playback != null && playback.parentSeriesMediaId == seriesId && playback.skipFillerEpisodes != enabled) {
            _state.value = _state.value.copy(currentPlayback = playback.copy(skipFillerEpisodes = enabled))
        }
        return enabled
    }

    fun setContentRating(entry: MediaEntry, rating: ContentRating?) {
        val current = _state.value
        if (fixtureDetailsMediaId == entry.id || current.details.entry?.id != entry.id ||
            current.route != AppRoute.Details(entry.id) || current.details.ratingSaving) return
        val boundary = capturePersonalizationBoundary()
        val sequence = ++contentRatingRequestSequence
        _state.value = current.copy(details = current.details.copy(ratingSaving = true))
        launchPersonalizationAction(boundary) {
            try {
                repository.recordContentRating(entry, rating, boundary)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                val latest = _state.value
                // The thumbs say "Saved" where they were pressed; only a failure needs a message.
                if (sequence == contentRatingRequestSequence && latest.details.entry?.id == entry.id) {
                    _state.value = latest.copy(details = latest.details.copy(contentRating = rating, ratingSaving = false))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (isPersonalizationBoundaryCurrent(boundary) && sequence == contentRatingRequestSequence &&
                    _state.value.details.entry?.id == entry.id) {
                    _state.value = _state.value.copy(details = _state.value.details.copy(ratingSaving = false))
                    showMessage("Unable to save preference. Please try again.")
                }
            }
        }
    }

    private fun ownsPlayerRating(identity: PlayerRatingIdentity): Boolean =
        _state.value.route == AppRoute.Player &&
            _state.value.currentPlayback?.playerRatingIdentity() == identity &&
            isPersonalizationBoundaryCurrent(identity.boundary)

    /** Optional local work starts only after pause/end, never in playback preparation. */
    fun loadPlayerContentRating(spec: PlaybackSpec) {
        val identity = spec.playerRatingIdentity() ?: return
        val existing = _state.value.playerRating
        if (!ownsPlayerRating(identity) || (existing.identity == identity &&
                (existing.loading || existing.target != null))) return
        _state.value = _state.value.copy(playerRating = PlayerRatingState(identity = identity, loading = true))
        launchPersonalizationAction(identity.boundary) {
            val result = bestEffort { repository.playerContentRating(spec, identity.boundary) }
            if (ownsPlayerRating(identity)) {
                _state.value = _state.value.copy(playerRating = PlayerRatingState(
                    identity = identity, target = result?.first, rating = result?.second,
                ))
            }
        }
    }

    fun setPlayerContentRating(spec: PlaybackSpec, rating: ContentRating?) {
        val identity = spec.playerRatingIdentity() ?: return
        val current = _state.value.playerRating
        val target = current.target ?: return
        if (!ownsPlayerRating(identity) || current.identity != identity || current.loading || current.saving) return
        _state.value = _state.value.copy(playerRating = current.copy(saving = true, status = "Saving…", error = false))
        launchPersonalizationAction(identity.boundary) {
            try {
                repository.recordPlayerContentRating(spec, target, rating, identity.boundary)
                if (ownsPlayerRating(identity)) {
                    _state.value = _state.value.copy(playerRating = current.copy(
                        rating = rating,
                        status = thumbsSavedLabel(rating).let { listOf(it.primary, it.secondary) }
                            .filter(String::isNotEmpty).joinToString(" · "),
                    ))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (ownsPlayerRating(identity)) {
                    _state.value = _state.value.copy(playerRating = current.copy(
                        status = "Couldn’t save. Press OK to try again.", error = true,
                    ))
                }
            }
        }
    }

    fun openDetails(mediaId: String) {
        openDetails(mediaId, oneOff = false)
    }

    /** Debug builds only: Details for a known title once the library has opened. */
    fun openDetailsAfterInitialization(mediaId: String) {
        viewModelScope.launch {
            if (!_state.value.initialized) state.first { it.initialized }
            openDetails(mediaId)
        }
    }

    private fun openDetails(mediaId: String, oneOff: Boolean) {
        fixtureDetailsMediaId = mediaId.takeIf { oneOff }
        if (_state.value.route == AppRoute.Details(mediaId)) return
        DetailsOpenTiming.markRequested(mediaId)
        _state.value = _state.value.prepareDetailsNavigation(mediaId)
        navigate(AppRoute.Details(mediaId))
    }

    private fun openRecommendationDetails(mediaId: String, origin: RecommendationPlaybackOrigin) {
        fixtureDetailsMediaId = null
        if (_state.value.route == AppRoute.Details(mediaId) && _state.value.details.recommendationOrigin == origin) return
        _state.value = _state.value.prepareDetailsNavigation(mediaId, origin)
        navigate(AppRoute.Details(mediaId))
    }

    fun requestPlayAfterInitialization(mediaId: String) {
        viewModelScope.launch {
            if (!_state.value.initialized) state.first { it.initialized }
            cancelRouteLoad()
            requestPlay(mediaId)
        }
    }

    fun setLibraryCategory(category: Category?) {
        val current = _state.value.library
        _state.value = _state.value.copy(
            library = current.copy(
                filter = current.filter.copy(
                    categoryRemoteId = category?.remoteId,
                    categoryProviderId = category?.providerId,
                ),
            ),
        )
        launchLibraryLoad(current.type)
    }

    fun setLibraryCategoryPrefix(prefix: LibraryCategoryPrefix?) = applyLibraryCategoryPrefix(prefix, remember = true)

    /**
     * [remember] saves the viewer's own choice for the provider; a collection the provider no
     * longer lists is dropped for this visit only, so a startup that cannot match it yet never
     * forgets the choice.
     */
    private fun applyLibraryCategoryPrefix(prefix: LibraryCategoryPrefix?, remember: Boolean) {
        val state = _state.value
        val current = state.library
        if (current.type != ContentType.LIVE || current.categoryPrefix == prefix) return
        _state.value = state.copy(library = current.selectCategoryPrefix(prefix, state.catalogProviderAliases))
        // The chosen collection is where Live TV opens next time.
        if (remember) {
            repository.settings.update { it.withLiveCategoryPrefix(state.selectedProviderId, prefix, current.categoryPrefix) }
        }
        // The catalog serves the collection itself; filtering only the loaded page reached one country.
        launchLibraryLoad(current.type)
    }

    private fun savedLiveCategoryPrefix(providerId: Long?): LibraryCategoryPrefix? =
        repository.settings.settings.value.savedLiveCategoryPrefix(providerId, _state.value.catalogProviderAliases)

    fun setLibrarySort(sort: SortMode) {
        val current = _state.value.library
        _state.value = _state.value.copy(library = current.copy(filter = current.filter.copy(sortMode = sort)))
        // The library opens with this sort next time, after a restart too.
        if (repository.settings.settings.value.librarySort(current.type) != sort) {
            updateSettings { it.copy(librarySorts = it.librarySorts + (current.type to sort)) }
        }
        launchLibraryLoad(current.type)
    }

    fun setLibraryShowHidden(showHidden: Boolean) {
        val current = _state.value.library
        if (current.type != ContentType.LIVE || current.filter.showHidden == showHidden) return
        _state.value = _state.value.copy(
            library = current.copy(filter = current.filter.copy(showHidden = showHidden)),
        )
        launchLibraryLoad(current.type)
    }

    fun setLibraryQuery(query: String) {
        val current = _state.value.library
        val filter = current.filter.copy(
            query = query,
            categoryRemoteId = if (query.isBlank()) current.filter.categoryRemoteId else null,
            categoryProviderId = if (query.isBlank()) current.filter.categoryProviderId else null,
        )
        _state.value = _state.value.copy(
            library = current.copy(
                filter = filter,
                // Search spans every collection; the choice returns when the query is cleared.
                categoryPrefix = current.categoryPrefix,
            ),
        )
        launchLibraryLoad(current.type, debounceMs = 250)
    }

    internal fun submitSearchQuery(query: String) {
        searchAssistance.submit(query)
        setSearchQuery(query)
    }

    fun setSearchQuery(query: String) {
        _state.value = _state.value.copy(searchLiveFixtureIntent = null)
        startSearchQuery(query, force = false)
    }

    fun searchFootballFixture(fixture: FootballFixture) {
        fixtureSearchJourneyActive = true
        navigate(AppRoute.Search)
        _state.value = _state.value.copy(searchLiveFixtureIntent = ++fixtureSearchIntentSequence)
        startSearchQuery(fixture.matchTitle, force = true)
    }

    fun selectSearchResult(entry: MediaEntry) {
        searchAssistance.submit(_state.value.searchQuery)
        val route = _state.value.route
        val oneOff = fixtureSearchJourneyActive && (route == AppRoute.Search || route is AppRoute.SearchEditions)
        if (!oneOff) {
            val boundary = capturePersonalizationBoundary()
            launchPersonalizationAction(boundary) {
                bestEffort { repository.recordSearchSelection(entry, boundary) }
            }
        }
        if (entry.isLive) {
            // The channel opens from Search itself; later result pages must not compete with it.
            if (route == AppRoute.Search) stopSearchPaging()
            requestPlay(entry.id, program = null, startPositionOverrideMs = null, oneOff = oneOff)
        } else openDetails(entry.id, oneOff = oneOff)
    }

    fun openSearchEditions(entries: List<MediaEntry>) {
        val editions = entries.distinctBy(MediaEntry::id)
        val primary = editions.firstOrNull() ?: return
        if (editions.size == 1) {
            selectSearchResult(primary)
            return
        }
        _state.value = _state.value.copy(searchEditions = editions, searchEditionsWatchHistory = emptyMap())
        navigate(AppRoute.SearchEditions(primary.id))
    }

    fun retrySearch() {
        startSearchQuery(_state.value.searchQuery, force = true)
    }

    /** Stops paging the current query; Search's route load restarts an unfinished one on return. */
    private fun stopSearchPaging() {
        searchJob?.cancel()
        searchJob = null
        searchRequestId++
        _state.value = _state.value.interruptActiveSearchLoad()
    }

    private fun startSearchQuery(query: String, force: Boolean) {
        if (!_state.value.shouldStartSearchLoad(query, force)) return
        searchJob?.cancel()
        searchJob = null
        val prepared = _state.value.prepareSearchLoad(query, requestId = ++searchRequestId)
        _state.value = prepared.state
        val request = prepared.request ?: return
        val job = viewModelScope.launch {
            delay(250)
            var programJob: Job? = null
            var requestedChannels = emptyList<String>()
            try {
                repository.searchSnapshots(
                    request.query,
                    request.providerId,
                    SEARCH_RESULT_LIMIT,
                    includeLocked = lockedContentVisible(),
                ).collect { snapshot ->
                    val results = snapshot.items.visibleSearchResults()
                    val loadedState = _state.value.applySearchResult(
                        request, results, isComplete = snapshot.isComplete,
                    ) ?: throw CancellationException("Search request is no longer visible")
                    _state.value = loadedState
                    val channels = liveProgramContextChannels(results)
                    val channelIds = channels.map(MediaEntry::id)
                    if (channelIds != requestedChannels) {
                        requestedChannels = channelIds
                        programJob?.cancel()
                        programJob = if (channels.isEmpty()) null else launch programEnrichment@ {
                            val enrichmentRequest = SearchProgramEnrichmentRequest(request, channelIds)
                            val programs = optionalCurrentPrograms(channels) ?: return@programEnrichment
                            _state.value = _state.value.applySearchProgramEnrichment(enrichmentRequest, programs)
                                ?: return@programEnrichment
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val failedState = _state.value.applySearchFailure(request, userFacingErrorMessage(error, "Unable to search library")) ?: return@launch
                _state.value = failedState
            } finally {
                if (_state.value.activeSearchRequest == request) {
                    _state.value = _state.value.interruptActiveSearchLoad()
                }
            }
        }
        searchJob = job
        job.invokeOnCompletion {
            if (searchJob === job) searchJob = null
        }
    }

    fun requestPlay(mediaId: String, program: Program? = null) {
        requestPlay(
            mediaId,
            program,
            startPositionOverrideMs = null,
            oneOff = fixtureDetailsMediaId == mediaId && _state.value.route == AppRoute.Details(mediaId),
            expectedSnapshot = _state.value.details.entry?.takeIf { it.id == mediaId }
                ?.let { capturePlaybackSourceSnapshot(it) },
        )
    }

    fun requestPlay(entry: MediaEntry, program: Program? = null) {
        requestPlay(
            entry.id, program, startPositionOverrideMs = null,
            oneOff = fixtureDetailsMediaId == entry.id && _state.value.route == AppRoute.Details(entry.id),
            expectedSnapshot = capturePlaybackSourceSnapshot(entry),
        )
    }

    private fun capturePlaybackSourceSnapshot(
        entry: MediaEntry,
        episode: Episode? = null,
    ): PlaybackProgressSourceSnapshot = entry.playbackProgressSourceSnapshot(
        episode = episode,
        providerConfigurationRevision = _state.value.providers.firstOrNull { it.id == entry.providerId }
            ?.configurationRevision,
    )

    private fun captureFeedPlaybackSourceSnapshot(item: FeedItem): PlaybackProgressSourceSnapshot =
        item.parentSeries?.takeIf { item.episode != null }?.let { parent ->
            capturePlaybackSourceSnapshot(parent, item.episode)
        } ?: capturePlaybackSourceSnapshot(item.media)

    private suspend fun loadSportsEvents() {
        val requestEpoch = ++sportsEventsRequestEpoch
        val accountEpoch = _state.value.accountBoundaryEpoch
        val providerId = _state.value.selectedProviderId
        try {
            val events = repository.sportsEvents(providerId)
            val state = _state.value
            if (requestEpoch != sportsEventsRequestEpoch || state.accountBoundaryEpoch != accountEpoch ||
                state.selectedProviderId != providerId
            ) return
            _state.value = state.copy(
                sportsEvents = SportsEventsState(events, providerId, System.currentTimeMillis()),
            )
            Log.d("SportsEvents", "events=${events.size} live=${events.count { it.isLiveAt(System.currentTimeMillis()) }} " +
                "major=${events.count(SportsEvent::major)}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The shelf is an enhancement: keep what was shown and try again on the next refresh.
            Log.w("SportsEvents", "Sports events unavailable (${error.javaClass.simpleName})")
        }
    }

    // ---- Live TV directory (TV) -------------------------------------------------------------

    private fun liveTvCurrent(epoch: Long, providerId: Long): Boolean {
        val state = _state.value
        return state.accountBoundaryEpoch == epoch && state.liveTv.providerId == providerId
    }

    private fun updateLiveTv(epoch: Long, providerId: Long, update: (LiveTvState) -> LiveTvState) {
        val state = _state.value
        if (state.accountBoundaryEpoch != epoch || state.liveTv.providerId != providerId) return
        val updated = update(state.liveTv)
        if (updated != state.liveTv) _state.value = state.copy(liveTv = updated)
    }

    /**
     * Live TV on TV: the catalog's directory (countries and genres), the viewer's own channels and
     * the list on screen. A catalog without a directory keeps the category rows.
     */
    private suspend fun loadLiveTv(force: Boolean = false) {
        val initial = _state.value
        val epoch = initial.accountBoundaryEpoch
        val providerId = bestEffort { repository.liveDirectoryProviderId(initial.selectedProviderId) }
        if (_state.value.accountBoundaryEpoch != epoch) return
        if (providerId == null) {
            _state.value = _state.value.copy(liveTv = LiveTvState(supported = false))
            loadLegacyLiveLibrary()
            return
        }
        if (_state.value.liveTv.providerId != providerId) {
            liveTvListJobs.values.forEach(Job::cancel)
            liveTvListJobs.clear()
            _state.value = _state.value.copy(liveTv = LiveTvState(providerId = providerId))
        }
        val includeLocked = lockedContentVisible()
        val now = System.currentTimeMillis()
        val known = _state.value.liveTv
        // Repository changes reload the route often; fresh lists stay as they are.
        val directoryFresh = !force && known.directory != null && now - known.directoryLoadedAt < LIVE_TV_DIRECTORY_STALE_MS
        val personalFresh = !force && known.list(LIVE_TV_FOR_YOU).let { it.loaded && now - it.loadedAt < LIVE_TV_PERSONAL_STALE_MS }
        val supported = coroutineScope {
            val personal = launch { if (!personalFresh) loadLiveTvPersonal(epoch, providerId, includeLocked) }
            val directory = if (directoryFresh) known.directory else loadLiveTvDirectory(epoch, providerId, includeLocked)
            if (directory == null) {
                personal.cancel()
                return@coroutineScope _state.value.liveTv.supported != false
            }
            personal.join()
            settleLiveTvSelection(epoch, providerId)
            true
        }
        if (!supported) {
            loadLegacyLiveLibrary()
            return
        }
        val live = _state.value.liveTv
        val list = live.current
        val listFresh = !force && list.loaded && System.currentTimeMillis() - list.loadedAt < LIVE_TV_LIST_STALE_MS
        if (live.supported == true && !live.collection.isPersonalLiveTvCollection() && !listFresh) {
            loadLiveTvList(live.currentKey, more = false)
        }
    }

    private suspend fun loadLegacyLiveLibrary() = coroutineScope {
        val library = launch { loadLibrary(ContentType.LIVE) }
        val fixtures = launch { loadFootballFixtures(pageIndex = 0, reanchor = true) }
        library.join()
        fixtures.join()
    }

    private suspend fun loadLiveTvDirectory(epoch: Long, providerId: Long, includeLocked: Boolean): LiveDirectory? {
        updateLiveTv(epoch, providerId) { it.copy(directoryLoading = true, directoryError = null) }
        return try {
            val directory = repository.liveDirectory(providerId, includeLocked)
            updateLiveTv(epoch, providerId) { live ->
                if (directory == null) live.copy(supported = false, directoryLoading = false)
                else live.copy(
                    supported = true, directory = directory, directoryLoading = false,
                    directoryLoadedAt = System.currentTimeMillis(),
                )
            }
            directory?.takeIf { liveTvCurrent(epoch, providerId) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("LiveTv", "Directory unavailable (${error.javaClass.simpleName})")
            updateLiveTv(epoch, providerId) { live ->
                live.copy(
                    directoryLoading = false,
                    // A directory read on an earlier visit stays usable; only a first read reports.
                    directoryError = if (live.directory == null) {
                        userFacingErrorMessage(error, "Live TV is unavailable")
                    } else null,
                )
            }
            _state.value.liveTv.directory?.takeIf { liveTvCurrent(epoch, providerId) }
        }
    }

    /** For you and My list: the viewer's own channels, found from their saved and recent streams. */
    private suspend fun loadLiveTvPersonal(epoch: Long, providerId: Long, includeLocked: Boolean) {
        val forYouKey = LiveTvListKey(null, LIVE_TV_FOR_YOU)
        val favoritesKey = LiveTvListKey(null, LIVE_TV_FAVORITES)
        updateLiveTv(epoch, providerId) { live ->
            live.withList(forYouKey) { it.copy(loading = true, error = null) }
                .withList(favoritesKey) { it.copy(loading = true, error = null) }
        }
        val picks = bestEffort {
            repository.liveRecommendations(providerId, includeLocked, limit = LIVE_TV_FOR_YOU_LIMIT).visibleItems()
        }.orEmpty()
        val favorites = bestEffort { favorites(ContentType.LIVE, providerId) }.orEmpty()
        val wanted = (favorites + picks).distinctBy(MediaEntry::id)
        val channels = try {
            if (wanted.isEmpty()) emptyList() else repository.liveChannelsFor(providerId, wanted, includeLocked)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = userFacingErrorMessage(error, "Your channels are unavailable")
            updateLiveTv(epoch, providerId) { live ->
                live.withList(forYouKey) { it.copy(loading = false, error = message.takeIf { _ -> !it.loaded }) }
                    .withList(favoritesKey) { it.copy(loading = false, error = message.takeIf { _ -> !it.loaded }) }
            }
            return
        }
        val now = System.currentTimeMillis()
        val byMedia = HashMap<String, LiveChannel>()
        channels.orEmpty().forEach { channel ->
            channel.matchedMediaId?.let { byMedia.putIfAbsent(it, channel) }
            channel.streams.forEach { stream -> byMedia.putIfAbsent(stream.id, channel) }
        }
        fun listOf(entries: List<MediaEntry>) = entries.mapNotNull { byMedia[it.id] }
            .visibleLiveChannels(showHidden = false, now = now)
        // Saved channels lead For you; then the viewer's recent and suggested channels, as ranked.
        val forYou = listOf(wanted)
        val saved = listOf(favorites).sortedBy { it.name.lowercase() }
        updateLiveTv(epoch, providerId) { live ->
            live.withList(forYouKey) {
                it.copy(channels = forYou, total = forYou.size, loading = false, loaded = true, loadedAt = now, error = null)
            }.withList(favoritesKey) {
                it.copy(channels = saved, total = saved.size, loading = false, loaded = true, loadedAt = now, error = null)
            }
        }
    }

    /** The country and collection to show, once the directory and the viewer's channels are known. */
    private fun settleLiveTvSelection(epoch: Long, providerId: Long) {
        val kids = _state.value.kidsViewer
        val saved = savedLiveCategoryPrefix(providerId)?.value
        updateLiveTv(epoch, providerId) { live ->
            val directory = live.directory ?: return@updateLiveTv live
            val region = live.region?.takeIf { directory.region(it) != null }
                ?: liveTvDefaultRegion(directory, saved, live.list(LIVE_TV_FOR_YOU).channels)
            val withRegion = live.copy(region = region)
            val entries = liveTvRailEntries(withRegion, kids)
            val collection = live.collection.takeIf { current ->
                live.collectionChosen && entries.any { it.collection == current }
            } ?: liveTvDefaultCollection(withRegion, kids)
            withRegion.copy(collection = collection)
        }
    }

    private suspend fun loadLiveTvList(key: LiveTvListKey, more: Boolean) {
        val state = _state.value
        val live = state.liveTv
        val providerId = live.providerId ?: return
        val epoch = state.accountBoundaryEpoch
        if (key.collection.isPersonalLiveTvCollection()) {
            loadLiveTvPersonal(epoch, providerId, lockedContentVisible())
            return
        }
        val region = key.region ?: return
        val list = live.lists[key] ?: LiveTvList()
        val cursor = if (more) list.nextCursor ?: return else null
        updateLiveTv(epoch, providerId) { current ->
            current.withList(key) { if (more) it.copy(loadingMore = true) else it.copy(loading = true, error = null) }
        }
        try {
            val page = repository.liveChannels(
                providerId, region, key.collection, cursor, LIVE_TV_PAGE_SIZE, lockedContentVisible(),
            )
            val now = System.currentTimeMillis()
            if (page == null) {
                updateLiveTv(epoch, providerId) { it.withList(key) { l -> l.copy(loading = false, loadingMore = false) } }
                return
            }
            val fresh = page.items.visibleLiveChannels(showHidden = false, now = now)
            updateLiveTv(epoch, providerId) { current ->
                current.withList(key) { previous ->
                    val channels = when {
                        more -> (previous.channels + fresh).distinctBy(LiveChannel::id)
                        // A refresh updates the channels in place, so focus never jumps under the remote.
                        previous.channels.isNotEmpty() -> {
                            val byId = fresh.associateBy(LiveChannel::id)
                            val kept = previous.channels.map { byId[it.id] ?: it }
                            val keptIds = kept.mapTo(HashSet(), LiveChannel::id)
                            kept + fresh.filterNot { it.id in keptIds }
                        }
                        else -> fresh
                    }
                    previous.copy(
                        channels = channels,
                        nextCursor = if (more || previous.channels.size <= fresh.size) page.nextCursor else previous.nextCursor,
                        total = page.total,
                        loading = false,
                        loadingMore = false,
                        loaded = true,
                        loadedAt = now,
                        error = null,
                    )
                }
            }
        } catch (error: CancellationException) {
            updateLiveTv(epoch, providerId) { it.withList(key) { l -> l.copy(loading = false, loadingMore = false) } }
            throw error
        } catch (error: HttpException) {
            if (error.statusCode == 409 && more) {
                // The catalog republished; read the list again from the top.
                updateLiveTv(epoch, providerId) { it.withList(key) { LiveTvList() } }
                loadLiveTvList(key, more = false)
                return
            }
            reportLiveTvListFailure(epoch, providerId, key, error)
        } catch (error: Exception) {
            reportLiveTvListFailure(epoch, providerId, key, error)
        }
    }

    private fun reportLiveTvListFailure(epoch: Long, providerId: Long, key: LiveTvListKey, error: Exception) {
        val message = userFacingErrorMessage(error, "Channels are unavailable")
        updateLiveTv(epoch, providerId) { live ->
            live.withList(key) { it.copy(loading = false, loadingMore = false, error = message) }
        }
    }

    private fun launchLiveTvList(key: LiveTvListKey, more: Boolean = false) {
        if (liveTvListJobs[key]?.isActive == true) return
        liveTvListJobs[key] = viewModelScope.launch { loadLiveTvList(key, more) }
    }

    fun selectLiveTvCollection(collection: String) {
        val state = _state.value
        val live = state.liveTv
        if (live.collection == collection && live.collectionChosen) return
        val updated = live.copy(collection = collection, collectionChosen = true)
        _state.value = state.copy(liveTv = updated)
        val list = updated.current
        val stale = System.currentTimeMillis() - list.loadedAt > LIVE_TV_LIST_STALE_MS
        if ((!list.loaded || stale) && !list.loading) launchLiveTvList(updated.currentKey)
    }

    fun selectLiveTvRegion(regionId: String) {
        val state = _state.value
        val live = state.liveTv
        val providerId = live.providerId ?: return
        val directory = live.directory ?: return
        val region = directory.region(regionId)?.id ?: return
        if (live.region == region) return
        val withRegion = live.copy(region = region)
        val entries = liveTvRailEntries(withRegion, state.kidsViewer)
        val collection = live.collection.takeIf { current -> entries.any { it.collection == current } }
            ?: liveTvDefaultCollection(withRegion, state.kidsViewer)
        val updated = withRegion.copy(collection = collection)
        _state.value = state.copy(liveTv = updated)
        // The chosen country is where Live TV and the guide open next time.
        repository.settings.update {
            it.withLiveCategoryPrefix(state.selectedProviderId, LibraryCategoryPrefix(providerId, region), savedLiveCategoryPrefix(providerId))
        }
        if (!collection.isPersonalLiveTvCollection() && !updated.current.loaded) launchLiveTvList(updated.currentKey)
    }

    fun loadMoreLiveTv() {
        val live = _state.value.liveTv
        val list = live.current
        if (list.nextCursor == null || list.loadingMore || list.loading) return
        launchLiveTvList(live.currentKey, more = true)
    }

    fun retryLiveTv() {
        viewModelScope.launch { loadLiveTv(force = true) }
    }

    /** Called while Live TV is on screen: guide times move on, so an old list reads again. */
    fun refreshLiveTvIfStale() {
        val live = _state.value.liveTv
        val list = live.current
        if (live.supported != true || list.loading || !list.loaded) return
        if (System.currentTimeMillis() - list.loadedAt < LIVE_TV_LIST_STALE_MS) return
        launchLiveTvList(live.currentKey)
    }

    /** OK on a channel: its leading copy, with its programmes ready for the player's banner. */
    fun playLiveTvChannel(channel: LiveChannel, stream: MediaEntry = channel.best) {
        val state = _state.value
        if (channel.programs.isNotEmpty()) {
            _state.value = state.copy(
                livePlayerPrograms = state.livePlayerPrograms.withLivePlayerPrograms(stream.id, channel.programs),
            )
        }
        requestPlay(stream)
    }

    fun toggleLiveTvFavorite(channel: LiveChannel) {
        val saved = channel.streams.filter(MediaEntry::favorite)
        if (saved.isEmpty()) toggleFavorite(channel.best.id) else saved.forEach { toggleFavorite(it.id) }
    }

    /** Hides every copy of the channel; it leaves the lists at once. */
    fun hideLiveTvChannel(channel: LiveChannel) {
        val boundary = capturePersonalizationBoundary()
        _state.value = _state.value.copy(liveTv = _state.value.liveTv.withoutChannel(channel.id))
        launchPersonalizationAction(boundary) {
            try {
                // A list names a channel by its best few copies; hide every copy so it stays hidden.
                val every = liveTvChannelSources(channel).streams
                (every + channel.streams).distinctBy(MediaEntry::id).filterNot(MediaEntry::userHidden).forEach { stream ->
                    repository.setChannelHidden(stream.id, true, boundary)
                }
                if (isPersonalizationBoundaryCurrent(boundary)) showMessage("${channel.name} hidden")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                launchRouteLoad()
                showMessage(userFacingErrorMessage(error, "Unable to hide the channel"))
            }
        }
    }

    /** Every stream of a channel, for choosing a source; the listed ones when the read fails. */
    suspend fun liveTvChannelSources(channel: LiveChannel): LiveChannel {
        val providerId = _state.value.liveTv.providerId ?: return channel
        if (channel.streamCount <= channel.streams.size) return channel
        val full = bestEffort { repository.liveChannel(providerId, channel.id) } ?: return channel
        val now = System.currentTimeMillis()
        val visible = listOf(full).visibleLiveChannels(showHidden = false, now = now).firstOrNull() ?: return channel
        // The copy the list plays stays first.
        val lead = channel.best.id
        return visible.copy(streams = visible.streams.sortedBy { if (it.id == lead) 0 else 1 })
    }

    /**
     * The card's one action: watch an event that is on (or about to start) on its best channel;
     * otherwise remember to announce it when it starts.
     */
    fun openSportsEvent(event: SportsEvent) {
        val now = System.currentTimeMillis()
        val channel = event.channels.firstOrNull() ?: return
        if (event.watchableAt(now)) {
            requestPlayFootballFixtureChannel(channel.localMediaId)
        } else {
            toggleSportsReminder(event)
        }
    }

    fun watchSportsEventChannel(channel: FootballFixtureChannel) {
        _state.value = _state.value.copy(sportsAlert = null)
        requestPlayFootballFixtureChannel(channel.localMediaId)
    }

    fun toggleSportsReminder(event: SportsEvent) {
        val adding = event.id !in _state.value.sportsReminders
        setSportsReminder(event, adding)
        if (adding) sportsAlertsShown -= event.id
        showMessage(if (adding) "We'll let you know when ${event.title} starts" else "Reminder removed")
    }

    /** Reminders are saved on the device, so a restart or a viewer switch keeps them. */
    private fun setSportsReminder(event: SportsEvent, reminded: Boolean) {
        val now = System.currentTimeMillis()
        val current = _state.value.settings.sportsReminders.withoutStaleSportsReminders(now)
        val updated = if (reminded) current + (event.id to event.startAt) else current - event.id
        _state.value = _state.value.copy(sportsReminders = updated.keys)
        updateSettings { it.copy(sportsReminders = updated) }
    }

    /** Called every few seconds while the app is in the foreground. */
    fun evaluateSportsAlerts(now: Long = System.currentTimeMillis()) {
        val state = _state.value
        state.sportsAlert?.let { alert ->
            if (now - alert.shownAt >= SPORTS_ALERT_VISIBLE_MS || alert.event.hasEndedAt(now)) {
                _state.value = state.copy(sportsAlert = null)
            }
            return
        }
        if (!state.initialized) return
        val next = nextSportsAlert(
            events = state.sportsEvents.items,
            reminders = state.sportsReminders,
            alreadyShown = sportsAlertsShown,
            route = state.route,
            playingMediaId = state.currentPlayback?.mediaId,
            now = now,
            lastMajorAlertAt = lastMajorSportsAlertAt,
            majorAlertsEnabled = state.settings.bigMatchAlerts,
        ) ?: return
        sportsAlertsShown += next.event.id
        if (next.kind == SportsAlertKind.MAJOR) lastMajorSportsAlertAt = now
        Log.i("SportsEvents", "prompt kind=${next.kind} event=${next.event.id} starts_in_s=${(next.event.startAt - now) / 1000}")
        _state.value = state.copy(sportsAlert = next)
    }

    fun dismissSportsAlert() {
        if (_state.value.sportsAlert != null) _state.value = _state.value.copy(sportsAlert = null)
    }

    fun acceptSportsAlert() {
        val alert = _state.value.sportsAlert ?: return
        val channel = alert.event.channels.firstOrNull()
        _state.value = _state.value.copy(sportsAlert = null)
        if (alert.event.id in _state.value.sportsReminders) setSportsReminder(alert.event, reminded = false)
        channel?.let { requestPlayFootballFixtureChannel(it.localMediaId) }
    }

    /** A match opens its match centre, where Watch is the first action. */
    fun openFootballFixture(fixture: FootballFixture) = openMatchCenter(fixture)

    fun openMatchCenter(fixture: FootballFixture) {
        showMatchCenter(MatchCenterState(fixture = fixture))
    }

    /**
     * A match broadcast opens the same centre. Its channels come first: the sports guide found them
     * for this broadcast. The fixture list's copy, when loaded, supplies the kickoff and score.
     */
    fun openSportsEventMatch(event: SportsEvent) {
        if (event.fixtureId.isBlank()) return
        val listed = _state.value.footballFixtures.items
            .firstOrNull { it.id == event.fixtureId && it.providerId == event.providerId }
        val fixture = listed ?: FootballFixture(
            id = event.fixtureId,
            providerId = event.providerId,
            league = event.competitionLabel(),
            kickoffAt = event.startAt,
            homeTeam = event.homeTeam,
            awayTeam = event.awayTeam,
            broadcaster = "",
            channels = event.channels,
            status = if (event.isLiveAt(System.currentTimeMillis())) FootballMatchStatus.LIVE else FootballMatchStatus.UNKNOWN,
            homeScore = event.homeScore,
            awayScore = event.awayScore,
            matchClock = event.matchClock,
        )
        showMatchCenter(
            MatchCenterState(
                fixture = fixture,
                channels = (event.channels + fixture.channels).distinctBy(FootballFixtureChannel::localMediaId),
                kickoffKnown = listed != null,
            ),
        )
    }

    private fun showMatchCenter(center: MatchCenterState) {
        _state.value = _state.value.copy(matchCenter = center, sportsAlert = null)
        loadMatchCenter(silent = false)
    }

    fun closeMatchCenter() {
        matchCenterJob?.cancel()
        matchCenterJob = null
        if (_state.value.matchCenter != null) _state.value = _state.value.copy(matchCenter = null)
    }

    /** Called on the centre's own clock while it is open; a read still running is left to finish. */
    fun refreshMatchCenter() {
        if (_state.value.matchCenter == null || matchCenterJob?.isActive == true) return
        loadMatchCenter(silent = true)
    }

    fun retryMatchCenter() {
        val center = _state.value.matchCenter ?: return
        _state.value = _state.value.copy(matchCenter = center.copy(loading = true, error = null))
        loadMatchCenter(silent = false)
    }

    private fun loadMatchCenter(silent: Boolean) {
        val requested = _state.value.matchCenter ?: return
        val fixture = requested.fixture
        matchCenterJob?.cancel()
        matchCenterJob = viewModelScope.launch {
            val result = try {
                Result.success(repository.footballMatch(fixture.providerId, fixture.id))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
            val current = _state.value.matchCenter ?: return@launch
            if (current.fixture.id != fixture.id || current.fixture.providerId != fixture.providerId) return@launch
            val updated = result.fold(
                onSuccess = { details ->
                    current.copy(details = details, loading = false, error = null, unavailable = details == null)
                },
                onFailure = { error ->
                    Log.w("MatchCenter", "match ${fixture.id} unavailable: ${error.javaClass.simpleName}")
                    // A refresh that fails keeps what is on screen; only a first read reports it.
                    if (silent && current.details != null) current.copy(loading = false)
                    else current.copy(loading = false, error = userFacingErrorMessage(error, "Match details are unavailable"))
                },
            )
            _state.value = _state.value.copy(matchCenter = updated)
        }
    }

    fun watchFromMatchCenter(channel: FootballFixtureChannel) {
        closeMatchCenter()
        requestPlayFootballFixtureChannel(channel.localMediaId)
    }

    fun findChannelsFromMatchCenter() {
        val fixture = _state.value.matchCenter?.fixture ?: return
        closeMatchCenter()
        searchFootballFixture(fixture)
    }

    fun requestPlayFootballFixtureChannel(mediaId: String) {
        requestPlay(mediaId, program = null, startPositionOverrideMs = null, oneOff = true)
    }

    /** Provider-authenticated preview resolution with no player/history/telemetry side effects. */
    internal suspend fun resolveDiscoveryPreviewPlayback(mediaId: String): PlaybackSpec {
        val boundary = personalizationUiBoundary
        return repository.discoveryPreviewPlayback(mediaId).copy(
            progressAccountNamespace = boundary.namespace,
            progressAccountEpoch = boundary.epoch,
        )
    }

    fun requestPlayFromStart(mediaId: String) {
        requestPlay(
            mediaId,
            program = null,
            startPositionOverrideMs = 0L,
            oneOff = fixtureDetailsMediaId == mediaId && _state.value.route == AppRoute.Details(mediaId),
            expectedSnapshot = _state.value.details.entry?.takeIf { it.id == mediaId }
                ?.let { capturePlaybackSourceSnapshot(it) },
        )
    }

    fun requestPlayFromStart(entry: MediaEntry) {
        requestPlay(
            entry.id, program = null, startPositionOverrideMs = 0L,
            oneOff = fixtureDetailsMediaId == entry.id && _state.value.route == AppRoute.Details(entry.id),
            expectedSnapshot = capturePlaybackSourceSnapshot(entry),
        )
    }

    fun requestPlayFeedItem(item: FeedItem) {
        if (item.primaryAction() == ContinuationPrimaryAction.DETAILS) {
            requestOpenFeedItemDetails(item)
            return
        }
        if (item.continuationType == FeedContinuationType.REWATCH) {
            requestStartOverFeedItem(item)
        } else {
            openFeedItem(item, startOver = false)
        }
    }

    fun requestStartOverFeedItem(item: FeedItem) {
        if (item.media.type == ContentType.SERIES && item.episode == null) {
            requestOpenFeedItemDetails(item)
            return
        }
        openFeedItem(item, startOver = true)
    }

    fun requestOpenFeedItemDetails(item: FeedItem) {
        val boundary = capturePersonalizationBoundary()
        launchPersonalizationAction(boundary) {
            guarded(item.feedAccessEntry(), boundary) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@guarded
                val detailsMediaId = item.parentSeries?.id ?: item.media.id
                item.recommendationPlaybackOrigin()?.let { origin ->
                    openRecommendationDetails(detailsMediaId, origin)
                } ?: openDetails(detailsMediaId)
                // Publish the selected show before optional telemetry waits for account sync.
                if (item.isRecommendation()) launchPersonalizationAction(boundary) {
                    bestEffort { repository.recordDetailsOpen(item, boundary) }
                }
            }
        }
    }

    private fun openFeedItem(item: FeedItem, startOver: Boolean) {
        val mediaId = item.media.id
        val expectedSnapshot = captureFeedPlaybackSourceSnapshot(item)
        launchPlaybackOpen(mediaId) { request ->
            val boundary = requireNotNull(request.personalizationBoundary)
            val recommendationOrigin = item.recommendationPlaybackOrigin()
            val resolutionStartedAt = System.currentTimeMillis()
            var playbackResolutionStarted = false
            val accessEntry = item.feedAccessEntry()
            guarded(accessEntry, boundary) {
                if (!isActivePlaybackOpenRequest(request)) return@guarded
                var startOverRestore: WatchProgressRestore? = null
                try {
                    val restore = if (startOver) repository.startOver(mediaId, boundary, expectedSnapshot) else null
                    startOverRestore = restore
                    if (!isActivePlaybackOpenRequest(request)) return@guarded
                    if (startOver) {
                        _state.value = _state.value.copy(
                            continuationFeed = _state.value.continuationFeed.without(mediaId),
                        )
                    }
                    val episode = item.episode
                    playbackResolutionStarted = true
                    if (episode == null) {
                        playInternal(
                            entry = item.media,
                            program = null,
                            request = request,
                            startPositionOverrideMs = if (startOver) 0L else null,
                            recommendationOrigin = recommendationOrigin,
                            expectedSnapshot = expectedSnapshot,
                        )
                    } else {
                        val fillerSkip = if (startOver || item.continuationType != FeedContinuationType.NEXT) null
                            else continueWatchingFillerSkip(item, boundary.namespace)
                        if (!isActivePlaybackOpenRequest(request)) return@guarded
                        val playback = if (fillerSkip != null) {
                            val target = fillerSkip.queue[fillerSkip.index]
                            repository.playback(
                                target.id,
                                expectedSnapshot = capturePlaybackSourceSnapshot(fillerSkip.series, target),
                            ).withEpisodeContext(
                                episode = target,
                                seriesName = fillerSkip.series.name,
                                queue = fillerSkip.queue,
                                index = fillerSkip.index,
                                queueComplete = fillerSkip.complete,
                                artworkFallback = fillerSkip.series.logoUrl,
                                identity = fillerSkip.series.subtitleEpisodeIdentity(target),
                            )
                        } else {
                            val resolved = repository.playback(mediaId, expectedSnapshot = expectedSnapshot)
                            resolved.withFeedEpisodeContext(
                                item = item,
                                startPositionMs = if (startOver) 0L else resolved.startPositionMs,
                            ).copy(recommendationOrigin = recommendationOrigin)
                        }
                        if (!isActivePlaybackOpenRequest(request)) return@guarded
                        openPlayer(playback, cancelPendingOpenJob = false)
                    }
                    if (restore != null) showUndoMessage("Starting from the beginning", restore)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (playbackResolutionStarted) {
                        recordRecommendationResolutionFailure(
                            recommendationOrigin,
                            request,
                            resolutionStartedAt,
                            error,
                        )
                    }
                    if (isActivePlaybackOpenRequest(request)) {
                        var restoreFailed = false
                        startOverRestore?.let { restore ->
                            try {
                                repository.restoreWatchProgress(restore, boundary)
                            } catch (restoreError: CancellationException) {
                                throw restoreError
                            } catch (_: Exception) {
                                restoreFailed = true
                            }
                            retryContinuationFeed()
                        }
                        showMessage(
                            if (restoreFailed) {
                                "Unable to start playback; your previous position could not be restored"
                            } else {
                                userFacingErrorMessage(error, if (startOver) "Unable to start over" else "Unable to start playback")
                            },
                        )
                    }
                }
            }
        }
    }

    private fun requestPlay(
        mediaId: String,
        program: Program?,
        startPositionOverrideMs: Long?,
        oneOff: Boolean = false,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ) {
        launchPlaybackOpen(mediaId) { request ->
            val boundary = requireNotNull(request.personalizationBoundary)
            val recommendationOrigin = if (oneOff) {
                null
            } else {
                _state.value
                    .takeIf { it.route == AppRoute.Details(mediaId) && program == null }
                    ?.details
                    ?.recommendationOrigin
                    ?.takeIf { it.appliesToDirectPlayback(mediaId) }
            }
            val resolutionStartedAt = System.currentTimeMillis()
            var playbackResolutionStarted = false
            val entry = try {
                // Browsing already admitted this live source. Optional catalog details must not
                // delay opening its stream; playback() still validates the current source/account.
                val liveEntry = if (program == null) {
                    repository.cachedMedia(mediaId)?.takeIf { it.isLive && it.streamUrl.isNotBlank() }
                } else null
                liveEntry ?: repository.media(mediaId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isActivePlaybackOpenRequest(request)) showMessage(userFacingErrorMessage(error, "Unable to start playback"))
                return@launchPlaybackOpen
            }
            if (!isActivePlaybackOpenRequest(request)) return@launchPlaybackOpen
            if (entry == null) return@launchPlaybackOpen showMessage("This item is no longer available")
            guarded(entry, boundary) {
                if (!isActivePlaybackOpenRequest(request)) return@guarded
                var startOverRestore: WatchProgressRestore? = null
                try {
                    if (startPositionOverrideMs == 0L && program == null && !oneOff) {
                        startOverRestore = repository.startOver(mediaId, boundary, expectedSnapshot)
                        if (!isActivePlaybackOpenRequest(request)) return@guarded
                        refreshSelectedDetailsEntryAfterWatchAction(request)
                        if (!isActivePlaybackOpenRequest(request)) return@guarded
                    }
                    playbackResolutionStarted = true
                    playInternal(entry, program, request, startPositionOverrideMs, recommendationOrigin, oneOff, expectedSnapshot)
                    startOverRestore?.let { showUndoMessage("Starting from the beginning", it) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (playbackResolutionStarted) {
                        recordRecommendationResolutionFailure(
                            recommendationOrigin,
                            request,
                            resolutionStartedAt,
                            error,
                        )
                    }
                    if (isActivePlaybackOpenRequest(request)) {
                        var restoreFailed = false
                        startOverRestore?.let { restore ->
                            try {
                                repository.restoreWatchProgress(restore, boundary)
                                refreshSelectedDetailsEntryAfterWatchAction(request)
                            } catch (restoreError: CancellationException) {
                                throw restoreError
                            } catch (_: Exception) {
                                restoreFailed = true
                            }
                            retryContinuationFeed()
                        }
                        showMessage(
                            if (restoreFailed) {
                                "Unable to start playback; your previous position could not be restored"
                            } else {
                                userFacingErrorMessage(error,
                                    if (startPositionOverrideMs == 0L) "Unable to start over" else "Unable to start playback")
                            },
                        )
                    }
                }
            }
        }
    }

    /**
     * Continue watching's next episode is the server's pick, made without the series' Skip filler
     * switch. When the switch passes over that episode, the next one it does not pass over starts
     * instead, from the cached episode list; without a cached list the server's pick plays.
     */
    private suspend fun continueWatchingFillerSkip(item: FeedItem, namespace: String): FillerSkipStart? {
        val episode = item.episode ?: return null
        val series = item.parentSeries?.takeIf { it.type == ContentType.SERIES } ?: return null
        if (!seriesFillerSkips.enabled(namespace, series.id)) return null
        // Optional: a cache that cannot be read leaves the server's pick to play.
        val cached = bestEffort { repository.cachedSeriesDetails(series.id) } ?: return null
        val queue = cached.details.seasons.toSortedMap().values.flatten()
        val index = queue.indexOfFirst { it.id == episode.id }.takeIf { it >= 0 } ?: return null
        if (!episode.fillerSkippable && !queue[index].fillerSkippable) return null
        val next = nextEpisodeIndex(queue, index, skipFiller = true) ?: return null
        return FillerSkipStart(series, queue, next, cached.complete)
    }

    private suspend fun refreshSelectedDetailsEntryAfterWatchAction(request: PlaybackOpenRequest) {
        val entry = repository.cachedMedia(request.mediaId) ?: return
        if (!isActivePlaybackOpenRequest(request)) return
        val current = _state.value
        if (current.details.entry?.id == entry.id) {
            _state.value = current.copy(details = current.details.copy(entry = entry))
        }
    }

    fun requestPlayEpisode(episode: Episode, series: MediaEntry) = openSeriesEpisode(episode, series, startOver = false)

    /**
     * TV series Details' Start over: the episode from its beginning. Like a movie's Start over it
     * first records a position-0 checkpoint, offers Undo, and restores the checkpoint on failure.
     */
    fun requestPlayEpisodeFromStart(episode: Episode, series: MediaEntry) =
        openSeriesEpisode(episode, series, startOver = true)

    private fun openSeriesEpisode(episode: Episode, series: MediaEntry, startOver: Boolean) {
        val expectedSnapshot = capturePlaybackSourceSnapshot(series, episode)
        launchPlaybackOpen(episode.id) { request ->
            val boundary = requireNotNull(request.personalizationBoundary)
            val oneOff = fixtureDetailsMediaId == series.id && _state.value.route == AppRoute.Details(series.id)
            val recommendationOrigin = _state.value.details.recommendationOrigin
                ?.takeUnless { oneOff }
                ?.takeIf { it.appliesToEpisode(episode.id, series.id) }
            val resolutionStartedAt = System.currentTimeMillis()
            guarded(series, boundary) {
                if (!isActivePlaybackOpenRequest(request)) return@guarded
                var startOverRestore: WatchProgressRestore? = null
                try {
                    if (startOver && !oneOff) {
                        startOverRestore = repository.startOver(episode.id, boundary, expectedSnapshot)
                        if (!isActivePlaybackOpenRequest(request)) return@guarded
                    }
                    val detailsSnapshot = _state.value.details
                    val availableEpisodes = detailsSnapshot.series
                        ?.takeIf { it.series.id == series.id }
                        ?.seasons?.toSortedMap()?.values?.flatten().orEmpty()
                    val matchingIndex = availableEpisodes.indexOfFirst { it.id == episode.id }
                    val queue = if (matchingIndex >= 0) availableEpisodes else listOf(episode)
                    val index = matchingIndex.coerceAtLeast(0)
                    val playbackSpec = repository.playback(episode.id, expectedSnapshot = expectedSnapshot)
                    val resolved = playbackSpec.withEpisodeContext(
                        episode = episode,
                        seriesName = series.name,
                        queue = queue,
                        index = index,
                        queueComplete = detailsSnapshot.seriesQueueComplete && matchingIndex >= 0,
                        artworkFallback = series.logoUrl,
                        startPositionMs = if (startOver) 0L else playbackSpec.startPositionMs,
                        identity = series.subtitleEpisodeIdentity(episode),
                    ).copy(
                        recommendationOrigin = recommendationOrigin,
                    )
                    val playback = if (oneOff) resolved.asOneOff() else resolved
                    if (!isActivePlaybackOpenRequest(request)) return@guarded
                    openPlayer(playback, cancelPendingOpenJob = false)
                    startOverRestore?.let { showUndoMessage("Starting from the beginning", it) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    recordRecommendationResolutionFailure(
                        recommendationOrigin,
                        request,
                        resolutionStartedAt,
                        error,
                    )
                    if (isActivePlaybackOpenRequest(request)) {
                        var restoreFailed = false
                        startOverRestore?.let { restore ->
                            try {
                                repository.restoreWatchProgress(restore, boundary)
                            } catch (restoreError: CancellationException) {
                                throw restoreError
                            } catch (_: Exception) {
                                restoreFailed = true
                            }
                            retryContinuationFeed()
                        }
                        showMessage(
                            when {
                                restoreFailed -> "Unable to start playback; your previous position could not be restored"
                                startOver -> userFacingErrorMessage(error, "Unable to start over")
                                else -> userFacingErrorMessage(error, "Unable to start playback")
                            },
                        )
                    }
                }
            }
        }
    }

    fun playAdjacentChannel(direction: Int) {
        val current = _state.value.currentPlayback ?: return
        val base = channelSwitchBase(enrichedChannelSwitchBase(current), pendingChannelSwitchSpec)
        val target = base.channelSwitchTarget(direction, ::isKnownOffAir)
        if (target == null) {
            if (current.isLive && current.channelList.size <= 1) startLineupChannelSwitch(current, direction)
            return
        }
        val pending = base.withPendingChannelSwitchTarget(target)
        pendingChannelSwitchSpec = pending
        val returnTo = current.zapReturnChannelFor(target.entry, livePlayedHere(current))
        startChannelSwitch(
            current = current,
            target = target.entry,
            failureMessage = "Unable to switch channels",
        ) {
            repository.playback(target.entry.id)
                .copy(
                    channelList = pending.channelList,
                    selectedChannelIndex = target.index,
                    playbackAttempt = SystemClock.elapsedRealtime(),
                    playbackAttemptStartedAt = System.currentTimeMillis(),
                    recommendationOrigin = null,
                    zapReturnChannel = returnTo,
                )
                .inheritOneOffPolicy(current)
        }
    }

    /** The player reports a live attempt that is actually playing: zaps from it can return to it. */
    fun markLivePlaying(spec: PlaybackSpec) {
        if (spec.isLive) livePlayedAttempt = spec.mediaId to spec.playbackAttempt
    }

    private fun livePlayedHere(spec: PlaybackSpec): Boolean = livePlayedAttempt == (spec.mediaId to spec.playbackAttempt)

    /**
     * Back on a channel that failed after a zap returns to the last channel that played before it,
     * rather than closing the player. False when there is nowhere to return to.
     */
    fun returnFromFailedZap(): Boolean {
        val current = _state.value.currentPlayback?.takeIf { it.isLive } ?: return false
        val target = current.zapReturnChannel?.takeIf { it.id != current.mediaId } ?: return false
        startChannelSwitch(
            current = current,
            target = target,
            failureMessage = "Unable to return to the previous channel",
        ) {
            val channels = current.channelList.ifEmpty { liveChannelLineup(target) }
                .let { channels -> if (channels.any { it.id == target.id }) channels else channels + target }
            val index = channels.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
            repository.playback(target.id)
                .copy(
                    channelList = channels,
                    selectedChannelIndex = index,
                    playbackAttempt = SystemClock.elapsedRealtime(),
                    playbackAttemptStartedAt = System.currentTimeMillis(),
                    recommendationOrigin = null,
                )
                .inheritOneOffPolicy(current)
        }
        return true
    }

    /**
     * Restarts the live channel's current programme from its beginning through the catch-up archive.
     *
     * The player offers Start over only for a programme its guide already names, so that programme
     * opens at once: the press is answered on screen, and Back or another channel cancels it like
     * any other playback request. Only without it is the guide read again first.
     */
    fun startOverLiveChannel(mediaId: String) {
        val now = System.currentTimeMillis()
        val state = _state.value
        val channel = state.currentPlayback?.takeIf { it.mediaId == mediaId }?.channelList?.firstOrNull { it.id == mediaId }
        val known = channel?.startOverProgram(state.liveProgramsFor(mediaId), now)
        if (channel != null && known != null) {
            showMessage("Starting from the beginning")
            requestPlay(channel, known)
            return
        }
        viewModelScope.launch {
            val entry = try {
                repository.media(mediaId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                return@launch showMessage(userFacingErrorMessage(error, "Unable to start over"))
            } ?: return@launch showMessage("This channel is no longer available")
            val programs = try {
                repository.programs(entry, now - START_OVER_LOOKBACK_MS, now + 3_600_000L)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            val current = entry.startOverProgram(programs, System.currentTimeMillis())
                ?: return@launch showMessage("No programme information to start over from")
            // The viewer may have left the channel while the guide was read.
            if (_state.value.route != AppRoute.Player || _state.value.currentPlayback?.mediaId != mediaId) return@launch
            showMessage("Starting from the beginning")
            requestPlay(entry, current)
        }
    }

    /**
     * Moves a catch-up programme to [programPositionMs] on its own timeline by opening its archive
     * again at that minute: the same repository path as the guide, with the original programme kept.
     * One request at a time; a newer seek, a retry, a new playback or closing the player supersedes it,
     * and the reopened stream replaces the current one, so only one stream is ever open.
     * [fromMs] is where the seek started, so a short forward seek still moves forward (see
     * [reopenStartAt]). [onFailure] runs when the archive could not be reopened and the current
     * stream stays.
     */
    fun seekCatchup(programPositionMs: Long, fromMs: Long? = null, onFailure: () -> Unit = {}) {
        val current = _state.value.currentPlayback ?: return
        val catchup = current.catchup ?: return
        val startAt = catchup.reopenStartAt(
            targetMs = programPositionMs,
            now = System.currentTimeMillis(),
            fromMs = fromMs,
        )
        cancelPendingNextEpisodePlayback()
        playbackRetryJob?.cancel()
        val request = nextPlaybackRetryRequest(current)
        playbackRetryRequest = request
        val job = viewModelScope.launch {
            val reopened = try {
                resolveCatchupFrom(current, catchup, startAt).copy(
                    playbackAttempt = SystemClock.elapsedRealtime(),
                    playbackAttemptStartedAt = System.currentTimeMillis(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isActivePlaybackRetry(request)) {
                    onFailure()
                    showMessage(userFacingErrorMessage(error, "Unable to move through this programme"))
                }
                return@launch
            }
            if (!isActivePlaybackRetry(request)) return@launch
            openPlayer(reopened, navigate = false)
        }
        playbackRetryJob = job
        PlaybackActivity.trackPreparation(job)
        job.invokeOnCompletion {
            if (playbackRetryJob === job) {
                playbackRetryJob = null
                playbackRetryRequest = null
            }
        }
    }

    /** Catch-up's Go live: the channel's live stream through the ordinary live path, its lineup and all. */
    fun playCatchupChannelLive() {
        val current = _state.value.currentPlayback ?: return
        val catchup = current.catchup ?: return
        current.catchupChannel()?.let { requestPlay(it) } ?: requestPlay(catchup.channelId)
    }

    /** Up next: another programme of the catch-up channel, from its archive. */
    fun playCatchupProgram(program: Program) {
        val current = _state.value.currentPlayback ?: return
        val catchup = current.catchup ?: return
        current.catchupChannel()?.let { requestPlay(it, program) } ?: requestPlay(catchup.channelId, program)
    }

    /**
     * [current]'s catch-up programme opened again from [startAt] (a whole minute, the archive's
     * precision): through the same repository path as the guide, never the channel's live stream.
     * What the programme is and what follows it carry over.
     */
    private suspend fun resolveCatchupFrom(current: PlaybackSpec, catchup: CatchupContext, startAt: Long): PlaybackSpec =
        repository.playback(
            current.mediaId,
            catchup.program,
            expectedSnapshot = current.progressSourceSnapshot,
            archiveStartAt = startAt,
        ).let { resolved ->
            resolved.copy(
                catchup = catchup.copy(streamStartAt = resolved.catchup?.streamStartAt ?: catchup.program.startAt),
                subtitleIdentity = current.subtitleIdentity,
                channelList = current.channelList,
                selectedChannelIndex = current.selectedChannelIndex,
                recommendationOrigin = current.recommendationOrigin,
                zapReturnChannel = current.zapReturnChannel,
            ).inheritOneOffPolicy(current)
        }

    /**
     * Learns which programme follows a catch-up one, for its Up next card: from the guides already
     * loaded, else from one guide read. Without it the card offers the channel live.
     */
    private suspend fun loadCatchupNextProgram(entry: MediaEntry, opened: PlaybackSpec) {
        val catchup = opened.catchup ?: return
        if (catchup.nextProgram != null) return
        val next = nextCatchupProgram(catchup.program, _state.value.knownProgramsFor(entry.id))
            ?: bestEffort {
                repository.programs(
                    entry,
                    catchup.program.endAt - CATCHUP_NEXT_PROGRAM_LOOKBEHIND_MS,
                    catchup.program.endAt + CATCHUP_NEXT_PROGRAM_LOOKAHEAD_MS,
                )
            }?.let { schedule -> nextCatchupProgram(catchup.program, schedule) }
            ?: return
        val state = _state.value
        state.currentPlayback?.withCatchupNextProgram(opened, next)?.let { updated ->
            _state.value = state.copy(currentPlayback = updated)
        }
    }

    fun playPreviousChannel() {
        val current = _state.value.currentPlayback ?: return
        if (!current.isLive) return
        val previous = _state.value.previousLiveChannel ?: return showMessage("No previous channel yet")
        if (previous.id == current.mediaId) return showMessage("No previous channel yet")
        val returnTo = current.zapReturnChannelFor(previous, livePlayedHere(current))
        startChannelSwitch(
            current = current,
            target = previous,
            failureMessage = "Unable to return to previous channel",
        ) {
            val channels = (current.channelList.ifEmpty { liveChannelLineup(previous) } + previous).distinctBy(MediaEntry::id)
            val index = channels.indexOfFirst { it.id == previous.id }.coerceAtLeast(0)
            repository.playback(previous.id)
                .copy(
                    channelList = channels,
                    selectedChannelIndex = index,
                    playbackAttempt = SystemClock.elapsedRealtime(),
                    playbackAttemptStartedAt = System.currentTimeMillis(),
                    recommendationOrigin = null,
                    zapReturnChannel = returnTo,
                )
                .inheritOneOffPolicy(current)
        }
    }

    fun setPlayerModalVisible(visible: Boolean) {
        if (_state.value.playerModalVisible != visible) {
            _state.value = _state.value.copy(playerModalVisible = visible)
        }
    }

    fun playNextEpisode(
        automatic: Boolean = false,
        onFailure: (() -> Unit)? = null,
    ): Boolean {
        val current = _state.value.currentPlayback ?: return false
        if (automatic && !_state.value.settings.autoPlayNextEpisode) return false
        val nextIndex = current.nextEpisodeQueueIndex() ?: return false
        val episode = current.episodeQueue[nextIndex]
        if (nextEpisodePlaybackJob?.isActive == true) return true
        val boundary = capturePersonalizationBoundary()
        val requestedAt = SystemClock.elapsedRealtime()
        val request = NextEpisodePlaybackRequest(
            mediaId = current.mediaId,
            playbackAttempt = current.playbackAttempt,
            playbackOpenRequestId = playbackOpenRequestId,
            personalizationBoundary = boundary,
        )
        val job = launchPersonalizationAction(boundary) {
            try {
                openNextEpisodeIfCurrent(
                    resolve = { resolveNextEpisodePlayback(current, episode, nextIndex) },
                    isCurrent = { isActiveNextEpisodeRequest(request) },
                    open = { playback ->
                        openPlayer(
                            playback,
                            navigate = false,
                            cancelPendingNextEpisodeJob = false,
                            requestedElapsedMs = requestedAt,
                            nextEpisodeHandoff = true,
                        )
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isActiveNextEpisodeRequest(request)) return@launchPersonalizationAction
                onFailure?.invoke()
                showMessage(userFacingErrorMessage(error, "Unable to play next episode"))
            }
        }
        nextEpisodePlaybackJob = job
        PlaybackActivity.trackPreparation(job)
        job.invokeOnCompletion {
            if (nextEpisodePlaybackJob === job) nextEpisodePlaybackJob = null
        }
        return true
    }

    private suspend fun resolveNextEpisodePlayback(current: PlaybackSpec, episode: Episode, nextIndex: Int): PlaybackSpec {
        val seriesName = current.seriesTitle.ifBlank { current.subtitle.substringBefore(" · S") }.ifBlank { "Series" }
        return repository.playback(episode.id, expectedSnapshot = current.progressSourceSnapshot?.let { original ->
            check(episode.providerId == original.providerId &&
                (current.parentSeriesMediaId == null || current.parentSeriesMediaId == original.rootMediaId)) {
                "The next episode no longer belongs to this playback"
            }
            original.copy(mediaId = episode.id, mediaType = ContentType.EPISODE,
                seasonNumber = episode.seasonNumber, episodeNumber = episode.episodeNumber)
        })
            .withNextEpisodeContext(current, episode, nextIndex, seriesName)
    }

    /**
     * When the credits card appears, resolves the next episode's provider redirect (one GET to the
     * redirector, never followed, no stream opened), so the handoff opens the CDN directly. The
     * owner's test on 2026-11-20 showed such a request leaves the playing stream untouched. While
     * a target is fresh (its 4 min TTL), the prewarmer sends nothing again.
     */
    fun prewarmNextEpisodeRedirect() {
        val current = _state.value.currentPlayback ?: return
        val nextIndex = current.nextEpisodeQueueIndex() ?: return
        val episode = current.episodeQueue[nextIndex]
        if (current.isLive) return
        val boundary = capturePersonalizationBoundary()
        viewModelScope.launch {
            val next = try {
                resolveNextEpisodePlayback(current, episode, nextIndex)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return@launch // The handoff resolves and reports for itself.
            }
            if (!isPersonalizationBoundaryCurrent(boundary) ||
                _state.value.currentPlayback?.playbackAttempt != current.playbackAttempt
            ) return@launch
            // The same account fields openPlayer stamps, so the player's redirect key matches.
            app.container.streamRedirectPrewarmer.prewarm(
                next.copy(progressAccountNamespace = boundary.namespace, progressAccountEpoch = boundary.epoch),
            )
        }
    }

    fun updatePlaybackProgress(
        mediaId: String,
        position: Long,
        duration: Long,
        ended: Boolean = false,
        playedAt: Long = System.currentTimeMillis(),
        expectedBoundary: dev.mohamed.openiptv.data.PersonalizationBoundary = personalizationUiBoundary,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        val originalSnapshot = expectedSnapshot ?: _state.value.currentPlayback
            ?.takeIf { it.mediaId == mediaId }?.progressSourceSnapshot
        viewModelScope.launch {
            val accepted = repository.updateHistory(
                mediaId,
                position,
                duration,
                ended,
                playedAt,
                expectedBoundary,
                originalSnapshot,
            )
            if (!accepted || !isPersonalizationBoundaryCurrent(expectedBoundary)) return@launch
            _state.value = _state.value.applyEpisodePlaybackProgress(
                mediaId = mediaId,
                positionMs = position,
                durationMs = duration,
                ended = ended,
                playedAt = playedAt,
                expectedSnapshot = originalSnapshot,
            )
        }
    }

    internal fun capturePersonalizationBoundary(): PersonalizationBoundary =
        personalizationUiBoundary

    private fun isPersonalizationBoundaryCurrent(expected: PersonalizationBoundary): Boolean =
        personalizationBoundaryIsCurrent(
            expected,
            personalizationUiBoundary,
            repository.personalizationBoundary.value,
        )

    private fun launchPersonalizationAction(
        expectedBoundary: PersonalizationBoundary,
        block: suspend () -> Unit,
    ): Job {
        lateinit var job: Job
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return@launch
            block()
        }
        personalizationActionJobs += job
        job.invokeOnCompletion { personalizationActionJobs.remove(job) }
        job.start()
        return job
    }

    fun recordSelectableSubtitleTracks(
        mediaId: String,
        streamUri: String,
        languages: Set<String>,
        parentSeriesMediaId: String? = null,
    ) {
        if (mediaId.isBlank() || streamUri.isBlank()) return
        viewModelScope.launch {
            val observations = buildList {
                repository.recordSelectableSubtitleTracks(mediaId, streamUri, languages)?.let(::add)
                parentSeriesMediaId
                    ?.takeIf { parentId -> parentId.isNotBlank() && parentId != mediaId }
                    ?.let { parentId ->
                        repository.recordSelectableSubtitleTracks(
                            mediaId = parentId,
                            streamUri = streamUri,
                            languages = languages,
                            verificationScope = SUBTITLE_SCOPE_OBSERVED_EPISODE,
                        )
                    }
                    ?.let(::add)
            }
            observations.forEach { observation ->
                libraryStateCache.keys.toList().forEach { key ->
                    val cached = libraryStateCache[key] ?: return@forEach
                    val items = cached.items.mapPreservingIdentity { entry ->
                        if (entry.id == observation.mediaId) {
                            entry.withVerifiedSelectableSubtitleTracks(
                                languages = observation.languages,
                                verificationScope = observation.verificationScope,
                            )
                        } else {
                            entry
                        }
                    }
                    if (items !== cached.items) libraryStateCache[key] = cached.copy(items = items)
                }
                _state.value = _state.value.withVerifiedSelectableSubtitleTracks(
                    mediaId = observation.mediaId,
                    languages = observation.languages,
                    verificationScope = observation.verificationScope,
                )
            }
        }
    }

    internal fun recordPreviewVideoQuality(
        spec: PlaybackSpec,
        quality: PreviewVideoQuality,
    ) {
        if (spec.progressAccountNamespace.isBlank() || spec.progressAccountEpoch < 0L) return
        val boundary = PersonalizationBoundary(spec.progressAccountNamespace, spec.progressAccountEpoch)
        viewModelScope.launch {
            // Serialize source observations and preserve the playback account boundary.
            previewObservationMutex.lock()
            try {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                val observations = repository.recordObservedVideoTrack(
                    spec.mediaId, spec.uri, quality.width, quality.height,
                    parentSeriesMediaId = null,
                    // Episode samples must never make a claim about the entire series.
                    serverMediaId = spec.videoObservationServerMediaId.takeIf { spec.parentSeriesMediaId == null }.orEmpty(),
                    expectedBoundary = boundary,
                    verificationScope = quality.source,
                )
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                observations.forEach(::applyObservedVideoTrack)
            } finally {
                previewObservationMutex.unlock()
            }
        }
    }

    private fun applyLiveOffAirObservation(observation: LiveOffAirObservation) {
        libraryStateCache.keys.toList().forEach { key ->
            val cached = libraryStateCache[key] ?: return@forEach
            val updated = cached.withLiveOffAirObservation(observation)
            if (updated !== cached) libraryStateCache[key] = updated
        }
        _state.value = _state.value.withLiveOffAirObservation(observation)
    }

    /** Another copy of the playing live channel, in its collection, not known to be off air. */
    fun liveChannelAlternative(): MediaEntry? {
        val state = _state.value
        val current = state.currentPlayback?.takeIf { it.isLive } ?: return null
        return state.liveChannelCopies(current.mediaId).firstOrNull()
    }

    fun playLiveAlternative(target: MediaEntry) {
        val current = _state.value.currentPlayback ?: return
        if (!current.isLive || !target.isLive || target.id == current.mediaId) return
        startChannelSwitch(
            current = current,
            target = target,
            failureMessage = "Unable to open the other copy",
        ) {
            val channels = current.channelList.ifEmpty { liveChannelLineup(target) }.withCopyInPlaceOf(current.mediaId, target)
            val index = channels.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
            repository.playback(target.id)
                .copy(
                    channelList = channels,
                    selectedChannelIndex = index,
                    playbackAttempt = SystemClock.elapsedRealtime(),
                    playbackAttemptStartedAt = System.currentTimeMillis(),
                    recommendationOrigin = null,
                    // Another copy of the same channel: Back still returns to where the zap began.
                    zapReturnChannel = current.zapReturnChannel?.takeIf { it.id != target.id },
                )
                .inheritOneOffPolicy(current)
        }
    }

    private fun applyObservedVideoTrack(observation: VideoTrackObservation) {
        fun MediaEntry.updated() = if (id == observation.mediaId) withChangedObservedVideoTrack(observation) else this
        libraryStateCache.keys.toList().forEach { key ->
            val cached = libraryStateCache[key] ?: return@forEach
            val items = cached.items.mapPreservingIdentity { it.updated() }
            val favoriteItems = cached.favoriteItems.mapPreservingIdentity { it.updated() }
            val livePicks = cached.liveRecommendationItems.mapPreservingIdentity { it.updated() }
            if (items !== cached.items || favoriteItems !== cached.favoriteItems || livePicks !== cached.liveRecommendationItems) {
                libraryStateCache[key] = cached.copy(items = items, favoriteItems = favoriteItems, liveRecommendationItems = livePicks)
            }
        }
        _state.value = _state.value.withObservedVideoTrack(observation)
    }

    /** One summary per playback attempt: time to picture and stalls, for the catalog's quality report. */
    internal fun recordPlaybackSession(spec: PlaybackSpec, summary: PlaybackSessionSummary) {
        app.container.streamTelemetry.recordPlaybackSession(spec, summary)
    }

    /** The attempt's record so far, sent only if the process ends before the attempt does. */
    internal fun holdPlaybackSession(spec: PlaybackSpec, summary: PlaybackSessionSummary) {
        app.container.streamTelemetry.recordPlaybackSession(spec, summary, held = true)
    }

    fun recordObservedVideoTrack(
        spec: PlaybackSpec,
        width: Int,
        height: Int,
        expectedBoundary: PersonalizationBoundary = personalizationUiBoundary,
        tracks: MeasuredTracks? = null,
    ) {
        if (
            spec.mediaId.isBlank() || spec.uri.isBlank() || width <= 0 || height <= 0 ||
            !isPersonalizationBoundaryCurrent(expectedBoundary)
        ) return
        viewModelScope.launch {
            repository.recordObservedVideoTrack(
                mediaId = spec.mediaId,
                streamUri = spec.uri,
                width = width,
                height = height,
                parentSeriesMediaId = spec.parentSeriesMediaId,
                serverMediaId = spec.videoObservationServerMediaId,
                expectedBoundary = expectedBoundary,
                // An episode's track lists would describe its whole series row; leave them unknown.
                audio = tracks?.audio?.takeIf { spec.parentSeriesMediaId == null },
                subtitles = tracks?.subtitles?.takeIf { spec.parentSeriesMediaId == null },
            ).forEach { observation ->
                if (isPersonalizationBoundaryCurrent(expectedBoundary)) applyObservedVideoTrack(observation)
            }
        }
    }

    fun recordRecommendationPlaybackSignal(
        spec: PlaybackSpec,
        signal: RecommendationPlaybackSignal,
        expectedBoundary: PersonalizationBoundary = personalizationUiBoundary,
    ) {
        if (spec.interactionOrigin == null || spec.playbackAttemptStartedAt <= 0L) return
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        recommendationTelemetryDispatches.trySend(
            RecommendationTelemetryDispatch.Signal(
                spec,
                signal,
                expectedBoundary,
            ),
        )
    }

    private suspend fun recordRecommendationResolutionFailure(
        origin: RecommendationPlaybackOrigin?,
        request: PlaybackOpenRequest,
        attemptStartedAt: Long,
        error: Throwable,
    ) {
        val safeFailure = classifyPlaybackResolutionFailure(error) ?: return
        origin ?: return
        bestEffort {
            repository.recordRecommendationPlaybackSignal(
                origin = origin,
                attemptKey = "resolve-${request.id}",
                attemptStartedAt = attemptStartedAt,
                signal = RecommendationPlaybackSignal.Failure(safeFailure),
                expectedBoundary = request.personalizationBoundary
                    ?: throw CancellationException("Playback boundary is unavailable"),
            )
        }
    }

    fun markFeedItemWatched(item: FeedItem) {
        if (item.isRecommendation()) {
            recordRecommendationFeedback(
                item = item,
                type = PersonalizationInteractionType.ALREADY_WATCHED,
                successMessage = "Marked as already watched",
                failureMessage = "Unable to mark this title as watched",
                offerUndo = false,
            )
            return
        }
        val expectedSnapshot = captureFeedPlaybackSourceSnapshot(item)
        mutateFeedItem(
            item = item,
            successMessage = "Marked as watched",
            failureMessage = "Unable to mark as watched",
            mutation = { mediaId, boundary -> repository.markWatched(mediaId, boundary, expectedSnapshot) },
        )
    }

    fun markEpisodeWatched(episode: Episode, series: MediaEntry? = _state.value.details.series?.series) {
        if (episode.isWatched()) return
        if (series != null && (series.providerId != episode.providerId || series.remoteId != episode.seriesRemoteId)) {
            showMessage("This episode no longer belongs to the selected series")
            return
        }
        val expectedSnapshot = series?.let { capturePlaybackSourceSnapshot(it, episode) }
        val boundary = capturePersonalizationBoundary()
        launchPersonalizationAction(boundary) {
            try {
                val restore = repository.markWatched(episode.id, boundary, expectedSnapshot)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                if (restore == null) {
                    showMessage("This episode is no longer available")
                    return@launchPersonalizationAction
                }
                val durationMs = episode.watchProgress?.durationMs
                    ?.takeIf { it > 0L }
                    ?: episode.durationMs?.takeIf { it > 0L }
                    ?: restore.durationMs.coerceAtLeast(0L)
                _state.value = _state.value.applyEpisodePlaybackProgress(
                    mediaId = episode.id,
                    positionMs = durationMs,
                    durationMs = durationMs,
                    ended = true,
                    playedAt = System.currentTimeMillis(),
                    expectedSnapshot = expectedSnapshot,
                )
                showUndoMessage("Marked as watched", restore)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                showMessage(userFacingErrorMessage(error, "Unable to mark episode as watched"))
            }
        }
    }

    /**
     * Reverses a watched episode from its Details row. Start over is the existing reversal: the
     * same owner- and revision-checked progress write as Mark watched, clearing completion and the
     * resume point. A feed removal would instead tombstone the episode and skip it as the show's
     * next target. The row and Details' next-up then match a never-watched episode; Continue
     * watching does not, because this is the show's newest progress event (CONTINUE at 0%).
     */
    fun markEpisodeUnwatched(episode: Episode, series: MediaEntry? = _state.value.details.series?.series) {
        if (!episode.isWatched()) return
        if (series != null && (series.providerId != episode.providerId || series.remoteId != episode.seriesRemoteId)) {
            showMessage("This episode no longer belongs to the selected series")
            return
        }
        val expectedSnapshot = series?.let { capturePlaybackSourceSnapshot(it, episode) }
        val boundary = capturePersonalizationBoundary()
        launchPersonalizationAction(boundary) {
            try {
                val restore = repository.startOver(episode.id, boundary, expectedSnapshot)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                if (restore == null) {
                    showMessage("This episode is no longer available")
                    return@launchPersonalizationAction
                }
                _state.value = _state.value.applyEpisodeUnwatched(
                    mediaId = episode.id,
                    playedAt = System.currentTimeMillis(),
                    expectedSnapshot = expectedSnapshot,
                )
                showUndoMessage("Marked as unwatched", restore)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                showMessage(userFacingErrorMessage(error, "Unable to mark episode as unwatched"))
            }
        }
    }

    fun removeFeedItem(item: FeedItem) {
        if (item.isRecommendation()) {
            recordRecommendationFeedback(
                item = item,
                type = PersonalizationInteractionType.NOT_INTERESTED,
                successMessage = "Hidden from recommendations",
                failureMessage = "Unable to hide this recommendation",
            )
            return
        }
        val expectedSnapshot = captureFeedPlaybackSourceSnapshot(item)
        mutateFeedItem(
            item = item,
            successMessage = "Removed from your feed",
            failureMessage = "Unable to remove from your feed",
            offerUndo = item.hasRestorableWatchState(),
            mutation = { mediaId, boundary -> repository.removeFromFeed(mediaId, boundary, expectedSnapshot) },
        )
    }

    private val _feedRating = MutableStateFlow(FeedRatingState())

    /** The thumbs in a card's long-press menu: the same saved rating as Details and the player. */
    internal val feedItemRatings: FeedItemRatingController = object : FeedItemRatingController {
        override val state: StateFlow<FeedRatingState> = _feedRating.asStateFlow()
        override fun load(item: FeedItem) = loadFeedItemRating(item)
        override fun rate(item: FeedItem, rating: ContentRating?) = setFeedItemRating(item, rating)
    }

    private fun loadFeedItemRating(item: FeedItem) {
        val target = item.ratingTarget() ?: return
        val current = _feedRating.value
        if (current.itemId == item.id && current.saving) return
        val boundary = capturePersonalizationBoundary()
        _feedRating.value = FeedRatingState(itemId = item.id, target = target, loading = true)
        launchPersonalizationAction(boundary) {
            val rating = bestEffort { repository.contentRating(target, boundary) }
            val latest = _feedRating.value
            if (isPersonalizationBoundaryCurrent(boundary) && latest.itemId == item.id && latest.loading) {
                _feedRating.value = latest.copy(rating = rating, loading = false)
            }
        }
    }

    private fun setFeedItemRating(item: FeedItem, rating: ContentRating?) {
        val target = item.ratingTarget() ?: return
        val current = _feedRating.value.takeIf { it.itemId == item.id && it.target?.id == target.id }
        if (current?.saving == true) return
        // Unknown when rated without the menu (accessibility actions): Undo then clears it.
        val previous = current?.takeIf { !it.loading }?.rating
        val boundary = capturePersonalizationBoundary()
        _feedRating.value = (current ?: FeedRatingState(itemId = item.id, target = target))
            .copy(loading = false, saving = true, error = false)
        launchPersonalizationAction(boundary) {
            try {
                repository.recordContentRating(target, rating, boundary)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                _feedRating.update { if (it.itemId == item.id) it.copy(rating = rating, saving = false) else it }
                if (rating == ContentRating.NOT_MY_THING && item.isRecommendation()) {
                    // The thumbs say "Saved" in the menu; the card leaves the rows with Undo.
                    _state.value = _state.value.copy(
                        continuationFeed = _state.value.continuationFeed.withoutCanonicalWork(item.canonicalWorkId),
                        libraryBrowse = _state.value.libraryBrowse.mapValues { (_, browse) ->
                            browse.withoutCanonicalWork(item.canonicalWorkId)
                        },
                        message = UiMessage(
                            text = "Hidden from your recommendations",
                            actionLabel = "Undo",
                            actionToken = FeedUndoAction.Rating(item, target, previous),
                        ),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                _feedRating.update { if (it.itemId == item.id) it.copy(saving = false, error = true) else it }
            }
        }
    }

    fun recordRecommendationExposure(item: FeedItem) {
        if (!item.isRecommendation()) return
        val boundary = capturePersonalizationBoundary()
        launchPersonalizationAction(boundary) {
            try {
                repository.recordRecommendationExposure(item, boundary)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Exposure telemetry is best effort; it must never block or reshuffle Home.
            }
        }
    }

    private fun recordRecommendationFeedback(
        item: FeedItem,
        type: PersonalizationInteractionType,
        successMessage: String,
        failureMessage: String,
        hideItem: Boolean = true,
        offerUndo: Boolean = true,
    ) {
        val requiredAction = when (type) {
            PersonalizationInteractionType.NOT_INTERESTED -> RecommendationAction.NOT_INTERESTED
            PersonalizationInteractionType.ALREADY_WATCHED -> RecommendationAction.ALREADY_WATCHED
            PersonalizationInteractionType.MORE_LIKE_THIS -> RecommendationAction.MORE_LIKE_THIS
            else -> null
        }
        if (requiredAction != null && requiredAction !in item.allowedActions) return
        val boundary = capturePersonalizationBoundary()
        if (hideItem) {
            _state.value = _state.value.copy(
                continuationFeed = _state.value.continuationFeed.withoutCanonicalWork(item.canonicalWorkId),
                libraryBrowse = _state.value.libraryBrowse.mapValues { (_, browse) ->
                    browse.withoutCanonicalWork(item.canonicalWorkId)
                },
            )
        }
        launchPersonalizationAction(boundary) {
            try {
                val feedbackEventId = repository.recordRecommendationFeedback(
                    item,
                    type,
                    expectedBoundary = boundary,
                )
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                if (offerUndo) {
                    _state.value = _state.value.copy(
                        message = UiMessage(
                            text = successMessage,
                            actionLabel = "Undo",
                            actionToken = FeedUndoAction.Recommendation(item, feedbackEventId),
                        ),
                    )
                } else {
                    showMessage(successMessage)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                retryContinuationFeed()
                showMessage(userFacingErrorMessage(error, failureMessage))
            }
        }
    }

    private fun mutateFeedItem(
        item: FeedItem,
        successMessage: String,
        failureMessage: String,
        offerUndo: Boolean = true,
        mutation: suspend (String, PersonalizationBoundary) -> WatchProgressRestore?,
    ) {
        val boundary = capturePersonalizationBoundary()
        val mediaId = item.media.id
        _state.value = _state.value.copy(continuationFeed = _state.value.continuationFeed.without(mediaId))
        launchPersonalizationAction(boundary) {
            try {
                val restore = mutation(mediaId, boundary)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                if (restore == null) {
                    retryContinuationFeed()
                    showMessage("This item is no longer available")
                } else if (offerUndo) {
                    showUndoMessage(successMessage, restore)
                } else {
                    // A fresh START recommendation has no prior progress row to restore. The
                    // remove is intentionally suppressive, so do not advertise a false Undo.
                    showMessage(successMessage)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                retryContinuationFeed()
                showMessage(userFacingErrorMessage(error, failureMessage))
            }
        }
    }

    fun undoFeedAction(action: FeedUndoAction) {
        val boundary = capturePersonalizationBoundary()
        feedActionJob?.cancel()
        feedActionJob = launchPersonalizationAction(boundary) {
            try {
                when (action) {
                    is FeedUndoAction.WatchProgress -> repository.restoreWatchProgress(action.restore, boundary)
                    is FeedUndoAction.Recommendation -> repository.recordRecommendationFeedback(
                        item = action.item,
                        type = PersonalizationInteractionType.UNDO_FEEDBACK,
                        undoEventId = action.feedbackEventId,
                        expectedBoundary = boundary,
                    )
                    is FeedUndoAction.Rating -> {
                        repository.recordContentRating(action.target, action.previous, boundary)
                        _feedRating.update {
                            if (it.itemId == action.item.id) it.copy(rating = action.previous) else it
                        }
                    }
                }
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                showMessage("Restored to your feed")
                retryContinuationFeed()
                _state.value.libraryBrowse.filterValues(BrowseFeedState::published).keys
                    .forEach { type -> ensureBrowseFeed(type, force = true) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                showMessage(userFacingErrorMessage(error, "Unable to restore this item"))
            }
        }
    }

    fun retryLibrary() {
        if (_state.value.library.type == ContentType.LIVE) {
            launchRouteLoad()
        } else {
            launchLibraryLoad(_state.value.library.type)
        }
    }

    fun setChannelHidden(mediaId: String, hidden: Boolean) {
        val boundary = capturePersonalizationBoundary()
        val current = _state.value
        val channel = current.library.items.firstOrNull { it.id == mediaId }
            ?: current.library.favoriteItems.firstOrNull { it.id == mediaId }
            ?: current.library.liveRecommendationItems.firstOrNull { it.id == mediaId }
            ?: current.searchResults.firstOrNull { it.id == mediaId }
            ?: return
        if (!channel.isLive || channel.userHidden == hidden) return
        val showHidden = current.library.filter.showHidden
        _state.value = current.copy(
            library = current.library.copy(
                items = current.library.items.mapNotNull { entry ->
                    if (entry.id != mediaId) entry
                    else if (hidden && !showHidden) null
                    else entry.copy(userHidden = hidden)
                },
                favoriteItems = current.library.favoriteItems.mapNotNull { entry ->
                    if (entry.id != mediaId) entry
                    else if (hidden && !showHidden) null
                    else entry.copy(userHidden = hidden)
                },
                liveRecommendationItems = current.library.liveRecommendationItems.filterNot { it.id == mediaId },
                programs = if (hidden && !showHidden) current.library.programs - mediaId else current.library.programs,
            ),
        )
        launchPersonalizationAction(boundary) {
            try {
                repository.setChannelHidden(mediaId, hidden, boundary)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                showMessage(if (hidden) "Channel hidden" else "Channel restored")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                retryLibrary()
                showMessage(userFacingErrorMessage(error, "Unable to update hidden channels"))
            }
        }
    }

    fun retryRowScreen() {
        if (_state.value.route == AppRoute.Home || _state.value.route == AppRoute.Favorites) launchRouteLoad()
    }

    /** Called only while a fixture-bearing route is in the foreground. */
    suspend fun refreshFootballScores() {
        val state = _state.value
        val showsFixtures = state.route == AppRoute.Home || state.route == AppRoute.Sports ||
            (state.route as? AppRoute.Library)?.type == ContentType.LIVE
        if (!showsFixtures || !state.initialized || state.footballFixtures.loading ||
            state.footballFixtures.windowStartAt <= 0L
        ) return
        loadFootballFixtures(silent = true)
    }

    fun retryFootballFixtures() {
        if (_state.value.route == AppRoute.Sports) launchRouteLoad()
    }

    fun showPreviousFootballFixtures() = moveFootballFixtureWindow(-1)

    fun showNextFootballFixtures() = moveFootballFixtureWindow(1)

    private fun moveFootballFixtureWindow(delta: Int) {
        val current = _state.value
        if (current.route != AppRoute.Sports || delta == 0) return
        val nextPage = (current.footballFixtures.pageIndex + delta).coerceAtLeast(0)
        if (nextPage == current.footballFixtures.pageIndex) return
        _state.value = current.copy(
            footballFixtures = current.footballFixtures.copy(pageIndex = nextPage),
        )
        launchRouteLoad()
    }

    /**
     * Loads the recommendation rows of a TV Movies or Series tab: recently stored rows first
     * (offline paint), then an ETag revalidation whose rows show as soon as they are read. Rows
     * already shown stay through a failed refresh without a warning, and stay in place through a
     * newer one while the tab is open (see [BrowseFeedState.receive]); [force] shows them at once.
     */
    fun ensureBrowseFeed(type: ContentType, force: Boolean = false) {
        if (type !in TV_RECOMMENDATION_ROW_TYPES) return
        val current = _state.value
        val providerId = current.selectedProviderId
        val includeLocked = lockedContentVisible()
        val boundaryEpoch = personalizationUiBoundary.epoch
        val browse = current.libraryBrowse[type] ?: BrowseFeedState()
        val sameOwner = browse.boundaryEpoch == boundaryEpoch && browse.providerId == providerId &&
            browse.includeLocked == includeLocked
        if (!force && sameOwner && browseFeedJobs[type]?.isActive == true) return
        if (!force && sameOwner && browse.published &&
            SystemClock.elapsedRealtime() - browse.refreshedAtElapsedMs < LIBRARY_BROWSE_FRESH_MS
        ) return
        browseFeedJobs[type]?.cancel()
        val base = if (sameOwner) browse else BrowseFeedState(
            providerId = providerId,
            includeLocked = includeLocked,
            boundaryEpoch = boundaryEpoch,
        )
        _state.value = current.copy(libraryBrowse = current.libraryBrowse + (type to base.copy(loading = true, error = null)))
        val logRoute = "${type.name.lowercase()}_browse"
        fun stillCurrent() = personalizationUiBoundary.epoch == boundaryEpoch &&
            _state.value.selectedProviderId == providerId && lockedContentVisible() == includeLocked
        fun update(transform: (BrowseFeedState) -> BrowseFeedState) {
            if (!stillCurrent()) {
                Log.d("RouteLoad", "route=$logRoute action=discard_stale")
                return
            }
            val latest = _state.value
            _state.value = latest.copy(
                libraryBrowse = latest.libraryBrowse + (type to transform(latest.libraryBrowse[type] ?: base)),
            )
        }
        // The server's Continue watching row is kept for the first paint; the tab prefers the
        // shared feed's, which reflects local playback, once that has loaded.
        fun visible(sections: List<FeedSection>): List<FeedSection> = sections
            .visibleContinuationSections(providerId, includeLocked, preferAuthoritativeRecommendations = true)
        // The tab, or a title opened from it, is on screen: newer rows must not move its cards.
        fun holdShown() = !force && AppRoute.Library(type) in backStack
        browseFeedJobs[type] = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            fun logRows(source: String, detail: String = "") = Log.i(
                FEED_ROWS_LOG_TAG,
                "event=browse_rows type=${type.name.lowercase()} source=$source " +
                    "held=${_state.value.libraryBrowse[type]?.pending != null} " +
                    "ms=${SystemClock.elapsedRealtime() - startedAt}$detail",
            )
            // Rows saved long ago are not painted first: today's would replace them moments later.
            // They still show when the server is slow or unreachable.
            var oldSaved: List<FeedSection>? = null
            var oldSavedFallback: Job? = null
            fun BrowseFeedState.orOldSaved(): BrowseFeedState =
                oldSaved?.takeUnless { published }?.let { copy(sections = it, published = true) } ?: this
            try {
                if (!base.published) {
                    bestEffort { repository.storedBrowseFeed(type, includeLocked, providerId) }
                        ?.let { stored ->
                            val sections = withContext(Dispatchers.Default) { visible(stored.feed.sections) }
                            val ageMinutes = (System.currentTimeMillis() - stored.storedAt) / 60_000L
                            if (System.currentTimeMillis() - stored.storedAt in 0..BROWSE_SAVED_ROWS_FRESH_MS) {
                                update { it.copy(sections = sections, published = true) }
                                logRows("saved", " age_min=$ageMinutes")
                            } else {
                                logRows("saved_old_waiting", " age_min=$ageMinutes")
                                oldSaved = sections
                                oldSavedFallback = launch {
                                    delay(BROWSE_STALE_SAVED_ROWS_WAIT_MS)
                                    if (_state.value.libraryBrowse[type]?.published != true) {
                                        update { it.orOldSaved() }
                                        logRows("saved_old_fallback")
                                    }
                                }
                            }
                        }
                }
                val read = repository.browseFeed(type, includeLocked, providerId) { fetched ->
                    val sections = withContext(Dispatchers.Default) { visible(fetched.sections) }
                    withContext(Dispatchers.Main.immediate) {
                        oldSavedFallback?.cancel()
                        update { it.receive(sections, holdShown()) }
                        logRows("fetched")
                    }
                }
                oldSavedFallback?.cancel()
                Log.d("RouteLoad", "route=$logRoute action=${read.javaClass.simpleName.lowercase()} " +
                    "sections=${(read as? BrowseFeedRead.Loaded)?.feed?.sections?.size ?: 0}")
                when (read) {
                    BrowseFeedRead.Unsupported -> {
                        update { it.copy(loading = false, supported = false, error = null) }
                        // Without the layout (a direct provider or an older server) the tab shows
                        // its catalog again, which the TV load skipped.
                        if (stillCurrent() && _state.value.route == AppRoute.Library(type) &&
                            _state.value.library.type == type
                        ) {
                            launchLibraryLoad(type)
                        }
                    }
                    is BrowseFeedRead.Loaded -> {
                        val sections = withContext(Dispatchers.Default) { visible(read.feed.sections) }
                        update {
                            it.receive(sections, holdShown()).copy(
                                loading = false,
                                supported = true,
                                error = null,
                                refreshedAtElapsedMs = SystemClock.elapsedRealtime(),
                            )
                        }
                        logRows("saved_to_device")
                    }
                    is BrowseFeedRead.Failed -> update {
                        val shown = it.orOldSaved()
                        shown.copy(loading = false, error = read.message.takeUnless { shown.published })
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                oldSavedFallback?.cancel()
                Log.w("RouteLoad", "route=$logRoute action=failed error=${error.javaClass.simpleName}")
                update {
                    val shown = it.orOldSaved()
                    shown.copy(
                        loading = false,
                        error = userFacingErrorMessage(error, "Recommendations are unavailable")
                            .takeUnless { shown.published },
                    )
                }
            }
        }
    }

    // ---- Movies and Series genres (TV) -----------------------------------------------------

    /**
     * Reads the genre rail of a TV Movies or Series tab: once a session, again when old, and anew
     * for another source or parental lock state. A failed read shows no rail; the next visit retries.
     */
    fun ensureLibraryGenres(type: ContentType) {
        if (!tvBrowseRecommendationsOnly || type !in TV_RECOMMENDATION_ROW_TYPES) return
        val current = _state.value
        val providerId = current.selectedProviderId
        val includeLocked = lockedContentVisible()
        val epoch = current.accountBoundaryEpoch
        val known = current.libraryGenres[type]
        val owned = known?.takeIf { it.ownedBy(providerId, includeLocked, epoch) }
        if (owned != null) {
            if (libraryGenreJobs[type]?.isActive == true) return
            val age = SystemClock.elapsedRealtime() - owned.readAtElapsedMs
            val reuseFor = if (owned.loaded) LIBRARY_GENRES_FRESH_MS else LIBRARY_GENRES_RETRY_MS
            if (owned.readAtElapsedMs > 0L && age < reuseFor) return
        }
        libraryGenreJobs[type]?.cancel()
        val base = owned ?: run {
            libraryGenreTitleJobs.keys.filter { it.first == type }.forEach { libraryGenreTitleJobs.remove(it)?.cancel() }
            // The viewer's choice outlives a source or lock change while the new genres still list it.
            LibraryGenresState(
                providerId = providerId,
                includeLocked = includeLocked,
                boundaryEpoch = epoch,
                selected = known?.takeIf { it.boundaryEpoch == epoch }?.selected,
            )
        }
        if (base !== known) _state.value = current.copy(libraryGenres = current.libraryGenres + (type to base))
        libraryGenreJobs[type] = viewModelScope.launch {
            val genres = try {
                repository.mediaGenres(type, providerId, includeLocked)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("RouteLoad", "route=${type.name.lowercase()}_genres action=failed error=${error.javaClass.simpleName}")
                // Genres shown earlier stay; a first failure leaves the tab without a rail.
                updateLibraryGenres(type, base) { it.copy(readAtElapsedMs = SystemClock.elapsedRealtime()) }
                return@launch
            }
            updateLibraryGenres(type, base) {
                it.copy(genres = genres.orEmpty(), loaded = true, readAtElapsedMs = SystemClock.elapsedRealtime())
            }
            Log.d("RouteLoad", "route=${type.name.lowercase()}_genres action=loaded genres=${genres?.size ?: -1}")
            // A tab that reopens on a genre (another source, a relock) reads that genre's titles.
            val loaded = _state.value.libraryGenres[type] ?: return@launch
            loaded.selected?.takeIf { id -> loaded.genres.any { it.id == id } && !loaded.titlesOf(id).loaded }
                ?.let { selectLibraryGenre(type, it) }
        }
    }

    private fun updateLibraryGenres(
        type: ContentType,
        owner: LibraryGenresState,
        update: (LibraryGenresState) -> LibraryGenresState,
    ) {
        val state = _state.value
        val current = state.libraryGenres[type] ?: return
        if (!current.ownedBy(owner.providerId, owner.includeLocked, owner.boundaryEpoch)) return
        val updated = update(current)
        if (updated != current) _state.value = state.copy(libraryGenres = state.libraryGenres + (type to updated))
    }

    /** The rail's choice for the session: null shows the recommendation rows, a genre its titles. */
    fun selectLibraryGenre(type: ContentType, genre: String?) {
        val state = _state.value
        val genres = state.libraryGenres[type] ?: return
        if (genres.selected != genre) {
            _state.value = state.copy(libraryGenres = state.libraryGenres + (type to genres.copy(selected = genre)))
        }
        if (genre == null) return
        val titles = genres.titlesOf(genre)
        val fresh = titles.loaded && SystemClock.elapsedRealtime() - titles.loadedAtElapsedMs < LIBRARY_GENRES_FRESH_MS
        if (titles.loading || fresh) return
        launchLibraryGenreTitles(type, genre, more = false)
    }

    /** The next page of the genre on screen; a failed page waits for [retryLibraryGenre]. */
    fun loadMoreLibraryGenre(type: ContentType) {
        val genres = _state.value.libraryGenres[type] ?: return
        val genre = genres.selected ?: return
        val titles = genres.titlesOf(genre)
        if (titles.nextCursor == null || titles.loading || titles.loadingMore || titles.loadMoreError != null) return
        launchLibraryGenreTitles(type, genre, more = true)
    }

    fun retryLibraryGenre(type: ContentType) {
        val genres = _state.value.libraryGenres[type] ?: return
        val genre = genres.selected ?: return
        val titles = genres.titlesOf(genre)
        if (titles.loading || titles.loadingMore) return
        launchLibraryGenreTitles(type, genre, more = titles.items.isNotEmpty() && titles.nextCursor != null)
    }

    private fun launchLibraryGenreTitles(type: ContentType, genre: String, more: Boolean) {
        val key = type to genre
        if (libraryGenreTitleJobs[key]?.isActive == true) return
        val owner = _state.value.libraryGenres[type] ?: return
        libraryGenreTitleJobs[key] = viewModelScope.launch { loadLibraryGenreTitles(type, genre, owner, more) }
    }

    private suspend fun loadLibraryGenreTitles(type: ContentType, genre: String, owner: LibraryGenresState, more: Boolean) {
        val cursor = if (more) _state.value.libraryGenres[type]?.titlesOf(genre)?.nextCursor ?: return else ""
        updateLibraryGenres(type, owner) { state ->
            state.withTitles(genre) {
                if (more) it.copy(loadingMore = true, loadMoreError = null) else it.copy(loading = true, error = null)
            }
        }
        try {
            val page = repository.genreMediaPage(
                type = type,
                genre = genre,
                providerId = owner.providerId,
                cursor = cursor,
                pageSize = LIBRARY_GENRE_PAGE_SIZE,
                includeLocked = owner.includeLocked,
                // A genre opens on what the catalog added last.
                sort = SortMode.NEWEST,
            )
            val items = page.items.visibleItems()
            updateLibraryGenres(type, owner) { state ->
                state.withTitles(genre) { it.withPage(items, page.nextCursor, more, SystemClock.elapsedRealtime()) }
            }
        } catch (error: CancellationException) {
            updateLibraryGenres(type, owner) { state ->
                state.withTitles(genre) { it.copy(loading = false, loadingMore = false) }
            }
            throw error
        } catch (error: Exception) {
            if (more && error is HttpException && error.statusCode == 409) {
                // The catalog republished; read the genre again from the top.
                updateLibraryGenres(type, owner) { state -> state.withTitles(genre) { LibraryGenreTitles() } }
                loadLibraryGenreTitles(type, genre, owner, more = false)
                return
            }
            Log.w("RouteLoad", "route=${type.name.lowercase()}_genre action=failed error=${error.javaClass.simpleName}")
            val message = userFacingErrorMessage(error, "These titles are unavailable")
            updateLibraryGenres(type, owner) { state ->
                state.withTitles(genre) { titles ->
                    if (more) titles.copy(loadingMore = false, loadMoreError = message)
                    // Titles already shown stay through a failed refresh.
                    else titles.copy(loading = false, error = message.takeIf { titles.items.isEmpty() })
                }
            }
        }
    }

    fun retryContinuationFeed() {
        if (!_state.value.route.supportsPersonalizedFeed()) return
        startPersonalizedFeedLoad(forceRemote = true)
    }

    /** A recommendation refresh may outlive the current tab's catalog load. Keep one refresh
     * for the active provider and account boundary so tab changes cannot repeatedly cancel it. */
    private fun startPersonalizedFeedLoad(forceRemote: Boolean = false) {
        if (!_state.value.route.supportsPersonalizedFeed()) return
        val key = PersonalizedFeedCacheKey(
            _state.value.selectedProviderId,
            lockedContentVisible(),
            personalizationUiBoundary.epoch,
        )
        if (!forceRemote && personalizedFeedJob?.isActive == true && personalizedFeedJobKey == key) return
        cancelPersonalizedFeedJob()
        val job = viewModelScope.launch { loadPersonalizedFeed(forceRemote) }
        personalizedFeedJob = job
        personalizedFeedJobKey = key
        job.invokeOnCompletion {
            if (personalizedFeedJob === job) {
                personalizedFeedJob = null
                personalizedFeedJobKey = null
            }
        }
    }

    private fun cancelPersonalizedFeedJob() {
        // Clear ownership before cancelling: a completed old job must not clear its replacement.
        val previous = personalizedFeedJob
        personalizedFeedJob = null
        personalizedFeedJobKey = null
        previous?.cancel()
        val current = _state.value
        val interrupted = current.continuationFeed.interruptLoadMore()
        if (interrupted !== current.continuationFeed) {
            _state.value = current.copy(continuationFeed = interrupted)
        }
    }

    fun loadMorePersonalizedFeed() {
        val current = _state.value
        val cursor = current.continuationFeed.nextCursor ?: return
        if (
            !current.route.supportsPersonalizedFeed() ||
            current.continuationFeed.loading ||
            current.continuationFeed.loadingMore ||
            personalizedFeedJob?.isActive == true
        ) return
        val providerId = current.selectedProviderId
        val includeLocked = lockedContentVisible()
        val boundaryEpoch = personalizationUiBoundary.epoch
        val requestSerial = personalizedFeedRequestSerial
        _state.value = current.copy(
            continuationFeed = current.continuationFeed.beginLoadMore(),
        )
        val job = viewModelScope.launch {
            try {
                val page = repository.remotePersonalizedFeedPage(
                    cursor = cursor,
                    includeLocked = includeLocked,
                    limit = 30,
                    providerId = providerId,
                    preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
                )
                if (
                    requestSerial == personalizedFeedRequestSerial &&
                    lockedContentVisible() == includeLocked &&
                    _state.value.continuationFeed.nextCursor == cursor &&
                    personalizationUiBoundary.epoch == boundaryEpoch &&
                    _state.value.route.supportsPersonalizedFeed() &&
                    _state.value.selectedProviderId == providerId
                ) {
                    _state.value = _state.value.copy(
                        continuationFeed = _state.value.continuationFeed.appendPage(
                            providerId = providerId,
                            pageSections = page.sections.visibleContinuationSections(
                                providerId,
                                includeLocked,
                                preserveEmptySections = true,
                                preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
                            ),
                        ),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: RecommendationSnapshotChangedException) {
                if (
                    requestSerial == personalizedFeedRequestSerial &&
                    lockedContentVisible() == includeLocked &&
                    _state.value.continuationFeed.nextCursor == cursor &&
                    personalizationUiBoundary.epoch == boundaryEpoch &&
                    _state.value.route.supportsPersonalizedFeed() &&
                    _state.value.selectedProviderId == providerId
                ) {
                    // The rows on screen belong to an older snapshot. They stop growing instead of
                    // being replaced under the viewer; the new snapshot waits for the next visit.
                    _state.value = _state.value.copy(
                        continuationFeed = _state.value.continuationFeed.copy(nextCursor = null, loadingMore = false),
                    )
                    loadPersonalizedFeed(forceRemote = true, holdShown = true)
                }
            } catch (error: Exception) {
                if (
                    requestSerial == personalizedFeedRequestSerial &&
                    lockedContentVisible() == includeLocked &&
                    _state.value.continuationFeed.nextCursor == cursor &&
                    personalizationUiBoundary.epoch == boundaryEpoch &&
                    _state.value.selectedProviderId == providerId
                ) {
                    _state.value = _state.value.copy(
                        continuationFeed = _state.value.continuationFeed.failLoadMore(
                            userFacingErrorMessage(error, "Unable to load more recommendations"),
                        ),
                    )
                }
            }
        }
        personalizedFeedJob = job
        personalizedFeedJobKey = null
        job.invokeOnCompletion {
            if (personalizedFeedJob === job) personalizedFeedJob = null
        }
    }

    fun retryDetails() {
        if (_state.value.route is AppRoute.Details) launchRouteLoad()
    }

    fun retrySeriesDetails() {
        val route = _state.value.route as? AppRoute.Details ?: return
        val entry = _state.value.details.entry ?: return retryDetails()
        if (entry.type != ContentType.SERIES || entry.isDirectM3uSeries()) return
        if (_state.value.details.seriesLoading) return
        routeLoadJob?.cancel()
        _state.value = _state.value.copy(
            details = _state.value.details.copy(seriesLoading = true, seriesError = null),
        )
        val boundary = capturePersonalizationBoundary()
        val request = DetailsLoadRequest(route.mediaId, accountBoundaryEpoch = _state.value.accountBoundaryEpoch)
        val job = viewModelScope.launch {
            coroutineScope {
                launch { loadSeriesDetails(request, entry, forceRefresh = true) }
                launch { loadSeriesVersions(request, entry, boundary) }
            }
        }
        routeLoadJob = job
        job.invokeOnCompletion {
            if (routeLoadJob === job) routeLoadJob = null
        }
    }

    /**
     * Other versions is on screen and nothing plays: read each listed movie copy's container
     * header, one copy at a time, in the catalog's order. Copies the catalog measured within 30
     * days, and copies already read in this session, are skipped. The provider allows a single
     * connection per account, so playback, leaving the list or backgrounding cancels the read in
     * flight at once ([stopVersionHeaderReads]). Each read is reported to the catalog.
     */
    fun readVersionHeaders(sourceId: String, versionIds: List<String>) {
        stopVersionHeaderReads()
        if (versionIds.isEmpty() || PlaybackActivity.active) return
        val boundary = personalizationUiBoundary
        val job = viewModelScope.launch {
            for (id in versionIds) {
                val state = _state.value
                if (!isPersonalizationBoundaryCurrent(boundary) || state.route != AppRoute.Details(sourceId) ||
                    PlaybackActivity.active) return@launch
                val entry = state.details.seriesVersions.firstOrNull { it.id == id } ?: continue
                if (!shouldReadVersionHeader(entry, state.versionTrackFacts, versionHeaderReadsAttempted,
                        System.currentTimeMillis())) continue
                val spec = try {
                    resolveDiscoveryPreviewPlayback(id)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    versionHeaderReadsAttempted += id
                    continue
                }
                if (PlaybackActivity.active || !isPersonalizationBoundaryCurrent(boundary)) return@launch
                val tracks = try {
                    withTimeoutOrNull(VERSION_HEADER_READ_TIMEOUT_MS) { containerHeaderReader.read(spec) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                // A read cancelled by playback or by leaving the list may run again later; one
                // that finished or failed is not repeated in this session.
                versionHeaderReadsAttempted += id
                if (tracks == null) continue
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                _state.value = _state.value.copy(versionTrackFacts = _state.value.versionTrackFacts + (id to tracks))
                val serverMediaId = spec.videoObservationServerMediaId
                    .ifBlank { entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID].orEmpty() }
                // The report goes to the catalog, not the provider; the next copy need not wait.
                viewModelScope.launch {
                    repository.reportHeaderReadTracks(id, serverMediaId, tracks, boundary)
                }
            }
        }
        versionHeaderReadJob = job
        job.invokeOnCompletion { if (versionHeaderReadJob === job) versionHeaderReadJob = null }
    }

    /** Cancels the header read in flight, which closes its provider connection. */
    fun stopVersionHeaderReads() {
        versionHeaderReadJob?.cancel()
        versionHeaderReadJob = null
    }

    fun retrySeriesVersions() {
        val route = _state.value.route as? AppRoute.Details ?: return
        val entry = _state.value.details.entry ?: return retryDetails()
        if (entry.type !in VERSIONED_MEDIA_TYPES || _state.value.details.seriesVersionsLoading) return
        val boundary = capturePersonalizationBoundary()
        val request = DetailsLoadRequest(route.mediaId, accountBoundaryEpoch = _state.value.accountBoundaryEpoch)
        seriesVersionsRetryJob?.cancel()
        seriesVersionsRetryJob = viewModelScope.launch { loadSeriesVersions(request, entry, boundary) }
    }

    /** Fills partially shown TV category shelves from their own categories, a few at a time. */
    internal fun fillLibraryCategories(keys: List<TvLibraryCategoryKey>) {
        val current = _state.value
        val library = current.library
        val request = library.loadedRequest ?: return
        if (current.route != AppRoute.Library(library.type) || !library.categoryShelvesPartial) return
        val fills = library.currentCategoryFills()
        // A merged Live TV shelf can span many categories; fill a few per visit.
        val pending = keys.distinct().filterNot(fills.requested::contains).take(TV_LIBRARY_CATEGORY_FILLS_PER_SHELF)
        if (pending.isEmpty()) return
        _state.value = current.copy(
            library = library.copy(categoryFills = fills.copy(requested = fills.requested + pending)),
        )
        val includeLocked = lockedContentVisible()
        pending.forEach { key ->
            viewModelScope.launch {
                val items = libraryCategoryFillPermits.withPermit {
                    // The viewer may have scrolled on or changed the library while this waited.
                    if (_state.value.library.loadedRequest != request) return@withPermit null
                    try {
                        repository.libraryMediaPage(
                            type = request.type,
                            filter = request.filter.copy(
                                categoryRemoteId = key.remoteId,
                                categoryProviderId = key.providerId,
                            ),
                            pageSize = TV_LIBRARY_CATEGORY_SHELF_FILL_SIZE,
                            includeLocked = includeLocked,
                        ).items.visibleItems(showUserHidden = request.filter.showHidden)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // The shelf keeps the cards from the catalog page.
                        null
                    }
                } ?: return@launch
                val latest = _state.value
                val latestFills = latest.library.categoryFills
                if (latest.library.loadedRequest != request || latestFills.request != request) return@launch
                _state.value = latest.copy(
                    library = latest.library.copy(
                        categoryFills = latestFills.copy(entries = latestFills.entries + (key to items)),
                    ),
                )
            }
        }
    }

    fun loadMoreLibrary() {
        val current = _state.value
        if (current.route != AppRoute.Library(current.library.type)) return
        val (loadingLibrary, request) = current.library.prepareMoreLoad(current.selectedProviderId) ?: return
        _state.value = current.copy(library = loadingLibrary)
        libraryJob?.cancel()
        libraryJob = viewModelScope.launch {
            try {
                val page = repository.libraryMediaPage(
                    type = request.type,
                    filter = request.filter,
                    pageSize = REMOTE_LIBRARY_PAGE_SIZE,
                    cursor = request.cursor,
                    includeLocked = lockedContentVisible(),
                )
                val latest = _state.value
                if (latest.route != AppRoute.Library(request.type)) return@launch
                val loadedLibrary = latest.library.applyMoreLoadResult(
                    request = request,
                    currentProviderId = latest.selectedProviderId,
                    loadedItems = page.items.visibleItems(showUserHidden = request.filter.showHidden),
                    newCursor = page.nextCursor,
                ) ?: return@launch
                _state.value = latest.copy(library = loadedLibrary)
            } catch (error: CancellationException) {
                throw error
            } catch (_: LibrarySnapshotChangedException) {
                val latest = _state.value
                if (latest.route != AppRoute.Library(request.type)) return@launch
                val retained = latest.library.retainThroughChangedSnapshot(
                    request = request,
                    currentProviderId = latest.selectedProviderId,
                ) ?: return@launch
                _state.value = latest.copy(library = retained)
                loadLibrary(request.type)
                // The viewer asked for more: continue with the next page of the new catalog.
                val reloaded = _state.value
                if (reloaded.route == AppRoute.Library(request.type) && reloaded.library.error == null &&
                    reloaded.library.loadedRequest != null && reloaded.library.nextCursor != null
                ) {
                    loadMoreLibrary()
                }
            } catch (error: Exception) {
                val latest = _state.value
                if (latest.route != AppRoute.Library(request.type)) return@launch
                val failedLibrary = latest.library.applyMoreLoadFailure(
                    request,
                    latest.selectedProviderId,
                    userFacingErrorMessage(error, "Unable to load more items"),
                ) ?: return@launch
                _state.value = latest.copy(library = failedLibrary)
            }
        }
    }

    fun retryGuide() {
        val guide = _state.value.guide
        if (guide.channels.isNotEmpty() && guide.programLoadErrors.isNotEmpty()) {
            _state.value = _state.value.copy(guide = guide.retryFailedPrograms())
        } else {
            launchGuideLoad()
        }
    }

    fun retryProviderEditor() {
        if (_state.value.route is AppRoute.ProviderEditor) launchRouteLoad()
    }

    suspend fun ensureGuidePrograms(channel: MediaEntry) {
        val current = _state.value
        if (current.route != AppRoute.Guide || current.guide.channels.none { it.id == channel.id }) return
        val request = GuideProgramLoadRequest(
            providerId = current.selectedProviderId,
            mediaId = channel.id,
            windowStartAt = current.guide.windowStartAt,
            windowHours = current.guide.windowHours,
        )
        val loadingGuide = current.guide.beginProgramLoad(request) ?: return
        _state.value = current.copy(guide = loadingGuide)

        val endAt = request.windowStartAt + request.windowHours * 3_600_000L
        val programs = try {
            repository.programs(channel, request.windowStartAt, endAt)
        } catch (error: CancellationException) {
            val latest = _state.value
            val cancelledGuide = latest.guide.applyProgramLoadCancellation(
                request = request,
                currentProviderId = latest.selectedProviderId,
            )
            if (latest.route == AppRoute.Guide && cancelledGuide != null) {
                _state.value = latest.copy(guide = cancelledGuide)
            }
            throw error
        } catch (error: Exception) {
            val latest = _state.value
            if (latest.route != AppRoute.Guide) return
            val failedGuide = latest.guide.applyProgramLoadFailure(
                request = request,
                currentProviderId = latest.selectedProviderId,
                message = userFacingErrorMessage(error, "Programme information unavailable"),
            ) ?: return
            _state.value = latest.copy(guide = failedGuide)
            return
        }
        val latest = _state.value
        if (latest.route != AppRoute.Guide) return
        val updatedGuide = latest.guide.applyProgramLoadResult(
            request = request,
            currentProviderId = latest.selectedProviderId,
            channelPrograms = programs,
        ) ?: return
        _state.value = latest.copy(guide = updatedGuide)
    }

    /**
     * [catchupPositionMs] is where a catch-up viewer was on the programme's timeline: its retry opens
     * the archive again at that minute (the stream's own position cannot be trusted).
     */
    fun retryCurrentPlayback(
        sessionStartPositionMs: Long?,
        repairEpisodeCache: Boolean = false,
        catchupPositionMs: Long? = null,
    ) {
        val current = _state.value.currentPlayback ?: return
        if (_state.value.shouldIgnorePlaybackRetryInput(playbackRetryRequest, playbackRetryJob?.isActive == true)) return
        cancelPendingNextEpisodePlayback()
        playbackRetryJob?.cancel()
        val request = nextPlaybackRetryRequest(current)
        playbackRetryRequest = request
        val job = viewModelScope.launch {
            val attempt = SystemClock.elapsedRealtime()
            val refreshed = try {
                current.progressSourceSnapshot?.let {
                    repository.requirePlaybackProgressSourceSnapshot(current.mediaId, it)
                }
                val catchup = current.catchup
                if (repairEpisodeCache && current.parentSeriesMediaId != null) {
                    repository.refreshEpisodePlayback(current)
                        .withRetryAttempt(attempt, sessionStartPositionMs = sessionStartPositionMs)
                } else if (catchup != null) {
                    val startAt = catchup.reopenStartAt(
                        targetMs = catchupPositionMs ?: catchup.streamOffsetMs(),
                        now = System.currentTimeMillis(),
                    )
                    current.withRetryAttempt(attempt, resolveCatchupFrom(current, catchup, startAt))
                } else {
                    val resolved = if (current.shouldRefreshOnRetry()) repository.playback(current.mediaId, expectedSnapshot = current.progressSourceSnapshot) else current
                    current.withRetryAttempt(attempt, resolved, sessionStartPositionMs)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: PlaybackProgressSourceChangedException) {
                if (isActivePlaybackRetry(request)) {
                    showMessage(userFacingErrorMessage(error, "This version changed; open its details again"))
                }
                return@launch
            } catch (error: Exception) {
                // A catalog correction can arrive during a failed network refresh. Verify the
                // original intent again before falling back to its existing stream URL.
                try {
                    current.progressSourceSnapshot?.let {
                        repository.requirePlaybackProgressSourceSnapshot(current.mediaId, it)
                    }
                } catch (sourceError: CancellationException) {
                    throw sourceError
                } catch (sourceError: Exception) {
                    if (isActivePlaybackRetry(request)) {
                        showMessage(userFacingErrorMessage(sourceError, "This version changed; open its details again"))
                    }
                    return@launch
                }
                if (isActivePlaybackRetry(request)) {
                    showMessage(userFacingErrorMessage(error, "Unable to reconnect"))
                }
                current.withRetryAttempt(attempt, sessionStartPositionMs = sessionStartPositionMs)
            }
            if (!isActivePlaybackRetry(request)) return@launch
            openPlayer(refreshed, navigate = false)
        }
        playbackRetryJob = job
        PlaybackActivity.trackPreparation(job)
        job.invokeOnCompletion {
            if (playbackRetryJob === job) {
                playbackRetryJob = null
                playbackRetryRequest = null
            }
        }
    }

    fun toggleFavorite(
        mediaId: String,
        recommendationOrigin: RecommendationPlaybackOrigin? = null,
    ) {
        val boundary = capturePersonalizationBoundary()
        launchPersonalizationAction(boundary) {
            try {
                val favorite = repository.toggleFavorite(mediaId, recommendationOrigin, boundary)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                _state.value = _state.value.withFavorite(mediaId, favorite)
                // TV names favourites "My list" (preferAuthoritativeRecommendations is the TV flag).
                val list = if (preferAuthoritativeRecommendations) MY_LIST_LABEL else "favorites"
                showMessage(if (favorite) "Added to $list" else "Removed from $list")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launchPersonalizationAction
                showMessage(userFacingErrorMessage(error, "Unable to update favorite"))
            }
        }
    }

    fun recordProgram(entry: MediaEntry, program: Program) {
        viewModelScope.launch {
            try {
                repository.scheduleRecording(entry, program)
                showMessage("Recording scheduled")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to schedule recording"))
            }
        }
    }

    fun recordNow(entry: MediaEntry, minutes: Int = 60) {
        viewModelScope.launch {
            try {
                repository.startRecordingNow(entry, minutes)
                showMessage("Recording queued")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to start recording"))
            }
        }
    }

    fun cancelRecording(recording: Recording) {
        viewModelScope.launch {
            try {
                val cancelled = repository.cancelRecording(recording)
                showMessage(if (cancelled) "Recording cancelled" else "Recording already finished")
                loadRecordings()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to cancel recording"))
            }
        }
    }

    fun openMultiView(seed: MediaEntry? = null) {
        cancelPendingPlaybackOpens()
        cancelPendingPlaybackRetries()
        cancelPendingMultiViewOpens()
        val request = nextMultiViewOpenRequest()
        val job = viewModelScope.launch {
            val seedMediaId = multiViewSeedMediaId(seed, _state.value.currentPlayback)
            val seedEntry = seed ?: seedMediaId?.let { repository.media(it) }?.takeIf(MediaEntry::isLive)
            if (!isActiveMultiViewOpenRequest(request)) return@launch
            val libraryItems = _state.value.library.items
            val needsFallback = multiViewCandidateChannels(libraryItems, seedEntry, fallbackItems = emptyList()).size < 2
            val fallbackItems = if (needsFallback) {
                repository
                    .media(
                        ContentType.LIVE,
                        LibraryFilter(providerId = _state.value.selectedProviderId),
                        100,
                        includeLocked = lockedContentVisible(),
                    )
                    .visibleItems()
            } else {
                emptyList()
            }
            if (!isActiveMultiViewOpenRequest(request)) return@launch
            val candidates = multiViewCandidateChannels(libraryItems, seedEntry, fallbackItems)
            val specs = candidates.mapNotNull { candidate ->
                if (!isActiveMultiViewOpenRequest(request)) return@launch
                bestEffort { repository.playback(candidate.id) }
            }
            if (!isActiveMultiViewOpenRequest(request)) return@launch
            if (specs.size < 2) return@launch showMessage("Multiview needs at least two playable live channels")
            val closingPlaybackGeneration = PlaybackRuntime.currentGeneration()
            app.container.cancelStreamRedirectPrewarm()
            playbackController.cancelStart()
            val replaceCurrentPlayerRoute = _state.value.route == AppRoute.Player
            _state.value = _state.value.copy(currentPlayback = null, multiViewSpecs = specs)
            if (replaceCurrentPlayerRoute) replaceCurrentRoute(AppRoute.MultiView) else navigate(AppRoute.MultiView)
            mainHandler.post {
                PlaybackRuntime.stopAndClearIfCurrent(closingPlaybackGeneration)
                playbackController.closeIfCurrent(closingPlaybackGeneration)
            }
        }
        multiViewOpenJob = job
        PlaybackActivity.trackPreparation(job)
        job.invokeOnCompletion {
            if (multiViewOpenJob === job) multiViewOpenJob = null
        }
    }

    fun closeMultiView() {
        cancelPendingMultiViewOpens()
        _state.value = _state.value.copy(multiViewSpecs = emptyList())
        if (!back()) navigateRoot(AppRoute.Home)
    }

    /** Earlier, Later or a day: the rows move without reloading the week of schedules they hold. */
    fun showGuideAt(startAt: Long, anchorAt: Long) {
        _state.value = _state.value.copy(guide = _state.value.guide.showing(GuideView(startAt, anchorAt)))
    }

    fun jumpGuideToNow() {
        _state.value = _state.value.copy(guide = _state.value.guide.showingNow())
    }

    /** Remembers where the rows are as a programme opens, so Back returns to the same time. */
    fun keepGuideView(startAt: Long, anchorAt: Long) {
        val guide = _state.value.guide
        val kept = guide.keepingView(GuideView(startAt, anchorAt))
        if (kept !== guide) _state.value = _state.value.copy(guide = kept)
    }

    fun openProviderEditor(providerId: Long? = null) = navigate(AppRoute.ProviderEditor(providerId))

    fun saveProvider(profile: ProviderProfile, secrets: ProviderSecrets) {
        val boundary = capturePersonalizationBoundary()
        if (!isPersonalizationBoundaryCurrent(boundary)) return
        val route = _state.value.route as? AppRoute.ProviderEditor ?: return
        val request = nextProviderEditorSaveRequest(route.providerId)
        if (!request.accepts(profile)) {
            _state.value = _state.value.copy(
                providerEditor = ProviderEditorState(loading = true),
                message = UiMessage(text = "Provider changed before save; the editor was reloaded"),
            )
            launchRouteLoad()
            return
        }
        providerSaveJob?.cancel()
        providerSaveJob = null
        providerSaveCommitting = false
        _state.value = _state.value.prepareProviderEditorSave(request) ?: return
        val job = viewModelScope.launch {
            try {
                val validation = repository.validate(profile, secrets, expectedBoundary = boundary)
                if (!isPersonalizationBoundaryCurrent(boundary) || !isActiveProviderEditorSaveRequest(request)) return@launch
                if (!validation.valid) error(validation.message)
                // From here the provider is being written: stopping now could save it behind the form.
                providerSaveCommitting = true
                val outcome = repository.saveProvider(profile, secrets, syncImmediately = true, expectedBoundary = boundary)
                if (!isPersonalizationBoundaryCurrent(boundary) || !isActiveProviderEditorSaveRequest(request)) return@launch
                _state.value = _state.value.applyProviderEditorSaveSuccess(request) ?: return@launch
                showMessage(providerSaveMessage(outcome, profile.enabled))
                navigateRoot(AppRoute.Providers)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary) || !isActiveProviderEditorSaveRequest(request)) return@launch
                val failedState = _state.value.applyProviderEditorSaveFailure(request, userFacingErrorMessage(error, "Connection failed")) ?: return@launch
                _state.value = failedState
            }
        }
        providerSaveJob = job
        job.invokeOnCompletion {
            if (providerSaveJob === job) {
                providerSaveJob = null
                providerSaveCommitting = false
            }
        }
    }

    /** Stops a connection check the viewer cancelled; the form keeps what they typed. */
    fun stopProviderCheck() {
        if (!_state.value.providerEditor.saving || providerSaveCommitting) return
        cancelPendingProviderSave()
        _state.value = _state.value.copy(providerEditor = _state.value.providerEditor.copy(saving = false))
    }

    fun deleteProvider(id: Long) {
        val boundary = capturePersonalizationBoundary()
        if (!isPersonalizationBoundaryCurrent(boundary)) return
        viewModelScope.launch {
            try {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                val outcome = repository.deleteProvider(id)
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                if (outcome.providerRemoved && _state.value.selectedProviderId == id) {
                    searchJob?.cancel()
                    _state.value = _state.value.withSelectedProvider(null)
                    rememberSelectedProvider(null)
                }
                showMessage(providerDeleteMessage(outcome))
                loadProviders()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                showMessage(userFacingErrorMessage(error, "Unable to remove provider"))
            }
        }
    }

    fun syncProvider(id: Long) { repository.enqueueSync(id, replace = true); showMessage("Sync queued. Lists update when it finishes.") }
    fun updateSettings(transform: (AppSettings) -> AppSettings) = repository.settings.update(transform)
    fun hasParentalPin(): Boolean = repository.settings.hasParentalPin()

    fun loadSubtitleProviderConfiguration(
        onComplete: (SubtitleConfigurationStatus, String?) -> Unit,
    ) {
        val boundary = repository.personalizationBoundary.value
        viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) { subtitleRepository.configuration(boundary.namespace) }
                if (repository.personalizationBoundary.value != boundary) return@launch
                onComplete(status, null)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (repository.personalizationBoundary.value != boundary) return@launch
                onComplete(
                    SubtitleConfigurationStatus(configured = false, username = "", accountConfigured = false),
                    userFacingErrorMessage(error, "Unable to read OpenSubtitles settings"),
                )
            }
        }
    }

    fun configureSubtitleProvider(
        apiKey: String,
        username: String,
        password: String,
        onComplete: (SubtitleConfigurationStatus?, String?) -> Unit,
    ) {
        val boundary = repository.personalizationBoundary.value
        viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    subtitleRepository.configure(apiKey, username, password, boundary.namespace)
                }
                if (repository.personalizationBoundary.value != boundary) return@launch
                showMessage("OpenSubtitles settings saved")
                onComplete(status, null)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (repository.personalizationBoundary.value != boundary) return@launch
                onComplete(null, userFacingErrorMessage(error, "Unable to save OpenSubtitles settings"))
            }
        }
    }

    fun clearSubtitleProviderConfiguration(onComplete: (String?) -> Unit) {
        val boundary = repository.personalizationBoundary.value
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { subtitleRepository.clearConfiguration(boundary.namespace) }
                if (repository.personalizationBoundary.value != boundary) return@launch
                showMessage("OpenSubtitles settings removed")
                onComplete(null)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (repository.personalizationBoundary.value != boundary) return@launch
                onComplete(userFacingErrorMessage(error, "Unable to remove OpenSubtitles settings"))
            }
        }
    }

    fun updateOnlineSubtitleQuery(query: String) {
        val current = _state.value.onlineSubtitles
        _state.value = _state.value.copy(
            onlineSubtitles = current.copy(query = query.take(200), error = null),
        )
    }

    /**
     * Finds, in the background, the file the player offers for each one-press language, so
     * choosing Arabic or English on the controls needs no search. Searching is free; nothing is
     * downloaded until the viewer picks a language.
     */
    private fun loadQuickSubtitles(playback: PlaybackSpec) {
        quickSubtitleJob?.cancel()
        val generation = ++quickSubtitleGeneration
        val identity = playback.subtitleIdentity
        val languages = _state.value.settings.quickSubtitleLanguages()
        if (identity == null || playback.isLive || playback.isOneOff || languages.isEmpty()) return
        val mediaId = playback.mediaId
        fun update(transform: (OnlineSubtitleUiState) -> OnlineSubtitleUiState) {
            val current = _state.value.onlineSubtitles
            if (generation != quickSubtitleGeneration || current.mediaId != mediaId ||
                _state.value.currentPlayback?.mediaId != mediaId
            ) return
            _state.value = _state.value.copy(onlineSubtitles = transform(current))
        }
        update { it.copy(quickCandidates = emptyMap(), quickSearching = true) }
        val boundary = personalizationUiBoundary
        val job = viewModelScope.launch {
            try {
                val translatable = withContext(Dispatchers.IO) {
                    repository.subtitleTranslationAvailable(mediaId, boundary.namespace)
                }
                update { it.copy(translationAvailable = translatable) }
                // What the viewer chose on another version of this title comes first; picking it
                // here is timed for this version (see seedTiming).
                val chosen = otherVersionCandidates(mediaId, boundary, languages, translatable)
                if (chosen.isNotEmpty()) update { it.copy(quickCandidates = chosen) }
                val configured = withContext(Dispatchers.IO) { subtitleRepository.configuration().configured }
                if (!configured) return@launch
                // The stream's first segments matter more than a list nobody has asked for yet.
                delay(QUICK_SUBTITLE_SEARCH_DELAY_MS)
                // A translation the viewer asked for beats a provider file in that language.
                val saved = if (translatable) savedTranslationCandidates(mediaId, boundary, languages) else emptyMap()
                val found = linkedMapOf<SubtitleLanguage, SubtitleSearchResult>()
                for (language in languages) {
                    val savedTranslation = chosen[language] ?: saved[language]
                    if (savedTranslation != null) {
                        found[language] = savedTranslation
                        update { it.copy(quickCandidates = found.toMap()) }
                        continue
                    }
                    val results = runCatching { subtitleRepository.search(identity, listOf(language.apiCode)) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(emptyList())
                    quickSubtitleCandidate(identity, results, language.apiCode)?.let { found[language] = it }
                    update { it.copy(quickCandidates = found.toMap()) }
                }
                Log.i(
                    "OpenIPTV/Subtitles",
                    "event=quick_subtitles languages=${languages.joinToString(",") { it.apiCode }} " +
                        "found=${found.keys.joinToString(",") { it.apiCode }}",
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // The Options menu still searches by hand; a failed background look never surfaces.
                Log.w("OpenIPTV/Subtitles", "event=quick_subtitles_failed error=${error.javaClass.simpleName}")
            } finally {
                update { it.copy(quickSearching = false) }
            }
        }
        quickSubtitleJob = job
        job.invokeOnCompletion { if (quickSubtitleJob === job) quickSubtitleJob = null }
    }

    private suspend fun otherVersionCandidates(
        mediaId: String,
        boundary: PersonalizationBoundary,
        languages: List<SubtitleLanguage>,
        translatable: Boolean,
    ): Map<SubtitleLanguage, SubtitleSearchResult> {
        // A translation another version kept is fetched from the catalog unless this device has it.
        val choices = subtitleRepository.otherVersionChoices(mediaId, boundary.namespace)
            .filter { translatable || subtitleTranslationId(it.resultId) == null }
        return languages.mapNotNull { language ->
            choices.firstOrNull { primarySubtitleLanguage(it.language) == primarySubtitleLanguage(language.apiCode) }
                ?.openSubtitlesRestoreResult()
                ?.let { language to it }
        }.toMap()
    }

    private suspend fun savedTranslationCandidates(
        mediaId: String,
        boundary: PersonalizationBoundary,
        languages: List<SubtitleLanguage>,
    ): Map<SubtitleLanguage, SubtitleSearchResult> = try {
        val translations = subtitleRepository.savedTranslations(mediaId, boundary.namespace, targetLanguage = "")
        languages.mapNotNull { language ->
            translations.firstOrNull {
                it.sourceFileId > 0L &&
                    primarySubtitleLanguage(it.targetLanguage) == primarySubtitleLanguage(language.apiCode)
            }?.let { language to it.toSearchResult(it.sourceFileId) }
        }.toMap()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w("OpenIPTV/Subtitles", "event=saved_translations_failed error=${error.javaClass.simpleName}")
        emptyMap()
    }

    /**
     * Has the catalog translate the applied subtitle into the viewer's preferred language, then
     * applies and remembers the translation like a picked file. The catalog keeps it, so this
     * file never needs translating again, on this device or another.
     */
    fun translateOnlineSubtitle(requested: SubtitleLanguage) {
        val playback = _state.value.currentPlayback ?: return
        val mediaId = playback.mediaId
        val current = _state.value.onlineSubtitles.takeIf { it.mediaId == mediaId } ?: return
        val target = current.translationOffer(requested) ?: return
        if (current.currentTranslation()?.running == true) return
        val source = current.activeArtifact ?: return
        val sourceResultId = current.activeResultId ?: return
        val parentSeriesMediaId = playback.parentSeriesMediaId
        val identity = playback.subtitleIdentity
        val boundary = capturePersonalizationBoundary()
        fun stillTranslating(): Boolean {
            val latest = _state.value.onlineSubtitles
            return _state.value.currentPlayback?.mediaId == mediaId && latest.mediaId == mediaId &&
                latest.translation?.sourceResultId == sourceResultId && isPersonalizationBoundaryCurrent(boundary)
        }
        fun updateTranslation(transform: (SubtitleTranslationUiState) -> SubtitleTranslationUiState) {
            if (!stillTranslating()) return
            val latest = _state.value.onlineSubtitles
            val translation = latest.translation ?: return
            _state.value = _state.value.copy(onlineSubtitles = latest.copy(translation = transform(translation)))
        }
        subtitleTranslationJob?.cancel()
        _state.value = _state.value.copy(
            onlineSubtitles = current.copy(
                translation = SubtitleTranslationUiState(targetLanguage = target, sourceResultId = sourceResultId),
            ),
        )
        val job = viewModelScope.launch {
            try {
                val artifact = subtitleRepository.translate(
                    mediaId = mediaId,
                    namespace = boundary.namespace,
                    source = source,
                    targetLanguage = target.apiCode,
                    identity = identity,
                    onProgress = { progress: SubtitleTranslation ->
                        updateTranslation {
                            it.copy(
                                running = progress.status == SubtitleTranslationStatus.RUNNING,
                                translatedBatches = progress.translatedBatches,
                                totalBatches = progress.totalBatches,
                            )
                        }
                    },
                )
                val parsed = withContext(Dispatchers.Default) { Media3SubtitleParser.parse(artifact) }
                if (!stillTranslating()) return@launch
                // Apply only over the subtitle that was translated; a newer pick wins.
                if (_state.value.onlineSubtitles.activeResultId != sourceResultId) return@launch
                subtitleRestoreJob?.cancel()
                embeddedSubtitleFallbackAttempt = null
                subtitleDownloadJob?.cancel()
                val operationId = ++subtitleOperationId
                val delayMs = _state.value.onlineSubtitles.delayMs
                val selection = withContext(Dispatchers.IO) {
                    subtitleRepository.select(mediaId, artifact.copy(delayMs = delayMs), boundary.namespace)
                }
                if (!stillTranslating() || subtitleOperationId != operationId) return@launch
                subtitleRepository.preference(mediaId, boundary.namespace)?.let { exactPreference ->
                    scheduleSubtitlePreferenceSync(exactPreference, boundary)
                    if (parentSeriesMediaId != null) {
                        val seriesPreference = subtitleRepository.rememberSeriesOnlineSubtitle(
                            parentSeriesMediaId,
                            artifact.toTranslationResult(),
                            boundary.namespace,
                        )
                        scheduleSubtitlePreferenceSync(seriesPreference, boundary)
                    }
                }
                val latest = _state.value.onlineSubtitles
                val carriedSync = latest.streamTimingSync
                    ?.takeIf { it.sourceResultId == sourceResultId }
                    ?.copy(sourceResultId = artifact.resultId)
                _state.value = _state.value.copy(
                    onlineSubtitles = latest.copy(
                        activeResultId = artifact.resultId,
                        activeArtifact = artifact.copy(delayMs = selection.delayMs),
                        parsedSubtitle = parsed,
                        delayMs = selection.delayMs,
                        quickCandidates = latest.quickCandidates + (target to artifact.toTranslationResult()),
                        pendingResultId = null,
                        loading = false,
                        error = null,
                        translation = null,
                        streamTimingSync = carriedSync,
                    ),
                )
                Log.i("OpenIPTV/Subtitles", "event=subtitle_translated target=${target.apiCode}")
                // The series choice may have just become a translation; the next episode can follow it.
                _state.value.currentPlayback?.takeIf { it.mediaId == mediaId }
                    ?.let { prefetchNextEpisodeSubtitle(it, boundary) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("OpenIPTV/Subtitles", "event=subtitle_translation_failed error=${error.javaClass.simpleName}")
                updateTranslation { it.copy(running = false, error = subtitleTranslationErrorMessage(error)) }
            }
        }
        subtitleTranslationJob = job
        job.invokeOnCompletion { if (subtitleTranslationJob === job) subtitleTranslationJob = null }
    }

    /**
     * Translates the selected built-in track into the viewer's language as the player reads it,
     * and remembers to do so for this title and its series on this device.
     */
    fun translateEmbeddedSubtitle(trackId: String, language: String, label: String, requested: SubtitleLanguage) {
        val playback = _state.value.currentPlayback ?: return
        val current = _state.value.onlineSubtitles.takeIf { it.mediaId == playback.mediaId } ?: return
        val track = capturedSubtitleTrackFor(trackId, language, label) ?: return
        val target = current.embeddedTranslationOffer(requested, track) ?: return
        val boundary = capturePersonalizationBoundary()
        runCatching {
            // Keep this track as the title's and series' choice, so a later episode knows which
            // built-in track to translate even when the player had picked it on its own.
            val descriptor = SubtitleTrackDescriptor(trackId = trackId, language = language, label = label)
            scheduleSubtitlePreferenceSync(
                subtitleRepository.selectEmbedded(playback.mediaId, descriptor, boundary.namespace), boundary,
            )
            playback.parentSeriesMediaId?.let { seriesId ->
                scheduleSubtitlePreferenceSync(subtitleRepository.selectEmbedded(seriesId, descriptor, boundary.namespace), boundary)
            }
            subtitleRepository.rememberLiveTranslation(
                boundary.namespace, playback.mediaId, playback.parentSeriesMediaId,
                LiveTranslationMarker(primarySubtitleLanguage(track.language), target.apiCode),
            )
        }.onFailure { Log.w("OpenIPTV/Subtitles", "event=live_translation_remember_failed error=${it.javaClass.simpleName}") }
        startLiveTranslation(playback, track, target, boundary)
    }

    /**
     * Starts translating a built-in track for a later episode or a reopened title when the viewer
     * asked for it before and the player is about to show that track's language. True when it did.
     */
    private fun resumeLiveTranslation(
        playback: PlaybackSpec,
        candidates: List<SubtitleTrackDescriptor>,
        boundary: PersonalizationBoundary,
    ): Boolean {
        val online = _state.value.onlineSubtitles
        if (online.mediaId != playback.mediaId || online.active || liveTranslationJob?.isActive == true) return false
        if (subtitleRestoreJob?.isActive == true || subtitleDownloadJob?.isActive == true) return false
        val attempt = playback.mediaId to playback.playbackAttempt
        if (liveTranslationResumeAttempt == attempt) return false
        val marker = runCatching {
            subtitleRepository.liveTranslationMarker(boundary.namespace, playback.mediaId, playback.parentSeriesMediaId)
        }.getOrNull() ?: return false
        val wanted = subtitlePreference(playback.mediaId, playback.parentSeriesMediaId, boundary)
            ?.takeIf { it.kind == SubtitlePreferenceKind.EMBEDDED }
            ?.track ?: return false
        if (primarySubtitleLanguage(wanted.language) != primarySubtitleLanguage(marker.sourceLanguage)) return false
        val descriptor = inheritedSubtitleTrackIndex(wanted, candidates)?.let(candidates::get) ?: return false
        val track = capturedSubtitleTrackFor(descriptor.trackId, descriptor.language, descriptor.label)
            ?.takeIf { it.isText } ?: return false
        val target = SubtitleLanguage.entries.firstOrNull {
            it != SubtitleLanguage.ALL && primarySubtitleLanguage(it.apiCode) == primarySubtitleLanguage(marker.targetLanguage)
        } ?: return false
        if (primarySubtitleLanguage(track.language) == primarySubtitleLanguage(target.apiCode)) return false
        val mediaId = playback.mediaId
        liveTranslationResumeAttempt = attempt
        viewModelScope.launch {
            val available = withContext(Dispatchers.IO) {
                repository.subtitleTranslationAvailable(mediaId, boundary.namespace)
            }
            val latest = _state.value
            val current = latest.currentPlayback ?: return@launch
            if (!available || current.mediaId != mediaId || latest.onlineSubtitles.active ||
                liveTranslationJob?.isActive == true || !isPersonalizationBoundaryCurrent(boundary)
            ) return@launch
            Log.i("OpenIPTV/Subtitles", "event=live_translation_resumed target=${target.apiCode}")
            startLiveTranslation(current, track, target, boundary)
        }
        return true
    }

    private fun startLiveTranslation(
        playback: PlaybackSpec,
        track: CapturedSubtitleTrack,
        target: SubtitleLanguage,
        boundary: PersonalizationBoundary,
    ) {
        val mediaId = playback.mediaId
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        subtitleDownloadJob?.cancel()
        subtitleTranslationJob?.cancel()
        liveTranslationJob?.cancel()
        streamSubtitleSyncJob?.cancel()
        streamSubtitleSyncJob = null
        val operationId = ++subtitleOperationId
        val trackKey = embeddedSubtitleTrackKey(track.id, track.language, track.label)
        val sourceLanguage = primarySubtitleLanguage(track.language)
        val label = subtitleTranslationLabel(target.apiCode, sourceLanguage)
        val identity = playback.subtitleIdentity
        val artifact = SubtitleDownloadArtifact(
            resultId = LIVE_TRANSLATION_RESULT_PREFIX + trackKey,
            fileId = 0L,
            language = target.apiCode,
            label = label,
            format = SubtitleFormat.SRT,
            localFile = File(app.cacheDir, "live-subtitle-translation.srt"),
            text = "",
        )
        val current = _state.value.onlineSubtitles
        _state.value = _state.value.copy(
            onlineSubtitles = current.withoutActiveSubtitle().copy(
                activeResultId = artifact.resultId,
                activeArtifact = artifact,
                parsedSubtitle = ParsedMedia3Subtitle(SubtitleFormat.SRT, emptyList()),
                translation = null,
                liveTranslation = LiveSubtitleTranslationUiState(
                    targetLanguage = target, trackId = track.id, trackKey = trackKey, sourceLanguage = sourceLanguage,
                ),
            ),
        )
        fun stillLive(): Boolean = _state.value.currentPlayback?.mediaId == mediaId &&
            _state.value.onlineSubtitles.liveTranslation?.trackKey == trackKey &&
            subtitleOperationId == operationId && isPersonalizationBoundaryCurrent(boundary)
        fun update(transform: (LiveSubtitleTranslationUiState) -> LiveSubtitleTranslationUiState) {
            if (!stillLive()) return
            val latest = _state.value.onlineSubtitles
            val live = latest.liveTranslation ?: return
            _state.value = _state.value.copy(onlineSubtitles = latest.copy(liveTranslation = transform(live)))
        }
        val job = viewModelScope.launch {
            val translations = HashMap<LiveCueKey, String>()
            var rendered: Pair<Long, Int>? = null
            var renderedAt = 0L
            var waitingSince: Long? = null
            var failures = 0
            var pausedUntil = 0L
            try {
                runCatching { subtitleRepository.savedLiveCues(mediaId, boundary.namespace, trackKey, target.apiCode) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()?.cues?.forEach { translations[it.liveKey()] = normalizedSubtitleCueText(it.text) }
                Log.i("OpenIPTV/Subtitles", "event=live_translation_started target=${target.apiCode} saved=${translations.size}")
                while (isActive && stillLive()) {
                    val captured = EmbeddedSubtitleCues.cues(track.id)
                    val now = SystemClock.elapsedRealtime()
                    val version = EmbeddedSubtitleCues.version to translations.size
                    if (version != rendered && (rendered == null || now - renderedAt >= LIVE_TRANSLATION_RENDER_INTERVAL_MS)) {
                        val display = liveDisplayCues(captured, translations)
                        val parsed = withContext(Dispatchers.Default) {
                            runCatching {
                                Media3SubtitleParser.parse(liveSubtitleSrt(display).toByteArray(Charsets.UTF_8), SubtitleFormat.SRT)
                            }.getOrNull()
                        }
                        if (!stillLive()) break
                        if (parsed != null) {
                            _state.value = _state.value.copy(
                                onlineSubtitles = _state.value.onlineSubtitles.copy(parsedSubtitle = parsed),
                            )
                        }
                        rendered = version
                        renderedAt = now
                    }
                    val pending = captured.filter { it.liveKey() !in translations }
                    waitingSince = if (pending.isEmpty()) null else waitingSince ?: now
                    val batch = if (now >= pausedUntil) {
                        liveTranslationBatch(pending, PlaybackRuntime.positionMs() ?: 0L, waitingSince, now)
                    } else emptyList()
                    if (batch.isEmpty()) {
                        delay(LIVE_TRANSLATION_TICK_MS)
                        continue
                    }
                    try {
                        val previous = captured.filter { it.endMs <= batch.first().startMs }.takeLast(3).map { it.text }
                        val result = subtitleRepository.translateLiveCues(
                            mediaId, boundary.namespace,
                            SubtitleCueTranslationRequest(
                                serverMediaId = "",
                                trackKey = trackKey,
                                trackLanguage = track.language.ifBlank { sourceLanguage },
                                trackLabel = track.label,
                                targetLanguage = target.apiCode,
                                cues = batch,
                                previous = previous,
                                title = identity?.title.orEmpty(),
                                seasonNumber = identity?.seasonNumber.takeIf { identity?.type == SubtitleMediaType.EPISODE },
                                episodeNumber = identity?.episodeNumber.takeIf { identity?.type == SubtitleMediaType.EPISODE },
                            ),
                        )
                        if (result.cues.size == batch.size) {
                            batch.forEachIndexed { index, cue -> translations[cue.liveKey()] = normalizedSubtitleCueText(result.cues[index].text) }
                        } else {
                            result.cues.forEach { translations[it.liveKey()] = normalizedSubtitleCueText(it.text) }
                        }
                        failures = 0
                        waitingSince = null
                        update { it.copy(translatedLines = translations.size, error = null) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        failures++
                        val status = (error as? AccountCatalogHttpException)?.statusCode
                        pausedUntil = SystemClock.elapsedRealtime() + when {
                            status == 429 -> 10 * 60_000L
                            failures == 1 -> 3_000L
                            else -> 30_000L
                        }
                        Log.w("OpenIPTV/Subtitles", "event=live_translation_batch_failed status=${status ?: 0} failures=$failures")
                        if (failures >= 2 || status == 429) update { it.copy(error = subtitleTranslationErrorMessage(error)) }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("OpenIPTV/Subtitles", "event=live_translation_failed error=${error.javaClass.simpleName}")
                update { it.copy(error = subtitleTranslationErrorMessage(error)) }
            }
        }
        liveTranslationJob = job
        job.invokeOnCompletion { if (liveTranslationJob === job) liveTranslationJob = null }
    }

    /** Ends a live translation; [forget] also drops the request to translate this title and series. */
    private fun stopLiveTranslation(playback: PlaybackSpec, boundary: PersonalizationBoundary, forget: Boolean) {
        val live = _state.value.onlineSubtitles.liveTranslation
        liveTranslationJob?.cancel()
        liveTranslationJob = null
        if (forget && live != null) forgetLiveTranslation(playback.mediaId, playback.parentSeriesMediaId, boundary)
    }

    private fun forgetLiveTranslation(mediaId: String, parentSeriesMediaId: String?, boundary: PersonalizationBoundary) {
        liveTranslationJob?.cancel()
        liveTranslationJob = null
        runCatching { subtitleRepository.clearLiveTranslation(boundary.namespace, mediaId, parentSeriesMediaId) }
    }

    /** Searches again in [language]; the pick lasts for the rest of this app session. */
    fun selectOnlineSubtitleLanguage(language: SubtitleLanguage) {
        val current = _state.value.onlineSubtitles
        _state.value = _state.value.copy(onlineSubtitles = current.copy(language = language, error = null))
        searchOnlineSubtitles()
    }

    fun searchOnlineSubtitles() {
        val playback = _state.value.currentPlayback ?: return
        val identity = playback.subtitleIdentity ?: return
        val mediaId = playback.mediaId
        val subtitleState = _state.value.onlineSubtitles
        val query = subtitleState.query.trim().ifBlank { identity.title }
        val language = subtitleState.language ?: _state.value.settings.subtitleLanguage
        subtitleSearchJob?.cancel()
        _state.value = _state.value.copy(
            onlineSubtitles = subtitleState.copy(
                mediaId = mediaId,
                query = query,
                results = emptyList(),
                pendingResultId = null,
                loading = true,
                error = null,
            ),
        )
        val job = viewModelScope.launch {
            try {
                val results = subtitleRepository.search(
                    identity = identity.copy(title = query),
                    languages = listOfNotNull(language.apiCode.takeIf(String::isNotBlank)),
                )
                if (_state.value.currentPlayback?.mediaId != mediaId) return@launch
                val current = _state.value.onlineSubtitles
                _state.value = _state.value.copy(
                    onlineSubtitles = current.copy(
                        results = results,
                        resultsLanguage = language,
                        loading = false,
                        error = if (results.isEmpty()) onlineSubtitleEmptyMessage(language) else null,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (_state.value.currentPlayback?.mediaId != mediaId) return@launch
                val current = _state.value.onlineSubtitles
                _state.value = _state.value.copy(
                    onlineSubtitles = current.copy(
                        results = emptyList(),
                        loading = false,
                        error = userFacingErrorMessage(error, "Unable to search OpenSubtitles"),
                    ),
                )
            }
        }
        subtitleSearchJob = job
        job.invokeOnCompletion { if (subtitleSearchJob === job) subtitleSearchJob = null }
    }

    fun selectOnlineSubtitle(result: SubtitleSearchResult) {
        val playback = _state.value.currentPlayback ?: return
        val mediaId = playback.mediaId
        val parentSeriesMediaId = playback.parentSeriesMediaId
        val boundary = capturePersonalizationBoundary()
        stopLiveTranslation(playback, boundary, forget = true)
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        subtitleDownloadJob?.cancel()
        val operationId = ++subtitleOperationId
        val current = _state.value.onlineSubtitles
        _state.value = _state.value.copy(
            onlineSubtitles = current.copy(loading = true, pendingResultId = result.id, error = null),
        )
        val job = viewModelScope.launch {
            try {
                val artifact = subtitleRepository.download(result, mediaId, boundary.namespace)
                val parsed = withContext(Dispatchers.Default) { Media3SubtitleParser.parse(artifact) }
                if (
                    _state.value.currentPlayback?.mediaId != mediaId ||
                    subtitleOperationId != operationId ||
                    !isPersonalizationBoundaryCurrent(boundary)
                ) return@launch
                // Timed from what the viewer already set for this title, here or on another version.
                val timing = subtitleRepository.seedTiming(mediaId, boundary.namespace, artifact, PlaybackRuntime.positionMs())
                if (
                    _state.value.currentPlayback?.mediaId != mediaId ||
                    subtitleOperationId != operationId ||
                    !isPersonalizationBoundaryCurrent(boundary)
                ) return@launch
                val selection = withContext(Dispatchers.IO) {
                    subtitleRepository.select(mediaId, artifact.copy(delayMs = timing.delayMs), boundary.namespace)
                }
                if (
                    _state.value.currentPlayback?.mediaId != mediaId ||
                    subtitleOperationId != operationId ||
                    !isPersonalizationBoundaryCurrent(boundary)
                ) return@launch
                subtitleRepository.preference(mediaId, boundary.namespace)?.let { exactPreference ->
                    scheduleSubtitlePreferenceSync(exactPreference, boundary)
                    if (parentSeriesMediaId != null && result.language.isNotBlank()) {
                        val seriesPreference = subtitleRepository.rememberSeriesOnlineSubtitle(
                            parentSeriesMediaId, result, boundary.namespace,
                        )
                        scheduleSubtitlePreferenceSync(seriesPreference, boundary)
                    }
                }
                streamSubtitleSyncJob?.cancel()
                streamSubtitleSyncJob = null
                val latest = _state.value.onlineSubtitles
                _state.value = _state.value.copy(
                    onlineSubtitles = latest.copy(
                        activeResultId = result.id,
                        activeArtifact = artifact.copy(delayMs = selection.delayMs),
                        parsedSubtitle = parsed,
                        delayMs = selection.delayMs,
                        timingFromOtherVersion = timing.fromOtherVersion,
                        pendingResultId = null,
                        loading = false,
                        error = null,
                        liveTranslation = null,
                        streamTimingSync = null,
                    ),
                )
                if (timing.origin != SubtitleTimingOrigin.NONE) {
                    Log.i("OpenIPTV/Subtitles", "event=subtitle_timing_seeded origin=${timing.origin} delay_ms=${timing.delayMs}")
                }
                startStreamSubtitleSync(automatic = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (_state.value.currentPlayback?.mediaId != mediaId || subtitleOperationId != operationId) return@launch
                val latest = _state.value.onlineSubtitles
                _state.value = _state.value.copy(
                    onlineSubtitles = latest.copy(
                        pendingResultId = null,
                        loading = false,
                        error = userFacingErrorMessage(error, "Unable to load this subtitle"),
                    ),
                )
            }
        }
        subtitleDownloadJob = job
        job.invokeOnCompletion { error ->
            if (subtitleDownloadJob === job) subtitleDownloadJob = null
            if (error == null && subtitleOperationId == operationId && isPersonalizationBoundaryCurrent(boundary)) {
                _state.value.currentPlayback?.takeIf { it.mediaId == mediaId }
                    ?.let { prefetchNextEpisodeSubtitle(it, boundary) }
            }
        }
    }

    fun adjustOnlineSubtitleDelay(deltaMs: Long) {
        val mediaId = _state.value.currentPlayback?.mediaId ?: return
        val current = _state.value.onlineSubtitles.takeIf { it.mediaId == mediaId && it.active } ?: return
        setOnlineSubtitleDelay(mediaId, current.delayMs + deltaMs)
    }

    /**
     * Saves [delayMs] for the downloaded subtitle playing on [mediaId]. The player's live timing
     * strip shows its own value at once and saves through here when the remote rests.
     */
    fun setOnlineSubtitleDelay(mediaId: String, delayMs: Long) {
        // Live translations follow the built-in track's own timing.
        if (_state.value.onlineSubtitles.liveTranslation != null) return
        val boundary = capturePersonalizationBoundary()
        val current = _state.value.onlineSubtitles.takeIf { it.mediaId == mediaId && it.active } ?: return
        if (current.delayMs == normalizeSubtitleDelayMs(delayMs) && current.error == null) return
        try {
            val updated = subtitleRepository.updateDelay(
                mediaId,
                delayMs,
                boundary.namespace,
            ) ?: return
            scheduleSubtitlePreferenceSync(mediaId, boundary)
            _state.value = _state.value.copy(
                // Saved here, the timing is this version's own from now on.
                onlineSubtitles = current.copy(delayMs = updated.delayMs, timingFromOtherVersion = false, error = null),
            )
        } catch (error: Exception) {
            _state.value = _state.value.copy(
                onlineSubtitles = current.copy(
                    error = userFacingErrorMessage(error, "Unable to save subtitle timing"),
                ),
            )
        }
    }

    fun resetOnlineSubtitleDelay() {
        stopStreamSubtitleSync()
        val current = _state.value.onlineSubtitles
        if (current.delayMs != 0L) adjustOnlineSubtitleDelay(-current.delayMs)
    }

    /** Turns stream-cue timing alignment on or off for the active online subtitle. */
    fun toggleStreamSubtitleSync() {
        val activeSync = _state.value.onlineSubtitles.currentStreamTimingSync()
        if (activeSync != null && activeSync.status != StreamSubtitleSyncStatus.FAILED) {
            stopStreamSubtitleSync()
        } else {
            startStreamSubtitleSync()
        }
    }

    /** Stops live stream-cue timing alignment and returns the online subtitle to its own clock. */
    fun stopStreamSubtitleSync() {
        val active = _state.value.onlineSubtitles
        // The viewer turned it off or reset the timing: it does not start again by itself.
        active.activeResultId?.let { streamSyncDeclined += "${active.mediaId}|$it" }
        streamSubtitleSyncJob?.cancel()
        streamSubtitleSyncJob = null
        val current = _state.value.onlineSubtitles
        if (current.streamTimingSync != null) {
            _state.value = _state.value.copy(onlineSubtitles = current.copy(streamTimingSync = null))
        }
    }

    /**
     * Saves a locked plain shift as the subtitle's offset, so its next play is timed from the first
     * line and other devices follow. The sync's zero point moves with the saved offset, so the
     * timing on screen and the fine-tune the viewer sees do not change.
     */
    private fun rememberStreamSync(mediaId: String, alignment: SubtitleTimingAlignment, positionMs: Long) {
        val before = _state.value.onlineSubtitles
        val sync = before.streamTimingSync ?: return
        val fineTuneMs = before.delayMs - sync.baseDelayMs
        val remembered = rememberedStreamSyncDelayMs(alignment, positionMs, fineTuneMs) ?: return
        if (remembered == before.delayMs) return
        setOnlineSubtitleDelay(mediaId, remembered)
        val after = _state.value.onlineSubtitles
        val afterSync = after.streamTimingSync ?: return
        // Only a save that took moves the zero point; a refused one leaves the timing untouched.
        if (after.delayMs == before.delayMs || afterSync.sourceResultId != sync.sourceResultId) return
        _state.value = _state.value.copy(
            onlineSubtitles = after.copy(streamTimingSync = afterSync.copy(baseDelayMs = after.delayMs - fineTuneMs)),
        )
        Log.i("OpenIPTV/Subtitles", "event=stream_subtitle_sync_remembered delay_ms=${after.delayMs}")
    }

    /**
     * Aligns the active online subtitle's timing to the stream's own embedded subtitle cues
     * (offset, FPS speed ratio, and mid-episode cuts) and tracks changes while playback runs.
     *
     * An [automatic] sync starts by itself when a downloaded subtitle with no saved timing is
     * picked or restored. It waits for the stream's tracks, and when there is no built-in text
     * track or no match it ends quietly, leaving the subtitle as it was.
     */
    fun startStreamSubtitleSync(automatic: Boolean = false) {
        val playback = _state.value.currentPlayback ?: return
        val mediaId = playback.mediaId
        val boundary = capturePersonalizationBoundary()
        val current = _state.value.onlineSubtitles.takeIf {
            it.mediaId == mediaId && it.active && it.liveTranslation == null
        } ?: return
        val sourceResultId = current.activeResultId ?: return
        val parsed = current.parsedSubtitle ?: return
        val syncKey = "$mediaId|$sourceResultId"
        if (automatic) {
            if (!shouldAutoSyncStream(current.delayMs, syncKey in streamSyncDeclined, current.timingFromOtherVersion)) return
            // A sync already running for this subtitle carries on.
            if (current.streamTimingSync?.sourceResultId == sourceResultId && streamSubtitleSyncJob?.isActive == true) return
        } else {
            streamSyncDeclined -= syncKey
            if (EmbeddedSubtitleCues.tracks().none { it.isText }) return
        }

        // The viewer's own offset stays saved: a sync that fails, is stopped or ends with the
        // player leaves the subtitle as it was. Once locked, nudges fine-tune relative to it.
        streamSubtitleSyncJob?.cancel()
        val operationId = subtitleOperationId
        val initialSync = StreamSubtitleSyncUiState(
            sourceResultId = sourceResultId,
            status = StreamSubtitleSyncStatus.SYNCING,
            baseDelayMs = current.delayMs,
        )
        _state.value = _state.value.copy(
            onlineSubtitles = _state.value.onlineSubtitles.copy(streamTimingSync = initialSync),
        )

        fun stillSyncing(): Boolean {
            val latest = _state.value
            val online = latest.onlineSubtitles
            return latest.currentPlayback?.mediaId == mediaId &&
                online.mediaId == mediaId &&
                online.active &&
                online.liveTranslation == null &&
                online.streamTimingSync != null &&
                online.activeResultId == online.streamTimingSync.sourceResultId &&
                subtitleOperationId == operationId &&
                isPersonalizationBoundaryCurrent(boundary)
        }

        // An automatic sync that cannot help leaves no trace: no failure, the subtitle as it was.
        fun endQuietly(reason: String) {
            if (!stillSyncing()) return
            val latest = _state.value.onlineSubtitles
            _state.value = _state.value.copy(onlineSubtitles = latest.copy(streamTimingSync = null))
            Log.i("OpenIPTV/Subtitles", "event=stream_subtitle_sync_auto_ended reason=$reason")
        }

        val job = viewModelScope.launch {
            if (automatic) {
                // The stream declares its tracks once playback starts.
                val waitUntilMs = SystemClock.elapsedRealtime() + STREAM_SYNC_AUTO_TRACK_WAIT_MS
                while (isActive && stillSyncing() && EmbeddedSubtitleCues.tracks().none { it.isText }) {
                    if (SystemClock.elapsedRealtime() >= waitUntilMs) {
                        endQuietly("no_text_track")
                        return@launch
                    }
                    delay(1_000L)
                }
            }
            val startedAtMs = SystemClock.elapsedRealtime()
            val onlineIndex = withContext(Dispatchers.Default) { parsed.timingIndex() }
            if (onlineIndex.isEmpty) {
                if (automatic) {
                    endQuietly("no_dialogue")
                    return@launch
                }
                if (stillSyncing()) {
                    val latest = _state.value.onlineSubtitles
                    _state.value = _state.value.copy(
                        onlineSubtitles = latest.copy(
                            streamTimingSync = latest.streamTimingSync?.copy(
                                status = StreamSubtitleSyncStatus.FAILED,
                                error = "This subtitle has no dialogue timing to align.",
                            ),
                        ),
                    )
                }
                return@launch
            }
            var lockedTrackId = ""
            var lockedTrackLabel = ""
            var lockedAlignment: SubtitleTimingAlignment? = null
            var lastCueVersion = -1L
            var lastCheckedAtMs = 0L
            var lastCheckedPosMs = -1L
            var firstCheckDone = false

            var lastPollAtMs = 0L
            var playedSinceCheckMs = 0L
            while (isActive && stillSyncing()) {
                val nowMs = SystemClock.elapsedRealtime()
                if (lastPollAtMs > 0L && PlaybackRuntime.isPlaying()) playedSinceCheckMs += nowMs - lastPollAtMs
                lastPollAtMs = nowMs
                // Before the player reports a position there is nothing to align at.
                val positionMs = PlaybackRuntime.positionMs()
                if (positionMs == null) {
                    delay(STREAM_SYNC_POLL_UNLOCKED_MS)
                    continue
                }
                val cueVersion = EmbeddedSubtitleCues.version
                val currentAlignment = lockedAlignment
                val seekDetected = streamSyncSeekDetected(positionMs, lastCheckedPosMs, playedSinceCheckMs)

                val shouldEvaluate = when {
                    currentAlignment == null -> !firstCheckDone || cueVersion != lastCueVersion || seekDetected
                    seekDetected -> true
                    cueVersion != lastCueVersion && nowMs - lastCheckedAtMs >= STREAM_SYNC_RECHECK_INTERVAL_MS -> true
                    else -> false
                }

                if (shouldEvaluate) {
                    firstCheckDone = true
                    lastCueVersion = cueVersion
                    lastCheckedAtMs = nowMs
                    lastCheckedPosMs = positionMs
                    playedSinceCheckMs = 0L

                    if (currentAlignment != null) {
                        val spans = withContext(Dispatchers.Default) {
                            capturedCuesToTimeSpans(EmbeddedSubtitleCues.cues(lockedTrackId))
                        }
                        val updated = withContext(Dispatchers.Default) {
                            SubtitleCueAligner.reconcile(
                                current = currentAlignment,
                                referenceCues = spans,
                                online = onlineIndex,
                                playbackPositionMs = positionMs,
                                afterSeek = seekDetected,
                            )
                        }
                        if (!stillSyncing()) break
                        if (updated != currentAlignment) {
                            lockedAlignment = updated
                            val latest = _state.value.onlineSubtitles
                            _state.value = _state.value.copy(
                                onlineSubtitles = latest.copy(
                                    streamTimingSync = latest.streamTimingSync?.copy(
                                        status = StreamSubtitleSyncStatus.SYNCED,
                                        referenceTrackId = lockedTrackId,
                                        referenceTrackLabel = lockedTrackLabel,
                                        alignment = updated,
                                        error = null,
                                    ),
                                ),
                            )
                            Log.i(
                                "OpenIPTV/Subtitles",
                                "event=stream_subtitle_sync_updated track=$lockedTrackLabel offset_ms=${updated.effectiveDelayMsAt(positionMs)} rate=${updated.rate}",
                            )
                            rememberStreamSync(mediaId, updated, positionMs)
                        }
                    } else {
                        val tracks = EmbeddedSubtitleCues.tracks()
                        val outcome = withContext(Dispatchers.Default) {
                            val ranked = rankReferenceSubtitleTracks(tracks, EmbeddedSubtitleCues::cues, positionMs)
                            var bestCueCount = 0
                            var bestSpanMs = 0L
                            var matched: Triple<CapturedSubtitleTrack, SubtitleCueAlignmentResult.Matched, Int>? = null
                            for (track in ranked.take(3)) {
                                val spans = capturedCuesToTimeSpans(EmbeddedSubtitleCues.cues(track.id))
                                if (spans.size > bestCueCount) bestCueCount = spans.size
                                if (spans.size >= 2) {
                                    val span = spans.last().endMs - spans.first().startMs
                                    if (span > bestSpanMs) bestSpanMs = span
                                }
                                val result = SubtitleCueAligner.align(spans, onlineIndex, positionMs)
                                if (result is SubtitleCueAlignmentResult.Matched) {
                                    matched = Triple(track, result, spans.size)
                                    break
                                }
                            }
                            Triple(matched, bestCueCount, bestSpanMs)
                        }
                        if (!stillSyncing()) break
                        val (matched, bestCueCount, bestSpanMs) = outcome
                        if (matched != null) {
                            val (track, result, _) = matched
                            lockedTrackId = track.id
                            lockedTrackLabel = streamSyncTrackDisplayName(track)
                            lockedAlignment = result.alignment
                            val latest = _state.value.onlineSubtitles
                            _state.value = _state.value.copy(
                                onlineSubtitles = latest.copy(
                                    streamTimingSync = latest.streamTimingSync?.copy(
                                        status = StreamSubtitleSyncStatus.SYNCED,
                                        referenceTrackId = lockedTrackId,
                                        referenceTrackLabel = lockedTrackLabel,
                                        alignment = result.alignment,
                                        error = null,
                                    ),
                                ),
                            )
                            Log.i(
                                "OpenIPTV/Subtitles",
                                "event=stream_subtitle_sync_locked track=$lockedTrackLabel offset_ms=${result.alignment.effectiveDelayMsAt(positionMs)} rate=${result.alignment.rate} dice=${"%.2f".format(result.speechDice)}",
                            )
                            rememberStreamSync(mediaId, result.alignment, positionMs)
                        } else {
                            val enoughEvidence = bestCueCount >= STREAM_SYNC_FAIL_MIN_CUES && bestSpanMs >= STREAM_SYNC_FAIL_MIN_SPAN_MS
                            val timedOutWithCues = bestCueCount >= 4 && nowMs - startedAtMs >= STREAM_SYNC_WAIT_FAIL_MS
                            if (automatic && (enoughEvidence || timedOutWithCues)) {
                                endQuietly("no_match")
                                break
                            }
                            if (automatic && nowMs - startedAtMs >= STREAM_SYNC_AUTO_GIVE_UP_MS) {
                                endQuietly("timeout")
                                break
                            }
                            if (enoughEvidence || timedOutWithCues) {
                                val latest = _state.value.onlineSubtitles
                                _state.value = _state.value.copy(
                                    onlineSubtitles = latest.copy(
                                        streamTimingSync = latest.streamTimingSync?.copy(
                                            status = StreamSubtitleSyncStatus.FAILED,
                                            error = "Couldn't match timing. This subtitle may be for a different cut or episode.",
                                        ),
                                    ),
                                )
                                Log.i("OpenIPTV/Subtitles", "event=stream_subtitle_sync_no_match cues=$bestCueCount span_ms=$bestSpanMs")
                                break
                            } else {
                                val latest = _state.value.onlineSubtitles
                                if (latest.streamTimingSync?.status != StreamSubtitleSyncStatus.WAITING_FOR_CUES) {
                                    _state.value = _state.value.copy(
                                        onlineSubtitles = latest.copy(
                                            streamTimingSync = latest.streamTimingSync?.copy(
                                                status = StreamSubtitleSyncStatus.WAITING_FOR_CUES,
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                delay(if (lockedAlignment == null) STREAM_SYNC_POLL_UNLOCKED_MS else STREAM_SYNC_POLL_LOCKED_MS)
            }
        }
        streamSubtitleSyncJob = job
        job.invokeOnCompletion { if (streamSubtitleSyncJob === job) streamSubtitleSyncJob = null }
    }

    fun clearOnlineSubtitle(
        expectedBoundary: PersonalizationBoundary = personalizationUiBoundary,
        rememberOff: Boolean = true,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        val playback = _state.value.currentPlayback ?: return
        val mediaId = playback.mediaId
        stopLiveTranslation(playback, expectedBoundary, forget = rememberOff)
        streamSubtitleSyncJob?.cancel()
        streamSubtitleSyncJob = null
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        subtitleDownloadJob?.cancel()
        subtitleOperationId++
        val current = _state.value.onlineSubtitles
        try {
            subtitleRepository.clearSelection(mediaId, expectedBoundary.namespace)
            if (rememberOff) {
                scheduleSubtitlePreferenceSync(
                    subtitleRepository.selectOff(mediaId, expectedBoundary.namespace),
                    expectedBoundary,
                )
                playback.parentSeriesMediaId?.let { seriesId ->
                    scheduleSubtitlePreferenceSync(
                        subtitleRepository.selectOff(seriesId, expectedBoundary.namespace),
                        expectedBoundary,
                    )
                }
            }
            _state.value = _state.value.copy(
                onlineSubtitles = current.copy(
                    activeResultId = null,
                    activeArtifact = null,
                    parsedSubtitle = null,
                    delayMs = 0L,
                    loading = false,
                    error = null,
                    liveTranslation = null,
                    streamTimingSync = null,
                ),
            )
        } catch (error: Exception) {
            _state.value = _state.value.copy(
                onlineSubtitles = current.copy(
                    error = userFacingErrorMessage(error, "Unable to turn off online subtitles"),
                ),
            )
        }
    }

    fun subtitlePreference(
        mediaId: String,
        parentSeriesMediaId: String?,
        expectedBoundary: PersonalizationBoundary,
    ): SubtitlePreference? = if (isPersonalizationBoundaryCurrent(expectedBoundary)) {
        resolvedSubtitlePreference(
            exact = subtitleRepository.preference(mediaId, expectedBoundary.namespace),
            series = parentSeriesMediaId?.let { seriesId ->
                subtitleRepository.preference(seriesId, expectedBoundary.namespace)
            },
        )
    } else {
        null
    }

    internal fun audioTrackPreference(
        mediaId: String,
        parentSeriesMediaId: String?,
        expectedBoundary: PersonalizationBoundary,
    ): AudioTrackPreference? = if (isPersonalizationBoundaryCurrent(expectedBoundary)) {
        audioTrackPreferences.preference(
            expectedBoundary.namespace,
            audioPreferenceMediaId(mediaId, parentSeriesMediaId),
        )
    } else {
        null
    }

    internal fun rememberAudioTrack(
        mediaId: String,
        parentSeriesMediaId: String?,
        preference: AudioTrackPreference,
        expectedBoundary: PersonalizationBoundary,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        try {
            audioTrackPreferences.remember(
                expectedBoundary.namespace,
                audioPreferenceMediaId(mediaId, parentSeriesMediaId),
                preference,
            )
        } catch (error: Exception) {
            showMessage(userFacingErrorMessage(error, "Unable to remember this audio track"))
        }
    }

    internal fun rememberDefaultAudio(
        mediaId: String,
        parentSeriesMediaId: String?,
        expectedBoundary: PersonalizationBoundary,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        try {
            audioTrackPreferences.forget(
                expectedBoundary.namespace,
                audioPreferenceMediaId(mediaId, parentSeriesMediaId),
            )
        } catch (error: Exception) {
            showMessage(userFacingErrorMessage(error, "Unable to restore the default audio language"))
        }
    }

    fun rememberEmbeddedSubtitle(
        mediaId: String,
        parentSeriesMediaId: String?,
        track: SubtitleTrackDescriptor,
        expectedBoundary: PersonalizationBoundary,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        forgetLiveTranslation(mediaId, parentSeriesMediaId, expectedBoundary)
        streamSubtitleSyncJob?.cancel()
        streamSubtitleSyncJob = null
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        subtitleDownloadJob?.cancel()
        subtitleOperationId++
        try {
            subtitleRepository.clearSelection(mediaId, expectedBoundary.namespace)
            scheduleSubtitlePreferenceSync(
                subtitleRepository.selectEmbedded(mediaId, track, expectedBoundary.namespace),
                expectedBoundary,
            )
            parentSeriesMediaId?.let { seriesId ->
                scheduleSubtitlePreferenceSync(
                    subtitleRepository.selectEmbedded(seriesId, track, expectedBoundary.namespace),
                    expectedBoundary,
                )
            }
            val online = _state.value.onlineSubtitles
            if (online.mediaId == mediaId) {
                _state.value = _state.value.copy(
                    onlineSubtitles = online.withoutActiveSubtitle(),
                )
            }
        } catch (error: Exception) {
            showMessage(userFacingErrorMessage(error, "Unable to remember this subtitle track"))
        }
    }

    fun rememberSubtitlesOff(
        mediaId: String,
        parentSeriesMediaId: String?,
        expectedBoundary: PersonalizationBoundary,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        forgetLiveTranslation(mediaId, parentSeriesMediaId, expectedBoundary)
        streamSubtitleSyncJob?.cancel()
        streamSubtitleSyncJob = null
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        subtitleDownloadJob?.cancel()
        subtitleOperationId++
        try {
            subtitleRepository.clearSelection(mediaId, expectedBoundary.namespace)
            scheduleSubtitlePreferenceSync(
                subtitleRepository.selectOff(mediaId, expectedBoundary.namespace),
                expectedBoundary,
            )
            parentSeriesMediaId?.let { seriesId ->
                scheduleSubtitlePreferenceSync(
                    subtitleRepository.selectOff(seriesId, expectedBoundary.namespace),
                    expectedBoundary,
                )
            }
        } catch (error: Exception) {
            showMessage(userFacingErrorMessage(error, "Unable to remember that subtitles are off"))
        }
    }

    private fun scheduleSubtitlePreferenceSync(
        mediaId: String,
        boundary: PersonalizationBoundary,
    ) {
        val preference = subtitleRepository.preference(mediaId, boundary.namespace) ?: return
        scheduleSubtitlePreferenceSync(preference, boundary)
    }

    private fun scheduleSubtitlePreferenceSync(
        preference: SubtitlePreference,
        boundary: PersonalizationBoundary,
    ) {
        // A choice followed from another version is worked out on each device from that choice.
        if (preference.isVersionCopy()) return
        viewModelScope.launch {
            repository.updateSubtitlePreference(preference, boundary)
        }
    }

    fun setAdultContentHidden(hidden: Boolean) {
        if (hidden) {
            unlockedUntilElapsedRealtime = 0L
            parentalRelockJob?.cancel()
            parentalRelockJob = null
            _state.value = _state.value.copy(
                parentalUnlocked = false,
                library = _state.value.library.clearSelectedLockedCategory(),
            ).filterHomeRowsForVisibility()
            repository.settings.update { it.copy(adultContentHidden = true) }
            return
        }
        val unlocked = parentalLeaseActive(SystemClock.elapsedRealtime(), unlockedUntilElapsedRealtime)
        if (repository.settings.hasParentalPin() && !unlocked) {
            pendingLockedAction = {
                repository.settings.update { it.copy(adultContentHidden = false) }
            }
            openParentalPrompt()
        } else {
            repository.settings.update { it.copy(adultContentHidden = false) }
        }
    }

    fun playRecording(recording: Recording) {
        if (recording.accountNamespace != repository.activeRecordingNamespace()) return
        if (recording.destinationUri.isBlank()) return showMessage("Recording file is unavailable")
        openPlayer(
            PlaybackSpec(
                mediaId = "recording:${recording.id}",
                title = recording.title,
                uri = recording.destinationUri,
                isLive = false,
                durableProgressAllowed = false,
            ),
        )
    }

    fun openCurrentExternally(): Boolean {
        val spec = _state.value.currentPlayback ?: return false
        val launched = launchExternalPlayer(app, spec)
        if (launched) closePlayer()
        return launched
    }

    fun recordCurrent(minutes: Int = 60) {
        val mediaId = _state.value.currentPlayback?.mediaId ?: return
        viewModelScope.launch {
            try {
                val entry = repository.media(mediaId)
                    ?: return@launch showMessage("This channel is unavailable")
                repository.startRecordingNow(entry, minutes)
                showMessage("Recording queued")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to start recording"))
            }
        }
    }

    fun verifyCurrentParentalPin(pin: String, onComplete: (Boolean) -> Unit) {
        parentalSettingsJob?.cancel()
        parentalSettingsJob = viewModelScope.launch {
            try {
                val valid = withContext(Dispatchers.Default) { repository.settings.verifyParentalPin(pin) }
                if (!valid) showMessage("Incorrect current PIN")
                onComplete(valid)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to verify parental PIN"))
                onComplete(false)
            }
        }
    }

    fun setParentalPin(currentPin: String?, newPin: String, onComplete: (Boolean) -> Unit) {
        parentalSettingsJob?.cancel()
        parentalSettingsJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    if (repository.settings.hasParentalPin()) {
                        require(currentPin != null && repository.settings.verifyParentalPin(currentPin)) {
                            "Incorrect current PIN"
                        }
                    }
                    repository.settings.setParentalPin(newPin)
                }
                showMessage("Parental PIN saved")
                onComplete(true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to save parental PIN"))
                onComplete(false)
            }
        }
    }

    fun clearParentalPin(currentPin: String, onComplete: (Boolean) -> Unit) {
        parentalSettingsJob?.cancel()
        parentalSettingsJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    require(repository.settings.verifyParentalPin(currentPin)) { "Incorrect current PIN" }
                    repository.settings.clearParentalPin()
                }
                unlockedUntilElapsedRealtime = 0L
                parentalRelockJob?.cancel()
                parentalRelockJob = null
                _state.value = _state.value.copy(parentalUnlocked = false).filterHomeRowsForVisibility()
                showMessage("Parental PIN removed")
                onComplete(true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showMessage(userFacingErrorMessage(error, "Unable to remove parental PIN"))
                onComplete(false)
            }
        }
    }

    fun submitParentalPin(
        pin: String,
        expectedRequestId: Long = _state.value.parentalPromptRequestId,
        expectedAccountEpoch: Long = _state.value.accountBoundaryEpoch,
    ) {
        val current = _state.value
        if (!current.parentalPromptVisible || current.parentalPromptSubmitting ||
            current.parentalPromptRequestId != expectedRequestId || current.accountBoundaryEpoch != expectedAccountEpoch
        ) return
        parentalPromptJob?.cancel()
        _state.value = _state.value.copy(parentalPromptSubmitting = true, parentalPromptError = null)
        parentalPromptJob = viewModelScope.launch {
            try {
                val valid = withContext(Dispatchers.Default) { repository.settings.verifyParentalPin(pin) }
                val latest = _state.value
                if (!latest.parentalPromptVisible || latest.parentalPromptRequestId != expectedRequestId ||
                    latest.accountBoundaryEpoch != expectedAccountEpoch
                ) return@launch
                if (!valid) {
                    _state.value = _state.value.copy(parentalPromptSubmitting = false, parentalPromptError = "Incorrect PIN")
                    return@launch
                }
                unlockedUntilElapsedRealtime = SystemClock.elapsedRealtime() + PARENTAL_UNLOCK_DURATION_MS
                _state.value = _state.value.copy(
                    parentalPromptVisible = false,
                    parentalPromptSubmitting = false,
                    parentalPromptError = null,
                    parentalUnlocked = true,
                )
                scheduleParentalRelock(unlockedUntilElapsedRealtime)
                val action = pendingLockedAction
                pendingLockedAction = null
                action?.invoke()
                libraryStateCache.clear()
                personalizedFeedRefreshedAt.clear()
                routeSnapshotRefreshedAt.clear()
                if (_state.value.initialized) launchRouteLoad(forceSearchRefresh = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val latest = _state.value
                if (latest.parentalPromptRequestId != expectedRequestId || latest.accountBoundaryEpoch != expectedAccountEpoch) return@launch
                if (latest.parentalPromptVisible) {
                    _state.value = _state.value.copy(
                        parentalPromptSubmitting = false,
                        parentalPromptError = userFacingErrorMessage(error, "Unable to verify parental PIN"),
                    )
                } else {
                    showMessage(userFacingErrorMessage(error, "Unable to open protected content"))
                }
            }
        }
    }

    private fun openParentalPrompt() {
        parentalPromptJob?.cancel()
        parentalPromptJob = null
        _state.value = _state.value.copy(
            parentalPromptVisible = true,
            parentalPromptRequestId = _state.value.parentalPromptRequestId + 1L,
            parentalPromptSubmitting = false,
            parentalPromptError = null,
        )
    }

    fun dismissParentalPrompt(
        expectedRequestId: Long = _state.value.parentalPromptRequestId,
        expectedAccountEpoch: Long = _state.value.accountBoundaryEpoch,
    ) {
        if (_state.value.parentalPromptRequestId != expectedRequestId ||
            _state.value.accountBoundaryEpoch != expectedAccountEpoch
        ) return
        parentalPromptJob?.cancel()
        parentalPromptJob = null
        pendingLockedAction = null
        cancelPendingChannelSwitch()
        _state.value = _state.value.copy(
            parentalPromptVisible = false,
            parentalPromptSubmitting = false,
            parentalPromptError = null,
        )
    }

    fun clearMessage(id: Long) { if (_state.value.message?.id == id) _state.value = _state.value.copy(message = null) }
    /** A short snackbar message from a screen, e.g. when no installed app can open a trailer. */
    fun showUserMessage(text: String) = showMessage(text)

    private suspend fun loadCurrentRoute(forceSearchRefresh: Boolean = false) {
        when (val route = _state.value.route) {
            AppRoute.Home -> loadHome()
            is AppRoute.Library -> if (route.supportsPersonalizedFeed()) {
                startPersonalizedFeedLoad()
                ensureLibraryGenres(route.type)
                loadLibrary(route.type)
            } else if (route.type == ContentType.LIVE && liveTvDirectoryEnabled && _state.value.liveTv.supported != false) {
                loadLiveTv()
            } else if (route.type == ContentType.LIVE) {
                coroutineScope {
                    val library = launch { loadLibrary(route.type) }
                    val fixtures = launch { loadFootballFixtures(pageIndex = 0, reanchor = true) }
                    library.join()
                    fixtures.join()
                }
            } else {
                loadLibrary(route.type)
            }
            AppRoute.Sports -> loadFootballFixtures()
            AppRoute.Guide -> loadGuide()
            AppRoute.Search -> if (_state.value.searchQuery.isNotBlank()) startSearchQuery(_state.value.searchQuery, force = forceSearchRefresh)
            is AppRoute.SearchEditions -> refreshSearchEditions()
            AppRoute.Favorites -> loadFavorites()
            AppRoute.Recordings -> loadRecordings()
            AppRoute.Providers -> loadProviders()
            is AppRoute.ProviderEditor -> loadProviderEditor(route.providerId)
            AppRoute.Settings -> loadStats()
            is AppRoute.Details -> loadDetails(route.mediaId)
            AppRoute.Player, AppRoute.MultiView -> Unit
        }
    }

    private suspend fun refreshSearchEditions() {
        val initial = _state.value
        val route = initial.route as? AppRoute.SearchEditions ?: return
        val boundary = personalizationUiBoundary
        try {
            val entries = repository.refreshUserState(initial.searchEditions)
            val editions = currentSearchEditions(initial, entries) ?: return
            val history = repository.cachedWatchHistory(editions)
            currentCoroutineContext().ensureActive()
            if (isPersonalizationBoundaryCurrent(boundary)) {
                _state.value.applyCachedSearchEditions(initial, editions, history)?.let { _state.value = it }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val current = _state.value
            if (isPersonalizationBoundaryCurrent(boundary) && current.route == route &&
                current.searchEditions == initial.searchEditions
            ) {
                showMessage(userFacingErrorMessage(error, "Unable to load watch progress"))
            }
        }
    }

    private suspend fun optionalCurrentPrograms(channels: List<MediaEntry>): Map<String, List<Program>>? =
        try {
            withTimeoutOrNull(PROGRAM_CONTEXT_ENRICHMENT_TIMEOUT_MS) {
                repository.currentPrograms(channels)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    private suspend fun loadHomeRows(
        loads: List<suspend () -> HomeRow>,
    ): List<HomeRow> = coroutineScope {
        loads
            .map { load -> async { bestEffort { load() } } }
            .awaitAll()
            .filterNotNull()
            .map { row -> row.copy(items = row.items.distinctBy(MediaEntry::id).take(30)) }
            .filter { row -> row.items.isNotEmpty() }
    }

    private suspend fun freshHomeRows(providerId: Long?, includeLocked: Boolean): List<HomeRowRefresh> =
        loadHomeRowsIndependently(
            listOf(
                HomeRowSource("Recently watched channels", ContentType.LIVE) {
                    recent(ContentType.LIVE, providerId)
                },
                HomeRowSource("Favorite channels", ContentType.LIVE) {
                    favorites(ContentType.LIVE, providerId)
                },
                HomeRowSource("Live for you", ContentType.LIVE) {
                    repository.liveRecommendations(
                        providerId = providerId, includeLocked = includeLocked, refresh = true,
                    ).visibleItems()
                },
                HomeRowSource("Recently added movies", ContentType.MOVIE) {
                    newest(ContentType.MOVIE, providerId)
                },
                HomeRowSource("Recently added series", ContentType.SERIES) {
                    newest(ContentType.SERIES, providerId)
                },
            ),
        )

    private suspend fun cachedSavedHomeRows(providerId: Long?): List<HomeRow> =
        loadHomeRows(
            listOf(
                { HomeRow("Recently watched channels", recent(ContentType.LIVE, providerId), ContentType.LIVE) },
                { HomeRow("Favorite channels", favorites(ContentType.LIVE, providerId), ContentType.LIVE) },
            ),
        )

    private suspend fun cachedHomeCatalogRows(providerId: Long?, includeLocked: Boolean): List<HomeRow> =
        loadHomeRows(
            listOf(
                {
                    HomeRow(
                        "Live for you",
                        repository.liveRecommendations(
                            providerId = providerId, includeLocked = includeLocked,
                        ).visibleItems(),
                        ContentType.LIVE,
                    )
                },
                {
                    HomeRow(
                        "Recently added movies",
                        repository.cachedMedia(
                            ContentType.MOVIE,
                            LibraryFilter(providerId = providerId, sortMode = SortMode.NEWEST),
                            30,
                            includeLocked = includeLocked,
                        ).visibleItems(),
                        ContentType.MOVIE,
                    )
                },
                {
                    HomeRow(
                        "Recently added series",
                        repository.cachedMedia(
                            ContentType.SERIES,
                            LibraryFilter(providerId = providerId, sortMode = SortMode.NEWEST),
                            30,
                            includeLocked = includeLocked,
                        ).visibleItems(),
                        ContentType.SERIES,
                    )
                },
            ),
        )

    private suspend fun cachedHomeRows(providerId: Long?, includeLocked: Boolean): List<HomeRow> = coroutineScope {
        val saved = async { cachedSavedHomeRows(providerId) }
        val catalog = async { cachedHomeCatalogRows(providerId, includeLocked) }
        saved.await() + catalog.await()
    }

    private suspend fun loadFootballFixtures(
        pageIndex: Int = _state.value.footballFixtures.pageIndex,
        reanchor: Boolean = false,
        silent: Boolean = false,
    ) {
        // Sports events ride the fixtures' route loads and minute refresh.
        viewModelScope.launch { loadSportsEvents() }
        val requestEpoch = ++footballFixtureRequestEpoch
        val accountEpoch = _state.value.accountBoundaryEpoch
        val providerId = _state.value.selectedProviderId
        val current = _state.value.footballFixtures
        val boundedPageIndex = pageIndex.coerceAtLeast(0)
        val anchorAt = current.anchorAt.takeIf { it > 0L && !reanchor } ?: System.currentTimeMillis()
        val windowStartAt = anchorAt + boundedPageIndex * FOOTBALL_FIXTURE_WINDOW_MS
        val windowEndAt = windowStartAt + FOOTBALL_FIXTURE_WINDOW_MS
        val requestStartAt = footballFixtureRequestStart(windowStartAt, boundedPageIndex)
        fun requestIsCurrent(): Boolean {
            val state = _state.value
            val fixtures = state.footballFixtures
            return requestEpoch == footballFixtureRequestEpoch && state.accountBoundaryEpoch == accountEpoch &&
                state.selectedProviderId == providerId &&
                fixtures.anchorAt == anchorAt && fixtures.pageIndex == boundedPageIndex &&
                fixtures.windowStartAt == windowStartAt && fixtures.windowEndAt == windowEndAt
        }
        if (!silent) _state.value = _state.value.copy(
            footballFixtures = current.beginLoad(
                providerId = providerId,
                anchorAt = anchorAt,
                pageIndex = boundedPageIndex,
                windowStartAt = windowStartAt,
                windowEndAt = windowEndAt,
            ),
        )
        try {
            val fixtures = repository.footballFixtures(
                providerId = providerId,
                fromAt = requestStartAt,
                toAt = windowEndAt,
            )
            if (!requestIsCurrent()) return
            Log.d(
                "FootballFixtures",
                "page=$boundedPageIndex fixtures=${fixtures.size} " +
                    "linked=${fixtures.count { it.channels.isNotEmpty() }} " +
                    "channels=${fixtures.sumOf { it.channels.size }} " +
                    "leagues=${fixtures.map { it.leagueId.ifBlank { it.league } }.distinct().size} " +
                    "missing_league_ids=${fixtures.count { it.leagueId.isBlank() }}",
            )
            _state.value = _state.value.copy(
                footballFixtures = _state.value.footballFixtures.finishLoad(providerId, fixtures),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!requestIsCurrent() || silent) return
            _state.value = _state.value.copy(
                footballFixtures = _state.value.footballFixtures.failLoad(
                    providerId,
                    userFacingErrorMessage(error, "Unable to load football fixtures"),
                ),
            )
        }
    }

    private suspend fun loadHome() {
        val providerId = _state.value.selectedProviderId
        val boundary = capturePersonalizationBoundary()
        val includeLocked = lockedContentVisible()
        val request = RowScreenLoadRequest(AppRoute.Home, providerId)
        _state.value = _state.value.prepareRowScreenLoad(request)
        try {
            coroutineScope {
                val fixtures = launch { loadFootballFixtures(pageIndex = 0, reanchor = true) }
                loadHomeSlicesIndependently(
                    feedLoad = { startPersonalizedFeedLoad() },
                    genericRowsLoad = genericRows@{
                        val freshRowsLoad = async { freshHomeRows(providerId, includeLocked) }
                        if (_state.value.loadedRowScreenRequest != request && _state.value.homeRows.isEmpty()) {
                            var publishedBootstrapRows = emptyList<HomeRow>()
                            loadSavedHomeRowsFirst(
                                savedRowsLoad = { cachedSavedHomeRows(providerId) },
                                catalogRowsLoad = { cachedHomeCatalogRows(providerId, includeLocked) },
                            ) { cachedRows ->
                                if (isPersonalizationBoundaryCurrent(boundary) && lockedContentVisible() == includeLocked) {
                                    // Append to this load's own saved prefix, never replace cards changed by
                                    // a newer publication or a user action while the catalog reads were held.
                                    _state.value.applyRowScreenCachedBootstrap(
                                        request, cachedRows, expectedRows = publishedBootstrapRows,
                                    )?.let { cachedState ->
                                        _state.value = cachedState
                                        publishedBootstrapRows = cachedRows
                                        Log.d("RouteLoad", "route=home action=publish_cached rows=${cachedRows.size}")
                                    }
                                }
                            }
                        }
                        val rows = freshRowsLoad.await()
                        if (!isPersonalizationBoundaryCurrent(boundary) || lockedContentVisible() != includeLocked) {
                            return@genericRows
                        }
                        val loadedState = _state.value.applyHomeRowsRefresh(request, rows) ?: return@genericRows
                        _state.value = loadedState
                        val channels = liveProgramChannels(loadedState.homeRows)
                        if (channels.isEmpty()) return@genericRows
                        val enrichmentRequest = RowProgramEnrichmentRequest(request, channels.map(MediaEntry::id))
                        val programs = optionalCurrentPrograms(channels) ?: return@genericRows
                        if (!isPersonalizationBoundaryCurrent(boundary)) return@genericRows
                        _state.value = _state.value.applyRowProgramEnrichment(enrichmentRequest, programs)
                            ?: return@genericRows
                    },
                )
                fixtures.join()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            val failedState = _state.value.applyRowScreenFailure(
                request,
                userFacingErrorMessage(error, "Unable to load the home screen"),
            ) ?: return
            _state.value = failedState
        }
    }

    /**
     * [holdShown] keeps recommendation cards on screen where they are (see [finishHeldLoad]); only an
     * explicit action that changes the rows, such as Undo, shows the server's rows at once.
     */
    private suspend fun loadPersonalizedFeed(forceRemote: Boolean = false, holdShown: Boolean = !forceRemote) {
        val providerId = _state.value.selectedProviderId
        val includeLocked = lockedContentVisible()
        if (!_state.value.route.supportsPersonalizedFeed()) return
        val boundaryEpoch = personalizationUiBoundary.epoch
        val cacheKey = PersonalizedFeedCacheKey(providerId, includeLocked, boundaryEpoch)
        if (
            !forceRemote && personalizedFeedSnapshotIsFresh(
                state = _state.value.continuationFeed,
                providerId = providerId,
                refreshedAtElapsedRealtime = personalizedFeedRefreshedAt[cacheKey],
                nowElapsedRealtime = SystemClock.elapsedRealtime(),
            )
        ) {
            return
        }
        val requestSerial = ++personalizedFeedRequestSerial
        _state.value = _state.value.copy(
            continuationFeed = _state.value.continuationFeed.beginLoad(providerId),
        )
        try {
            // Compare with the shown feed off the main thread; equal sections keep their instances.
            val shownBeforeLocal = _state.value.continuationFeed.sections
            val localSections = withContext(Dispatchers.Default) {
                repository.localPersonalizedFeed(
                    includeLocked = includeLocked,
                    limit = 30,
                    providerId = providerId,
                    preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
                ).sections.visibleContinuationSections(providerId, includeLocked,
                    preferAuthoritativeRecommendations = preferAuthoritativeRecommendations)
                    .sharingEqualWith(shownBeforeLocal)
            }
            if (
                requestSerial == personalizedFeedRequestSerial &&
                lockedContentVisible() == includeLocked &&
                personalizationUiBoundary.epoch == boundaryEpoch &&
                _state.value.selectedProviderId == providerId
            ) {
                val shownBeforePublish = _state.value.continuationFeed.sections
                _state.value = _state.value.copy(
                    continuationFeed = _state.value.continuationFeed.publishLocal(providerId, localSections),
                )
                logContinueWatchingChange("local", shownBeforePublish, _state.value.continuationFeed.sections)
            } else {
                return
            }
            val remoteFeed = repository.remotePersonalizedFeed(
                includeLocked = includeLocked,
                limit = 30,
                providerId = providerId,
                forceRemote = forceRemote,
                preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
            )
            val shownBeforeRemote = _state.value.continuationFeed.sections
            val (remoteSections, sharedRefresh) = withContext(Dispatchers.Default) {
                val visible = remoteFeed.sections.visibleContinuationSections(
                    providerId,
                    includeLocked,
                    preserveEmptySections = true,
                    preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
                )
                val refreshed = if (forceRemote) visible else stablePersonalizedRefresh(shownBeforeRemote, visible)
                visible to refreshed.sharingEqualWith(shownBeforeRemote)
            }
            if (
                requestSerial == personalizedFeedRequestSerial &&
                lockedContentVisible() == includeLocked &&
                personalizationUiBoundary.epoch == boundaryEpoch &&
                _state.value.selectedProviderId == providerId
            ) {
                if (!remoteFeed.refreshFailed && !remoteFeed.stale) {
                    personalizedFeedRefreshedAt[cacheKey] = SystemClock.elapsedRealtime()
                } else {
                    personalizedFeedRefreshedAt.remove(cacheKey)
                }
                val shown = _state.value.continuationFeed.sections
                val refreshedSections = if (shown === shownBeforeRemote) {
                    sharedRefresh
                } else {
                    // The shown feed changed while the refresh was prepared; merge with the latest.
                    (if (forceRemote) remoteSections else stablePersonalizedRefresh(shown, remoteSections))
                        .sharingEqualWith(shown)
                }
                val feed = _state.value.continuationFeed
                val shownBeforeFinish = feed.sections
                val nextCursor = remoteFeed.sections.nextPrimaryRecommendationCursor()
                _state.value = _state.value.copy(
                    continuationFeed = if (holdShown) {
                        feed.finishHeldLoad(providerId, refreshedSections, nextCursor, pending = remoteSections)
                    } else {
                        feed.finishLoad(providerId, refreshedSections, nextCursor)
                    }.let { loaded ->
                        if (remoteFeed.refreshFailed) loaded.copy(
                            error = "Recommendations could not refresh. Showing saved picks.",
                        ) else loaded
                    },
                )
                logContinueWatchingChange(
                    if (remoteFeed.refreshFailed) "saved" else "server", shownBeforeFinish,
                    _state.value.continuationFeed.sections,
                )
                if (_state.value.continuationFeed.pendingSections != null) {
                    Log.i(FEED_ROWS_LOG_TAG, "event=home_rows held=true forced=$forceRemote")
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (
                requestSerial == personalizedFeedRequestSerial &&
                lockedContentVisible() == includeLocked &&
                personalizationUiBoundary.epoch == boundaryEpoch &&
                _state.value.selectedProviderId == providerId
            ) {
                _state.value = _state.value.copy(
                    continuationFeed = _state.value.continuationFeed.failLoad(
                        providerId,
                        userFacingErrorMessage(error, "Unable to refresh recommendations"),
                    ),
                )
            }
        }
    }

    private suspend fun loadLibrary(type: ContentType) {
        // Live TV's Multiview depends on each account's stream limit; learn it before a channel plays.
        if (type == ContentType.LIVE) _state.value.liveLibraryProviderIds().forEach(::refreshConnectionLimit)
        val providerId = _state.value.selectedProviderId
        val currentLibrary = _state.value.library
        val cachedLibrary = libraryStateCache[
            LibraryCacheKey(type, providerId, personalizationUiBoundary.epoch)
        ]
        val baseState = libraryLoadBaseState(currentLibrary, cachedLibrary, type, providerId)
        val (loadingState, request) = baseState.prepareLoad(
            type,
            providerId,
            repository.settings.settings.value.librarySort(type),
            savedLiveCategoryPrefix(providerId),
        )
        _state.value = _state.value.copy(library = loadingState)
        try {
            val includeLocked = lockedContentVisible()
            // Until the server proves it has no browse layout, TV Movies and Series need no catalog page.
            val recommendationsOnly = tvBrowseRecommendationsOnly &&
                _state.value.browseFeed(request.type)?.supported == true
            val (snapshot, favoriteItems) = coroutineScope {
                val snapshotLoad = async {
                    if (recommendationsOnly) {
                        return@async Result.success(LibrarySnapshotPage(emptyList(), LibraryMediaPage(emptyList(), null)))
                    }
                    try {
                        Result.success(
                            repository.librarySnapshotPage(
                                type = request.type,
                                filter = request.filter,
                                pageSize = libraryMediaLoadLimit(request.type),
                                includeLocked = includeLocked,
                            ),
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
                val favoritesLoad = async {
                    try {
                        Result.success(
                            favorites(
                                type = request.type,
                                providerId = request.providerId,
                                showUserHidden = request.filter.showHidden,
                            ),
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
                val cachedSnapshotLoad = if (
                    !recommendationsOnly &&
                    loadingState.loadedRequest == null &&
                    loadingState.items.isEmpty() &&
                    loadingState.favoriteItems.isEmpty()
                ) {
                    async {
                        bestEffort {
                            repository.cachedLibraryBootstrapPage(
                                type = request.type,
                                filter = request.filter,
                                pageSize = libraryCachedBootstrapLimit(request.type),
                                includeLocked = includeLocked,
                            )
                        }
                    }
                } else {
                    null
                }
                val cachedSnapshot = cachedSnapshotLoad?.await()
                val favoritesResult = favoritesLoad.await()
                if (cachedSnapshot != null) {
                    val cachedCategories = cachedSnapshot.categories.visibleCategories(includeLocked)
                    val cachedItems = cachedSnapshot.media.items
                        .visibleItems(showUserHidden = request.filter.showHidden)
                    val cachedFavorites = favoritesResult.getOrNull().orEmpty()
                    if (cachedItems.isNotEmpty() || cachedFavorites.isNotEmpty()) {
                        _state.value.applyLibraryCachedBootstrap(
                            request = request,
                            categories = cachedCategories,
                            items = cachedItems,
                            favoriteItems = cachedFavorites,
                        )?.let { bootstrapped ->
                            _state.value = bootstrapped
                            Log.d(
                                "RouteLoad",
                                "route=library_${request.type.name.lowercase()} action=publish_cached " +
                                    "items=${cachedItems.size}",
                            )
                        }
                    }
                }
                snapshotLoad.await().getOrThrow() to favoritesResult.getOrThrow()
            }
            val categories = snapshot.categories.visibleCategories(includeLocked)
            val page = snapshot.media
            val items = page.items
                .visibleItems(showUserHidden = request.filter.showHidden)
            _state.value = _state.value.applyLibraryLoadResult(
                request,
                categories,
                items,
                emptyMap(),
                favoriteItems,
                page.nextCursor,
            ) ?: return
            if (request.type != ContentType.LIVE) return
            val prefix = _state.value.library.categoryPrefix
            if (prefix != null && categories.isNotEmpty() && categories.none { category ->
                    category.matchesCategoryPrefix(prefix, _state.value.catalogProviderAliases)
                }
            ) {
                // The provider no longer has that collection; open on every channel instead.
                applyLibraryCategoryPrefix(null, remember = false)
                return
            }
            val boundary = personalizationUiBoundary
            for (refresh in listOf(false, true)) {
                val livePicks = bestEffort {
                    repository.liveRecommendations(request.providerId, includeLocked, refresh = refresh).visibleItems()
                } ?: continue
                if (!isPersonalizationBoundaryCurrent(boundary) || lockedContentVisible() != includeLocked) return
                _state.value = _state.value.applyLibraryLiveRecommendations(request, livePicks) ?: return
            }
            val channels = libraryLiveProgramContextChannels(_state.value.library)
            if (channels.isEmpty()) return
            val enrichmentRequest = LibraryProgramEnrichmentRequest(request, channels.map(MediaEntry::id))
            val programs = optionalCurrentPrograms(channels) ?: return
            _state.value = _state.value.applyLibraryProgramEnrichment(enrichmentRequest, programs) ?: return
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = userFacingErrorMessage(error, "Unable to load library")
            _state.value = _state.value.applyLibraryLoadFailure(request, message) ?: return
        }
    }

    /** Progress and feedback change user state, not the catalog or its pagination. */
    private suspend fun refreshCurrentRoutePersonalization() = coroutineScope {
        val initial = _state.value
        val boundary = personalizationUiBoundary
        if (initial.route.supportsPersonalizedFeed()) startPersonalizedFeedLoad()
        when (val route = initial.route) {
            is AppRoute.Library -> {
                val library = initial.library
                val items = repository.refreshUserState(library.items)
                val favorites = favorites(route.type, initial.selectedProviderId, library.filter.showHidden)
                val livePicks = if (route.type == ContentType.LIVE) {
                    repository.liveRecommendations(initial.selectedProviderId, lockedContentVisible()).visibleItems()
                } else emptyList()
                val current = _state.value
                if (boundary == personalizationUiBoundary && current.route == route &&
                    current.selectedProviderId == initial.selectedProviderId &&
                    current.library.filter == library.filter && current.library.items == library.items
                ) {
                    _state.value = current.copy(library = current.library.copy(items = items, favoriteItems = favorites,
                        liveRecommendationItems = stableLibraryRefresh(library.liveRecommendationItems, livePicks, hasMore = false)))
                }
            }
            AppRoute.Home -> {
                val rows = cachedHomeRows(initial.selectedProviderId, lockedContentVisible())
                val current = _state.value
                if (boundary == personalizationUiBoundary && current.route == initial.route &&
                    current.selectedProviderId == initial.selectedProviderId
                ) _state.value = current.copy(homeRows = rows)
            }
            AppRoute.Favorites -> loadFavorites()
            AppRoute.Search -> {
                val results = repository.refreshUserState(initial.searchResults)
                val current = _state.value
                if (boundary == personalizationUiBoundary && current.route == initial.route &&
                    current.searchResults == initial.searchResults
                ) _state.value = current.copy(searchResults = results)
            }
            is AppRoute.SearchEditions -> refreshSearchEditions()
            is AppRoute.Details -> refreshDetailsAuthority(initial, boundary)
            else -> Unit
        }
    }

    private suspend fun refreshDetailsAuthority(initial: AppUiState, boundary: PersonalizationBoundary) {
        val entry = initial.details.entry ?: return
        // The series cache returns its current owned root and checkpoint queue in one bulk read.
        val cachedSeries = if (entry.type == ContentType.SERIES)
            repository.cachedSeriesDetails(entry.id)?.details else null
        val currentEntry = cachedSeries?.series ?: repository.cachedMedia(entry.id) ?: return
        val authorityChanged = entry.exactMediaWorkMatchContext() != currentEntry.exactMediaWorkMatchContext()
        if (!authorityChanged && entry.type != ContentType.MOVIE && entry.type != ContentType.SERIES) return
        val versions = if (authorityChanged && currentEntry.type in VERSIONED_MEDIA_TYPES)
            repository.cachedSeriesVersions(entry.id, lockedContentVisible()) else emptyList()
        currentCoroutineContext().ensureActive()
        if (!isPersonalizationBoundaryCurrent(boundary)) return
        val current = _state.value
        val refreshed = current.applyCachedDetailsPersonalization(
            initial, currentEntry, cachedSeries, versions, seriesVersionsRequestSequence + 1L,
        ) ?: return
        if (refreshed === current) return
        if (authorityChanged) {
            seriesVersionsRequestSequence += 1L
            seriesVersionsRetryJob?.cancel()
            seriesVersionsRetryJob = null
        }
        _state.value = refreshed
    }

    private fun launchRouteLoad(
        debounceMs: Long = 0L,
        forceSearchRefresh: Boolean = false,
        reason: RouteLoadReason = RouteLoadReason.INITIAL_OR_NAVIGATION,
        allowRepositoryFollowup: Boolean = reason != RouteLoadReason.REPOSITORY_INVALIDATION,
        refreshPersonalizationOnly: Boolean = false,
    ) {
        if (reason != RouteLoadReason.REPOSITORY_INVALIDATION) pendingRouteInvalidations.clear()
        val previousJob = routeLoadJob
        routeLoadJob = null
        previousJob?.cancel()
        val job = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val routeBeforeLoad = _state.value.route
            Log.d("RouteLoad", "route=${routeBeforeLoad.telemetryName()} reason=${reason.name.lowercase()} action=load")
            if (refreshPersonalizationOnly) {
                bestEffort { refreshCurrentRoutePersonalization() }
            } else {
                loadCurrentRoute(forceSearchRefresh)
            }
            val loadedState = _state.value
            if (!refreshPersonalizationOnly && loadedState.route == routeBeforeLoad && loadedState.hasCompletedRouteSnapshot()) {
                routeSnapshotRefreshedAt[loadedState.routeSnapshotKey(personalizationUiBoundary.epoch)] =
                    SystemClock.elapsedRealtime()
            }
        }
        routeLoadJob = job
        job.invokeOnCompletion {
            if (routeLoadJob !== job) return@invokeOnCompletion
            routeLoadJob = null
            if (pendingRouteInvalidations.isEmpty()) return@invokeOnCompletion
            val pending = pendingRouteInvalidations.toSet()
            pendingRouteInvalidations.clear()
            invalidateRouteSnapshots(pending)
            if (allowRepositoryFollowup && _state.value.initialized) {
                val personalizationOnly = pending == setOf(RepositoryRouteInvalidation.PERSONALIZATION)
                launchRouteLoad(
                    debounceMs = 250,
                    reason = RouteLoadReason.REPOSITORY_INVALIDATION,
                    allowRepositoryFollowup = personalizationOnly &&
                        (_state.value.route is AppRoute.Details || _state.value.route is AppRoute.SearchEditions),
                    refreshPersonalizationOnly = personalizationOnly,
                )
            }
        }
    }

    private fun cancelRouteLoad() {
        seriesVersionsRetryJob?.cancel()
        seriesVersionsRetryJob = null
        routeLoadJob?.cancel()
        routeLoadJob = null
    }

    private fun launchLibraryLoad(type: ContentType, debounceMs: Long = 0L) {
        libraryJob?.cancel()
        libraryJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            loadLibrary(type)
        }
    }

    private suspend fun loadGuide() {
        val providerId = _state.value.selectedProviderId
        // The guide lists the collection Live TV browses and, where the catalog can tell, only
        // channels with programmes. Without a current catalog guide it lists every channel.
        val collection = guideCollection(
            liveLibrary = _state.value.library.takeIf {
                it.type == ContentType.LIVE && it.filter.providerId == providerId
            } ?: libraryStateCache[LibraryCacheKey(ContentType.LIVE, providerId, personalizationUiBoundary.epoch)],
            saved = savedLiveCategoryPrefix(providerId),
        )
        val guide = _state.value.guide.anchoredToNow(System.currentTimeMillis()).forCollection(collection, providerId)
        val request = guide.loadRequest(providerId)
        // A refresh of the same list keeps its schedules on screen until each row reloads.
        val shownSchedules = guide.programs
        _state.value = _state.value.copy(guide = guide.copy(loading = true, error = null))
        try {
            val includeLocked = lockedContentVisible()
            suspend fun listed(guideOnly: Boolean): List<MediaEntry> = repository.media(
                ContentType.LIVE,
                guideChannelFilter(request.providerId, collection, guideOnly),
                GUIDE_CHANNEL_LIMIT,
                includeLocked = includeLocked,
            ).visibleItems()
            var guideOnly = true
            val entries = try {
                listed(guideOnly = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!error.guideFilterUnavailable()) throw error
                guideOnly = false
                listed(guideOnly = false)
            }
            val channels = guideChannels(entries, collection)
            val loaded = _state.value.applyGuideLoadResult(request, channels, emptyMap()) ?: return
            val listed = loaded.guide.copy(
                collectionLabel = collection?.value?.viewerCollectionLabel(),
                collectionPrefix = collection,
                collectionProviderId = providerId,
                guideOnly = guideOnly,
            )
            _state.value = loaded.copy(
                guide = listed.applyNowNextPreview(request, providerId, shownSchedules) ?: listed,
            )
            previewGuideNowNext(request, channels)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = userFacingErrorMessage(error, "Unable to load guide")
            _state.value = _state.value.applyGuideLoadFailure(request, message) ?: return
        }
    }

    private fun launchGuideLoad() {
        guideJob?.cancel()
        guideJob = viewModelScope.launch { loadGuide() }
    }

    /** One bulk read shows now/next in the rows while each row's own schedule loads. */
    private suspend fun previewGuideNowNext(request: GuideLoadRequest, channels: List<MediaEntry>) {
        val now = System.currentTimeMillis()
        if (now < request.windowStartAt || now >= request.windowStartAt + request.windowHours * 3_600_000L) return
        val previews = bestEffort {
            repository.bulkNowNextPrograms(channels.take(GUIDE_NOW_NEXT_PREVIEW_LIMIT))
        }.orEmpty()
        if (previews.isEmpty()) return
        val latest = _state.value
        if (latest.route != AppRoute.Guide) return
        val updated = latest.guide.applyNowNextPreview(request, latest.selectedProviderId, previews) ?: return
        _state.value = latest.copy(guide = updated)
    }

    private fun scheduleParentalRelock(expiresAtElapsedRealtime: Long) {
        parentalRelockJob?.cancel()
        parentalRelockJob = viewModelScope.launch {
            while (unlockedUntilElapsedRealtime == expiresAtElapsedRealtime) {
                val remaining = expiresAtElapsedRealtime - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                delay(remaining)
            }
            if (unlockedUntilElapsedRealtime != expiresAtElapsedRealtime) return@launch
            unlockedUntilElapsedRealtime = 0L
            _state.value = _state.value.copy(
                parentalUnlocked = false,
                library = _state.value.library.clearSelectedLockedCategory(),
            ).filterHomeRowsForVisibility()
            libraryStateCache.clear()
            personalizedFeedRefreshedAt.clear()
            routeSnapshotRefreshedAt.clear()
            if (_state.value.initialized) launchRouteLoad(forceSearchRefresh = true)
        }
    }

    private suspend fun loadFavorites() {
        val providerId = _state.value.selectedProviderId
        val boundary = capturePersonalizationBoundary()
        val request = RowScreenLoadRequest(AppRoute.Favorites, providerId)
        _state.value = _state.value.prepareRowScreenLoad(request)
        try {
            val rows = listOf(ContentType.LIVE, ContentType.MOVIE, ContentType.SERIES)
                .map { type -> HomeRow(type.label(), favorites(type, providerId), type) }
                .filter { it.items.isNotEmpty() }
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            // Saved cards are usable immediately; optional channel schedules must not hold them.
            val loadedState = _state.value.applyRowScreenResult(request, rows) ?: return
            _state.value = loadedState
            val channels = liveProgramChannels(rows)
            if (channels.isEmpty()) return
            val enrichmentRequest = RowProgramEnrichmentRequest(request, channels.map(MediaEntry::id))
            val programs = optionalCurrentPrograms(channels) ?: return
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            _state.value = _state.value.applyRowProgramEnrichment(enrichmentRequest, programs) ?: return
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            val failedState = _state.value.applyRowScreenFailure(
                request,
                userFacingErrorMessage(error, "Unable to load favorites"),
            ) ?: return
            _state.value = failedState
        }
    }

    private suspend fun loadRecordings() = loadLocalRouteSnapshot(
        route = AppRoute.Recordings,
        failureMessage = "Unable to load recordings",
        load = { repository.recordings() },
        publish = { current, recordings -> current.copy(recordings = recordings) },
    )

    private suspend fun loadProviders() = loadLocalRouteSnapshot(
        route = AppRoute.Providers,
        failureMessage = "Unable to load providers",
        load = {
            val providers = repository.providersSnapshot()
            providers to repository.catalogProviderAliases(providers)
        },
        publish = { current, (providers, aliases) ->
            current.copy(providers = providers, catalogProviderAliases = aliases)
        },
    )

    private suspend fun loadStats() = loadLocalRouteSnapshot(
        route = AppRoute.Settings,
        failureMessage = "Unable to load library statistics",
        load = { repository.stats() },
        publish = { current, stats -> current.copy(stats = stats) },
    )

    private suspend fun <T> loadLocalRouteSnapshot(
        route: AppRoute,
        failureMessage: String,
        load: suspend () -> T,
        publish: (AppUiState, T) -> AppUiState,
    ) {
        val boundary = capturePersonalizationBoundary()
        try {
            val result = load()
            currentCoroutineContext().ensureActive()
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            val current = _state.value
            _state.value = publish(current, result).copy(
                completedLocalRouteLoads = current.completedLocalRouteLoads + route,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            val current = _state.value
            _state.value = current.copy(
                completedLocalRouteLoads = current.completedLocalRouteLoads + route,
                message = UiMessage(text = userFacingErrorMessage(error, failureMessage)),
            )
        }
    }

    private suspend fun loadProviderEditor(providerId: Long?) {
        val boundary = capturePersonalizationBoundary()
        if (!isPersonalizationBoundaryCurrent(boundary)) return
        val request = ProviderEditorLoadRequest(providerId)
        _state.value = _state.value.prepareProviderEditorLoad(request) ?: return
        if (providerId == null) {
            val loadedState = _state.value.applyProviderEditorResult(request, profile = null, secrets = ProviderSecrets()) ?: return
            _state.value = loadedState
            return
        }
        try {
            val configuration = repository.providerConfiguration(providerId)
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            if (configuration == null) {
                _state.value = _state.value.applyProviderEditorLoadFailure(
                    request,
                    "This provider no longer exists. Return to Providers and choose another entry.",
                ) ?: return
                return
            }
            val loadedState = _state.value.applyProviderEditorResult(
                request,
                configuration.profile,
                configuration.secrets,
            ) ?: return
            _state.value = if (configuration.credentialsUnavailable) {
                loadedState.copy(
                    providerEditor = loadedState.providerEditor.copy(
                        error = "Stored credentials could not be read. Re-enter them and save this provider to recover it.",
                    ),
                )
            } else {
                loadedState
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            _state.value = _state.value.applyProviderEditorLoadFailure(
                request,
                userFacingErrorMessage(error, "Unable to load provider settings"),
            ) ?: return
        }
    }

    private suspend fun loadDetails(mediaId: String) = coroutineScope {
        seriesVersionsRetryJob?.cancel()
        seriesVersionsRetryJob = null
        val origin = _state.value.details.recommendationOrigin
            ?.takeIf { it.appliesToDetails(mediaId) }
        val boundary = capturePersonalizationBoundary()
        val request = DetailsLoadRequest(mediaId, origin, _state.value.accountBoundaryEpoch)
        val cached = _state.value.details.entry?.takeIf { it.id == mediaId }
            ?: repository.cachedMedia(mediaId)
        if (cached != null) {
            _state.value = _state.value.applyDetailsEntryResult(request, cached) ?: return@coroutineScope
        }
        val cachedVersionsLoad = if (cached != null && cached.type in VERSIONED_MEDIA_TYPES) {
            launch { loadSeriesVersions(request, cached, boundary) }
        } else null
        val cachedSeriesLoad = if (cached?.type == ContentType.SERIES && !cached.isDirectM3uSeries()) {
            launch { loadSeriesDetails(request, cached) }
        } else null
        val entry = try {
            repository.media(mediaId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (cached == null) {
                _state.value = _state.value.applyDetailsLoadFailure(
                    request, userFacingErrorMessage(error, "Unable to load item details"),
                ) ?: return@coroutineScope
            } else if (cached.isLive) {
                // The cached channel stays on screen; its schedule must not wait for a guide read
                // that will not start.
                _state.value.applyDetailsPrograms(request, null)?.let { _state.value = it }
            }
            return@coroutineScope
        }
        if (!isPersonalizationBoundaryCurrent(boundary)) return@coroutineScope
        if (entry == null) {
            cachedVersionsLoad?.cancel()
            cachedSeriesLoad?.cancel()
            _state.value = _state.value.applyDetailsLoadFailure(
                request, "This item is no longer available from the provider.",
            ) ?: return@coroutineScope
            return@coroutineScope
        }
        _state.value = _state.value.applyDetailsEntryResult(request, entry) ?: return@coroutineScope
        val versionContextChanged = cached?.exactMediaWorkMatchContext() != entry.exactMediaWorkMatchContext()
        if (cachedVersionsLoad != null && versionContextChanged) cachedVersionsLoad.cancel()
        if ((cachedVersionsLoad == null || versionContextChanged) && entry.type in VERSIONED_MEDIA_TYPES) {
            launch { loadSeriesVersions(request, entry, boundary) }
        }
        if (entry.isLive) {
            // Details offers Record and Multiview only when the account can play a second stream.
            refreshConnectionLimit(entry.providerId)
            // Catch-up browses back to the start of the archive, so read the guide that far.
            val now = System.currentTimeMillis()
            val programs = bestEffort {
                repository.programs(entry, entry.detailsScheduleFromAt(now), detailsScheduleToAt(now))
            }
            _state.value.applyDetailsPrograms(request, programs)?.let { _state.value = it }
        }
        if (cachedSeriesLoad == null && entry.type == ContentType.SERIES && !entry.isDirectM3uSeries()) {
            loadSeriesDetails(request, entry)
        }
    }

    private suspend fun loadSeriesVersions(
        initialRequest: DetailsLoadRequest,
        entry: MediaEntry,
        boundary: PersonalizationBoundary,
    ) {
        if (!isPersonalizationBoundaryCurrent(boundary) ||
            !_state.value.isDetailsLoadActive(initialRequest) || _state.value.details.entry?.id != entry.id ||
            entry.type !in VERSIONED_MEDIA_TYPES ||
            _state.value.details.entry?.exactMediaWorkMatchContext() != entry.exactMediaWorkMatchContext()) return
        var request = initialRequest.copy(
            seriesVersionsRequestId = ++seriesVersionsRequestSequence,
            seriesVersionsMatchContext = entry.exactMediaWorkMatchContext(),
        )
        _state.value = _state.value.copy(
            details = _state.value.details.copy(seriesVersionsLoading = true, seriesVersionsError = null,
                seriesVersionsRequestId = request.seriesVersionsRequestId!!),
        )
        try {
            val cached = repository.cachedSeriesVersions(entry.id, lockedContentVisible())
            val cachedRoot = repository.cachedMedia(entry.id)
                ?: error(entry.noLongerAvailableMessage())
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            _state.value = _state.value.applySeriesVersionsResult(
                request, cached, refreshing = true, currentEntry = cachedRoot,
            ) ?: return
            request = request.copy(seriesVersionsMatchContext = cachedRoot.exactMediaWorkMatchContext())
            val versions = repository.seriesVersions(entry.id, lockedContentVisible())
            val currentRoot = repository.cachedMedia(entry.id)
                ?: error(entry.noLongerAvailableMessage())
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            _state.value = _state.value.applySeriesVersionsResult(
                request, versions, currentEntry = currentRoot,
            ) ?: return
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!isPersonalizationBoundaryCurrent(boundary)) return
            _state.value = _state.value.applySeriesVersionsFailure(
                request, userFacingErrorMessage(error, "Unable to load other versions"),
            ) ?: return
        }
    }

    private suspend fun loadSeriesDetails(request: DetailsLoadRequest, entry: MediaEntry, forceRefresh: Boolean = false) {
        if (!_state.value.isDetailsLoadActive(request) || _state.value.details.entry?.id != entry.id) return
        _state.value = _state.value.copy(
            details = _state.value.details.copy(seriesLoading = true, seriesError = null),
        )
        try {
            repository.cachedSeriesDetails(entry.id)?.let { cached ->
                val refresh = forceRefresh || !cached.complete
                _state.value = _state.value.applySeriesDetailsResult(
                    request, cached.details, completeSnapshot = cached.complete, refreshing = refresh,
                ) ?: return
                if (!refresh) {
                    if (cached.revalidationDue(System.currentTimeMillis())) revalidateSeriesDetails(request, entry)
                    return
                }
            }
            val recoveryInitial = _state.value
            val boundary = capturePersonalizationBoundary()
            coroutineScope {
                val recovery = if (!recoveryInitial.details.seriesQueueComplete) launch {
                    try {
                        val recovered = repository.recoverSavedSeriesEpisode(entry.id) ?: return@launch
                        if (!isPersonalizationBoundaryCurrent(boundary) ||
                            !_state.value.isDetailsLoadActive(request)) return@launch
                        val beforeVersions = _state.value
                        val selected = beforeVersions.details.entry ?: return@launch
                        val returnedContext = recovered.details.series.exactMediaWorkMatchContext()
                        val readVersions = selected.exactMediaWorkMatchContext() != returnedContext
                        val versions = if (readVersions)
                            repository.cachedSeriesVersions(entry.id, lockedContentVisible()) else emptyList()
                        currentCoroutineContext().ensureActive()
                        if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
                        val current = _state.value
                        val currentContext = current.details.entry?.exactMediaWorkMatchContext()
                        val authorityChanged = currentContext != returnedContext
                        // An independent child can already publish this same proof while the
                        // cache read runs. Keep that child's versions and still publish Resume.
                        if (readVersions && authorityChanged && (currentContext !=
                                selected.exactMediaWorkMatchContext() ||
                                current.details.seriesVersionsRequestId != beforeVersions.details.seriesVersionsRequestId)) return@launch
                        val refreshed = current.applyRecoveredSeriesEpisode(
                            request, recoveryInitial, recovered, versions, seriesVersionsRequestSequence + 1L,
                        ) ?: return@launch
                        if (authorityChanged) {
                            seriesVersionsRequestSequence += 1L
                            seriesVersionsRetryJob?.cancel()
                            seriesVersionsRetryJob = null
                        }
                        _state.value = refreshed
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // The full-list request owns visible loading errors and Retry.
                    }
                } else null
                try {
                    val series = repository.seriesDetails(entry.id, forceRefresh = forceRefresh)
                    _state.value = _state.value.applySeriesDetailsResult(
                        request,
                        series,
                        completeSnapshot = series != null,
                    ) ?: return@coroutineScope
                    // A successful full snapshot supersedes its one-target recovery. A failed
                    // list leaves that independent request useful for the saved Resume action.
                    recovery?.cancel()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    _state.value = _state.value.applySeriesDetailsFailure(
                        request, userFacingErrorMessage(error, "Unable to load episodes"),
                    ) ?: return@coroutineScope
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _state.value = _state.value.applySeriesDetailsFailure(
                request,
                userFacingErrorMessage(error, "Unable to load episodes"),
            ) ?: return
        }
    }

    /**
     * An old complete list is already on screen and usable. Re-read the server's stored collection
     * (never `refresh=true`) and show it only when the list changed, such as a newly aired episode.
     * Nothing waits for this, and a failure leaves the cached list without an error.
     */
    private suspend fun revalidateSeriesDetails(request: DetailsLoadRequest, entry: MediaEntry) {
        try {
            val series = repository.revalidateSeriesDetails(entry.id, SeriesEpisodeRead.SERVER_COLLECTION) ?: return
            _state.value = _state.value.applySeriesDetailsResult(request, series, completeSnapshot = true) ?: return
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Refresh still reports its own errors.
        }
    }

    private suspend fun playInternal(
        entry: MediaEntry,
        program: Program?,
        request: PlaybackOpenRequest? = null,
        startPositionOverrideMs: Long? = null,
        recommendationOrigin: RecommendationPlaybackOrigin? = null,
        oneOff: Boolean = false,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ) {
        val resolvedPlayback = repository.playback(entry.id, program,
            expectedSnapshot = expectedSnapshot ?: capturePlaybackSourceSnapshot(entry)).let { playback ->
            playback.copy(
                parentSeriesMediaId = playback.parentSeriesMediaId ?: entry
                    .takeIf { it.type == ContentType.EPISODE }
                    ?.metadata
                    ?.get("series_id")
                    ?.takeIf(String::isNotBlank),
                subtitleIdentity = entry.subtitleMediaIdentity(),
                recommendationOrigin = recommendationOrigin,
            )
        }
        val resolved = if (oneOff) resolvedPlayback.asOneOff() else resolvedPlayback
        val base = startPositionOverrideMs
            ?.let { resolved.copy(startPositionMs = it.coerceAtLeast(0L)) }
            ?: resolved
        if (!isActivePlaybackOpenRequest(request)) return
        if (!entry.isLive) {
            openPlayer(base, cancelPendingOpenJob = false)
            return
        }
        val immediate = base.copy(
            channelList = listOf(entry),
            selectedChannelIndex = 0,
            playbackAttempt = SystemClock.elapsedRealtime(),
            playbackAttemptStartedAt = System.currentTimeMillis(),
        )
        openPlayer(immediate, cancelPendingOpenJob = false)
        if (immediate.catchup != null) {
            // Catch-up does not zap; Go live finds the lineup when it tunes the channel.
            loadCatchupNextProgram(entry, immediate)
            return
        }
        val channels = bestEffort { liveChannelLineup(entry) } ?: return
        _state.value.currentPlayback
            ?.withEnrichedLiveLineup(immediate, entry, channels)
            ?.let { enriched -> _state.value = _state.value.copy(currentPlayback = enriched) }
    }

    private fun openPlayer(
        spec: PlaybackSpec,
        navigate: Boolean = true,
        cancelPendingOpenJob: Boolean = true,
        cancelPendingNextEpisodeJob: Boolean = true,
        requestedElapsedMs: Long = 0L,
        nextEpisodeHandoff: Boolean = false,
    ) {
        if (cancelPendingNextEpisodeJob) cancelPendingNextEpisodePlayback()
        if (cancelPendingOpenJob) cancelPendingPlaybackOpens() else invalidatePendingPlaybackOpenRequests()
        invalidatePendingPlaybackRetries()
        pendingChannelSwitchSpec = null
        if (navigate && repository.settings.settings.value.useExternalPlayer && launchExternalPlayer(app, spec)) {
            app.container.cancelStreamRedirectPrewarm()
            showMessage("Stream handed to external player")
            return
        }
        cancelRouteLoad()
        val playbackBoundary = personalizationUiBoundary
        val openedAt = SystemClock.elapsedRealtime()
        // The wait the viewer sees starts at their request (OK on Play), not after it resolved.
        // A spec copied from the current playback (retry, other copy) must not keep its old stamp.
        val requestedAt = requestedElapsedMs.takeIf { it in 1L..openedAt }
            ?: pendingPlaybackRequestedElapsedMs.takeIf { it > 0L && openedAt - it in 0L..PLAYBACK_REQUEST_STAMP_MAX_AGE_MS }
            ?: openedAt
        pendingPlaybackRequestedElapsedMs = 0L
        val attempted = spec.copy(
            requestedElapsedMs = requestedAt,
            nextEpisodeHandoff = nextEpisodeHandoff,
            playbackAttempt = spec.playbackAttempt.takeIf { it != 0L } ?: SystemClock.elapsedRealtime(),
            playbackAttemptStartedAt = spec.playbackAttemptStartedAt.takeIf { it > 0L }
                ?: System.currentTimeMillis(),
            progressAccountNamespace = playbackBoundary.namespace,
            progressAccountEpoch = playbackBoundary.epoch,
            skipFillerEpisodes = spec.parentSeriesMediaId?.let { seriesId ->
                seriesFillerSkips.enabled(playbackBoundary.namespace, seriesId)
            } == true,
        )
        PlaybackRuntime.set(attempted)
        PlaybackTiming.mark { "player spec published live=${attempted.isLive}" }
        app.container.cancelStreamRedirectPrewarm()
        if (prewarmsRedirectAtOpen(attempted.toMediaItem().playsAsHls(), PlaybackRuntime.hasPendingLivePreview())) {
            // Resolve an HLS redirect while the Player route, service and controller start.
            app.container.streamRedirectPrewarmer.prewarm(attempted)
        }
        playbackController.start(attempted, repository.settings.settings.value.bufferProfile)
        val priorState = _state.value
        val previousChannel = previousLiveChannelFor(priorState.currentPlayback, attempted, priorState.previousLiveChannel)
        val sameSubtitleMedia = priorState.onlineSubtitles.mediaId == attempted.mediaId
        val onlineSubtitles = if (sameSubtitleMedia) {
            priorState.onlineSubtitles
        } else {
            subtitleSearchJob?.cancel()
            quickSubtitleJob?.cancel()
            subtitleTranslationJob?.cancel()
            liveTranslationJob?.cancel()
            streamSubtitleSyncJob?.cancel()
            streamSubtitleSyncJob = null
            subtitleDownloadJob?.cancel()
            subtitleRestoreJob?.cancel()
            embeddedSubtitleFallbackAttempt = null
            subtitleOperationId++
            OnlineSubtitleUiState(
                mediaId = attempted.mediaId,
                query = attempted.subtitleIdentity?.title.orEmpty(),
                // A language picked for the last title is still the one this viewer reads.
                language = priorState.onlineSubtitles.language,
            )
        }
        _state.value = priorState.copy(
            currentPlayback = attempted,
            playerRating = PlayerRatingState(),
            previousLiveChannel = previousChannel,
            pendingChannelSwitch = null,
            onlineSubtitles = onlineSubtitles,
        )
        if (!sameSubtitleMedia || (onlineSubtitles.quickCandidates.isEmpty() && !onlineSubtitles.quickSearching)) {
            loadQuickSubtitles(attempted)
        }
        loadPlaybackSegmentsAfterOpen(attempted)
        loadPlaybackEpisodeQueueAfterOpen(attempted)
        if (attempted.isLive) {
            attempted.liveProviderId()?.let(::refreshConnectionLimit)
            attempted.channelList.firstOrNull { it.id == attempted.mediaId }?.let(::ensureLivePrograms)
        }
        attempted.interactionOrigin?.let {
            recommendationTelemetryDispatches.trySend(
                RecommendationTelemetryDispatch.Started(attempted, personalizationUiBoundary),
            )
        }
        if (!sameSubtitleMedia) {
            restoreOnlineSubtitle(attempted, personalizationUiBoundary)
        }
        if (navigate && _state.value.route != AppRoute.Player) navigate(AppRoute.Player)
    }

    /** Learns the account's stream limit once in a while; Multiview and Record depend on it. */
    private fun refreshConnectionLimit(providerId: Long) {
        val now = SystemClock.elapsedRealtime()
        if ((connectionLimitNextCheck[providerId] ?: Long.MIN_VALUE) > now) return
        connectionLimitNextCheck[providerId] = now + CONNECTION_LIMIT_RETRY_MS
        val boundary = personalizationUiBoundary
        viewModelScope.launch {
            val limit = repository.connectionLimit(providerId) ?: return@launch
            if (!isPersonalizationBoundaryCurrent(boundary)) return@launch
            connectionLimitNextCheck[providerId] = SystemClock.elapsedRealtime() + CONNECTION_LIMIT_REFRESH_MS
            val limits = _state.value.providerConnectionLimits
            if (limits[providerId] != limit) {
                _state.value = _state.value.copy(providerConnectionLimits = limits + (providerId to limit))
            }
        }
    }

    private fun loadPlaybackEpisodeQueueAfterOpen(playback: PlaybackSpec) {
        playbackEpisodeQueueJob?.cancel()
        playbackEpisodeQueueJob = null
        val seriesId = playback.parentSeriesMediaId ?: return
        val boundary = personalizationUiBoundary
        playbackEpisodeQueueJob = viewModelScope.launch {
            try {
                val cached = repository.cachedSeriesDetails(seriesId)
                val series = if (cached?.complete == true) cached.details else repository.seriesDetails(seriesId)
                if (series != null && isPersonalizationBoundaryCurrent(boundary)) {
                    _state.value = _state.value.applyPlaybackSeriesDetails(playback, series)
                    _state.value.currentPlayback?.let { prefetchNextEpisodeSubtitle(it, boundary) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Playback and its resume position remain usable even if the next-episode list is offline.
            }
        }
    }

    private fun loadPlaybackSegmentsAfterOpen(playback: PlaybackSpec) {
        playbackSegmentsJob?.cancel()
        playbackSegmentsJob = null
        val episode = playback.episodeQueue.getOrNull(playback.selectedEpisodeIndex)
            ?.takeIf { it.id == playback.mediaId }
            ?: return
        if (playback.segments.isNotEmpty()) return
        val job = viewModelScope.launch {
            val segments = try {
                repository.mediaSegments(episode.id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            if (segments.isEmpty()) return@launch
            val current = _state.value.currentPlayback
                ?.takeIf {
                    it.mediaId == playback.mediaId &&
                        it.playbackAttempt == playback.playbackAttempt &&
                        it.segments.isEmpty()
                }
                ?: return@launch
            val enriched = current.copy(segments = segments)
            _state.value = _state.value.copy(currentPlayback = enriched)
        }
        playbackSegmentsJob = job
        job.invokeOnCompletion {
            if (playbackSegmentsJob === job) playbackSegmentsJob = null
        }
    }

    private fun restoreOnlineSubtitle(
        playback: PlaybackSpec,
        boundary: PersonalizationBoundary,
        embeddedFallback: AutomaticEpisodeSubtitleRequest? = null,
    ) {
        val mediaId = playback.mediaId
        subtitleRestoreJob?.cancel()
        val operationId = ++subtitleOperationId
        fun currentOperation(): Boolean = _state.value.currentPlayback?.mediaId == mediaId &&
            subtitleOperationId == operationId && isPersonalizationBoundaryCurrent(boundary)
        val job = viewModelScope.launch {
            try {
                if (!playback.isOneOff && !playback.isLive) {
                    // A version the viewer has not set up starts from their subtitles on another one.
                    subtitleRepository.followOtherVersions(mediaId, playback.parentSeriesMediaId, boundary.namespace)
                    if (!currentOperation()) return@launch
                }
                val preference = subtitleRepository.preference(mediaId, boundary.namespace)
                val automaticRequest = if (playback.isOneOff || playback.isLive) null else {
                    embeddedFallback ?: subtitleRepository.automaticEpisodeRequest(
                        mediaId, playback.parentSeriesMediaId, playback.subtitleIdentity, boundary.namespace,
                    )
                }
                if (preference?.kind != dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind.OPEN_SUBTITLES &&
                    automaticRequest == null
                ) return@launch
                _state.value = _state.value.copy(
                    onlineSubtitles = _state.value.onlineSubtitles.copy(loading = true, error = null),
                )
                val artifact = if (automaticRequest != null) {
                    subtitleRepository.prepareAutomaticEpisodeSubtitle(automaticRequest)
                } else {
                    subtitleRepository.selectedArtifact(mediaId, boundary.namespace)
                }
                if (!currentOperation()) return@launch
                if (artifact == null) {
                    _state.value = _state.value.copy(
                        onlineSubtitles = _state.value.onlineSubtitles.copy(
                            loading = false,
                            error = if (automaticRequest != null) "No matching subtitle found for this episode. Try Online search." else null,
                        ),
                    )
                    return@launch
                }
                val parsed = withContext(Dispatchers.Default) { Media3SubtitleParser.parse(artifact) }
                if (!currentOperation()) return@launch
                if (automaticRequest != null) {
                    // Complete the small preference write in the same main-thread turn as the
                    // availability check; a newly discovered embedded track must not race it.
                    val selected = subtitleRepository.selectAutomaticEpisodeSubtitle(automaticRequest, artifact)
                    if (!currentOperation()) return@launch
                    if (selected == null) {
                        _state.value = _state.value.copy(
                            onlineSubtitles = _state.value.onlineSubtitles.copy(loading = false),
                        )
                        return@launch
                    }
                    scheduleSubtitlePreferenceSync(mediaId, boundary)
                }
                val followed = automaticRequest == null &&
                    subtitleRepository.preference(mediaId, boundary.namespace)?.isVersionCopy() == true
                _state.value = _state.value.copy(
                    onlineSubtitles = _state.value.onlineSubtitles.copy(
                        activeResultId = artifact.resultId,
                        activeArtifact = artifact,
                        parsedSubtitle = parsed,
                        delayMs = artifact.delayMs,
                        timingFromOtherVersion = followed && artifact.delayMs != 0L,
                        loading = false,
                        error = null,
                        streamTimingSync = null,
                    ),
                )
                if (followed) Log.i("OpenIPTV/Subtitles", "event=subtitle_followed_version delay_ms=${artifact.delayMs}")
                startStreamSubtitleSync(automatic = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!currentOperation()) return@launch
                _state.value = _state.value.copy(
                    onlineSubtitles = _state.value.onlineSubtitles.copy(
                        loading = false,
                        error = userFacingErrorMessage(error, "Unable to load subtitles. Try Online search."),
                    ),
                )
            }
        }
        subtitleRestoreJob = job
        job.invokeOnCompletion { error ->
            if (subtitleRestoreJob === job) subtitleRestoreJob = null
            if (error == null && currentOperation()) {
                _state.value.currentPlayback?.let { prefetchNextEpisodeSubtitle(it, boundary) }
            }
        }
    }

    fun updateEmbeddedSubtitleTracks(
        mediaId: String,
        playbackAttempt: Long,
        tracksReady: Boolean,
        candidates: List<SubtitleTrackDescriptor>,
        expectedBoundary: PersonalizationBoundary,
    ) {
        if (!tracksReady || !isPersonalizationBoundaryCurrent(expectedBoundary)) return
        val playback = _state.value.currentPlayback?.takeIf {
            it.mediaId == mediaId && it.playbackAttempt == playbackAttempt && !it.isLive && !it.isOneOff
        } ?: return
        if (resumeLiveTranslation(playback, candidates, expectedBoundary)) return
        val prior = embeddedSubtitleFallbackAttempt?.takeIf {
            it.first == playbackAttempt && it.second.mediaId == mediaId && it.second.namespace == expectedBoundary.namespace
        }?.second
        if (prior != null) {
            val available = preferredSubtitleTrackIndex(prior.policy.language, candidates)?.let(candidates::get)
            if (available != null) {
                // A late track announcement can still avoid the download while it is pending.
                // Selection stays with the normal player preference flow, including remote Off.
                if (subtitleRestoreJob?.isActive == true) {
                    subtitleRestoreJob?.cancel()
                    subtitleOperationId++
                    _state.value = _state.value.copy(
                        onlineSubtitles = _state.value.onlineSubtitles.copy(loading = false, error = null),
                    )
                }
                return
            }
        }
        if (subtitleRestoreJob?.isActive == true || subtitleDownloadJob?.isActive == true) return
        val request = runCatching {
            subtitleRepository.automaticEpisodeRequest(
                mediaId, playback.parentSeriesMediaId, playback.subtitleIdentity, expectedBoundary.namespace,
                allowEmbeddedFallback = true,
            )
        }.getOrNull() ?: return
        if (!needsEmbeddedSubtitleFallback(request, tracksReady, candidates)) return
        val attempt = playbackAttempt to request
        if (embeddedSubtitleFallbackAttempt == attempt) return
        embeddedSubtitleFallbackAttempt = attempt
        restoreOnlineSubtitle(playback, expectedBoundary, embeddedFallback = request)
    }

    /**
     * Prepares the next episode's subtitle from the viewer's series choice once they have really
     * been watching this one: the right file, checked against a verified English one, or a
     * translation of that English file (see [NextEpisodeSubtitlePlan]). Uses only OpenSubtitles
     * and the catalog, never a provider stream. Every failure is silent; opening the next episode
     * then looks for its subtitle as before.
     */
    private fun prefetchNextEpisodeSubtitle(playback: PlaybackSpec, boundary: PersonalizationBoundary) {
        if (!isPersonalizationBoundaryCurrent(boundary) || subtitleRestoreJob?.isActive == true ||
            subtitleDownloadJob?.isActive == true
        ) return
        val demand = episodeSubtitleDemand?.takeIf {
            it.mediaId == playback.mediaId && it.playbackAttempt == playback.playbackAttempt
        } ?: return
        val next = playback.nextEpisodeSubtitle() ?: return
        val request = runCatching {
            subtitleRepository.automaticEpisodeRequest(
                next.mediaId, playback.parentSeriesMediaId, next.identity, boundary.namespace,
            )
        }.getOrNull() ?: return
        val attemptKey = request.preparationKey
        if (attemptKey in nextEpisodeSubtitleAttempts) return
        if (SystemClock.elapsedRealtime() < nextEpisodeTranslationPausedUntil) return
        val nextEpisodeName = playback.episodeQueue.firstOrNull { it.id == request.mediaId }?.name.orEmpty()
        nextEpisodeSubtitleAttempts += attemptKey
        val decided = when (
            val decision = nextEpisodeSubtitleDecision(
                request, listOf(playback.seriesTitle, nextEpisodeName), demand.audioLanguage,
            )
        ) {
            is NextEpisodeSubtitleDecision.Skip -> {
                Log.i("OpenIPTV/Subtitles", "event=next_episode_subtitle_skipped reason=${decision.reason}")
                return
            }
            is NextEpisodeSubtitleDecision.Prepare -> decision.plan
        }
        val job = viewModelScope.launch {
            try {
                val (configured, translatable) = withContext(Dispatchers.IO) {
                    subtitleRepository.configuration().configured to
                        repository.subtitleTranslationAvailable(request.mediaId, boundary.namespace)
                }
                if (!configured || !isPersonalizationBoundaryCurrent(boundary)) return@launch
                val plan = decided.copy(translationAvailable = translatable)
                when (val outcome = subtitleRepository.prepareNextEpisodeSubtitle(request, plan)) {
                    is PreparedEpisodeSubtitle.Ready -> Log.i(
                        "OpenIPTV/Subtitles",
                        "event=next_episode_subtitle_prepared target=${plan.targetLanguage} " +
                            "kind=${if (outcome.translated) "translation" else "provider_file"} reused=${outcome.reused}",
                    )
                    is PreparedEpisodeSubtitle.Skipped -> Log.i(
                        "OpenIPTV/Subtitles", "event=next_episode_subtitle_skipped reason=${outcome.reason}",
                    )
                }
            } catch (error: CancellationException) {
                // Interrupted, not decided: a later look at this episode may try again.
                nextEpisodeSubtitleAttempts -= attemptKey
                throw error
            } catch (error: Exception) {
                if (error.isSubtitleTranslationLimit()) {
                    nextEpisodeTranslationPausedUntil = SystemClock.elapsedRealtime() + NEXT_EPISODE_TRANSLATION_LIMIT_PAUSE_MS
                }
                Log.w("OpenIPTV/Subtitles", "event=next_episode_subtitle_failed error=${error.javaClass.simpleName}")
            }
        }
        nextEpisodeSubtitleJobs[attemptKey] = job
        job.invokeOnCompletion { if (nextEpisodeSubtitleJobs[attemptKey] === job) nextEpisodeSubtitleJobs.remove(attemptKey) }
    }

    /**
     * The player calls this once the viewer has really been watching [mediaId] (see
     * [nextEpisodeSubtitleDemandReached]). [audioLanguage] is the playing audio track's language,
     * when the stream names one.
     */
    fun noteEpisodeSubtitleDemand(
        mediaId: String,
        playbackAttempt: Long,
        audioLanguage: String?,
        expectedBoundary: PersonalizationBoundary,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        val playback = _state.value.currentPlayback?.takeIf {
            it.mediaId == mediaId && it.playbackAttempt == playbackAttempt && !it.isLive && !it.isOneOff
        } ?: return
        episodeSubtitleDemand = EpisodeSubtitleDemand(mediaId, playbackAttempt, audioLanguage)
        prefetchNextEpisodeSubtitle(playback, expectedBoundary)
    }

    private fun cancelNextEpisodeSubtitlePreparation() {
        nextEpisodeSubtitleJobs.values.toList().forEach(Job::cancel)
        nextEpisodeSubtitleJobs.clear()
        episodeSubtitleDemand = null
    }

    private suspend fun liveChannelLineup(entry: MediaEntry): List<MediaEntry> {
        // Opened from a Live TV list: zap through that list, one copy per channel.
        _state.value.liveTv.zapLineup(entry)?.let { lineup -> return lineup }
        val providerId = liveLineupProviderId(_state.value.selectedProviderId, entry)
        val library = _state.value.library
        withContext(Dispatchers.Default) { library.contextualLiveLineup(entry, providerId) }?.let { contextual -> return contextual }
        // Opened outside browse (search, Home, the guide): zap through the channel's own category,
        // which belongs to one country, not through the provider's first channels.
        val categoryLineup = entry.categoryRemoteId.takeIf(String::isNotBlank)?.let { categoryRemoteId ->
            bestEffort {
                repository.media(
                    ContentType.LIVE,
                    LibraryFilter(
                        providerId = entry.providerId,
                        categoryRemoteId = categoryRemoteId,
                        sortMode = SortMode.PROVIDER_ORDER,
                    ),
                    LIVE_LIBRARY_ITEM_LIMIT,
                    includeLocked = lockedContentVisible(),
                ).visibleItems()
            }
        }.orEmpty()
        val lineup = categoryLineup.takeIf { channels -> channels.any { it.id != entry.id } } ?: repository
            .media(
                ContentType.LIVE,
                LibraryFilter(providerId = providerId, sortMode = SortMode.PROVIDER_ORDER),
                LIVE_LIBRARY_ITEM_LIMIT,
                includeLocked = lockedContentVisible(),
            )
            .visibleItems()
        val prefixes = _state.value.library.categories.associate { (it.providerId to it.remoteId) to it.prefix }
        return liveZapOrder(lineup, entry) { channel ->
            prefixes[channel.providerId to channel.categoryRemoteId]?.takeIf(String::isNotBlank)
                ?: "category:${channel.categoryRemoteId}"
        }
    }

    private fun enrichedChannelSwitchBase(current: PlaybackSpec): PlaybackSpec {
        if (!current.isLive || current.channelList.size > 1) return current
        val entry = current.channelList.firstOrNull { it.id == current.mediaId } ?: return current
        val providerId = liveLineupProviderId(_state.value.selectedProviderId, entry)
        val channels = _state.value.liveTv.zapLineup(entry)
            ?: _state.value.library.contextualLiveLineup(entry, providerId)
            ?: return current
        return current.withLiveLineup(entry, channels)
    }

    private fun startLineupChannelSwitch(current: PlaybackSpec, direction: Int) {
        cancelPendingPlaybackRetries()
        channelSwitchJob?.cancel()
        val request = ChannelSwitchRequest(
            ++channelSwitchRequestId,
            current.mediaId,
            capturePersonalizationBoundary(),
        )
        channelSwitchJob = viewModelScope.launch {
            try {
                val entry = current.channelList.firstOrNull { it.id == current.mediaId }
                    ?: repository.media(current.mediaId)
                    ?: return@launch
                val base = current.withLiveLineup(entry, liveChannelLineup(entry))
                val target = base.channelSwitchTarget(direction, ::isKnownOffAir) ?: return@launch
                if (!isActiveChannelSwitch(request)) return@launch
                val pending = base.withPendingChannelSwitchTarget(target)
                pendingChannelSwitchSpec = pending
                val returnTo = current.zapReturnChannelFor(target.entry, livePlayedHere(current))
                guarded(target.entry) {
                    try {
                        showPendingChannelSwitch(target.entry)
                        val spec = repository.playback(target.entry.id)
                            .copy(
                                channelList = pending.channelList,
                                selectedChannelIndex = target.index,
                                playbackAttempt = SystemClock.elapsedRealtime(),
                                playbackAttemptStartedAt = System.currentTimeMillis(),
                                recommendationOrigin = null,
                                zapReturnChannel = returnTo,
                            )
                            .inheritOneOffPolicy(current)
                        if (!isActiveChannelSwitch(request)) return@guarded
                        openPlayer(spec, navigate = false)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (isActiveChannelSwitch(request)) {
                            clearPendingChannelSwitch()
                            showMessage(userFacingErrorMessage(error, "Unable to switch channels"))
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isActiveChannelSwitch(request)) {
                    clearPendingChannelSwitch()
                    showMessage(userFacingErrorMessage(error, "Unable to switch channels"))
                }
            }
        }
    }

    private fun startChannelSwitch(
        current: PlaybackSpec,
        target: MediaEntry,
        failureMessage: String,
        buildSpec: suspend () -> PlaybackSpec,
    ) {
        cancelPendingPlaybackRetries()
        channelSwitchJob?.cancel()
        val request = ChannelSwitchRequest(
            ++channelSwitchRequestId,
            current.mediaId,
            capturePersonalizationBoundary(),
        )
        channelSwitchJob = viewModelScope.launch {
            guarded(target) {
                try {
                    showPendingChannelSwitch(target)
                    val spec = buildSpec()
                    if (!isActiveChannelSwitch(request)) return@guarded
                    openPlayer(spec, navigate = false)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (isActiveChannelSwitch(request)) {
                        clearPendingChannelSwitch()
                        showMessage(userFacingErrorMessage(error, failureMessage))
                    }
                }
            }
        }
    }

    private fun showPendingChannelSwitch(target: MediaEntry) {
        if (_state.value.pendingChannelSwitch?.id != target.id) {
            _state.value = _state.value.copy(pendingChannelSwitch = target)
        }
        ensureLivePrograms(target)
    }

    /**
     * Fetches Now/Next for a tuned channel that no screen has loaded, without holding up the tune.
     * Guide reads are coalesced in the repository, so a zap back and forth asks once.
     */
    private fun ensureLivePrograms(entry: MediaEntry) {
        if (!entry.isLive) return
        val now = System.currentTimeMillis()
        if (_state.value.liveProgramsFor(entry.id).any { it.endAt > now }) return
        if (!livePlayerProgramRequests.add(entry.id)) return
        val boundary = personalizationUiBoundary
        viewModelScope.launch {
            try {
                val programs = bestEffort {
                    repository.programs(entry, now - LIVE_PLAYER_PROGRAM_LOOKBACK_MS, now + LIVE_PLAYER_PROGRAM_LOOKAHEAD_MS)
                }.orEmpty()
                if (programs.isNotEmpty() && isPersonalizationBoundaryCurrent(boundary)) {
                    _state.value = _state.value.copy(
                        livePlayerPrograms = _state.value.livePlayerPrograms.withLivePlayerPrograms(entry.id, programs),
                    )
                }
            } finally {
                livePlayerProgramRequests.remove(entry.id)
            }
        }
    }

    private fun clearPendingChannelSwitch() {
        pendingChannelSwitchSpec = null
        if (_state.value.pendingChannelSwitch != null) {
            _state.value = _state.value.copy(pendingChannelSwitch = null)
        }
    }

    /** Known to be off air: marked by the catalog or seen serving the placeholder clip here. */
    private fun isKnownOffAir(entry: MediaEntry): Boolean = LiveOffAirMarks.shared.overlay(entry).isLiveOffAir()

    private fun isActiveChannelSwitch(request: ChannelSwitchRequest): Boolean =
        request.id == channelSwitchRequestId &&
            request.personalizationBoundary?.let(::isPersonalizationBoundaryCurrent) != false &&
            _state.value.matchesChannelSwitch(request)

    private fun nextPlaybackOpenRequest(mediaId: String): PlaybackOpenRequest =
        PlaybackOpenRequest(++playbackOpenRequestId, mediaId, capturePersonalizationBoundary())

    private fun nextPlaybackRetryRequest(spec: PlaybackSpec): PlaybackRetryRequest =
        PlaybackRetryRequest(
            ++playbackRetryRequestId,
            spec.mediaId,
            spec.playbackAttempt,
            capturePersonalizationBoundary(),
        )

    private fun nextMultiViewOpenRequest(): MultiViewOpenRequest =
        MultiViewOpenRequest(++multiViewOpenRequestId, capturePersonalizationBoundary())

    private fun nextProviderEditorSaveRequest(providerId: Long?): ProviderEditorSaveRequest =
        ProviderEditorSaveRequest(++providerSaveRequestId, providerId)

    private fun launchPlaybackOpen(mediaId: String, block: suspend (PlaybackOpenRequest) -> Unit) {
        PlaybackTiming.mark { "open requested" }
        // The provider allows one connection per account: playback always wins over a header read.
        stopVersionHeaderReads()
        cancelPendingNextEpisodePlayback()
        cancelPendingPlaybackRetries()
        playbackOpenJob?.cancel()
        playbackOpenJob = null
        val request = nextPlaybackOpenRequest(mediaId)
        val requestedAt = SystemClock.elapsedRealtime()
        pendingPlaybackRequestedElapsedMs = requestedAt
        val job = viewModelScope.launch { block(request) }
        playbackOpenJob = job
        PlaybackActivity.trackPreparation(job)
        job.invokeOnCompletion {
            if (playbackOpenJob === job) playbackOpenJob = null
            if (pendingPlaybackRequestedElapsedMs == requestedAt) pendingPlaybackRequestedElapsedMs = 0L
        }
    }

    private fun isActivePlaybackOpenRequest(request: PlaybackOpenRequest?): Boolean =
        request == null || (
            request.isCurrent(playbackOpenRequestId) &&
                request.personalizationBoundary?.let(::isPersonalizationBoundaryCurrent) != false
            )

    private fun isActivePlaybackRetry(request: PlaybackRetryRequest): Boolean =
        request.id == playbackRetryRequestId &&
            request.personalizationBoundary?.let(::isPersonalizationBoundaryCurrent) != false &&
            _state.value.matchesPlaybackRetry(request)

    private fun isActiveMultiViewOpenRequest(request: MultiViewOpenRequest): Boolean =
        request.isCurrent(multiViewOpenRequestId) &&
            request.personalizationBoundary?.let(::isPersonalizationBoundaryCurrent) != false

    private fun isActiveProviderEditorSaveRequest(request: ProviderEditorSaveRequest): Boolean =
        request.id == providerSaveRequestId && _state.value.isProviderEditorSaveActive(request)

    private fun isActiveNextEpisodeRequest(request: NextEpisodePlaybackRequest): Boolean =
        _state.value.matchesNextEpisodePlaybackRequest(
            request, playbackOpenRequestId, personalizationUiBoundary,
        ) && isPersonalizationBoundaryCurrent(request.personalizationBoundary)

    private fun cancelPendingNextEpisodePlayback() {
        nextEpisodePlaybackJob?.cancel()
        nextEpisodePlaybackJob = null
    }

    private fun cancelPendingPlaybackOpens() {
        playbackOpenJob?.cancel()
        playbackOpenJob = null
        invalidatePendingPlaybackOpenRequests()
    }

    private fun cancelPendingPlaybackRetries() {
        playbackRetryJob?.cancel()
        playbackRetryJob = null
        playbackRetryRequest = null
        invalidatePendingPlaybackRetries()
    }

    private fun cancelPendingMultiViewOpens() {
        multiViewOpenJob?.cancel()
        multiViewOpenJob = null
        invalidatePendingMultiViewOpenRequests()
    }

    private fun cancelPendingProviderSave() {
        providerSaveJob?.cancel()
        providerSaveJob = null
        providerSaveCommitting = false
        invalidatePendingProviderSaveRequests()
    }

    private fun cancelPendingChannelSwitch() {
        channelSwitchJob?.cancel()
        channelSwitchJob = null
        clearPendingChannelSwitch()
        channelSwitchRequestId++
    }

    private fun invalidatePendingPlaybackOpenRequests() {
        playbackOpenRequestId++
    }

    private fun invalidatePendingPlaybackRetries() {
        playbackRetryRequestId++
    }

    private fun invalidatePendingMultiViewOpenRequests() {
        multiViewOpenRequestId++
    }

    private fun invalidatePendingProviderSaveRequests() {
        providerSaveRequestId++
    }

    private suspend fun guarded(
        entry: MediaEntry,
        expectedBoundary: PersonalizationBoundary = capturePersonalizationBoundary(),
        action: suspend () -> Unit,
    ) {
        if (!isPersonalizationBoundaryCurrent(expectedBoundary)) return
        val unlocked = parentalLeaseActive(SystemClock.elapsedRealtime(), unlockedUntilElapsedRealtime)
        _state.value = _state.value.copy(parentalUnlocked = unlocked)
        if (entry.locked && repository.settings.hasParentalPin() && !unlocked) {
            pendingLockedAction = {
                if (isPersonalizationBoundaryCurrent(expectedBoundary)) action()
            }
            openParentalPrompt()
        } else if (isPersonalizationBoundaryCurrent(expectedBoundary)) action()
    }

    private suspend fun newest(type: ContentType, providerId: Long?) =
        repository
            .media(type, LibraryFilter(providerId = providerId, sortMode = SortMode.NEWEST), 30, includeLocked = lockedContentVisible())
            .visibleItems()

    private suspend fun recent(type: ContentType, providerId: Long?) =
        repository
            .media(type, LibraryFilter(providerId = providerId, sortMode = SortMode.RECENTLY_WATCHED), 30, includeLocked = lockedContentVisible())
            .visibleItems()
            .filter { it.lastPlayedAt != null }

    private suspend fun favorites(
        type: ContentType,
        providerId: Long?,
        showUserHidden: Boolean = false,
    ) =
        repository
            .media(
                type,
                LibraryFilter(providerId = providerId, favoritesOnly = true, sortMode = SortMode.NAME_ASC),
                LIBRARY_FAVORITES_LIMIT,
                includeLocked = lockedContentVisible(),
            )
            .visibleItems(showUserHidden = showUserHidden)

    private fun lockedContentVisible(): Boolean {
        val settings = repository.settings.settings.value
        val unlocked = parentalLeaseActive(SystemClock.elapsedRealtime(), unlockedUntilElapsedRealtime)
        return !settings.adultContentHidden || unlocked
    }

    private fun List<MediaEntry>.visibleItems(showUserHidden: Boolean = false): List<MediaEntry> {
        val settings = repository.settings.settings.value
        val unlocked = parentalLeaseActive(SystemClock.elapsedRealtime(), unlockedUntilElapsedRealtime)
        return visibleItems(settings, unlocked, showUserHidden)
    }

    private fun List<MediaEntry>.visibleSearchResults(): List<MediaEntry> {
        val settings = repository.settings.settings.value
        val unlocked = parentalLeaseActive(SystemClock.elapsedRealtime(), unlockedUntilElapsedRealtime)
        return visibleSearchResults(settings, unlocked)
    }

    private fun updateRoute(route: AppRoute) {
        val previousRoute = _state.value.route
        PlaybackTiming.mark { "route ${previousRoute.timingLabel()} -> ${route.timingLabel()}" }
        if (previousRoute == AppRoute.Player && route != AppRoute.Player && _state.value.currentPlayback != null) {
            val closingGeneration = PlaybackRuntime.currentGeneration()
            app.container.cancelStreamRedirectPrewarm()
            playbackController.cancelStart()
            _state.value = _state.value.copy(currentPlayback = null)
            mainHandler.post {
                PlaybackRuntime.stopAndClearIfCurrent(closingGeneration)
                playbackController.closeIfCurrent(closingGeneration)
            }
        }
        if (previousRoute is AppRoute.Library && previousRoute != route) {
            rememberCurrentLibraryState()
            libraryJob?.cancel()
            libraryJob = null
        }
        if (previousRoute != route) cancelPendingProviderSave()
        // A match centre belongs to the screen it opened over; leaving that screen closes it.
        if (previousRoute != route) closeMatchCenter()
        // Keep a first-page refresh alive after a tab switch so its validated snapshot can
        // populate the cache. A pagination request belongs to its visible route and can stop.
        if (!route.supportsPersonalizedFeed() && personalizedFeedJobKey == null) {
            cancelPersonalizedFeedJob()
        }
        if (previousRoute == AppRoute.Search && route != AppRoute.Search) stopSearchPaging()
        if (route != AppRoute.Player) cancelPendingNextEpisodePlayback()
        cancelPendingPlaybackOpens()
        if (route != AppRoute.MultiView) cancelPendingMultiViewOpens()
        val current = _state.value
        val restoredLibrary = (route as? AppRoute.Library)?.let { libraryRoute ->
            libraryStateForRoute(current, libraryRoute)
        } ?: current.library
        _state.value = current.prepareDetailsRouteTransition(route).copy(
            canGoBack = backStack.size > 1,
            library = restoredLibrary,
        )
    }

    private fun libraryStateForRoute(current: AppUiState, route: AppRoute.Library): LibraryState {
        val providerId = current.selectedProviderId
        val cached = libraryStateCache[
            LibraryCacheKey(route.type, providerId, personalizationUiBoundary.epoch)
        ]
        if (cached != null) return cached
        val retained = current.library.takeIf { library ->
            library.type == route.type &&
                library.filter.providerId == providerId &&
                library.loadedRequest != null
        }
        if (retained != null) return retained
        val savedPrefix = savedLiveCategoryPrefix(providerId).takeIf { route.type == ContentType.LIVE }
        return LibraryState(
            type = route.type,
            filter = LibraryFilter(
                providerId = providerId,
                sortMode = repository.settings.settings.value.librarySort(route.type),
                categoryPrefix = savedPrefix?.value,
            ),
            categoryPrefix = savedPrefix,
        )
    }

    private fun handlePersonalizationBoundary(
        boundary: dev.mohamed.openiptv.data.PersonalizationBoundary,
    ) {
        if (boundary == personalizationUiBoundary) return
        personalizationUiBoundary = boundary
        stopVersionHeaderReads()
        versionHeaderReadsAttempted.clear()
        _state.value = _state.value.copy(versionTrackFacts = emptyMap())
        searchAssistance.changeOwner(boundary)
        routeLoadJob?.cancel()
        libraryJob?.cancel()
        personalizedFeedJob?.cancel()
        searchJob?.cancel()
        guideJob?.cancel()
        channelSwitchJob?.cancel()
        playbackOpenJob?.cancel()
        playbackSegmentsJob?.cancel()
        playbackEpisodeQueueJob?.cancel()
        nextEpisodePlaybackJob?.cancel()
        playbackRetryJob?.cancel()
        multiViewOpenJob?.cancel()
        providerSaveJob?.cancel()
        feedActionJob?.cancel()
        subtitleSearchJob?.cancel()
        quickSubtitleJob?.cancel()
        subtitleTranslationJob?.cancel()
        subtitleDownloadJob?.cancel()
        subtitleRestoreJob?.cancel()
        embeddedSubtitleFallbackAttempt = null
        cancelNextEpisodeSubtitlePreparation()
        parentalPromptJob?.cancel()
        personalizationActionJobs.toList().forEach { it.cancel() }
        personalizationActionJobs.clear()
        routeLoadJob = null
        libraryJob = null
        personalizedFeedJob = null
        personalizedFeedJobKey = null
        searchJob = null
        guideJob = null
        channelSwitchJob = null
        playbackOpenJob = null
        playbackSegmentsJob = null
        playbackEpisodeQueueJob = null
        nextEpisodePlaybackJob = null
        playbackRetryJob = null
        multiViewOpenJob = null
        providerSaveJob = null
        feedActionJob = null
        subtitleSearchJob = null
        subtitleDownloadJob = null
        subtitleRestoreJob = null
        parentalPromptJob = null
        channelSwitchRequestId += 1L
        playbackOpenRequestId += 1L
        playbackRetryRequestId += 1L
        multiViewOpenRequestId += 1L
        providerSaveRequestId += 1L
        searchRequestId += 1L
        pendingChannelSwitchSpec = null
        playbackRetryRequest = null
        pendingLockedAction = null
        app.container.cancelStreamRedirectPrewarm()
        playbackController.close()
        PlaybackRuntime.stopPlayer()
        PlaybackRuntime.clear()
        libraryStateCache.clear()
        personalizedFeedRefreshedAt.clear()
        routeSnapshotRefreshedAt.clear()
        pendingRouteInvalidations.clear()
        val currentRoute = _state.value.route
        val targetRoute = if (
            currentRoute is AppRoute.Details ||
            currentRoute is AppRoute.SearchEditions ||
            currentRoute == AppRoute.Player ||
            currentRoute == AppRoute.MultiView ||
            currentRoute is AppRoute.ProviderEditor
        ) {
            backStack.clear()
            backStack += AppRoute.Home
            AppRoute.Home
        } else {
            currentRoute
        }
        // Set with the reset so no frame pairs one viewer's content with another viewer's policy.
        _state.value = _state.value.resetForPersonalizationBoundary(targetRoute).copy(
            kidsViewer = repository.isKidsViewerNamespace(boundary.namespace),
            viewerPersonalizationNamespace = boundary.namespace,
        )
        viewModelScope.launch { loadProviders() }
        if (_state.value.initialized) launchRouteLoad(forceSearchRefresh = true)
    }

    private fun rememberCurrentLibraryState() {
        val current = _state.value
        val route = current.route as? AppRoute.Library ?: return
        val library = current.library
        if (library.type != route.type || library.loadedRequest == null) return
        val key = LibraryCacheKey(
            route.type,
            current.selectedProviderId,
            personalizationUiBoundary.epoch,
        )
        libraryStateCache[key] = library.copy(
            loading = false,
            loadingMore = false,
            error = null,
            loadMoreError = null,
        )
        while (libraryStateCache.size > MAX_LIBRARY_STATE_CACHE_ENTRIES) {
            val eldestKey = libraryStateCache.entries.firstOrNull()?.key ?: break
            libraryStateCache.remove(eldestKey)
        }
    }
    private fun showMessage(text: String) { _state.value = _state.value.copy(message = UiMessage(text = text)) }

    private fun showUndoMessage(text: String, restore: WatchProgressRestore) {
        _state.value = _state.value.copy(
            message = undoFeedMessage(text, restore),
        )
    }

    private fun rememberSelectedProvider(providerId: Long?) {
        if (repository.settings.settings.value.lastSelectedProviderId == providerId) return
        repository.settings.update { settings -> settings.copy(lastSelectedProviderId = providerId) }
    }

    private fun rememberStartupRoute(route: AppRoute) {
        val screen = route.toStartupScreen() ?: return
        if (repository.settings.settings.value.lastRootScreen == screen) return
        repository.settings.update { settings -> settings.copy(lastRootScreen = screen) }
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(application) as T
        }
    }
}

private fun PlaybackSpec.withEpisodeContext(
    episode: Episode,
    seriesName: String,
    queue: List<Episode>,
    index: Int,
    queueComplete: Boolean = false,
    artworkFallback: String,
    startPositionMs: Long = this.startPositionMs,
    identity: SubtitleMediaIdentity? = subtitleIdentity,
): PlaybackSpec = copy(
    mediaId = episode.id,
    title = episode.name,
    subtitle = "$seriesName · S${episode.seasonNumber} E${episode.episodeNumber}",
    seriesTitle = seriesName,
    artworkUri = episode.imageUrl.ifBlank { artworkFallback.ifBlank { artworkUri } },
    startPositionMs = startPositionMs,
    episodeQueue = queue,
    selectedEpisodeIndex = index,
    episodeQueueComplete = queueComplete,
    segments = episode.segments,
    parentSeriesMediaId = episode.seriesRemoteId
        .takeIf(String::isNotBlank)
        ?.let { seriesRemoteId -> stableMediaId(episode.providerId, ContentType.SERIES, seriesRemoteId) },
    subtitleIdentity = SubtitleMediaIdentity(
        title = identity?.title ?: parseProviderTitle(seriesName).canonicalTitle,
        year = identity?.year.validSubtitleYear(),
        seasonNumber = episode.seasonNumber.takeIf { it >= 0 },
        episodeNumber = episode.episodeNumber.takeIf { it >= 0 },
        type = SubtitleMediaType.EPISODE,
        imdbId = identity?.imdbId.orEmpty(),
        tmdbId = identity?.tmdbId,
        runtimeMs = episode.durationMs.validSubtitleRuntime(),
    ),
)

/** Where Continue watching starts instead of a next episode that Skip filler passes over. */
private data class FillerSkipStart(
    val series: MediaEntry,
    val queue: List<Episode>,
    val index: Int,
    val complete: Boolean,
)

/** NEXT resumes its own fresh checkpoint; only Play from start intentionally resets it. */
internal fun PlaybackSpec.withNextEpisodeContext(
    current: PlaybackSpec,
    episode: Episode,
    nextIndex: Int,
    seriesName: String,
): PlaybackSpec = withEpisodeContext(
    episode = episode,
    seriesName = seriesName,
    queue = current.episodeQueue,
    index = nextIndex,
    queueComplete = current.episodeQueueComplete,
    artworkFallback = current.artworkUri,
    identity = current.subtitleIdentity,
).copy(recommendationOrigin = null).inheritOneOffPolicy(current)

internal fun PlaybackSpec.withFeedEpisodeContext(
    item: FeedItem,
    startPositionMs: Long = this.startPositionMs,
): PlaybackSpec {
    val episode = requireNotNull(item.episode) { "Episode feed item requires episode context" }
    val series = item.parentSeries
    val queue = item.episodeQueue.ifEmpty { listOf(episode) }
    val index = queue.indexOfFirst { it.id == episode.id }.coerceAtLeast(0)
    val contextual = withEpisodeContext(
        episode = episode,
        seriesName = series?.name ?: item.media.name,
        queue = queue,
        index = index,
        artworkFallback = series?.logoUrl.orEmpty(),
        startPositionMs = startPositionMs,
        identity = series?.subtitleEpisodeIdentity(episode),
    )
    return series?.let { contextual.copy(parentSeriesMediaId = it.id) } ?: contextual
}

internal fun undoFeedMessage(text: String, restore: WatchProgressRestore): UiMessage =
    UiMessage(text = text, actionLabel = "Undo", actionToken = FeedUndoAction.WatchProgress(restore))

internal fun MediaEntry.subtitleEpisodeIdentity(episode: Episode): SubtitleMediaIdentity = SubtitleMediaIdentity(
    title = mediaPresentation().canonicalTitle,
    year = mediaPresentation().year.validSubtitleYear(),
    seasonNumber = episode.seasonNumber.takeIf { it >= 0 },
    episodeNumber = episode.episodeNumber.takeIf { it >= 0 },
    type = SubtitleMediaType.EPISODE,
    imdbId = subtitleMetadataValue("parent_imdb_id", "imdb_id", "imdb", "imdbId"),
    tmdbId = subtitleMetadataValue("parent_tmdb_id", "tmdb_id", "tmdb", "tmdbId").positiveLongOrNull(),
    runtimeMs = episode.durationMs.validSubtitleRuntime(),
)

internal fun MediaEntry.subtitleMediaIdentity(): SubtitleMediaIdentity? = when (type) {
    ContentType.MOVIE -> SubtitleMediaIdentity(
        title = mediaPresentation().canonicalTitle,
        year = mediaPresentation().year.validSubtitleYear(),
        type = SubtitleMediaType.MOVIE,
        imdbId = subtitleMetadataValue("imdb_id", "imdb", "imdbId"),
        tmdbId = subtitleMetadataValue("tmdb_id", "tmdb", "tmdbId").positiveLongOrNull(),
        runtimeMs = durationMs.validSubtitleRuntime(),
    )
    ContentType.EPISODE -> SubtitleMediaIdentity(
        title = parseProviderTitle(metadata["series_name"].orEmpty().ifBlank { name }).canonicalTitle,
        year = mediaPresentation().year.validSubtitleYear(),
        seasonNumber = metadata["season_number"]?.toIntOrNull()?.takeIf { it >= 0 },
        episodeNumber = metadata["episode_number"]?.toIntOrNull()?.takeIf { it >= 0 },
        type = SubtitleMediaType.EPISODE,
        imdbId = subtitleMetadataValue("parent_imdb_id", "imdb_id", "imdb", "imdbId"),
        tmdbId = subtitleMetadataValue("parent_tmdb_id", "tmdb_id", "tmdb", "tmdbId").positiveLongOrNull(),
        runtimeMs = durationMs.validSubtitleRuntime(),
    )
    ContentType.SERIES -> directSeriesEpisodeIdentity()
    ContentType.LIVE -> null
}

private fun MediaEntry.directSeriesEpisodeIdentity(): SubtitleMediaIdentity? {
    val match = DIRECT_EPISODE_PATTERN.find(name) ?: return null
    val title = name.removeRange(match.range).replace(Regex("[._-]+"), " ").trim()
    if (title.isBlank()) return null
    return SubtitleMediaIdentity(
        title = parseProviderTitle(title).canonicalTitle,
        year = mediaPresentation().year.validSubtitleYear(),
        seasonNumber = match.groupValues[1].toIntOrNull(),
        episodeNumber = match.groupValues[2].toIntOrNull(),
        type = SubtitleMediaType.EPISODE,
        imdbId = subtitleMetadataValue("parent_imdb_id", "imdb_id", "imdb", "imdbId"),
        tmdbId = subtitleMetadataValue("parent_tmdb_id", "tmdb_id", "tmdb", "tmdbId").positiveLongOrNull(),
        runtimeMs = durationMs.validSubtitleRuntime(),
    )
}

private fun MediaEntry.subtitleMetadataValue(vararg keys: String): String =
    keys.firstNotNullOfOrNull { key -> metadata[key]?.trim()?.takeIf(String::isNotBlank) }.orEmpty()

private fun Int?.validSubtitleYear(): Int? = this?.takeIf { it in 1870..2200 }
private fun Long?.validSubtitleRuntime(): Long? = this?.takeIf { it > 0L }
private fun String.positiveLongOrNull(): Long? = toLongOrNull()?.takeIf { it > 0L }

private val DIRECT_EPISODE_PATTERN = Regex("(?i)\\bS(\\d{1,3})[ ._-]*E(\\d{1,3})\\b")

private fun Int.floorMod(modulus: Int): Int = ((this % modulus) + modulus) % modulus
private fun ContentType.label(): String = when (this) {
    ContentType.LIVE -> "Live TV"
    ContentType.MOVIE -> "Movies"
    ContentType.SERIES -> "Series"
    ContentType.EPISODE -> "Episodes"
}
