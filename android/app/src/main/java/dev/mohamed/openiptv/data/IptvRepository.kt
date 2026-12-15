package dev.mohamed.openiptv.data

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountReauthenticationRequired
import dev.mohamed.openiptv.account.forManagedProvider
import dev.mohamed.openiptv.account.AuthException
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.domain.CatchupContext
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.exactWorkRootIds
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.episodeFillerSignature
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.VERSIONED_MEDIA_TYPES
import dev.mohamed.openiptv.domain.MEDIA3_HEADER_READ_SOURCE
import dev.mohamed.openiptv.domain.MeasuredAudioTrack
import dev.mohamed.openiptv.domain.MeasuredSubtitleTrack
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.compatibleExactMediaWorkSnapshot
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.KidsLivePolicy
import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveChannelPage
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.LiveRecommendations
import dev.mohamed.openiptv.domain.hasCatalogLiveKind
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaGenre
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballMatchDetails
import dev.mohamed.openiptv.domain.SportsEvent
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.compatiblePlaybackProgressSnapshots
import dev.mohamed.openiptv.domain.selectContinuationItems
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.ProviderValidation
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingPlaybackIntent
import dev.mohamed.openiptv.domain.RecordingStatus
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgressRestore
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.AccountSyncBatch
import dev.mohamed.openiptv.network.AccountSyncClient
import dev.mohamed.openiptv.network.AccountSyncMutationResult
import dev.mohamed.openiptv.network.AccountSyncTargetsUnavailableException
import dev.mohamed.openiptv.network.PersonalizationInteractionClient
import dev.mohamed.openiptv.network.PersonalizationInteractionProtocolException
import dev.mohamed.openiptv.network.ProviderRequestScope
import dev.mohamed.openiptv.network.WIRE_ITEM_ID
import dev.mohamed.openiptv.network.WIRE_DURATION_MS
import dev.mohamed.openiptv.network.WIRE_ENGAGED_MS
import dev.mohamed.openiptv.network.WIRE_FAILURE_CATEGORY
import dev.mohamed.openiptv.network.WIRE_FAILURE_CODE
import dev.mohamed.openiptv.network.WIRE_FAILURE_HTTP_STATUS
import dev.mohamed.openiptv.network.WIRE_OFFER_ID
import dev.mohamed.openiptv.network.WIRE_POSITION_MS
import dev.mohamed.openiptv.network.WIRE_ROW_INDEX
import dev.mohamed.openiptv.network.stablePersonalizationEventId
import dev.mohamed.openiptv.playback.DiscoveryPreviewPlaybackCache
import dev.mohamed.openiptv.playback.DiscoveryPreviewPlaybackCacheKey
import dev.mohamed.openiptv.playback.PlaybackActivity
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import dev.mohamed.openiptv.provider.AccountFavoriteSnapshot
import dev.mohamed.openiptv.provider.AccountProgressPage
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import dev.mohamed.openiptv.provider.NowNextAvailability
import dev.mohamed.openiptv.provider.ProviderClient
import dev.mohamed.openiptv.provider.ProviderException
import dev.mohamed.openiptv.provider.ProviderFactory
import dev.mohamed.openiptv.provider.RemoteCatalogProviderClient
import dev.mohamed.openiptv.provider.RemoteMediaPage
import dev.mohamed.openiptv.provider.PersonalizedFeedHttpCache
import dev.mohamed.openiptv.provider.StreamingProviderClient
import dev.mohamed.openiptv.recording.RecordingWorker
import dev.mohamed.openiptv.sync.EpisodeMetadataWarmupWorker
import dev.mohamed.openiptv.sync.ProviderSyncWorker
import dev.mohamed.openiptv.sync.SharedPreferencesEpisodeMetadataWarmupMarkers
import dev.mohamed.openiptv.sync.PersonalizationSyncWorker
import dev.mohamed.openiptv.sync.ProgressSyncWorker
import dev.mohamed.openiptv.sync.StreamObservationSyncWorker
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceStore
import dev.mohamed.openiptv.subtitle.SubtitleTranslation
import dev.mohamed.openiptv.subtitle.SubtitleTranslationErrorCode
import dev.mohamed.openiptv.subtitle.SubtitleTranslationException
import dev.mohamed.openiptv.subtitle.SubtitleTranslationRequest
import dev.mohamed.openiptv.subtitle.SubtitleTranslationService
import dev.mohamed.openiptv.subtitle.isAccountSyncable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class SearchSnapshot(val items: List<MediaEntry>, val isComplete: Boolean)

data class LibraryMediaPage(
    val items: List<MediaEntry>,
    val nextCursor: String?,
)

data class LibrarySnapshotPage(
    val categories: List<Category>,
    val media: LibraryMediaPage,
)

class LibrarySnapshotChangedException : RuntimeException("Catalog changed while loading the library")

class RecommendationSnapshotChangedException :
    RuntimeException("Recommendations changed while loading the next page")

data class RepositoryWarning(val message: String)

data class ProviderConfiguration(
    val profile: ProviderProfile,
    val secrets: ProviderSecrets,
    val credentialsUnavailable: Boolean = false,
)

private data class CatalogProviderDuplicateIdentity(
    val normalizedName: String,
    val normalizedServerUrl: String,
    val normalizedPlaylistUrl: String,
    val normalizedEpgUrl: String,
    val normalizedUserAgent: String,
    val normalizedMacAddress: String,
    val syncIntervalHours: Int,
    val secrets: ProviderSecrets,
)

/**
 * Returns only local provider IDs. Secret values participate in equality but never leave the data
 * layer, which lets presentation collapse true duplicate profiles without guessing account identity.
 */
internal fun canonicalCatalogProviderIds(
    configurations: List<ProviderConfiguration>,
): Map<Long, Long> {
    val canonicalIds = configurations.associate { configuration ->
        configuration.profile.id to configuration.profile.id
    }.toMutableMap()
    configurations
        .asSequence()
        .filter { configuration ->
            val profile = configuration.profile
            profile.enabled &&
                profile.type == ProviderType.CATALOG_SERVER &&
                profile.serverUrl.isNotBlank() &&
                !configuration.credentialsUnavailable
        }
        .groupBy { configuration ->
            val profile = configuration.profile
            CatalogProviderDuplicateIdentity(
                normalizedName = profile.name.trim().lowercase(),
                normalizedServerUrl = profile.serverUrl.trim().trimEnd('/'),
                normalizedPlaylistUrl = profile.playlistUrl.trim().trimEnd('/'),
                normalizedEpgUrl = profile.epgUrl.trim().trimEnd('/'),
                normalizedUserAgent = profile.userAgent.trim(),
                normalizedMacAddress = profile.macAddress.trim().lowercase(),
                syncIntervalHours = profile.syncIntervalHours,
                secrets = configuration.secrets,
            )
        }
        .values
        .filter { equivalentConfigurations -> equivalentConfigurations.size > 1 }
        .forEach { equivalentConfigurations ->
            val canonicalId = equivalentConfigurations.minOf { configuration -> configuration.profile.id }
            equivalentConfigurations.forEach { configuration ->
                canonicalIds[configuration.profile.id] = canonicalId
            }
        }
    return canonicalIds
}

data class ProviderSaveOutcome(
    val providerId: Long,
    val credentialFinalizationPending: Boolean,
    val backgroundWorkSchedulingFailed: Boolean,
)

data class ProviderDeleteOutcome(
    val providerRemoved: Boolean,
    val credentialCleanupPending: Boolean,
)

data class AccountPersonalizationMigrationResult(
    val eligible: Boolean,
    val progressQueued: Int,
    val interactionsQueued: Int,
    val favoritesQueued: Int,
    val snapshotCopied: Boolean,
)

data class AccountPersonalizationMigrationCounts(
    val eligibleProviders: Int = 0,
    val favorites: Int = 0,
    val progress: Int = 0,
    val watched: Int = 0,
    val interactions: Int = 0,
    val recommendationSnapshots: Int = 0,
) {
    val total: Int get() = favorites + progress + watched + interactions + recommendationSnapshots

    operator fun plus(other: AccountPersonalizationMigrationCounts) =
        AccountPersonalizationMigrationCounts(
            eligibleProviders = eligibleProviders + other.eligibleProviders,
            favorites = favorites + other.favorites,
            progress = progress + other.progress,
            watched = watched + other.watched,
            interactions = interactions + other.interactions,
            recommendationSnapshots = recommendationSnapshots + other.recommendationSnapshots,
        )
}

data class AccountSynchronizationStatus(
    val providerErrors: Int = 0,
    val queuedPersonalization: Int = 0,
    val queuedProgress: Int = 0,
    val quarantinedProgressFailures: Int = 0,
) {
    val needsAttention: Boolean get() = providerErrors > 0 || quarantinedProgressFailures > 0
    val queuedTotal: Int get() = queuedPersonalization + queuedProgress
}

private data class AccountReadAuthority(val boundary: PersonalizationBoundary, val generation: Long)

private data class PendingSearchMedia(
    val entry: MediaEntry,
    val authority: AccountReadAuthority,
    val configurationRevision: Long,
    val token: Long,
)

private data class RecentSearchMedia(
    val entry: MediaEntry,
    val authority: AccountReadAuthority,
    val configurationRevision: Long,
    val publishedAtElapsedMs: Long,
)

private data class ProviderMediaClientSnapshot(
    val entry: MediaEntry,
    val configurationRevision: Long,
    val client: ProviderClient,
    val accountBoundary: PersonalizationBoundary,
    val workIdentity: ExactMediaWorkIdentity?,
    val searchAuthority: AccountReadAuthority? = null,
)

private data class CatalogRead<T>(
    val providerId: Long,
    val items: List<T>,
    val catalogGeneration: Long?,
)

private data class AccountPersonalizationContext(
    val namespace: String,
    val epoch: Long,
)

data class PersonalizationBoundary(
    val namespace: String,
    val epoch: Long,
)

private data class LibraryCategoryRead(
    val items: List<Category>,
    val catalogGenerations: Map<Long, Long>,
)

private data class LibraryMediaRead(
    val items: List<MediaEntry>,
    val catalogGenerations: Map<Long, Long>,
)

private data class LibraryMediaPageRead(
    val page: LibraryMediaPage,
    val catalogGenerations: Map<Long, Long>,
)

internal fun Iterable<ProviderProfile>.enabledLibraryProviders(): List<ProviderProfile> =
    filter(ProviderProfile::enabled)

internal class PersonalizationSession(val id: String) {
    private val exposureTimes = mutableMapOf<String, Long>()
    private val searchSelectionTimes = mutableMapOf<String, Long>()
    private val favoriteTimes = mutableMapOf<String, Long>()
    private val detailsTimes = mutableMapOf<String, Long>()

    fun detailsAt(key: String, now: Long): Long = synchronized(detailsTimes) {
        detailsTimes.getOrPut(key) { now }
    }

    fun exposureAt(key: String, now: Long): Long = synchronized(exposureTimes) {
        exposureTimes.getOrPut(key) { now }
    }

    fun searchSelectionAt(key: String, now: Long): Long = synchronized(searchSelectionTimes) {
        searchSelectionTimes.getOrPut(key) { now }
    }

    fun favoriteAt(key: String, now: Long): Long = synchronized(favoriteTimes) {
        favoriteTimes.getOrPut(key) { now }
    }
}

internal fun personalizationExposureKey(deliveryId: String, itemId: String): String =
    "${deliveryId.length}:$deliveryId|${itemId.length}:$itemId"

internal fun FeedItem.personalizationInteractionContext(
    includeItemId: Boolean = false,
): Map<String, String> = buildMap {
    if (includeItemId) put(WIRE_ITEM_ID, serverInteractionItemId())
    offerId.takeIf(String::isNotBlank)?.let { put(WIRE_OFFER_ID, it) }
    rowIndex?.let { index ->
        require(index in 0..MAX_PERSONALIZATION_POSITION) {
            "Recommendation row index is outside the interaction contract"
        }
        put(WIRE_ROW_INDEX, index.toString())
    }
}

internal fun FeedItem.serverInteractionItemId(): String {
    val localPrefix = "${media.providerId}:"
    return id.removePrefix(localPrefix).also {
        require(it.isNotBlank()) { "Recommendation is missing its item id" }
    }
}

internal fun FeedItem.recommendationPlaybackOrigin(): RecommendationPlaybackOrigin? {
    if (canonicalWorkId.isBlank() || deliveryId.isBlank()) return null
    return RecommendationPlaybackOrigin(
        providerId = media.providerId,
        profileId = personalizationNamespace,
        itemId = serverInteractionItemId(),
        localMediaId = media.id,
        parentSeriesMediaId = parentSeries?.id,
        canonicalWorkId = canonicalWorkId,
        playableMediaId = media.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
            ?.takeIf(String::isNotBlank),
        offerId = offerId.takeIf(String::isNotBlank),
        deliveryId = deliveryId,
        snapshotId = snapshotId.takeIf(String::isNotBlank),
        feedRevision = feedRevision.takeIf(String::isNotBlank),
        algorithmVersion = algorithmVersion.takeIf(String::isNotBlank),
        sectionId = sectionId.takeIf(String::isNotBlank),
        rowIndex = rowIndex,
        rank = rank,
    )
}

private fun RecommendationPlaybackOrigin.personalizationInteractionContext(): Map<String, String> = buildMap {
    itemId.takeIf(String::isNotBlank)?.let { put(WIRE_ITEM_ID, it) }
    offerId?.takeIf(String::isNotBlank)?.let { put(WIRE_OFFER_ID, it) }
    rowIndex?.let { index ->
        require(index in 0..MAX_PERSONALIZATION_POSITION) {
            "Recommendation row index is outside the interaction contract"
        }
        put(WIRE_ROW_INDEX, index.toString())
    }
}

internal fun recommendationFavoriteEvent(
    installationId: String,
    sessionId: String,
    origin: RecommendationPlaybackOrigin,
    occurredAt: Long,
): PersonalizationInteractionEvent = origin.personalizationEvent(
    installationId = installationId,
    sessionId = sessionId,
    eventId = stablePersonalizationEventId(
        "favorite",
        sessionId,
        origin.deliveryId,
        origin.itemId,
    ),
    type = PersonalizationInteractionType.FAVORITE,
    occurredAt = occurredAt,
    context = origin.personalizationInteractionContext(),
)

internal fun recommendationPlaybackStartEvent(
    installationId: String,
    sessionId: String,
    origin: RecommendationPlaybackOrigin,
    attemptKey: String,
    occurredAt: Long,
): PersonalizationInteractionEvent {
    require(attemptKey.isNotBlank()) { "Playback attempt key cannot be blank" }
    require(occurredAt > 0L) { "Playback start time must be positive" }
    return origin.personalizationEvent(
        installationId = installationId,
        sessionId = stablePersonalizationEventId("playback-session", sessionId, attemptKey),
        eventId = stablePersonalizationEventId(
            "playback-start",
            sessionId,
            origin.deliveryId,
            origin.itemId,
            attemptKey,
        ),
        type = PersonalizationInteractionType.PLAYBACK_START,
        occurredAt = occurredAt,
        context = origin.personalizationInteractionContext(),
    )
}

internal fun recommendationPlaybackEvent(
    installationId: String,
    sessionId: String,
    origin: RecommendationPlaybackOrigin,
    attemptKey: String,
    attemptStartedAt: Long,
    signal: RecommendationPlaybackSignal,
): PersonalizationInteractionEvent {
    require(attemptKey.isNotBlank()) { "Playback attempt key cannot be blank" }
    require(attemptStartedAt > 0L) { "Playback attempt start time must be positive" }
    val eventType: PersonalizationInteractionType
    val discriminator: String
    val context = origin.personalizationInteractionContext().toMutableMap()
    val eventOffsetMs: Long
    when (signal) {
        is RecommendationPlaybackSignal.QualifiedPlay -> {
            require(signal.engagedMs in 1L..MAX_PERSONALIZATION_ENGAGED_MS) {
                "Qualified play engagement is outside the interaction contract"
            }
            eventType = PersonalizationInteractionType.QUALIFIED_PLAY
            discriminator = "qualified"
            eventOffsetMs = signal.engagedMs
            context[WIRE_ENGAGED_MS] = signal.engagedMs.toString()
        }
        is RecommendationPlaybackSignal.Progress -> {
            require(signal.milestonePercent in setOf(25, 50, 75, 90)) {
                "Progress milestone is outside the interaction contract"
            }
            require(signal.durationMs in 1L..MAX_PERSONALIZATION_PLAYBACK_MS) {
                "Progress duration is outside the interaction contract"
            }
            require(signal.positionMs in 0L..signal.durationMs) {
                "Progress position is outside the interaction contract"
            }
            require(signal.engagedMs in 1L..MAX_PERSONALIZATION_ENGAGED_MS) {
                "Progress engagement is outside the interaction contract"
            }
            eventType = PersonalizationInteractionType.PROGRESS
            discriminator = "progress-${signal.milestonePercent}"
            eventOffsetMs = signal.engagedMs
            context[WIRE_POSITION_MS] = signal.positionMs.toString()
            context[WIRE_DURATION_MS] = signal.durationMs.toString()
            context[WIRE_ENGAGED_MS] = signal.engagedMs.toString()
        }
        is RecommendationPlaybackSignal.Engagement -> {
            require(signal.durationMs in 1L..MAX_PERSONALIZATION_PLAYBACK_MS)
            require(signal.positionMs in 0L..signal.durationMs)
            require(signal.engagedMs in 1L..MAX_PERSONALIZATION_ENGAGED_MS)
            eventType = PersonalizationInteractionType.PROGRESS
            discriminator = "engagement-${signal.engagedMs}"
            eventOffsetMs = signal.engagedMs
            context[WIRE_POSITION_MS] = signal.positionMs.toString()
            context[WIRE_DURATION_MS] = signal.durationMs.toString()
            context[WIRE_ENGAGED_MS] = signal.engagedMs.toString()
        }
        is RecommendationPlaybackSignal.Completion -> {
            require(signal.durationMs in 1L..MAX_PERSONALIZATION_PLAYBACK_MS) {
                "Completion duration is outside the interaction contract"
            }
            require(signal.positionMs in 0L..signal.durationMs) {
                "Completion position is outside the interaction contract"
            }
            require(signal.engagedMs in 0L..MAX_PERSONALIZATION_ENGAGED_MS) {
                "Completion engagement is outside the interaction contract"
            }
            eventType = PersonalizationInteractionType.COMPLETION
            discriminator = "completion"
            eventOffsetMs = signal.engagedMs
            context[WIRE_POSITION_MS] = signal.positionMs.toString()
            context[WIRE_DURATION_MS] = signal.durationMs.toString()
            context[WIRE_ENGAGED_MS] = signal.engagedMs.toString()
        }
        is RecommendationPlaybackSignal.Failure -> {
            require(signal.occurredAfterAttemptMs in 0L..MAX_PERSONALIZATION_ENGAGED_MS) {
                "Playback failure time is outside the interaction contract"
            }
            require(signal.failure.category.matches(SAFE_PERSONALIZATION_IDENTIFIER)) {
                "Playback failure category is outside the interaction contract"
            }
            require(signal.failure.code.matches(SAFE_PERSONALIZATION_IDENTIFIER)) {
                "Playback failure code is outside the interaction contract"
            }
            require(signal.failure.httpStatus == null || signal.failure.httpStatus in 100..599) {
                "Playback failure HTTP status is outside the interaction contract"
            }
            eventType = PersonalizationInteractionType.PLAYBACK_FAILURE
            discriminator = "failure"
            eventOffsetMs = signal.occurredAfterAttemptMs
            context[WIRE_FAILURE_CATEGORY] = signal.failure.category
            context[WIRE_FAILURE_CODE] = signal.failure.code
            signal.failure.httpStatus?.let { context[WIRE_FAILURE_HTTP_STATUS] = it.toString() }
        }
    }
    val occurredAt = attemptStartedAt.coerceAtMost(Long.MAX_VALUE - eventOffsetMs) + eventOffsetMs
    return origin.personalizationEvent(
        installationId = installationId,
        sessionId = stablePersonalizationEventId("playback-session", sessionId, attemptKey),
        eventId = stablePersonalizationEventId(
            discriminator,
            sessionId,
            origin.deliveryId,
            origin.itemId,
            attemptKey,
        ),
        type = eventType,
        occurredAt = occurredAt,
        context = context,
    )
}

private fun RecommendationPlaybackOrigin.personalizationEvent(
    installationId: String,
    sessionId: String,
    eventId: String,
    type: PersonalizationInteractionType,
    occurredAt: Long,
    context: Map<String, String>,
): PersonalizationInteractionEvent = PersonalizationInteractionEvent(
    scope = PersonalizationScope(providerId, profileId),
    eventId = eventId,
    installationId = installationId,
    sessionId = sessionId,
    canonicalWorkId = canonicalWorkId,
    playableMediaId = playableMediaId,
    deliveryId = deliveryId.takeIf(String::isNotBlank),
    snapshotId = snapshotId,
    feedRevision = feedRevision,
    algorithmVersion = algorithmVersion,
    sectionId = sectionId,
    rank = rank,
    type = type,
    occurredAt = occurredAt,
    context = context,
)

private const val MAX_PERSONALIZATION_POSITION = 1_000
private const val MAX_PERSONALIZATION_PLAYBACK_MS = 2_592_000_000L
private const val MAX_PERSONALIZATION_ENGAGED_MS = 604_800_000L
private val SAFE_PERSONALIZATION_IDENTIFIER = Regex("^[A-Za-z0-9][A-Za-z0-9._:~-]{0,63}$")

/** An older catalog answers a movie id with 400 ("media is not a series"); 404 and 405 predate the endpoint. */
private val MOVIE_VERSIONS_UNSUPPORTED_STATUSES = setOf(400, 404, 405)

/** Kids live discovery reads a few family categories in full rather than the first page. */
private const val KIDS_LIVE_SAMPLED_CATEGORIES = 6
/** Categories looked at to find two worth discovering, skipping loop and scenery categories. */
private const val LIVE_DISCOVERY_PROBES = 8

/** Returning to the app often (player, dialogs, sleep) re-checks Continue watching at most this often. */
private const val AIRING_EPISODES_SCHEDULE_INTERVAL_MS = 30 * 60_000L

/** One provider's part of a versions read: the ids in the catalog's order, or why it failed. */
private class VersionsProviderRead(val order: List<String> = emptyList(), val error: Exception? = null)

class IptvRepository(
    private val context: Context,
    val database: IptvDatabase,
    val vault: ProviderSecretStore,
    val settings: SettingsStore,
    val providerFactory: ProviderFactory,
    personalizationIdentity: PersonalizationIdentityStore? = null,
    private val personalizationHttp: HttpClient = HttpClient(context),
    private val accountCatalogAccess: () -> AccountCatalogAccess? = { null },
    private val providerUiReadTimeoutMs: Long = PROVIDER_UI_READ_TIMEOUT_MS,
    elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val workManager = WorkManager.getInstance(context)
    private val syncLocks = mutableMapOf<Long, Mutex>()
    private val syncLocksGuard = Any()
    /** Last `/v1/status` summary (source and catalog counts) per catalog server, this process. */
    private val catalogServerStatusSummaries = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val accountSyncLocks = mutableMapOf<PersonalizationScope, Mutex>()
    private val accountSyncLocksGuard = Any()
    private val accountPullSchedule = AccountPullSchedule(elapsedRealtimeMs)
    private val accountPullsAwaitingPlayback: MutableSet<PersonalizationScope> = ConcurrentHashMap.newKeySet()
    /** The last account progress snapshot imported in full, per scope (see syncAccountProgress). */
    private val accountProgressImports = context.getSharedPreferences("account_progress_imports", Context.MODE_PRIVATE)
    private val providerMutationLock = Mutex()
    private val historyWriteLock = Mutex()
    private val startupMaintenanceLock = Mutex()
    @Volatile
    private var startupMaintenanceCompleted = false
    private val episodeMetadataWarmupMarkers: EpisodeMetadataWarmupMarkers by lazy {
        SharedPreferencesEpisodeMetadataWarmupMarkers(context)
    }
    /** When [scheduleAiringEpisodesRevalidation] last enqueued a run, on the elapsed-realtime clock. */
    @Volatile
    private var airingEpisodesScheduledAt: Long? = null
    private val personalizationAccountLock = Any()
    private val movieVersionOrders = MovieVersionOrderMemory()
    // Odd while an owner/session switch is underway; even for a stable materialized owner.
    private val accountReadGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var personalizationAccount: AccountPersonalizationContext? = null
    private val subtitleTrackObservations = SubtitleTrackObservationStore(context)
    private val videoTrackObservations = VideoTrackObservationStore(context)
    private val subtitlePreferenceStore = SubtitlePreferenceStore(context)
    private val discoveryPreviewPlaybackCache = DiscoveryPreviewPlaybackCache()
    private val personalizationIdentityStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        personalizationIdentity ?: PersonalizationIdentityStore(context)
    }
    private val personalizationSession by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PersonalizationSession(
            id = personalizationIdentityStore.newSessionId(),
        )
    }
    private val guideRequestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deferredProgressReconcileLock = Any()
    private var deferredProgressReconcileJob: Job? = null
    /** [progressReplayBasis] at each owner's last complete replay, or when it was last left. */
    private val progressReconciledAtCatalog = mutableMapOf<String, String>()
    /** Provider saves and deletes in this process: they change whose copies count as owned. */
    private val providerContentChanges = java.util.concurrent.atomic.AtomicLong(0L)
    // Search admission is independent of the screen lifetime. Small transactions never take the
    // account monitor, so another writer cannot stop a newly displayed card opening or playing.
    private val searchMediaLock = Any()
    private val searchMediaSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private val pendingSearchMedia = linkedMapOf<String, PendingSearchMedia>()
    // Read grants outlive admission, but never serve frozen progress or queue another cache write.
    private val recentSearchMedia = linkedMapOf<String, RecentSearchMedia>()
    private val searchMediaToPersist = linkedSetOf<String>()
    private val searchPersistenceWakeups = Channel<Unit>(Channel.CONFLATED)
    private val searchPersistenceWorker = guideRequestScope.launch {
        for (ignored in searchPersistenceWakeups) persistPendingSearchMedia()
    }
    private val guideRequests = GuideRequestCoalescer<GuideRequestKey, List<Program>>(
        scope = guideRequestScope,
        successTtlMs = GUIDE_REQUEST_SUCCESS_TTL_MS,
        orphanGraceMs = GUIDE_REQUEST_ORPHAN_GRACE_MS,
        maxEntries = MAX_GUIDE_REQUEST_CACHE_ENTRIES,
    )
    private val nowNextAvailability = NowNextAvailability()
    // Only requests are shared. Completed feeds live in the account-scoped database, not
    // in a second in-memory cache which could bypass current progress/visibility filtering.
    private val recommendationRequests = GuideRequestCoalescer<RecommendationRequestKey, PersonalizedFeed?>(
        scope = guideRequestScope,
        successTtlMs = 0L,
        orphanGraceMs = 1_000L,
        maxEntries = 16,
    )
    private val invalidations = RepositoryInvalidationTracker()
    private val _providers = MutableStateFlow<List<ProviderProfile>>(emptyList())
    val providers: StateFlow<List<ProviderProfile>> = _providers
    /** Compatibility aggregate. New UI collectors should subscribe to the narrowest revision. */
    val revision: StateFlow<Long> = invalidations.aggregate
    val providerRevision: StateFlow<Long> = invalidations.providers
    val catalogRevision: StateFlow<Long> = invalidations.catalog
    val personalizationRevision: StateFlow<Long> = invalidations.personalization
    val recordingRevision: StateFlow<Long> = invalidations.recordings
    private val _personalizationBoundary = MutableStateFlow(
        PersonalizationBoundary(LEGACY_PERSONALIZATION_NAMESPACE, 0L),
    )
    val personalizationBoundary: StateFlow<PersonalizationBoundary> = _personalizationBoundary
    private val _warnings = MutableSharedFlow<RepositoryWarning>(extraBufferCapacity = 8)
    val warnings: SharedFlow<RepositoryWarning> = _warnings.asSharedFlow()

    internal fun activateAccountPersonalization(
        namespace: String,
        epoch: Long,
        seedFromLegacyIfNew: Boolean,
        recoverSchedules: Boolean = true,
    ) {
        require(namespace.isAccountPersonalizationNamespace() && epoch > 0L)
        var ownerChanged = false
        val previous = timedSynchronized(personalizationAccountLock, "IptvRepository.activateAccountPersonalization") synchronized@ {
            val prior = personalizationAccount
            val changed = prior?.let { it.namespace == namespace && it.epoch == epoch } != true ||
                database.activePersonalizationUserStateNamespace() != namespace
            withAccountReadTransition(changed) {
                // Replaying every watched work here held a viewer switch for tens of seconds.
                // The switch publishes now; the replay runs in short steps right after.
                ownerChanged = switchPersonalizationUserState(namespace, seedFromLegacyIfNew, deferProgressReconcile = true)
                personalizationAccount = AccountPersonalizationContext(namespace, epoch)
                if (prior?.let { it.namespace == namespace && it.epoch == epoch } != true) {
                    _personalizationBoundary.value = PersonalizationBoundary(
                        namespace,
                        maxOf(epoch, _personalizationBoundary.value.epoch + 1L),
                    )
                }
                // A routine account sync re-activates the viewer that is already active; that
                // must not present as a provider/catalog change and reload every route.
                publishOwnedProviderState(onlyIfProvidersChanged = !changed)
                prior
            }
        }
        if (previous?.namespace != null && previous.namespace != namespace) {
            workManager.cancelAllWorkByTag(PersonalizationSyncWorker.accountTag(previous.namespace))
            workManager.cancelAllWorkByTag(ProgressSyncWorker.accountTag(previous.namespace))
            workManager.cancelAllWorkByTag(StreamObservationSyncWorker.accountTag(previous.namespace))
            workManager.cancelAllWorkByTag(EpisodeMetadataWarmupWorker.accountTag(previous.namespace))
        }
        workManager.cancelAllWorkByTag(
            PersonalizationSyncWorker.accountTag(LEGACY_PERSONALIZATION_NAMESPACE),
        )
        workManager.cancelAllWorkByTag(
            PersonalizationSyncWorker.accountTag(DEFAULT_PERSONALIZATION_PROFILE_ID),
        )
        workManager.cancelAllWorkByTag(ProgressSyncWorker.accountTag(LEGACY_PERSONALIZATION_NAMESPACE))
        if (recoverSchedules) recoverAccountPersonalizationSchedules(namespace)
        markChanged(RepositoryInvalidation.PERSONALIZATION)
        // While a viewer is active its own writes and catalog publications keep its projections
        // current, so it is current as of the moment it is left, unless its own replay was still
        // running (then it stays pending and replays on return).
        val left = previous?.namespace?.takeIf { it != namespace }
        if (ownerChanged && left != null) {
            synchronized(deferredProgressReconcileLock) {
                if (!isDeferredReconcilePending(left)) progressReconciledAtCatalog[left] = progressReplayBasis()
            }
        }
        if (ownerChanged || isDeferredReconcilePending(namespace)) scheduleDeferredProgressReconcile(namespace)
    }

    /**
     * What a viewer's shared-progress projections depend on besides its own writes: work
     * identities and owned providers. The CATALOG invalidation is not it: it also fires for
     * favorites, hidden channels, every viewer activation and a catalog server's routine "sync",
     * so the replay keyed on it never matched and each switch back to a viewer with a long history
     * replayed all of it (measured on a Fire TV: 57 steps, 281 s, nothing changed).
     */
    private fun progressReplayBasis(): String = "${database.workIdentityRevision}:${providerContentChanges.get()}"

    private fun isDeferredReconcilePending(namespace: String): Boolean =
        accountProgressImports.getStringSet(DEFERRED_RECONCILE_PENDING_KEY, emptySet()).orEmpty().contains(namespace)

    private fun setDeferredReconcilePending(namespace: String, pending: Boolean) {
        val current = accountProgressImports.getStringSet(DEFERRED_RECONCILE_PENDING_KEY, emptySet()).orEmpty()
        if ((namespace in current) == pending) return
        val updated = if (pending) current + namespace else current - namespace
        accountProgressImports.edit().putStringSet(DEFERRED_RECONCILE_PENDING_KEY, updated).commit()
    }

    /**
     * Re-projects shared progress for the owner a switch just activated, in short transactions,
     * after the new viewer's first screen has had time to load. A newer switch cancels it, and
     * each step stops by itself once [namespace] is no longer the active owner.
     */
    private fun scheduleDeferredProgressReconcile(namespace: String) {
        synchronized(deferredProgressReconcileLock) {
            deferredProgressReconcileJob?.cancel()
            // While a viewer was away only catalog changes can leave its projections behind; its
            // own progress writes kept them current. Switching back and forth replays nothing.
            val catalogAtStart = progressReplayBasis()
            if (progressReconciledAtCatalog[namespace] == catalogAtStart) {
                setDeferredReconcilePending(namespace, pending = false)
                return
            }
            // Durable, so a replay the process never finished resumes after a restart instead of
            // the restarted viewer being assumed current.
            setDeferredReconcilePending(namespace, pending = true)
            deferredProgressReconcileJob = guideRequestScope.launch {
                delay(DEFERRED_PROGRESS_RECONCILE_DELAY_MS)
                val startedAt = SystemClock.elapsedRealtime()
                var after = ""
                var steps = 0
                var changed = false
                var completed = false
                while (isActive) {
                    val batch = runCatching { database.reconcileActiveProgressBatch(namespace, after) }
                        .onFailure { Log.w(TAG, "event=deferred_progress_reconcile outcome=failed", it) }
                        .getOrNull() ?: break
                    steps += 1
                    changed = batch.changed || changed
                    val last = batch.lastMediaId
                    if (last == null || batch.finished) {
                        completed = true
                        break
                    }
                    after = last
                    // Let reads, writes and a pending switch take the database between steps.
                    delay(DEFERRED_PROGRESS_RECONCILE_PAUSE_MS)
                }
                if (completed) {
                    synchronized(deferredProgressReconcileLock) { progressReconciledAtCatalog[namespace] = catalogAtStart }
                    setDeferredReconcilePending(namespace, pending = false)
                }
                Log.i(
                    TAG,
                    "event=deferred_progress_reconcile steps=$steps changed=$changed completed=$completed " +
                        "ms=${SystemClock.elapsedRealtime() - startedAt}",
                )
                if (changed && isActivePersonalizationNamespace(namespace)) {
                    markChanged(RepositoryInvalidation.PERSONALIZATION)
                }
            }
        }
    }

    /** Re-arms durable work only after AccountSession has published the matching capability. */
    internal fun recoverAccountPersonalizationSchedules(namespace: String) {
        require(isActivePersonalizationNamespace(namespace)) {
            "Personalization account is not active"
        }
        database.recoverPersonalizationSyncSchedules().forEach { key ->
            if (key.scope.profileId == namespace) enqueuePersonalizationSync(key.scope)
        }
        database.recoverProgressSyncSchedules().forEach { key ->
            if (key.accountNamespace == namespace) enqueueProgressSync(key)
        }
        (context.applicationContext as? dev.mohamed.openiptv.OpenIptvApplication)?.container?.streamTelemetry?.schedule(namespace)
        // AccountSession calls this only after publishing bearer capability. Emit a second,
        // post-publication invalidation so UI hydration cannot race the earlier DB-overlay switch.
        markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    /**
     * Revokes account network work without changing the durable personalization owner.
     *
     * An expired bearer is not a sign-out. Keeping the account overlay selected means offline
     * playback continues to append to the same account-scoped outboxes and can converge after
     * reauthentication instead of silently forking into the anonymous legacy namespace.
     */
    internal fun suspendAccountPersonalization(namespace: String) {
        require(isCurrentPersonalizationNamespace(namespace)) {
            "Personalization account is not current"
        }
        workManager.cancelAllWorkByTag(PersonalizationSyncWorker.accountTag(namespace))
        workManager.cancelAllWorkByTag(ProgressSyncWorker.accountTag(namespace))
        workManager.cancelAllWorkByTag(StreamObservationSyncWorker.accountTag(namespace))
    }

    internal fun deactivateAccountPersonalization(namespace: String) {
        val removed = synchronized(personalizationAccountLock) {
            if (personalizationAccount?.namespace == namespace) {
                withAccountReadTransition(changed = true) {
                    switchPersonalizationUserState(
                        LEGACY_PERSONALIZATION_NAMESPACE,
                        seedFromLegacyIfNew = false,
                    )
                    personalizationAccount = null
                    _personalizationBoundary.value = PersonalizationBoundary(
                        LEGACY_PERSONALIZATION_NAMESPACE,
                        _personalizationBoundary.value.epoch + 1L,
                    )
                    publishOwnedProviderState()
                    true
                }
            } else {
                false
            }
        }
        if (removed) {
            workManager.cancelAllWorkByTag(PersonalizationSyncWorker.accountTag(namespace))
            workManager.cancelAllWorkByTag(ProgressSyncWorker.accountTag(namespace))
            workManager.cancelAllWorkByTag(StreamObservationSyncWorker.accountTag(namespace))
            database.recoverPersonalizationSyncSchedules()
                .filterNot { it.scope.profileId.isAccountPersonalizationNamespace() }
                .forEach { enqueuePersonalizationSync(it.scope) }
            database.recoverProgressSyncSchedules()
                .filterNot { it.accountNamespace.isAccountPersonalizationNamespace() }
                .forEach(::enqueueProgressSync)
            markChanged(RepositoryInvalidation.PERSONALIZATION)
        }
    }

    /**
     * Returns the durable owner of the materialized personalization view.
     *
     * This value is deliberately stored in SQLite rather than Android Keystore. It contains only
     * an opaque account namespace, never a bearer, refresh token, raw subject, or provider secret.
     * AccountSession uses it to keep account-owned offline state selected when credential
     * ciphertext is missing or unreadable.
     */
    internal fun durablePersonalizationNamespace(): String =
        database.activePersonalizationUserStateNamespace()

    /** Restores local-only state after an explicit sign-out or on a never-signed-in device. */
    internal fun restoreLegacyPersonalization() {
        val activeNamespace = synchronized(personalizationAccountLock) {
            val hadAccountContext = personalizationAccount != null
            val durableNamespace = database.activePersonalizationUserStateNamespace()
            withAccountReadTransition(hadAccountContext || durableNamespace != LEGACY_PERSONALIZATION_NAMESPACE) {
                switchPersonalizationUserState(
                    LEGACY_PERSONALIZATION_NAMESPACE,
                    seedFromLegacyIfNew = false,
                )
                personalizationAccount = null
                if (hadAccountContext || durableNamespace.isAccountPersonalizationNamespace()) {
                    _personalizationBoundary.value = PersonalizationBoundary(
                        LEGACY_PERSONALIZATION_NAMESPACE,
                        _personalizationBoundary.value.epoch + 1L,
                    )
                }
                publishOwnedProviderState()
                durableNamespace
            }
        }
        if (activeNamespace.isAccountPersonalizationNamespace()) {
            workManager.cancelAllWorkByTag(PersonalizationSyncWorker.accountTag(activeNamespace))
            workManager.cancelAllWorkByTag(ProgressSyncWorker.accountTag(activeNamespace))
            workManager.cancelAllWorkByTag(StreamObservationSyncWorker.accountTag(activeNamespace))
        }
        markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    /** Schedules canonical account pulls only for providers durably owned by this account. */
    internal fun scheduleAccountPersonalizationRefresh(
        namespace: String,
        managedProviderIds: Set<Long>,
    ) {
        require(isActivePersonalizationNamespace(namespace)) {
            "Personalization account is not active"
        }
        // AccountSession can reach this during the launcher gate, before repository.initialize()
        // has populated the StateFlow. The database is the durable provider authority on that
        // cold-start path, so history hydration must not depend on a later UI initialization.
        database.providers()
            .asSequence()
            .filter { it.id in managedProviderIds }
            .filter { it.enabled && it.isCatalogServer() }
            .filter { accountCatalogAccess()?.activeNamespace(it.serverUrl) == namespace }
            .forEach {
                val scope = PersonalizationScope(it.id, namespace)
                // Startup, foreground, sign-in, account switch and first-account migration all
                // refresh through here, so their drain pulls even inside ACCOUNT_PULL_INTERVAL_MS.
                accountPullSchedule.force(scope)
                enqueuePersonalizationSync(scope)
            }
    }

    /** Recordings are shared by every household viewer of the owning account. */
    internal fun activeRecordingNamespace(): String = database.providerOwnerNamespaceFor(activePersonalizationNamespace())

    /** Durably binds a household viewer namespace to its account-wide provider owner. */
    internal fun registerViewerNamespace(viewerNamespace: String, ownerNamespace: String, isKids: Boolean = false) {
        database.registerViewerNamespace(viewerNamespace, ownerNamespace, isKids)
    }

    /** Recommendation policy for reads captured in [namespace]; not a browsing or playback lock. */
    internal fun isKidsViewerNamespace(namespace: String): Boolean = database.isKidsViewerNamespace(namespace)

    internal fun activePersonalizationNamespace(): String = synchronized(personalizationAccountLock) {
        personalizationAccount?.namespace ?: LEGACY_PERSONALIZATION_NAMESPACE
    }

    private fun switchPersonalizationUserState(
        namespace: String,
        seedFromLegacyIfNew: Boolean,
        deferProgressReconcile: Boolean = false,
    ): Boolean = database.switchPersonalizationUserState(
        namespace,
        seedFromLegacyIfNew,
        deferProgressReconcile = deferProgressReconcile,
    )

    private fun publishOwnedProviderState(onlyIfProvidersChanged: Boolean = false) {
        val owned = database.providers()
        if (onlyIfProvidersChanged && owned == _providers.value) return
        _providers.value = owned
        markChanged(RepositoryInvalidation.PROVIDERS, RepositoryInvalidation.CATALOG, RepositoryInvalidation.RECORDINGS)
    }

    /** Called only under the account monitor; ordinary sync writes do not change read authority. */
    private fun <T> withAccountReadTransition(changed: Boolean, change: () -> T): T {
        if (!changed) return change()
        accountReadGeneration.incrementAndGet()
        synchronized(searchMediaLock) {
            pendingSearchMedia.clear()
            recentSearchMedia.clear()
            searchMediaToPersist.clear()
        }
        return try {
            change()
        } finally {
            // A failed switch must not leave reads permanently in the transitioning state.
            // The separate durable-owner/context checks still reject a partial failed switch.
            accountReadGeneration.incrementAndGet()
        }
    }

    private fun captureAccountReadAuthority(): AccountReadAuthority = AccountReadAuthority(
        personalizationBoundary.value, accountReadGeneration.get(),
    ).also(::requireAccountReadAuthority)

    /** Owned reads may use WAL snapshots while unrelated account sync holds its monitor. */
    private fun requireAccountReadAuthority(expected: AccountReadAuthority) {
        fun requireStable() {
            if ((expected.generation and 1L) != 0L || accountReadGeneration.get() != expected.generation ||
                personalizationBoundary.value != expected.boundary) {
                throw CancellationException("Stale account read boundary")
            }
        }
        requireStable()
        val namespace = personalizationAccount?.namespace ?: LEGACY_PERSONALIZATION_NAMESPACE
        if (namespace != expected.boundary.namespace ||
            database.activePersonalizationUserStateNamespace() != expected.boundary.namespace) {
            throw CancellationException("Stale account read owner")
        }
        requireStable()
    }

    private fun requirePersonalizationBoundaryLocked(
        expected: PersonalizationBoundary,
        profileId: String? = null,
    ) {
        if (_personalizationBoundary.value != expected) {
            throw CancellationException("Stale personalization boundary")
        }
        val activeNamespace = personalizationAccount?.namespace ?: LEGACY_PERSONALIZATION_NAMESPACE
        if (activeNamespace != expected.namespace || database.activePersonalizationUserStateNamespace() != expected.namespace) {
            throw CancellationException("Stale personalization namespace")
        }
        if (profileId != null) {
            val accepted = if (expected.namespace.isAccountPersonalizationNamespace()) {
                profileId == expected.namespace
            } else {
                profileId == LEGACY_PERSONALIZATION_NAMESPACE ||
                    profileId == DEFAULT_PERSONALIZATION_PROFILE_ID
            }
            if (!accepted) throw CancellationException("Stale personalization profile")
        }
    }

    internal fun isActivePersonalizationNamespace(namespace: String): Boolean =
        if (namespace.isAccountPersonalizationNamespace()) synchronized(personalizationAccountLock) {
            personalizationAccount?.namespace == namespace &&
                accountCatalogAccess()?.isActive(namespace) == true
        } else {
            synchronized(personalizationAccountLock) {
                personalizationAccount == null &&
                    (
                        namespace == LEGACY_PERSONALIZATION_NAMESPACE ||
                            namespace == DEFAULT_PERSONALIZATION_PROFILE_ID
                        )
            }
        }

    /**
     * Merges durable local state into the first account namespace without deleting the local copy.
     * Only the configured first-party catalog origin is eligible for account-authorized uploads.
     */
    internal suspend fun previewFirstAccountPersonalization(
        accountNamespace: String,
    ): AccountPersonalizationMigrationCounts = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
            require(personalizationAccount?.namespace == accountNamespace) {
                "Personalization account is not active"
            }
            database.providers()
                .asSequence()
                .filter { provider ->
                    provider.enabled && provider.isCatalogServer() &&
                        accountCatalogAccess()?.activeNamespace(provider.serverUrl) == accountNamespace
                }
                .map { provider ->
                    val counts = database.localPersonalizationMigrationCounts(provider.id)
                    AccountPersonalizationMigrationCounts(
                        eligibleProviders = 1,
                        favorites = counts.favorites,
                        progress = counts.progress,
                        watched = counts.watched,
                        interactions = counts.interactions,
                        recommendationSnapshots = counts.recommendationSnapshots,
                    )
                }
                .fold(AccountPersonalizationMigrationCounts(), AccountPersonalizationMigrationCounts::plus)
        }
    }

    internal suspend fun accountSynchronizationStatus(
        accountNamespace: String,
    ): AccountSynchronizationStatus = withContext(Dispatchers.IO) {
        val counts = database.accountSynchronizationCounts(accountNamespace)
        AccountSynchronizationStatus(
            providerErrors = counts.providerErrors,
            queuedPersonalization = counts.queuedPersonalization,
            queuedProgress = counts.queuedProgress,
            quarantinedProgressFailures = counts.quarantinedProgressFailures,
        )
    }

    internal suspend fun migrateFirstAccountPersonalization(
        providerId: Long,
        accountNamespace: String,
        migrationObservedAt: Long,
    ): AccountPersonalizationMigrationResult = historyWriteLock.withLock {
        withContext(Dispatchers.IO) {
            timedSynchronized(personalizationAccountLock, "IptvRepository.migrateFirstAccountPersonalization") synchronized@ {
                require(migrationObservedAt > 0L)
                require(personalizationAccount?.namespace == accountNamespace) {
                    "Personalization account is not active"
                }
                val provider = database.provider(providerId)
                val eligible = provider?.isCatalogServer() == true &&
                    provider.enabled &&
                    accountCatalogAccess()?.activeNamespace(provider.serverUrl) == accountNamespace
                if (!eligible) {
                    return@synchronized AccountPersonalizationMigrationResult(
                        eligible = false,
                        progressQueued = 0,
                        interactionsQueued = 0,
                        favoritesQueued = 0,
                        snapshotCopied = false,
                    )
                }
                database.mergeLegacyPersonalizationUserStateIntoAccount(
                    providerId,
                    accountNamespace,
                    migrationObservedAt,
                )
                val merge = database.mergeLocalPersonalizationIntoAccount(
                    providerId,
                    accountNamespace,
                    observedAt = migrationObservedAt,
                )
                val managedServerProviderId = vault.get(providerId).customHeaders.entries
                    .firstOrNull { it.key.equals("X-OpenIPTV-Provider-ID", ignoreCase = true) }
                    ?.value?.toLongOrNull()?.takeIf { it > 0L }
                val progressQueued = database.queueCurrentProgressForAccount(
                    providerId,
                    accountNamespace,
                    managedServerProviderId = managedServerProviderId,
                )
                val favoritesQueued = database.queueCurrentFavoritesForAccount(
                    providerId = providerId,
                    accountNamespace = accountNamespace,
                    installationId = personalizationIdentityStore.installationId,
                    sessionId = personalizationSession.id,
                    observedAt = migrationObservedAt,
                    managedServerProviderId = managedServerProviderId,
                )
                val scope = PersonalizationScope(providerId, accountNamespace)
                if (
                    merge.hasPendingInteractions ||
                    favoritesQueued > 0 ||
                    database.pendingAccountFavoriteMutations(scope, limit = 1).isNotEmpty()
                ) {
                    enqueuePersonalizationSync(scope)
                }
                if (
                    progressQueued > 0 ||
                    database.pendingProgressMutations(providerId, accountNamespace, limit = 1).isNotEmpty()
                ) {
                    enqueueProgressSync(ProgressSyncKey(providerId, accountNamespace))
                }
                markChanged(RepositoryInvalidation.PERSONALIZATION)
                AccountPersonalizationMigrationResult(
                    eligible = true,
                    progressQueued = progressQueued,
                    interactionsQueued = merge.interactionsQueued,
                    favoritesQueued = favoritesQueued,
                    snapshotCopied = merge.snapshotCopied,
                )
            }
        }
    }

    /** The selected local owner, independent of whether its bearer is currently usable. */
    internal fun isCurrentPersonalizationNamespace(namespace: String): Boolean =
        if (namespace.isAccountPersonalizationNamespace()) synchronized(personalizationAccountLock) {
            personalizationAccount?.namespace == namespace
        } else {
            synchronized(personalizationAccountLock) {
                personalizationAccount == null &&
                    (
                        namespace == LEGACY_PERSONALIZATION_NAMESPACE ||
                            namespace == DEFAULT_PERSONALIZATION_PROFILE_ID
                        )
            }
        }

    suspend fun initialize() = withContext(Dispatchers.IO) {
        providerMutationLock.withLock { reconcileProviderSecretMutations() }
        refreshProviders()
    }

    /**
     * Recovers background schedules after the UI has published its first useful snapshot. This is
     * intentionally separate from [initialize], because WorkManager and recording reconstruction
     * are correctness maintenance rather than prerequisites for rendering cached catalog data.
     */
    suspend fun runStartupMaintenance() = withContext(Dispatchers.IO) {
        if (startupMaintenanceCompleted) return@withContext
        startupMaintenanceLock.withLock {
            if (startupMaintenanceCompleted) return@withLock
            _providers.value.filter(ProviderProfile::enabled).forEach(::schedulePeriodicSync)
            database.recoverProgressSyncSchedules()
                .filter { isActivePersonalizationNamespace(it.accountNamespace) }
                .forEach(::enqueueProgressSync)
            database.recoverPersonalizationSyncSchedules().forEach { key ->
                if (isActivePersonalizationNamespace(key.scope.profileId)) {
                    enqueuePersonalizationSync(key.scope)
                } else {
                    Log.w(TAG, "A non-default personalization outbox remains blocked")
                }
            }
            database.recordings()
                .filter {
                    it.status == RecordingStatus.SCHEDULED ||
                        it.status == RecordingStatus.RECORDING ||
                        it.status == RecordingStatus.FINALIZING ||
                        it.pendingDestinationUri.isNotBlank()
                }
                .forEach { enqueueRecordingWork(it, ExistingWorkPolicy.KEEP) }
            scheduleEpisodeMetadataWarmup()
            scheduleAiringEpisodesRevalidation()
            startupMaintenanceCompleted = true
        }
    }

    /**
     * Captures this account's catalog-server providers that still need the one-time episode
     * metadata warm-up. Only startup maintenance calls this; Details and Resume never do.
     */
    private fun scheduleEpisodeMetadataWarmup() {
        try {
            val namespace = personalizationBoundary.value.namespace
            if (!isActivePersonalizationNamespace(namespace)) return
            val providers = _providers.value
                .filter { it.enabled && it.isCatalogServer() }
                .filter { episodeMetadataWarmupMarkers.pending(namespace, it.id, EpisodeMetadataWarmupPolicy.VERSION) }
                .map { EpisodeMetadataWarmupProvider(it.id, it.configurationRevision) }
            EpisodeMetadataWarmupWorker.enqueue(workManager, namespace, providers)
        } catch (error: Exception) {
            Log.w(TAG, "Episode metadata warm-up was not scheduled (${error.javaClass.simpleName})")
        }
    }

    /**
     * Captures this account's catalog-server providers for one airing revalidation run; see
     * [selectAiringEpisodesSeries]. Startup maintenance and the app returning to the foreground
     * call this, at most once per [AIRING_EPISODES_SCHEDULE_INTERVAL_MS]; Details and Resume never do.
     */
    fun scheduleAiringEpisodesRevalidation() {
        try {
            val now = SystemClock.elapsedRealtime()
            val last = airingEpisodesScheduledAt
            if (last != null && now - last < AIRING_EPISODES_SCHEDULE_INTERVAL_MS) return
            val namespace = personalizationBoundary.value.namespace
            if (!isActivePersonalizationNamespace(namespace)) return
            val providers = _providers.value
                .filter { it.enabled && it.isCatalogServer() }
                .map { EpisodeMetadataWarmupProvider(it.id, it.configurationRevision) }
            if (providers.isEmpty()) return
            airingEpisodesScheduledAt = now
            EpisodeMetadataWarmupWorker.enqueue(workManager, namespace, providers, airing = true)
        } catch (error: Exception) {
            Log.w(TAG, "Airing episode revalidation was not scheduled (${error.javaClass.simpleName})")
        }
    }

    /** One bounded, sequential pass; see [EpisodeMetadataWarmupRunner]. */
    internal suspend fun runEpisodeMetadataWarmup(
        namespace: String,
        providers: List<EpisodeMetadataWarmupProvider>,
    ): EpisodeMetadataWarmupOutcome = withContext(Dispatchers.IO) {
        EpisodeMetadataWarmupRunner(episodeListRefreshSource(airing = false), episodeMetadataWarmupMarkers)
            .run(namespace, providers)
    }

    /** One bounded, sequential pass over Continue watching; see [selectAiringEpisodesSeries]. */
    internal suspend fun runAiringEpisodesRevalidation(
        namespace: String,
        providers: List<EpisodeMetadataWarmupProvider>,
    ): EpisodeMetadataWarmupOutcome = withContext(Dispatchers.IO) {
        val source = episodeListRefreshSource(airing = true)
        // Only the list's date decides; reading each whole list here held the writer per show.
        EpisodeMetadataWarmupRunner(source, AiringEpisodesMarkers, select = { history ->
            selectAiringEpisodesSeries(history, System.currentTimeMillis()) { seriesId ->
                withOwnedRead { database.seriesListFetchedAt(seriesId) }
                    ?.let { fetchedAt -> EpisodeMetadataCacheSummary(true, 0, false, false, fetchedAt) }
            }
        }).run(namespace, providers)
    }

    private fun episodeListRefreshSource(airing: Boolean): EpisodeMetadataWarmupSource =
        object : EpisodeMetadataWarmupSource {
            override fun boundary(): PersonalizationBoundary = personalizationBoundary.value

            override fun provider(id: Long): EpisodeMetadataWarmupProviderState? =
                database.provider(id)?.let { EpisodeMetadataWarmupProviderState(it.type, it.enabled, it.configurationRevision) }

            override suspend fun history(providerId: Long, limit: Int): EpisodeMetadataWarmupHistory =
                withOwnedRead { database.episodeMetadataWarmupHistory(providerId, limit) }

            override suspend fun cacheSummary(seriesMediaId: String): EpisodeMetadataCacheSummary? =
                EpisodeMetadataCacheSummary.of(cachedSeriesDetails(seriesMediaId))

            override fun playbackActive(): Boolean = PlaybackActivity.active

            // Most airing revalidations find nothing new; only a changed list reloads the screens.
            override suspend fun refresh(seriesMediaId: String, read: SeriesEpisodeRead): Boolean =
                if (airing) revalidateSeriesDetails(seriesMediaId, read) != null
                else seriesDetails(seriesMediaId, read) != null

            override fun publishRefreshed() = markChanged(RepositoryInvalidation.CATALOG)
        }

    suspend fun validate(
        profile: ProviderProfile,
        secrets: ProviderSecrets,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): ProviderValidation = withContext(Dispatchers.IO) {
        val client = synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            val ownedProfile = if (profile.id == 0L) {
                // A new editor draft has no persisted owner; bind it to its captured UI account.
                profile.copy(ownerNamespace = database.providerOwnerNamespaceFor(expectedBoundary.namespace))
            } else {
                val stored = database.provider(profile.id)
                    ?: throw CancellationException("Provider is unavailable for this account")
                check(stored.ownerNamespace == profile.ownerNamespace &&
                    stored.configurationRevision == profile.configurationRevision) {
                    "Provider changed before validation"
                }
                profile
            }
            providerFactory.create(ownedProfile, secrets)
        }
        val result = client.validate()
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            if (profile.id != 0L) {
                check(database.provider(profile.id)?.configurationRevision == profile.configurationRevision) {
                    "Provider changed during validation"
                }
            }
        }
        result
    }

    /** The account's simultaneous-stream limit as its provider reports it; null when unknown or unreachable. */
    suspend fun connectionLimit(providerId: Long): Int? = withContext(Dispatchers.IO) {
        try {
            currentProviderClient(providerId).connectionLimit()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    /** Records at most one exposure for a delivery/item in this process browsing session. */
    suspend fun recordRecommendationExposure(
        item: FeedItem,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ) = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
            val scope = item.personalizationScope()
            requirePersonalizationBoundaryLocked(expectedBoundary, scope.profileId)
            val itemId = item.serverInteractionItemId()
            require(item.deliveryId.isNotBlank()) { "Recommendation exposure requires a delivery id" }
            val session = personalizationSession
            val exposureKey = personalizationExposureKey(item.deliveryId, itemId)
            val event = item.personalizationEvent(
                scope = scope,
                eventId = stablePersonalizationEventId(
                    "exposure",
                    session.id,
                    item.deliveryId,
                    itemId,
                ),
                type = PersonalizationInteractionType.RECOMMENDATION_EXPOSURE,
                occurredAt = session.exposureAt(exposureKey, System.currentTimeMillis()),
                context = item.personalizationInteractionContext(includeItemId = true),
            )
            database.enqueuePersonalizationInteraction(event, createdAt = System.currentTimeMillis())
            enqueuePersonalizationSync(scope)
        }
    }

    /**
     * Records a weak search-selection signal for every catalog-server result with a stable server
     * media id. Recommendation attribution is attached when available, but ordinary catalog
     * searches no longer disappear merely because the title was never present in a feed snapshot.
     */
    suspend fun recordSearchSelection(
        entry: MediaEntry,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): String? = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
        requirePersonalizationBoundaryLocked(expectedBoundary)
        if (database.provider(entry.providerId)?.isCatalogServer() != true) return@synchronized null
        val scope = PersonalizationScope(entry.providerId, expectedBoundary.namespace)
        val attribution = database.recommendationAttributionForMedia(scope, entry.id)
        val playableMediaId = entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
            ?.takeIf(String::isNotBlank)
            ?: attribution?.playableMediaId?.takeIf(String::isNotBlank)
            ?: return@synchronized null
        val canonicalWorkId = attribution?.canonicalWorkId.orEmpty()
        val stableTarget = canonicalWorkId.ifBlank { playableMediaId }
        val selectionKey = "${stableTarget.length}:$stableTarget|${playableMediaId.length}:$playableMediaId"
        val eventId = stablePersonalizationEventId(
            "search-selection",
            personalizationSession.id,
            stableTarget,
            playableMediaId,
        )
        val occurredAt = personalizationSession.searchSelectionAt(selectionKey, System.currentTimeMillis())
        database.enqueuePersonalizationInteraction(
            PersonalizationInteractionEvent(
                scope = scope,
                eventId = eventId,
                installationId = personalizationIdentityStore.installationId,
                sessionId = personalizationSession.id,
                canonicalWorkId = canonicalWorkId,
                playableMediaId = playableMediaId,
                deliveryId = attribution?.deliveryId,
                snapshotId = attribution?.snapshotId,
                feedRevision = attribution?.feedRevision,
                algorithmVersion = attribution?.algorithmVersion,
                sectionId = attribution?.sectionId,
                rank = attribution?.rank,
                type = PersonalizationInteractionType.SEARCH_SELECTION,
                occurredAt = occurredAt,
                context = buildMap {
                    attribution?.let { recommendation ->
                        put(WIRE_ITEM_ID, recommendation.itemId.removePrefix("${entry.providerId}:"))
                        recommendation.offerId?.let { put(WIRE_OFFER_ID, it) }
                        put(WIRE_ROW_INDEX, recommendation.rowIndex.toString())
                    }
                },
            ),
        )
        enqueuePersonalizationSync(scope)
        eventId
        }
    }

    /**
     * Persists optimistic feedback and its upload event together, returning the undo target id.
     *
     * [undoEventId] is the id returned by the original Not interested call. Callers may pass that
     * id back with [PersonalizationInteractionType.UNDO_FEEDBACK].
     */
    suspend fun recordRecommendationFeedback(
        item: FeedItem,
        type: PersonalizationInteractionType,
        undoEventId: String? = null,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): String = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
        require(
            type == PersonalizationInteractionType.MORE_LIKE_THIS ||
                type == PersonalizationInteractionType.NOT_INTERESTED ||
                type == PersonalizationInteractionType.UNDO_FEEDBACK ||
                type == PersonalizationInteractionType.ALREADY_WATCHED,
        ) { "$type is not explicit recommendation feedback" }
        val scope = item.personalizationScope()
        requirePersonalizationBoundaryLocked(expectedBoundary, scope.profileId)
        val eventId = UUID.randomUUID().toString()
        val event = item.personalizationEvent(
            scope = scope,
            eventId = eventId,
            type = type,
            occurredAt = System.currentTimeMillis(),
            context = item.personalizationInteractionContext(),
        )
        database.recordRecommendationFeedback(
            RecommendationFeedback(event = event, undoesEventId = undoEventId),
            createdAt = System.currentTimeMillis(),
        )
        enqueuePersonalizationSync(scope)
        eventId
        }
    }

    /** No transport or ranking work runs on the caller's UI dispatcher. */
    suspend fun contentRating(entry: MediaEntry, expectedBoundary: PersonalizationBoundary): ContentRating? =
        withContext(Dispatchers.IO) {
            synchronized(personalizationAccountLock) {
                requirePersonalizationBoundaryLocked(expectedBoundary)
                val serverId = entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
                    ?.takeIf(String::isNotBlank) ?: return@synchronized null
                if (database.provider(entry.providerId)?.isCatalogServer() != true) return@synchronized null
                database.contentRating(PersonalizationScope(entry.providerId, expectedBoundary.namespace), serverId)
            }
        }

    /** Optional player UI uses an owned cached read; account sync cannot hold up pause controls. */
    suspend fun playerContentRating(
        spec: PlaybackSpec,
        expectedBoundary: PersonalizationBoundary,
    ): Pair<MediaEntry, ContentRating?>? = withAccountRead { authority ->
        if (authority.boundary != expectedBoundary) throw CancellationException("Stale player rating owner")
        val target = playerRatingTarget(spec, expectedBoundary) ?: return@withAccountRead null
        val serverId = target.metadata.getValue(CatalogServerProviderClient.METADATA_SERVER_ID)
        val rating = database.contentRating(PersonalizationScope(target.providerId, expectedBoundary.namespace), serverId)
        // A catalog replacement during the cached read cannot publish a rating for the old target.
        requireCurrentPlaybackProgressSourceSnapshot(spec.mediaId, requireNotNull(spec.progressSourceSnapshot))
        target to rating
    }

    suspend fun recordContentRating(
        entry: MediaEntry,
        rating: ContentRating?,
        expectedBoundary: PersonalizationBoundary,
    ) = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
            enqueueContentRatingSync(recordContentRatingLocked(entry, rating, expectedBoundary))
        }
        markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    /** The accepted click keeps its frozen recipient even if navigation changes while it saves. */
    suspend fun recordPlayerContentRating(
        spec: PlaybackSpec,
        target: MediaEntry,
        rating: ContentRating?,
        expectedBoundary: PersonalizationBoundary,
    ) = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            // Keep source/provider validation and feedback+outbox under one writer snapshot.
            // The existing feedback transaction nests here and rolls back with this transaction.
            val db = database.writableDatabase
            db.beginTransaction()
            val scope = try {
                val current = playerRatingTarget(spec, expectedBoundary)
                    ?: throw PlaybackProgressSourceChangedException()
                if (current.id != target.id || current.providerId != target.providerId ||
                    current.type != target.type ||
                    current.metadata[CatalogServerProviderClient.METADATA_SERVER_ID] !=
                        target.metadata[CatalogServerProviderClient.METADATA_SERVER_ID] ||
                    !compatibleExactMediaWorkSnapshot(target.exactMediaWorkIdentity(), current.exactMediaWorkIdentity())) {
                    throw PlaybackProgressSourceChangedException()
                }
                recordContentRatingLocked(current, rating, expectedBoundary).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
            enqueueContentRatingSync(scope)
        }
        markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    /** Called only from owned reads or the account-locked feedback transaction. No network work. */
    private fun playerRatingTarget(
        spec: PlaybackSpec,
        expectedBoundary: PersonalizationBoundary,
    ): MediaEntry? {
        if (spec.progressAccountNamespace != expectedBoundary.namespace ||
            spec.progressAccountEpoch != expectedBoundary.epoch) {
            throw CancellationException("Stale player rating boundary")
        }
        val source = spec.progressSourceSnapshot ?: return null
        if (spec.isLive || spec.isOneOff || !spec.durableProgressAllowed ||
            spec.progressAccountNamespace.isBlank() || spec.progressAccountEpoch < 0L ||
            source.mediaId != spec.mediaId || source.providerConfigurationRevision == null ||
            source.mediaType !in setOf(ContentType.MOVIE, ContentType.EPISODE)) return null
        if (source.mediaType == ContentType.MOVIE && source.rootMediaId != spec.mediaId) return null
        if (spec.parentSeriesMediaId?.takeIf(String::isNotBlank)?.let { it != source.rootMediaId } == true) return null
        requireCurrentPlaybackProgressSourceSnapshot(spec.mediaId, source)
        val provider = database.provider(source.providerId)?.takeIf { it.enabled && it.isCatalogServer() }
            ?: return null
        val target = currentPendingSearchMedia(source.rootMediaId)?.entry
            ?: database.mediaById(source.rootMediaId) ?: return null
        val targetType = if (source.mediaType == ContentType.EPISODE) ContentType.SERIES else ContentType.MOVIE
        if (target.providerId != provider.id || target.type != targetType ||
            target.metadata[CatalogServerProviderClient.METADATA_SERVER_ID].isNullOrBlank()) return null
        if (!compatibleExactMediaWorkSnapshot(
                ExactMediaWorkIdentity(targetType, source.canonicalTitle, source.year, source.externalIds),
                target.exactMediaWorkIdentity(),
            )) throw PlaybackProgressSourceChangedException()
        return target
    }

    private fun recordContentRatingLocked(
        entry: MediaEntry,
        rating: ContentRating?,
        expectedBoundary: PersonalizationBoundary,
    ): PersonalizationScope {
        val event = contentInteraction(entry, rating?.interactionType ?: PersonalizationInteractionType.CLEAR_RATING,
            expectedBoundary, UUID.randomUUID().toString(), System.currentTimeMillis())
            ?: error("This title cannot be rated")
        database.recordRecommendationFeedback(RecommendationFeedback(event))
        return event.scope
    }

    private fun enqueueContentRatingSync(scope: PersonalizationScope) {
        // Scheduling failure cannot undo the committed preference; startup recovery re-arms it.
        try { enqueuePersonalizationSync(scope) }
        catch (error: Exception) { Log.w(TAG, "Saved rating upload deferred (${error.javaClass.simpleName})") }
    }

    suspend fun recordCatalogDetailsOpen(entry: MediaEntry, expectedBoundary: PersonalizationBoundary) =
        withContext(Dispatchers.IO) {
            synchronized(personalizationAccountLock) {
                val key = "${entry.providerId}:${entry.id}"
                val event = contentInteraction(entry, PersonalizationInteractionType.DETAILS_OPEN, expectedBoundary,
                    stablePersonalizationEventId("details", personalizationSession.id, key),
                    personalizationSession.detailsAt(key, System.currentTimeMillis())) ?: return@synchronized
                database.enqueuePersonalizationInteraction(event)
                enqueuePersonalizationSync(event.scope)
            }
        }

    private fun contentInteraction(
        entry: MediaEntry,
        type: PersonalizationInteractionType,
        expectedBoundary: PersonalizationBoundary,
        eventId: String,
        occurredAt: Long,
    ): PersonalizationInteractionEvent? {
        requirePersonalizationBoundaryLocked(expectedBoundary)
        if (entry.isLive || database.provider(entry.providerId)?.isCatalogServer() != true) return null
        val serverId = entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
            ?.takeIf(String::isNotBlank) ?: return null
        val scope = PersonalizationScope(entry.providerId, expectedBoundary.namespace)
        val attribution = database.recommendationAttributionForMedia(scope, entry.id)
        return PersonalizationInteractionEvent(
            scope = scope,
            eventId = eventId, installationId = personalizationIdentityStore.installationId,
            sessionId = personalizationSession.id, canonicalWorkId = if (type == PersonalizationInteractionType.DETAILS_OPEN) "" else attribution?.canonicalWorkId.orEmpty(), playableMediaId = serverId,
            type = type, occurredAt = occurredAt,
        )
    }

    suspend fun recordDetailsOpen(
        item: FeedItem,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): String = recordRecommendationInteraction(
        item,
        PersonalizationInteractionType.DETAILS_OPEN,
        expectedBoundary,
    )

    suspend fun recordRecommendationPlaybackStart(
        origin: RecommendationPlaybackOrigin,
        attemptKey: String,
        occurredAt: Long,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ) = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
        origin.requireValidPlaybackOrigin()
        require(attemptKey.isNotBlank()) { "Playback attempt key cannot be blank" }
        require(occurredAt > 0L) { "Playback start time must be positive" }
        val scope = PersonalizationScope(origin.providerId, origin.profileId)
        requirePersonalizationBoundaryLocked(expectedBoundary, scope.profileId)
        database.enqueuePersonalizationInteraction(
            recommendationPlaybackStartEvent(
                installationId = personalizationIdentityStore.installationId,
                sessionId = personalizationSession.id,
                origin = origin,
                attemptKey = attemptKey,
                occurredAt = occurredAt,
            ),
        )
        enqueuePersonalizationSync(scope)
        }
    }

    suspend fun recordRecommendationPlaybackSignal(
        origin: RecommendationPlaybackOrigin,
        attemptKey: String,
        attemptStartedAt: Long,
        signal: RecommendationPlaybackSignal,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ) = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
        origin.requireValidPlaybackOrigin()
        requirePersonalizationBoundaryLocked(expectedBoundary, origin.profileId)
        database.enqueuePersonalizationInteraction(
            recommendationPlaybackEvent(
                installationId = personalizationIdentityStore.installationId,
                sessionId = personalizationSession.id,
                origin = origin,
                attemptKey = attemptKey,
                attemptStartedAt = attemptStartedAt,
                signal = signal,
            ),
        )
        enqueuePersonalizationSync(PersonalizationScope(origin.providerId, origin.profileId))
        }
    }

    private suspend fun recordRecommendationInteraction(
        item: FeedItem,
        type: PersonalizationInteractionType,
        expectedBoundary: PersonalizationBoundary,
    ): String = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) {
        val scope = item.personalizationScope()
        requirePersonalizationBoundaryLocked(expectedBoundary, scope.profileId)
        val eventId = UUID.randomUUID().toString()
        database.enqueuePersonalizationInteraction(
            item.personalizationEvent(
                scope = scope,
                eventId = eventId,
                type = type,
                occurredAt = System.currentTimeMillis(),
                context = item.personalizationInteractionContext(),
            ),
        )
        enqueuePersonalizationSync(scope)
        eventId
        }
    }

    suspend fun saveProvider(
        profile: ProviderProfile,
        secrets: ProviderSecrets,
        syncImmediately: Boolean = true,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): ProviderSaveOutcome = saveProviderForOwner(
        profile, secrets, syncImmediately, expectedBoundary,
        database.providerOwnerNamespaceFor(expectedBoundary.namespace), scheduleWork = true,
    )

    /** Only the account registry uses this path before its namespace is activated. */
    internal suspend fun saveManagedProvider(profile: ProviderProfile, secrets: ProviderSecrets, namespace: String): ProviderSaveOutcome {
        require(namespace.isAccountPersonalizationNamespace())
        return saveProviderForOwner(profile, secrets, false, null, namespace, scheduleWork = false)
    }

    internal suspend fun managedProviderConfiguration(providerId: Long, namespace: String): ProviderConfiguration? = withContext(Dispatchers.IO) {
        providerMutationLock.withLock {
            val profile = database.providerForOwner(providerId, namespace) ?: return@withLock null
            database.providerSecretMutation(providerId)?.let(::finalizeProviderSecretMutation)
            try { ProviderConfiguration(profile, vault.get(providerId)) }
            catch (_: StoredProviderCredentialsUnavailableException) {
                ProviderConfiguration(profile, ProviderSecrets(), credentialsUnavailable = true)
            }
        }
    }

    internal suspend fun providerAdoptionCandidates(): List<ProviderProfile> = withContext(Dispatchers.IO) {
        require(activePersonalizationNamespace().isAccountPersonalizationNamespace())
        database.providers()
    }

    internal suspend fun providerConfigurationForAdoption(providerId: Long): ProviderConfiguration? {
        val namespace = activePersonalizationNamespace()
        require(namespace.isAccountPersonalizationNamespace())
        return providerConfiguration(providerId)
    }

    internal suspend fun managedProvidersSnapshot(namespace: String): List<ProviderProfile> = withContext(Dispatchers.IO) {
        database.providersForOwner(namespace)
    }

    internal fun restoreManagedProviderOwnership(providerId: Long, revision: Long, namespace: String) {
        database.claimLegacyProviderOwnership(providerId, revision, namespace)
    }

    internal suspend fun claimManagedProviderOwnership(providerId: Long, revision: Long, namespace: String): Boolean =
        withContext(Dispatchers.IO) {
            providerMutationLock.withLock {
                database.providerForOwner(providerId, namespace)?.configurationRevision == revision ||
                    database.claimLegacyProviderOwnership(providerId, revision, namespace)
            }
        }

    internal suspend fun deleteManagedProvider(providerId: Long, revision: Long, namespace: String): ProviderDeleteOutcome =
        deleteProviderMatchingRevision(providerId, revision, namespace, expectedBoundary = null)

    /** Account credentials must already be published before workers are armed. */
    internal fun activateManagedProviderBackgroundWork(namespace: String) {
        // [namespace] is the account-wide provider owner shared by every household viewer.
        check(database.providerOwnerNamespaceFor(activePersonalizationNamespace()) == namespace)
        val now = System.currentTimeMillis()
        database.providersForOwner(namespace).forEach { provider ->
            schedulePeriodicSync(provider)
            // A catalog server's sync is only a status check; within its interval the periodic
            // work covers it, so every account sync need not repeat it.
            val catalogServerFresh = provider.isCatalogServer() && provider.lastSyncError == null &&
                provider.lastSyncAt?.let { now - it < provider.syncIntervalHours.coerceAtLeast(1) * 3_600_000L } == true
            if (provider.enabled && !catalogServerFresh) enqueueSync(provider.id, replace = false)
        }
    }

    private suspend fun saveProviderForOwner(
        profile: ProviderProfile,
        secrets: ProviderSecrets,
        syncImmediately: Boolean = true,
        expectedBoundary: PersonalizationBoundary?,
        ownerNamespace: String,
        scheduleWork: Boolean,
    ): ProviderSaveOutcome = withContext(Dispatchers.IO) {
        synchronized(personalizationAccountLock) { expectedBoundary?.let(::requirePersonalizationBoundaryLocked) }
        val prepared = vault.prepare(secrets)
        var credentialFinalizationPending = false
        val saved = providerMutationLock.withLock {
            timedSynchronized(personalizationAccountLock, "IptvRepository.saveProviderForOwner") synchronized@ {
                expectedBoundary?.let(::requirePersonalizationBoundaryLocked)
                if (profile.id > 0L) {
                    check(database.providerForOwner(profile.id, ownerNamespace) != null) { "Provider is unavailable for this account" }
                    providerFactory.cancelProviderRequests(profile.id)
                }
                if (profile.id > 0L) {
                    database.providerSecretMutation(profile.id)?.let(::finalizeProviderSecretMutation)
                }
                val existingProfile = profile.id.takeIf { it > 0L }?.let { database.providerForOwner(it, ownerNamespace) }
                val existingSecrets = existingProfile?.let {
                    try {
                        vault.get(it.id)
                    } catch (_: StoredProviderCredentialsUnavailableException) {
                        null
                    }
                }
                val catalogIdentityChanged = existingProfile != null && (
                    existingSecrets == null ||
                        existingSecrets != secrets ||
                        existingProfile.type != profile.type ||
                        existingProfile.serverUrl.identityUrl() != profile.serverUrl.identityUrl() ||
                        existingProfile.playlistUrl.identityUrl() != profile.playlistUrl.identityUrl() ||
                        !existingProfile.macAddress.trim().equals(profile.macAddress.trim(), ignoreCase = true)
                    )
                val guideIdentityChanged = existingProfile != null &&
                    existingProfile.epgUrl.identityUrl() != profile.epgUrl.identityUrl()
                val managedProviderId = secrets.customHeaders.entries
                    .firstOrNull { it.key.equals("X-OpenIPTV-Provider-ID", ignoreCase = true) }
                    ?.value?.toLongOrNull()?.takeIf { it > 0L }
                val previousManagedProviderId = existingSecrets?.customHeaders?.entries
                    ?.firstOrNull { it.key.equals("X-OpenIPTV-Provider-ID", ignoreCase = true) }
                    ?.value?.toLongOrNull()
                // A source revision invalidates playable URLs, but queued account events still
                // belong to the same canonical provider and must survive that cache eviction.
                val preserveAccountProgress = ownerNamespace.isAccountPersonalizationNamespace() &&
                    profile.isCatalogServer() && existingProfile?.isCatalogServer() == true &&
                    existingProfile.serverUrl.identityUrl() == profile.serverUrl.identityUrl() &&
                    accountCatalogAccess()?.isTrustedCatalogBase(profile.serverUrl) == true &&
                    managedProviderId != null && managedProviderId == previousManagedProviderId
                val current = database.saveProviderWithSecretMutation(
                    profile = profile.copy(ownerNamespace = ownerNamespace),
                    ownerNamespace = ownerNamespace,
                    targetCiphertext = prepared.ciphertext,
                    invalidateCatalog = catalogIdentityChanged,
                    invalidatePrograms = !catalogIdentityChanged && guideIdentityChanged,
                    preserveAccountProgress = preserveAccountProgress,
                )
                val mutation = checkNotNull(database.providerSecretMutation(current.id)) {
                    "Provider credential mutation was not staged"
                }
                credentialFinalizationPending = !finalizeProviderSecretMutation(mutation)
                current
            }
        }
        refreshProviders()
        providerContentChanges.incrementAndGet()
        markChanged(RepositoryInvalidation.PROVIDERS, RepositoryInvalidation.CATALOG)
        val backgroundWorkSchedulingFailed = if (!scheduleWork) false else try {
            schedulePeriodicSync(saved)
            if (syncImmediately && saved.enabled) {
                enqueueSync(saved.id, replace = true)
            } else {
                workManager.cancelUniqueWork(syncWorkName(saved.id))
            }
            false
        } catch (failure: Exception) {
            Log.w(TAG, "Provider saved but background work could not be scheduled (${failure.javaClass.simpleName})")
            true
        }
        ProviderSaveOutcome(
            providerId = saved.id,
            credentialFinalizationPending = credentialFinalizationPending,
            backgroundWorkSchedulingFailed = backgroundWorkSchedulingFailed,
        )
    }

    suspend fun deleteProvider(
        providerId: Long,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): ProviderDeleteOutcome = deleteProviderMatchingRevision(
        providerId, null, database.providerOwnerNamespaceFor(expectedBoundary.namespace), expectedBoundary,
    )

    /**
     * Deletes only if the provider still has the configuration revision the caller inspected.
     * The comparison and deletion share [providerMutationLock], so a concurrent local edit wins
     * instead of being erased by delayed account reconciliation.
     */
    internal suspend fun deleteProviderIfConfigurationRevision(
        providerId: Long,
        expectedConfigurationRevision: Long,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): ProviderDeleteOutcome = deleteProviderMatchingRevision(
        providerId, expectedConfigurationRevision, database.providerOwnerNamespaceFor(expectedBoundary.namespace),
        expectedBoundary,
    )

    /** Retries scheduling after a provider save committed but WorkManager rejected its work. */
    internal suspend fun ensureProviderBackgroundWork(providerId: Long): Boolean =
        withContext(Dispatchers.IO) {
            val provider = database.provider(providerId) ?: return@withContext false
            try {
                schedulePeriodicSync(provider)
                if (provider.enabled) {
                    enqueueSync(provider.id, replace = false)
                } else {
                    workManager.cancelUniqueWork(syncWorkName(provider.id))
                }
                true
            } catch (failure: Exception) {
                Log.w(
                    TAG,
                    "Provider background work could not be rescheduled (${failure.javaClass.simpleName})",
                )
                false
            }
        }

    private suspend fun deleteProviderMatchingRevision(
        providerId: Long,
        expectedConfigurationRevision: Long?,
        ownerNamespace: String,
        expectedBoundary: PersonalizationBoundary?,
    ): ProviderDeleteOutcome = withContext(Dispatchers.IO) {
        var cleanupPending = false
        val removed = providerMutationLock.withLock {
            timedSynchronized(personalizationAccountLock, "IptvRepository.deleteProviderMatchingRevision") synchronized@ {
                expectedBoundary?.let(::requirePersonalizationBoundaryLocked)
                if (database.providerForOwner(providerId, ownerNamespace) == null) return@withLock false
                if (expectedConfigurationRevision != null) {
                    val current = database.providerForOwner(providerId, ownerNamespace) ?: return@withLock false
                    if (current.configurationRevision != expectedConfigurationRevision) {
                        return@withLock false
                    }
                }
                providerFactory.cancelProviderRequests(providerId)
                workManager.cancelUniqueWork(syncWorkName(providerId))
                workManager.cancelUniqueWork(periodicWorkName(providerId))
                workManager.cancelAllWorkByTag(PersonalizationSyncWorker.providerTag(providerId))
                val providerRemoved = database.deleteProviderWithSecretMutation(providerId, ownerNamespace)
                val mutation = database.providerSecretMutation(providerId)
                if (mutation != null) {
                    cleanupPending = !finalizeProviderSecretMutation(mutation)
                }
                providerRemoved
            }
        }
        if (removed) {
            refreshProviders()
            providerContentChanges.incrementAndGet()
            markChanged(RepositoryInvalidation.PROVIDERS, RepositoryInvalidation.CATALOG)
        }
        ProviderDeleteOutcome(
            providerRemoved = removed,
            credentialCleanupPending = cleanupPending,
        )
    }

    private fun finalizeProviderSecretMutation(mutation: ProviderSecretMutation): Boolean = try {
        when (mutation.operation) {
            ProviderSecretMutationOperation.SAVE -> {
                if (!database.providerExistsForSecretRecovery(mutation.providerId)) {
                    vault.delete(mutation.providerId)
                } else {
                    vault.materialize(
                        mutation.providerId,
                        PreparedProviderSecret(checkNotNull(mutation.targetCiphertext)),
                    )
                }
            }
            ProviderSecretMutationOperation.DELETE -> vault.delete(mutation.providerId)
        }
        val cleared = database.clearProviderSecretMutation(mutation)
        if (cleared) {
            true
        } else {
            val stillPending = database.providerSecretMutation(mutation.providerId) != null
            if (stillPending) Log.w(TAG, "Provider credential mutation changed before finalization")
            !stillPending
        }
    } catch (failure: Exception) {
        Log.w(TAG, "Provider credential mutation remains pending (${failure.javaClass.simpleName})")
        false
    }

    private fun reconcileProviderSecretMutations() {
        database.providerSecretMutations().forEach(::finalizeProviderSecretMutation)
    }

    private suspend fun currentProviderConfiguration(providerId: Long): ProviderConfiguration? =
        providerMutationLock.withLock {
            val profile = database.provider(providerId) ?: return@withLock null
            database.providerSecretMutation(providerId)?.let(::finalizeProviderSecretMutation)
            ProviderConfiguration(profile, vault.get(providerId))
        }

    private suspend fun currentProviderClient(
        providerId: Long,
        requestScope: ProviderRequestScope? = null,
    ): ProviderClient {
        val configuration = currentProviderConfiguration(providerId)
            ?: error("Provider is no longer available")
        return providerFactory.create(configuration.profile, configuration.secrets, requestScope)
    }

    private suspend fun currentProviderMediaClient(mediaId: String): ProviderMediaClientSnapshot? =
        providerMutationLock.withLock {
            val pending = currentPendingSearchMedia(mediaId)
            val entry = pending?.entry ?: database.mediaById(mediaId) ?: return@withLock null
            database.providerSecretMutation(entry.providerId)?.let(::finalizeProviderSecretMutation)
            val profile = database.provider(entry.providerId) ?: error("Provider is no longer available")
            val client = providerFactory.create(profile, vault.get(profile.id))
            val root = if (entry.type == ContentType.EPISODE) entry.metadata["series_id"]?.let(database::mediaById) else entry
            ProviderMediaClientSnapshot(entry, profile.configurationRevision, client, personalizationBoundary.value,
                root?.takeIf { it.type in setOf(ContentType.SERIES, ContentType.MOVIE) }?.exactMediaWorkIdentity(),
                pending?.authority)
        }

    fun enqueueSync(providerId: Long, replace: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<ProviderSyncWorker>()
            .setInputData(Data.Builder().putLong(ProviderSyncWorker.KEY_PROVIDER_ID, providerId).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, SYNC_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(ProviderSyncWorker.TAG)
            .build()
        workManager.enqueueUniqueWork(syncWorkName(providerId), if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
    }

    internal fun enqueueProgressSync(key: ProgressSyncKey) {
        require(isCurrentPersonalizationNamespace(key.accountNamespace)) {
            "Progress account is not current"
        }
        // Keep the durable outbox unclaimed while an account is offline. Reauthentication calls
        // recoverAccountPersonalizationSchedules(), which atomically rebuilds and re-arms claims.
        if (!isActivePersonalizationNamespace(key.accountNamespace)) return
        if (!database.claimProgressSyncSchedule(key.providerId, key.accountNamespace)) return
        enqueueClaimedProgressSync(key)
    }

    private fun enqueueClaimedProgressSync(key: ProgressSyncKey) {
        val request = OneTimeWorkRequestBuilder<ProgressSyncWorker>()
            .setInputData(
                Data.Builder()
                    .putLong(ProgressSyncWorker.KEY_PROVIDER_ID, key.providerId)
                    .putString(ProgressSyncWorker.KEY_ACCOUNT_NAMESPACE, key.accountNamespace)
                    .build(),
            )
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            // Local SQLite checkpoints remain immediate. The delayed unique drain lets bursts of
            // playback/seek checkpoints collapse into one absolute server mutation.
            .setInitialDelay(PROGRESS_REMOTE_COALESCE_SECONDS, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, PROGRESS_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(ProgressSyncWorker.TAG)
            .addTag(ProgressSyncWorker.providerTag(key.providerId))
            .addTag(ProgressSyncWorker.accountTag(key.accountNamespace))
            .build()
        workManager.enqueueUniqueWork(
            ProgressSyncWorker.workName(key.providerId, key.accountNamespace),
            // The DB claim coalesces every playback checkpoint into one scheduled drain. A second
            // request is appended only for the narrow empty-drain/late-write race.
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    private fun scheduleProgressWrite(result: ProgressWriteResult) {
        if (result.queuedForServer) {
            enqueueProgressSync(ProgressSyncKey(result.providerId, result.accountNamespace))
        }
    }

    internal fun enqueuePersonalizationSync(scope: PersonalizationScope) {
        require(isCurrentPersonalizationNamespace(scope.profileId)) {
            "Personalization account is not current"
        }
        if (!isActivePersonalizationNamespace(scope.profileId)) return
        if (!database.claimPersonalizationSyncSchedule(scope)) return
        enqueueClaimedPersonalizationSync(scope)
    }

    private fun enqueueClaimedPersonalizationSync(scope: PersonalizationScope) {
        val request = OneTimeWorkRequestBuilder<PersonalizationSyncWorker>()
            .setInitialDelay(10, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder()
                    .putLong(PersonalizationSyncWorker.KEY_PROVIDER_ID, scope.providerId)
                    .putString(PersonalizationSyncWorker.KEY_PROFILE_ID, scope.profileId)
                    .build(),
            )
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                PERSONALIZATION_BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .addTag(PersonalizationSyncWorker.TAG)
            .addTag(PersonalizationSyncWorker.providerTag(scope.providerId))
            .addTag(PersonalizationSyncWorker.accountTag(scope.profileId))
            .build()
        workManager.enqueueUniqueWork(
            PersonalizationSyncWorker.workName(scope),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    internal suspend fun drainPersonalizationOutbox(scope: PersonalizationScope) = withContext(Dispatchers.IO) {
        require(isActivePersonalizationNamespace(scope.profileId)) {
            "Personalization account is not active"
        }
        val configuration = currentProviderConfiguration(scope.providerId) ?: return@withContext
        database.pruneAcknowledgedPersonalizationInteractions(scope)
        if (!configuration.profile.isCatalogServer()) {
            throw IllegalStateException("Personalization events require a catalog-server provider")
        }
        if (scope.profileId.isAccountPersonalizationNamespace()) {
            synchronizeAccountOutboxes(configuration, scope)
            if (database.completePersonalizationSyncSchedule(scope)) {
                enqueueClaimedPersonalizationSync(scope)
            }
            return@withContext
        }
        val client = PersonalizationInteractionClient(
            profile = configuration.profile,
            secrets = configuration.secrets,
            http = personalizationHttp,
            accountCatalogAccess = accountCatalogAccess(),
        )
        var batchesProcessed = 0
        while (batchesProcessed < MAX_PERSONALIZATION_BATCHES_PER_RUN) {
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            val batch = database.pendingPersonalizationInteractions(
                scope,
                limit = PersonalizationInteractionClient.MAX_BATCH_SIZE,
            )
            if (batch.isEmpty()) break
            batch.forEach(database::recordPersonalizationInteractionAttempt)
            val response = client.post(batch)
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            val byEventId = batch.associateBy { it.event.eventId }
            response.results.forEach { result ->
                val interaction = checkNotNull(byEventId[result.eventId]) {
                    "Interaction response escaped its validated request boundary"
                }
                database.acknowledgePersonalizationInteraction(interaction)
            }
            if (response.results.size != batch.size) {
                // Accepted results remain durably acknowledged. Missing results retry with the
                // same event ids and payloads; an invalid response can never drop telemetry.
                throw PersonalizationInteractionProtocolException(
                    "Interaction response acknowledged only part of the requested batch",
                )
            }
            batchesProcessed++
        }
        if (database.completePersonalizationSyncSchedule(scope)) {
            enqueueClaimedPersonalizationSync(scope)
        }
    }

    /**
     * Pushes every account outbox, then pulls canonical account state when it is due.
     * Returns whether this run acknowledged or removed outbox rows or pulled.
     */
    private suspend fun synchronizeAccountOutboxes(
        configuration: ProviderConfiguration,
        scope: PersonalizationScope,
    ): Boolean = accountSyncLockFor(scope).withLock {
        if (!isActivePersonalizationNamespace(scope.profileId)) {
            throw StaleAccountGenerationException()
        }
        val access = accountCatalogAccess()
            ?: throw ProviderException("Signed-in synchronization requires account authorization")
        val syncClient = AccountSyncClient(configuration.profile, access.forManagedProvider(configuration.secrets.customHeaders))
        val catalogClient = remoteClient(configuration.profile)
        var batchesProcessed = 0
        var unavailable = AccountSyncBatch()
        var syncEndpointConfirmed = false
        var outboxChanged = false
        while (batchesProcessed < MAX_ACCOUNT_SYNC_BATCHES_PER_RUN) {
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            val subtitleCandidates = database.pendingSubtitlePreferences(
                scope,
                limit = ACCOUNT_SYNC_ITEMS_PER_KIND,
                excludeEventIds = unavailable.subtitlePreferences.mapTo(hashSetOf()) { it.preference.eventId },
                prioritizeUnattempted = true,
            )
            val (subtitlePreferences, invalidLegacySubtitles) = subtitleCandidates.partition {
                it.preference.isAccountSyncable()
            }
            if (invalidLegacySubtitles.isNotEmpty()) {
                invalidLegacySubtitles.forEach(database::acknowledgeSubtitlePreference)
                outboxChanged = true
                Log.w(
                    TAG,
                    "Removed ${invalidLegacySubtitles.size} unsyncable legacy subtitle outbox " +
                        "row(s); local subtitle preferences were preserved",
                )
            }
            val batch = AccountSyncBatch(
                progress = database.pendingProgressMutations(
                    scope.providerId,
                    scope.profileId,
                    limit = ACCOUNT_SYNC_ITEMS_PER_KIND,
                    excludeEventIds = unavailable.progress.mapTo(hashSetOf()) { it.progress.eventId },
                    prioritizeUnattempted = true,
                ),
                favorites = database.pendingAccountFavoriteMutations(
                    scope,
                    limit = ACCOUNT_SYNC_ITEMS_PER_KIND,
                    excludeEventIds = unavailable.favorites.mapTo(hashSetOf()) { it.mutation.eventId },
                    prioritizeUnattempted = true,
                ),
                subtitlePreferences = subtitlePreferences,
                hiddenChannels = database.pendingHiddenChannelMutations(
                    scope,
                    limit = ACCOUNT_SYNC_ITEMS_PER_KIND,
                    excludeEventIds = unavailable.hiddenChannels.mapTo(hashSetOf()) { it.preference.eventId },
                    prioritizeUnattempted = true,
                ),
                recommendationEvents = database.pendingPersonalizationInteractions(
                    scope,
                    limit = ACCOUNT_SYNC_ITEMS_PER_KIND,
                    excludeEventIds = unavailable.recommendationEvents.mapTo(hashSetOf()) { it.event.eventId },
                    // Feedback undo depends on its earlier event. Preserve this outbox's order.
                ),
            )
            if (batch.size == 0) break
            batch.progress.forEach(database::recordProgressMutationAttempt)
            batch.favorites.forEach(database::recordAccountFavoriteAttempt)
            batch.subtitlePreferences.forEach(database::recordSubtitlePreferenceAttempt)
            batch.hiddenChannels.forEach(database::recordHiddenChannelMutationAttempt)
            batch.recommendationEvents.forEach(database::recordPersonalizationInteractionAttempt)
            fun acknowledge(results: List<AccountSyncMutationResult>) {
                if (results.isEmpty()) return
                if (!isActivePersonalizationNamespace(scope.profileId)) throw StaleAccountGenerationException()
                val acknowledged = batch.selectEvents(results.mapTo(hashSetOf()) { it.eventId })
                acknowledged.progress.forEach(database::acknowledgeProgressMutation)
                acknowledged.favorites.forEach(database::acknowledgeAccountFavoriteMutation)
                acknowledged.subtitlePreferences.forEach(database::acknowledgeSubtitlePreference)
                acknowledged.hiddenChannels.forEach(database::acknowledgeHiddenChannelMutation)
                acknowledged.recommendationEvents.forEach(database::acknowledgePersonalizationInteraction)
                if (acknowledged.subtitlePreferences.isNotEmpty()) {
                    database.clearSubtitlePreferenceSyncDeferral(scope)
                }
                if (acknowledged.size > 0) outboxChanged = true
                syncEndpointConfirmed = true
            }
            var response = syncClient.postRecoveringMissingTargets(batch, scope.profileId)
            // Persist successful siblings before optional episode discovery, which may be slow
            // or fail independently. A transient discovery error must not resurrect accepted work.
            acknowledge(response.results)
            // Episode lists are fetched lazily. Give the catalog a chance to materialize an
            // episode before treating its checkpoint as an unavailable target.
            response.unavailableProgress.forEach { mutation ->
                val materialized = try {
                    materializeMissingServerEpisode(catalogClient, mutation)
                } catch (error: HttpException) {
                    if (error.statusCode != 404 && error.statusCode != 410) throw error
                    false
                }
                if (materialized) {
                    try {
                        val recovered = syncClient.post(AccountSyncBatch(progress = listOf(mutation)), scope.profileId)
                        acknowledge(recovered.results)
                        response = response.copy(
                            results = response.results + recovered.results,
                            unavailable = response.unavailable.copy(progress = response.unavailableProgress - mutation),
                        )
                    } catch (error: AccountCatalogHttpException) {
                        if (error.statusCode != 404 || error.retryable) throw error
                    }
                }
            }
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            unavailable += response.unavailable
            // A route-level 404 must retain every event. Only an accepted sibling proves that
            // this deployment implements /me/sync before a missing checkpoint is quarantined.
            if (syncEndpointConfirmed && unavailable.progress.isNotEmpty()) {
                unavailable.progress.forEach { database.quarantineProgressMutation(it, 404) }
                unavailable = unavailable.copy(progress = emptyList())
                outboxChanged = true
            }
            // Unavailable preferences stay in their outboxes and keep their original event ids.
            // Exclude them from this drain; fair attempt ordering admits newer work on its next
            // bounded run even if more than one run's worth of old targets has disappeared.
            batchesProcessed++
            // An unsupported route and a batch of missing targets are indistinguishable here.
            // Do not repeat a full split across every queued batch without any success evidence.
            // Lower-attempt-first selection gives later coalesced updates a turn on the retry.
            if (!syncEndpointConfirmed && response.results.isEmpty()) break
        }
        if (!syncEndpointConfirmed && unavailable.size > 0) {
            throw AccountSyncTargetsUnavailableException()
        }
        // Uploads above never wait. The full pulls re-read the whole account (thousands of
        // progress rows) and drains follow every playback checkpoint, so pull only when due,
        // and never while a video plays: a due pull is held and runs once playback ends.
        val configurationRevision = configuration.profile.configurationRevision
        val playing = PlaybackActivity.active
        val pulled = try {
            !playing && accountPullSchedule.pullIfDue(scope, configurationRevision) {
                syncAccountFavorites(catalogClient, scope, configurationRevision)
                syncAccountHiddenChannels(catalogClient, scope)
                syncAccountProgress(catalogClient, scope, configurationRevision)
                syncAccountSubtitlePreferences(configuration, catalogClient, scope)
            }
        } catch (_: AccountPullOvertakenByPlaybackException) {
            pullAccountAfterPlayback(scope)
            false
        }
        if (playing && accountPullSchedule.isDue(scope, configurationRevision)) pullAccountAfterPlayback(scope)
        if (unavailable.size > 0) {
            // Keep the durable schedule claimed. A normal completion would immediately append
            // another job for these same rows; the worker's retry uses exponential backoff.
            throw AccountSyncTargetsUnavailableException()
        }
        outboxChanged || pulled
    }

    /** Schedules one drain for [scope] once playback ends; its due pull then runs. */
    private fun pullAccountAfterPlayback(scope: PersonalizationScope) {
        if (!accountPullsAwaitingPlayback.add(scope)) return
        guideRequestScope.launch {
            try {
                while (PlaybackActivity.active) delay(ACCOUNT_PULL_PLAYBACK_POLL_MS)
            } finally {
                accountPullsAwaitingPlayback.remove(scope)
            }
            try {
                if (isActivePersonalizationNamespace(scope.profileId)) enqueuePersonalizationSync(scope)
            } catch (error: Exception) {
                // A viewer switch makes this moot: the new viewer's refresh forces its own pull.
                Log.w(TAG, "Account pull after playback was not scheduled (${error.javaClass.simpleName})")
            }
        }
    }

    private suspend fun syncAccountFavorites(
        catalogClient: RemoteCatalogProviderClient,
        scope: PersonalizationScope,
        configurationRevision: Long,
    ) {
        if (database.pendingAccountFavoriteMutations(scope, limit = 1).isNotEmpty()) return
        val authority = captureAccountReadAuthority()
        if (authority.boundary.namespace != scope.profileId) throw StaleAccountGenerationException()
        val canonical = catalogClient.accountFavorites(scope.profileId)
        // Metadata is a separately guarded cache admission; favorite projection retains its
        // existing atomic owner/outbox merge after the bounded cache writes complete.
        cacheRemoteMedia(canonical.media, scope.providerId, configurationRevision, authority = authority)
        val changed = timedSynchronized(personalizationAccountLock, "IptvRepository.syncAccountFavorites") synchronized@ {
            requireAccountReadAuthority(authority)
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            database.mergeRemoteAccountFavorites(
                providerId = scope.providerId,
                accountNamespace = scope.profileId,
                serverMediaIds = canonical.serverMediaIds,
                complete = canonical.complete,
                expectedConfigurationRevision = configurationRevision,
                candidateMediaIds = favoriteCandidateMediaIds(canonical),
            )
        }
        if (changed > 0) {
            markChanged(RepositoryInvalidation.CATALOG, RepositoryInvalidation.PERSONALIZATION)
        }
    }

    private suspend fun syncAccountHiddenChannels(
        catalogClient: RemoteCatalogProviderClient,
        scope: PersonalizationScope,
    ) {
        if (database.pendingHiddenChannelMutations(scope, limit = 1).isNotEmpty()) return
        val seenCursors = hashSetOf<String>()
        val seenServerMediaIds = hashSetOf<String>()
        var cursor = ""
        var pages = 0
        var changed = false
        do {
            if (pages >= MAX_ACCOUNT_HIDDEN_CHANNEL_PAGES_PER_RUN) {
                throw ProviderException("Signed-in hidden channels exceeded their synchronization limit")
            }
            val page = catalogClient.hiddenChannelPreferences(
                expectedNamespace = scope.profileId,
                cursor = cursor,
                limit = ACCOUNT_HIDDEN_CHANNEL_PAGE_SIZE,
            )
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            if (page.items.any { !seenServerMediaIds.add(it.serverMediaId) }) {
                throw ProviderException("Signed-in hidden channels repeated an item across pages")
            }
            changed = database.mergeRemoteHiddenChannelPreferences(scope, page.items) > 0 || changed
            pages += 1
            val nextCursor = page.nextCursor
            if (nextCursor.isBlank()) break
            if (!seenCursors.add(nextCursor)) {
                throw ProviderException("Signed-in hidden channels repeated a pagination cursor")
            }
            cursor = nextCursor
        } while (true)
        if (changed) {
            markChanged(RepositoryInvalidation.CATALOG, RepositoryInvalidation.PERSONALIZATION)
        }
    }

    private suspend fun syncAccountProgress(
        catalogClient: RemoteCatalogProviderClient,
        scope: PersonalizationScope,
        configurationRevision: Long,
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val seenCursors = hashSetOf<String>()
        val seenServerMediaIds = hashSetOf<String>()
        val seenLocalMediaIds = hashSetOf<String>()
        val digestKey = accountProgressDigestKey(scope)
        val basisKey = "$digestKey/basis"
        val revisionKey = "$digestKey/revision"
        fun localBasis() = database.accountProgressImportBasis(scope.providerId, scope.profileId)
        val initialBasis = localBasis()
        val savedDigest = accountProgressImports.getString(digestKey, null)
        var knownRevision = accountProgressImports.getString(revisionKey, null)?.takeIf {
            initialBasis != null && initialBasis == accountProgressImports.getString(basisKey, null) &&
                savedDigest != null && accountProgressImportCurrent(savedDigest, savedDigest.substringBefore('@'))
        }
        val pages = mutableListOf<AccountProgressPage>()
        var cursor = ""
        do {
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            if (pages.size >= MAX_ACCOUNT_PROGRESS_PAGES_PER_RUN) {
                throw ProviderException("Signed-in progress exceeded its synchronization limit")
            }
            // A dozen serial page requests must not compete with a play that started meanwhile.
            if (PlaybackActivity.active) throw AccountPullOvertakenByPlaybackException()
            val page = catalogClient.accountProgress(
                expectedNamespace = scope.profileId,
                cursor = cursor,
                limit = ACCOUNT_PROGRESS_PAGE_SIZE,
                knownRevision = knownRevision.takeIf { cursor.isEmpty() },
            )
            if (page.unchanged) {
                if (knownRevision == null || page.snapshotRevision != knownRevision || cursor.isNotEmpty()) {
                    throw ProviderException("Unexpected unchanged progress snapshot")
                }
                if (!isActivePersonalizationNamespace(scope.profileId)) throw StaleAccountGenerationException()
                if (localBasis() == initialBasis) return
                knownRevision = null
                continue
            }
            page.items.forEach { item ->
                if (
                    !seenServerMediaIds.add(item.serverMediaId) ||
                    !seenLocalMediaIds.add(item.progress.mediaId)
                ) {
                    throw ProviderException("Signed-in progress repeated an item across pages")
                }
            }
            pages += page
            val nextCursor = page.nextCursor
            if (nextCursor.isBlank()) break
            if (!seenCursors.add(nextCursor)) {
                throw ProviderException("Signed-in progress repeated a pagination cursor")
            }
            cursor = nextCursor
        } while (true)
        if (!isActivePersonalizationNamespace(scope.profileId)) {
            throw StaleAccountGenerationException()
        }
        // Startup, every return to the foreground and every viewer switch force this pull, and
        // importing thousands of rows re-derives each work's cohort: on a Fire TV that held the
        // database for about a minute each time, while Details and Play waited behind it. The
        // same snapshot imported onto the same local basis changes nothing, so skip it.
        val items = pages.sumOf { it.items.size }
        val snapshotRevision = pages.first().snapshotRevision?.takeIf { revision ->
            pages.all { it.snapshotRevision == revision }
        }
        val basis = localBasis()
        val digest = basis
            ?.let { basis -> accountProgressSnapshotDigest(basis, pages) }
        if (digest != null && accountProgressImportCurrent(accountProgressImports.getString(digestKey, null), digest)) {
            accountProgressImports.edit().putString(basisKey, basis).putString(revisionKey, snapshotRevision).apply()
            Log.i(TAG, "event=account_progress_sync outcome=unchanged items=$items pages=${pages.size} " +
                "ms=${SystemClock.elapsedRealtime() - startedAt}")
            return
        }
        var changed = false
        var importedItems = 0
        pages.forEach { page ->
            if (!isActivePersonalizationNamespace(scope.profileId)) {
                throw StaleAccountGenerationException()
            }
            database.requireProviderConfigurationRevision(scope.providerId, configurationRevision)
            val rootEvidence = database.mergeRemoteExactWorkRoots(
                page.items.mapNotNull { it.progress.exactWorkRoot },
                scope.profileId, configurationRevision)
            changed = rootEvidence.changed || changed
            // After any viewing the digest differs, but only the few rows that changed need the
            // writer: each imported row costs several lookups and a cohort walk on a Fire TV.
            val differing = database.remoteProgressNotYetApplied(
                progress = page.items.filter { it.progress.exactWorkRootId !in rootEvidence.rejectedRootIds }
                    .map { it.progress.copy(exactWorkRoot = null) },
                accountNamespace = scope.profileId,
            )
            importedItems += differing.size
            changed = database.importRemoteProgressPage(
                progress = differing,
                accountNamespace = scope.profileId,
                providerId = scope.providerId,
                expectedConfigurationRevision = configurationRevision,
            ) || changed
        }
        // Recorded only after every page imported. The basis is re-read so a catalog sync or
        // provider edit that landed during the import leaves the next pull due in full.
        val completedDigest = database.accountProgressImportBasis(scope.providerId, scope.profileId)
            ?.let { basis -> accountProgressSnapshotDigest(basis, pages) }
        if (completedDigest != null && completedDigest == digest) {
            accountProgressImports.edit()
                .putString(digestKey, "$completedDigest@${System.currentTimeMillis()}")
                .putString(basisKey, basis)
                .putString(revisionKey, snapshotRevision)
                .apply()
        } else {
            accountProgressImports.edit().remove(digestKey).apply()
        }
        Log.i(TAG, "event=account_progress_sync outcome=imported items=$items imported=$importedItems " +
            "pages=${pages.size} changed=$changed ms=${SystemClock.elapsedRealtime() - startedAt}")
        if (changed) markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    private suspend fun syncAccountSubtitlePreferences(
        configuration: ProviderConfiguration,
        catalogClient: RemoteCatalogProviderClient,
        scope: PersonalizationScope,
    ) {
        if (
            database.subtitlePreferenceSyncDeferred(
                scope,
                configuration.profile.configurationRevision,
            )
        ) return
        try {
            val pendingMediaIds = database.pendingSubtitlePreferences(scope, limit = 100)
                .mapTo(mutableSetOf(), PendingSubtitlePreferenceMutation::localMediaId)
            if (pendingMediaIds.isEmpty()) {
                val remote = catalogClient.subtitlePreferences(scope.profileId)
                if (!isActivePersonalizationNamespace(scope.profileId)) {
                    throw StaleAccountGenerationException()
                }
                val localIds = database.localSubtitlePreferenceMediaIds(
                    providerId = scope.providerId,
                    serverMediaIds = remote.mapTo(mutableSetOf(), { it.serverMediaId }),
                )
                remote.forEach { item ->
                    val localMediaId = localIds[item.serverMediaId] ?: return@forEach
                    if (localMediaId in pendingMediaIds) return@forEach
                    subtitlePreferenceStore.merge(item.preference.copy(mediaId = localMediaId))
                }
            }
            database.clearSubtitlePreferenceSyncDeferral(scope)
        } catch (error: Exception) {
            val statusCode = error.progressHttpStatus()
            if (statusCode !in setOf(404, 405)) throw error
            val now = System.currentTimeMillis()
            database.deferSubtitlePreferenceSync(
                scope = scope,
                configurationRevision = configuration.profile.configurationRevision,
                unavailableUntil = now.coerceAtMost(Long.MAX_VALUE - SUBTITLE_ENDPOINT_REPROBE_DELAY_MS) +
                    SUBTITLE_ENDPOINT_REPROBE_DELAY_MS,
            )
            // Keep the semantic local preference and its outbox row. Other personalization work
            // can continue without retrying an endpoint an older catalog server does not expose.
            Log.w(TAG, "Subtitle preference sync deferred; catalog endpoint is unavailable (HTTP $statusCode)")
        }
    }

    internal suspend fun drainProgressOutbox(
        providerId: Long,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
    ) = withContext(Dispatchers.IO) {
        require(isActivePersonalizationNamespace(accountNamespace)) {
            "Progress account is not active"
        }
        // Provider deletion cascades both outbox and claim through foreign keys.
        val provider = database.provider(providerId) ?: return@withContext
        if (
            !accountNamespace.isAccountPersonalizationNamespace() &&
            accountCatalogAccess()?.activeNamespace(provider.serverUrl) != null
        ) {
            // A legacy outbox may never be relabelled merely because an account is now active.
            // First-account migration creates a separate deterministic account-scoped copy.
            throw StaleAccountGenerationException()
        }
        if (!provider.isCatalogServer()) {
            database.discardProgressSyncForLocalProvider(providerId)
            return@withContext
        }
        val client = remoteClient(provider)
        if (accountNamespace.isAccountPersonalizationNamespace()) {
            val configuration = currentProviderConfiguration(providerId) ?: return@withContext
            val changed = synchronizeAccountOutboxes(
                configuration,
                PersonalizationScope(providerId, accountNamespace),
            )
            if (database.completeProgressSyncSchedule(providerId, accountNamespace)) {
                enqueueClaimedProgressSync(ProgressSyncKey(providerId, accountNamespace))
            }
            val errorCleared =
                database.updateProviderProgressSyncError(provider.id, provider.configurationRevision, null)
            // A drain that skipped its pull and changed no outbox row has nothing new to publish.
            if (changed || errorCleared) markChanged(RepositoryInvalidation.PERSONALIZATION)
            return@withContext
        }
        while (true) {
            if (!isActivePersonalizationNamespace(accountNamespace)) {
                throw StaleAccountGenerationException()
            }
            val mutation = database.pendingProgressMutations(
                providerId,
                accountNamespace,
                limit = 1,
            ).firstOrNull() ?: break
            database.recordProgressMutationAttempt(mutation)
            val canonical = try {
                pushProgressMutation(client, mutation)
            } catch (error: Exception) {
                val statusCode = error.progressHttpStatus() ?: throw error
                if (statusCode == 401 || statusCode == 403) {
                    if (!accountNamespace.isAccountPersonalizationNamespace()) {
                        database.updateProviderProgressSyncError(
                            provider.id,
                            provider.configurationRevision,
                            "Progress sync: authentication failed (HTTP $statusCode); update provider credentials",
                        )
                        refreshProviders()
                    }
                    throw error
                }
                if (statusCode == 404 && materializeMissingServerEpisode(client, mutation)) {
                    try {
                        pushProgressMutation(client, mutation)
                    } catch (retryError: Exception) {
                        val retryStatus = retryError.progressHttpStatus() ?: throw retryError
                        if (retryError.isPermanentProgressRejection()) {
                            Log.w(TAG, "Discarding rejected progress event after episode refresh (HTTP $retryStatus)")
                            database.quarantineProgressMutation(mutation, retryStatus)
                            continue
                        }
                        throw retryError
                    }
                } else if (error.isPermanentProgressRejection()) {
                    // The event is structurally unsupported (for example an invalid content kind).
                    // Drop only this poison row so later ordered progress is not blocked forever.
                    Log.w(TAG, "Discarding rejected progress event (HTTP $statusCode)")
                    database.quarantineProgressMutation(mutation, statusCode)
                    continue
                } else {
                    throw error
                }
            }
            if (!isActivePersonalizationNamespace(accountNamespace)) {
                throw StaleAccountGenerationException()
            }
            database.importRemoteProgress(
                canonical.copy(mediaId = mutation.mediaId),
                forceMatchingEvent = canonical.eventId == mutation.progress.eventId,
                accountNamespace = accountNamespace,
            )
            database.acknowledgeProgressMutation(mutation)
        }
        if (database.completeProgressSyncSchedule(providerId, accountNamespace)) {
            enqueueClaimedProgressSync(ProgressSyncKey(providerId, accountNamespace))
        }
        database.updateProviderProgressSyncError(provider.id, provider.configurationRevision, null)
        markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    private suspend fun pushProgressMutation(
        client: RemoteCatalogProviderClient,
        mutation: PendingProgressMutation,
    ) = when (mutation.operation) {
        ProgressOutboxOperation.PUT -> client.pushProgress(
            mutation.serverMediaId,
            mutation.progress,
            mutation.accountNamespace,
        )
        ProgressOutboxOperation.DELETE -> client.removeProgress(
            mutation.serverMediaId,
            mutation.progress,
            mutation.accountNamespace,
        )
    }

    private suspend fun materializeMissingServerEpisode(
        client: RemoteCatalogProviderClient,
        mutation: PendingProgressMutation,
    ): Boolean {
        val episode = database.mediaById(mutation.mediaId)?.takeIf { it.type == ContentType.EPISODE } ?: return false
        val parentId = episode.metadata["series_id"].orEmpty()
        val parent = database.mediaById(parentId) ?: return false
        val provider = database.provider(mutation.providerId) ?: return false
        val details = client.seriesDetails(parent) ?: return false
        synchronized(personalizationAccountLock) {
            if (!isActivePersonalizationNamespace(mutation.accountNamespace)) throw StaleAccountGenerationException()
            database.upsertSeriesEpisodes(parent, details.seasons, provider.configurationRevision)
        }
        return true
    }

    fun schedulePeriodicSync(provider: ProviderProfile) {
        if (!provider.enabled) {
            workManager.cancelUniqueWork(periodicWorkName(provider.id))
            return
        }
        val intervalHours = provider.syncIntervalHours.coerceAtLeast(1).toLong()
        val request = PeriodicWorkRequestBuilder<ProviderSyncWorker>(intervalHours, TimeUnit.HOURS)
            .setInputData(Data.Builder().putLong(ProviderSyncWorker.KEY_PROVIDER_ID, provider.id).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, SYNC_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .setInitialDelay(intervalHours, TimeUnit.HOURS)
            .addTag(ProviderSyncWorker.TAG)
            .build()
        workManager.enqueueUniquePeriodicWork(periodicWorkName(provider.id), ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    suspend fun syncProvider(
        providerId: Long,
        requestScope: ProviderRequestScope? = null,
        progress: (String, Int, Int) -> Unit = { _, _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val activeSyncJob: Job? = currentCoroutineContext()[Job]
        fun ensureSyncActive() {
            activeSyncJob?.ensureActive()
            if (requestScope != null && providerFactory.isRequestScopeCancelled(requestScope)) {
                throw CancellationException("Provider synchronization was cancelled")
            }
        }
        syncLockFor(providerId).withLock {
            ensureSyncActive()
            val configuration = currentProviderConfiguration(providerId) ?: error("Provider not found")
            val profile = configuration.profile
            try {
                val client = providerFactory.create(profile, configuration.secrets, requestScope)
                val validation = client.validate()
                ensureSyncActive()
                if (!validation.valid) error(validation.message)
                if (profile.type == ProviderType.CATALOG_SERVER) {
                    ensureSyncActive()
                    val updated = database.updateProviderSync(
                        providerId,
                        profile.configurationRevision,
                        System.currentTimeMillis(),
                        null,
                    )
                    if (!updated) throw ProviderSyncSupersededException()
                    refreshProviders()
                    // Catalog screens read the server live, so a routine status check changes
                    // nothing they show. Reload them only after a first or recovered sync, or when
                    // the server's catalog counts moved while the app was running.
                    val previousSummary = catalogServerStatusSummaries.put(providerId, validation.accountSummary)
                    val catalogChanged = profile.lastSyncAt == null || profile.lastSyncError != null ||
                        (previousSummary != null && previousSummary != validation.accountSummary)
                    if (catalogChanged) {
                        markChanged(RepositoryInvalidation.PROVIDERS, RepositoryInvalidation.CATALOG)
                    } else {
                        markChanged(RepositoryInvalidation.PROVIDERS)
                    }
                    return@withLock
                }
                val loggedProgress: (String, Int, Int) -> Unit = { phase, current, total ->
                    ensureSyncActive()
                    Log.i(TAG, "Provider $providerId sync: $phase ($current/$total)")
                    progress(phase, current, total)
                }
                if (client is StreamingProviderClient) {
                    client.syncCatalog(
                        replaceCatalog = { writeCatalog ->
                            database.replaceCatalogStreaming(
                                providerId = providerId,
                                preferIncomingWatchState = client.preferIncomingWatchState,
                                expectedConfigurationRevision = profile.configurationRevision,
                                beforePublish = ::ensureSyncActive,
                                writeCatalog = writeCatalog,
                            )
                        },
                        replacePrograms = { writeProgram ->
                            database.replaceProgramsStreaming(
                                providerId = providerId,
                                expectedConfigurationRevision = profile.configurationRevision,
                                beforePublish = ::ensureSyncActive,
                                writeProgram = writeProgram,
                            )
                        },
                        progress = loggedProgress,
                    )
                } else {
                    val catalog = client.fetchCatalog(loggedProgress)
                    ensureSyncActive()
                    val retainedTypes = catalog.preserveMediaTypes
                    val replacementCategories = catalog.categories.filterNot { it.type in retainedTypes } +
                        retainedTypes.flatMap { database.categories(providerId, it) }
                    val replacementMedia = catalog.media.filterNot { it.type in retainedTypes } +
                        retainedTypes.flatMap { database.mediaForProviderType(providerId, it) }
                    require(replacementMedia.isNotEmpty()) {
                        "${profile.type.label} returned no playable channels, movies, or series"
                    }
                    database.replaceCatalog(
                        providerId = providerId,
                        categories = replacementCategories,
                        media = replacementMedia,
                        preferIncomingWatchState = profile.type == ProviderType.JELLYFIN,
                        expectedConfigurationRevision = profile.configurationRevision,
                        beforePublish = ::ensureSyncActive,
                    )
                    if (catalog.epgProgramsAuthoritative) {
                        database.replacePrograms(
                            providerId,
                            catalog.epgPrograms,
                            expectedConfigurationRevision = profile.configurationRevision,
                            beforePublish = ::ensureSyncActive,
                        )
                    } else {
                        loggedProgress("Guide unavailable; keeping the previous guide", 0, 0)
                    }
                }
                ensureSyncActive()
                database.prunePrograms(System.currentTimeMillis() - 3L * 24 * 60 * 60_000L)
                val updated = database.updateProviderSync(
                    providerId,
                    profile.configurationRevision,
                    System.currentTimeMillis(),
                    null,
                )
                if (!updated) throw ProviderSyncSupersededException()
                refreshProviders()
                markChanged(RepositoryInvalidation.PROVIDERS, RepositoryInvalidation.CATALOG)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (superseded: ProviderSyncSupersededException) {
                Log.i(TAG, "Provider $providerId sync was superseded by a configuration change")
                throw superseded
            } catch (error: Exception) {
                ensureSyncActive()
                Log.e(TAG, "Provider $providerId sync failed", error)
                database.updateProviderSync(
                    providerId,
                    profile.configurationRevision,
                    profile.lastSyncAt,
                    providerSyncFailureMessage(error),
                )
                refreshProviders()
                markChanged(RepositoryInvalidation.PROVIDERS)
                throw error
            }
        }
    }

    private suspend fun <T> withOwnedRead(read: suspend () -> T): T = withAccountRead { read() }

    private suspend fun <T> withAccountRead(read: suspend (AccountReadAuthority) -> T): T {
        // Preserve the caller's owner even if a transition runs before IO starts the read.
        val requestedBoundary = personalizationBoundary.value
        return withContext(Dispatchers.IO) {
            val authority = captureAccountReadAuthority()
            if (authority.boundary != requestedBoundary) throw CancellationException("Stale requested account boundary")
            val result = read(authority)
            requireAccountReadAuthority(authority)
            result
        }
    }

    internal suspend fun searchAssistance(query: String, type: ContentType?, expectedBoundary: PersonalizationBoundary): dev.mohamed.openiptv.account.SearchAssistance =
        withAccountRead { authority ->
            if (authority.boundary != expectedBoundary) throw CancellationException("Stale search account")
            accountSearchClient(expectedBoundary)?.suggestions(query, type) ?: dev.mohamed.openiptv.account.SearchAssistance()
        }

    internal suspend fun recordSearchQuery(query: String, type: ContentType?, expectedBoundary: PersonalizationBoundary) =
        withAccountRead { authority ->
            if (authority.boundary != expectedBoundary) throw CancellationException("Stale search account")
            accountSearchClient(expectedBoundary)?.record(query, type)
            Unit
        }

    internal suspend fun deleteSearchQuery(recent: dev.mohamed.openiptv.account.RecentSearch?, expectedBoundary: PersonalizationBoundary) =
        withAccountRead { authority ->
            if (authority.boundary != expectedBoundary) throw CancellationException("Stale search account")
            accountSearchClient(expectedBoundary)?.remove(recent)
            Unit
        }

    private fun accountSearchClient(boundary: PersonalizationBoundary): dev.mohamed.openiptv.account.AccountSearchClient? {
        val access = accountCatalogAccess() ?: return null
        val base = database.providers().firstOrNull { provider ->
            provider.enabled && provider.isCatalogServer() && access.activeNamespace(provider.serverUrl) == boundary.namespace
        }?.serverUrl ?: return null
        return dev.mohamed.openiptv.account.AccountSearchClient(access, base, boundary.namespace)
    }

    suspend fun providersSnapshot(): List<ProviderProfile> = withOwnedRead { database.providers() }

    suspend fun catalogProviderAliases(providers: List<ProviderProfile>): Map<Long, Long> =
        withOwnedRead {
            providerMutationLock.withLock {
                val configurations = providers.mapNotNull { supplied ->
                    val profile = database.provider(supplied.id) ?: return@mapNotNull null
                    database.providerSecretMutation(profile.id)?.let(::finalizeProviderSecretMutation)
                    try {
                        ProviderConfiguration(profile, vault.get(profile.id))
                    } catch (_: StoredProviderCredentialsUnavailableException) {
                        null
                    }
                }
                configurations.associate { it.profile.id to it.profile.id } +
                    canonicalCatalogProviderIds(configurations)
            }
        }

    suspend fun providerSnapshot(providerId: Long): ProviderProfile? = withOwnedRead {
        database.provider(providerId)
    }

    suspend fun providerConfiguration(providerId: Long): ProviderConfiguration? = withOwnedRead {
        providerMutationLock.withLock {
            val profile = database.provider(providerId) ?: return@withLock null
            database.providerSecretMutation(providerId)?.let(::finalizeProviderSecretMutation)
            try {
                ProviderConfiguration(profile, vault.get(providerId))
            } catch (_: StoredProviderCredentialsUnavailableException) {
                ProviderConfiguration(
                    profile = profile,
                    secrets = ProviderSecrets(),
                    credentialsUnavailable = true,
                )
            }
        }
    }
    suspend fun categories(providerId: Long?, type: ContentType): List<Category> =
        withOwnedRead { categoriesInternal(providerId, type).items }

    suspend fun footballFixtures(providerId: Long?, fromAt: Long, toAt: Long): List<FootballFixture> =
        withOwnedRead {
            if (fromAt >= toAt) return@withOwnedRead emptyList()
            val providers = database.providers()
                .enabledLibraryProviders()
                .filter { provider -> provider.isCatalogServer() && (providerId == null || provider.id == providerId) }
            if (providers.isEmpty()) return@withOwnedRead emptyList()
            aggregateProviderReads(providers) { provider ->
                remoteClient(provider).footballFixtures(fromAt, toAt).also { requireCurrentRevision(provider) }
            }
                .distinctBy { fixture ->
                    listOf(
                        fixture.id,
                        fixture.kickoffAt.toString(),
                        fixture.homeTeam.lowercase(),
                        fixture.awayTeam.lowercase(),
                        fixture.broadcaster.lowercase(),
                    )
                }
                .sortedWith(compareBy<FootballFixture> { it.kickoffAt }.thenBy(FootballFixture::id))
                .take(MAX_FOOTBALL_FIXTURES)
        }

    /** The match centre from the catalog that listed the fixture; null when it has none. */
    suspend fun footballMatch(providerId: Long, fixtureId: String): FootballMatchDetails? =
        withOwnedRead {
            val provider = database.providers()
                .enabledLibraryProviders()
                .firstOrNull { provider -> provider.isCatalogServer() && provider.id == providerId }
                ?: return@withOwnedRead null
            remoteClient(provider).footballMatch(fixtureId).also { requireCurrentRevision(provider) }
        }

    /** Live and upcoming sports broadcasts from the catalog servers, live first as served. */
    suspend fun sportsEvents(providerId: Long?): List<SportsEvent> =
        withOwnedRead {
            val providers = database.providers()
                .enabledLibraryProviders()
                .filter { provider -> provider.isCatalogServer() && (providerId == null || provider.id == providerId) }
            if (providers.isEmpty()) return@withOwnedRead emptyList()
            aggregateProviderReads(providers) { provider ->
                remoteClient(provider).sportsEvents().also { requireCurrentRevision(provider) }
            }
                .distinctBy { event -> event.providerId to event.id }
                .take(MAX_SPORTS_EVENTS)
        }

    /**
     * The catalog whose Live TV directory the Live TV tab shows: the chosen provider when it is a
     * catalog, otherwise the first enabled one. Null when no catalog serves Live TV.
     */
    suspend fun liveDirectoryProviderId(providerId: Long?): Long? = withOwnedRead {
        liveDirectoryProvider(providerId)?.id
    }

    private fun liveDirectoryProvider(providerId: Long?): ProviderProfile? =
        database.providers().enabledLibraryProviders()
            .firstOrNull { provider -> provider.isCatalogServer() && (providerId == null || provider.id == providerId) }

    /** Null when the catalog predates the live directory, so the tab keeps its category rows. */
    suspend fun liveDirectory(providerId: Long, includeLocked: Boolean): LiveDirectory? = withOwnedRead {
        val provider = liveDirectoryProvider(providerId) ?: return@withOwnedRead null
        withProviderReadTimeout(providerUiReadTimeoutMs) {
            LiveRead(remoteClient(provider).liveDirectory(includeLocked))
        }.value.also { requireCurrentRevision(provider) }
    }

    /** One page of a region's channels; their streams join the local cache, with the viewer's state. */
    suspend fun liveChannels(
        providerId: Long,
        region: String,
        genre: String?,
        cursor: String?,
        limit: Int,
        includeLocked: Boolean,
    ): LiveChannelPage? = withOwnedRead {
        val provider = liveDirectoryProvider(providerId) ?: return@withOwnedRead null
        val authority = captureAccountReadAuthority()
        val page = withProviderReadTimeout(providerUiReadTimeoutMs) {
            LiveRead(remoteClient(provider).liveChannels(region, genre, cursor, limit, includeLocked))
        }.value ?: return@withOwnedRead null
        page.copy(items = cacheLiveChannels(page.items, provider, authority))
    }

    /** The channels of these saved or recent live entries, in their order. */
    suspend fun liveChannelsFor(providerId: Long, entries: List<MediaEntry>, includeLocked: Boolean): List<LiveChannel>? =
        withOwnedRead {
            val provider = liveDirectoryProvider(providerId) ?: return@withOwnedRead null
            val wanted = entries.filter { it.isLive && it.providerId == provider.id }
            if (wanted.isEmpty()) return@withOwnedRead emptyList()
            val authority = captureAccountReadAuthority()
            val channels = withProviderReadTimeout(providerUiReadTimeoutMs) {
                LiveRead(remoteClient(provider).liveChannelsForMedia(wanted, includeLocked))
            }.value ?: return@withOwnedRead null
            cacheLiveChannels(channels, provider, authority)
        }

    /** One channel with all of its streams, for choosing a source. */
    suspend fun liveChannel(providerId: Long, id: String): LiveChannel? = withOwnedRead {
        val provider = liveDirectoryProvider(providerId) ?: return@withOwnedRead null
        val authority = captureAccountReadAuthority()
        val channel = withProviderReadTimeout(providerUiReadTimeoutMs) {
            LiveRead(remoteClient(provider).liveChannel(id))
        }.value ?: return@withOwnedRead null
        cacheLiveChannels(listOf(channel), provider, authority).firstOrNull()
    }

    private suspend fun cacheLiveChannels(
        channels: List<LiveChannel>,
        provider: ProviderProfile,
        authority: AccountReadAuthority,
    ): List<LiveChannel> {
        val streams = channels.flatMap(LiveChannel::streams).distinctBy(MediaEntry::id)
        if (streams.isEmpty()) return channels
        val hydrated = cacheRemoteMedia(streams, provider.id, provider.configurationRevision, authority = authority)
            .associateBy(MediaEntry::id)
        return channels.map { channel -> channel.copy(streams = channel.streams.map { hydrated[it.id] ?: it }) }
    }

    private class LiveRead<T>(val value: T)

    private suspend fun categoriesInternal(providerId: Long?, type: ContentType): LibraryCategoryRead {
        val providers = database.providers()
        if (providerId != null) {
            val provider = providers.firstOrNull { it.id == providerId }
                ?: return LibraryCategoryRead(emptyList(), emptyMap())
            if (provider.isCatalogServer()) {
                val remote = withProviderReadTimeout(providerUiReadTimeoutMs) {
                    remoteClient(provider).remoteCategorySnapshot(
                        type = type,
                        includeLocked = true,
                        includeStale = false,
                    )
                }.also { requireCurrentRevision(provider) }
                return LibraryCategoryRead(
                    items = remote.items,
                    catalogGenerations = remote.catalogGeneration?.let { mapOf(provider.id to it) }.orEmpty(),
                )
            } else {
                return LibraryCategoryRead(database.categories(providerId, type), emptyMap())
            }
        }
        val reads = aggregateProviderReads(providers.enabledLibraryProviders()) { provider ->
            listOf(
                if (provider.isCatalogServer()) {
                    val remote = remoteClient(provider).remoteCategorySnapshot(
                        type = type,
                        includeLocked = true,
                        includeStale = false,
                    ).also { requireCurrentRevision(provider) }
                    CatalogRead(provider.id, remote.items, remote.catalogGeneration)
                } else {
                    CatalogRead(provider.id, database.categories(provider.id, type), null)
                },
            )
        }
        return LibraryCategoryRead(
            items = reads.flatMap(CatalogRead<Category>::items)
                .sortedWith(compareBy<Category> { it.sortOrder }.thenBy { it.name.lowercase() }),
            catalogGenerations = reads.catalogGenerations(),
        )
    }

    suspend fun media(type: ContentType, filter: LibraryFilter, limit: Int = 5_000, includeLocked: Boolean = true): List<MediaEntry> =
        withOwnedRead {
            mediaInternal(type, filter, limit, includeLocked).withTrackObservations()
        }

    suspend fun cachedMedia(
        type: ContentType,
        filter: LibraryFilter,
        limit: Int,
        includeLocked: Boolean = true,
    ): List<MediaEntry> = withOwnedRead {
        if (filter.query.isNotBlank()) return@withOwnedRead emptyList()
        database.queryMedia(type, filter, limit, includeLocked).withTrackObservations()
    }

    /**
     * Bounded live candidates, including saved channels outside the provider's first page.
     * Cached reads never wait on EPG or HTTP; refresh failures retain those usable candidates.
     */
    suspend fun liveRecommendations(
        providerId: Long? = null,
        includeLocked: Boolean = true,
        limit: Int = 30,
        refresh: Boolean = false,
    ): List<MediaEntry> = withAccountRead { authority ->
        if (limit <= 0) return@withAccountRead emptyList()
        val providers = database.providers().enabledLibraryProviders()
            .filter { providerId == null || it.id == providerId }
        if (providers.isEmpty()) return@withAccountRead emptyList()
        val providerIds = providers.mapTo(hashSetOf(), ProviderProfile::id)
        // The policy follows the captured viewer, so it cannot leak across a household switch.
        val kidsViewer = database.isKidsViewerNamespace(authority.boundary.namespace)
        @Suppress("NAME_SHADOWING")
        val includeLocked = includeLocked && !kidsViewer
        val kidsCategories = if (kidsViewer) {
            providers.flatMap { database.categories(it.id, ContentType.LIVE) }
                .filter { !it.synthetic && KidsLivePolicy.isKidsCategory(it) }
        } else {
            emptyList()
        }
        val kidsKeys = kidsCategories.mapTo(hashSetOf()) { it.providerId to it.remoteId }
        fun admitted(entry: MediaEntry) = !kidsViewer || KidsLivePolicy.eligible(entry, kidsKeys)
        val signals = providers.flatMap { provider ->
            database.queryMedia(ContentType.LIVE,
                LibraryFilter(providerId = provider.id, favoritesOnly = true), 30, includeLocked) +
                database.queryMedia(ContentType.LIVE,
                    LibraryFilter(providerId = provider.id, sortMode = SortMode.RECENTLY_WATCHED), 60, includeLocked)
                    .filter { it.lastPlayedAt != null }
        }.distinctBy(MediaEntry::id).filter(::admitted)
        val now = System.currentTimeMillis()
        val perProviderLimit = (240 / providers.size).coerceIn(30, 120)
        val candidates = signals.toMutableList()
        providers.forEach { provider ->
            candidates += database.queryMedia(ContentType.LIVE,
                LibraryFilter(providerId = provider.id), perProviderLimit, includeLocked).filter(::admitted)
        }
        val preferred = LiveRecommendations.preferredCategories(signals, now, includeLocked)
        // Reserve two category samples for discovery, even with a long favorites list.
        val categories = providers.flatMap { database.categories(it.id, ContentType.LIVE) }
            .filter { !it.hidden && (includeLocked || !it.locked) && !it.synthetic }
            .map { it.providerId to it.remoteId }.distinct()
        val discoveryGroups = categories.filterNot { it in preferred }.groupBy { it.first }.values.toList()
        // Sources whose cached channels carry the catalog's labels; their unlabelled copies are stale.
        val labelling = candidates.filter(MediaEntry::hasCatalogLiveKind).mapTo(hashSetOf(), MediaEntry::providerId)
        val categorySamples = mutableMapOf<Pair<Long, String>, List<MediaEntry>>()
        fun categorySample(key: Pair<Long, String>) = categorySamples.getOrPut(key) {
            database.queryMedia(ContentType.LIVE,
                LibraryFilter(providerId = key.first, categoryRemoteId = key.second), 40, includeLocked).filter(::admitted)
        }
        val sampledCategories = if (kidsViewer) {
            // Kids discovery samples family categories explicitly, so it can reach channels far
            // beyond the first catalog page. Categories the viewer already enjoys come first.
            val kidsGroups = kidsCategories.map { it.providerId to it.remoteId }.distinct()
                .sortedBy { key -> preferred.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it } }
                .groupBy { it.first }.values.toList()
            sequence {
                for (index in 0 until (kidsGroups.maxOfOrNull { it.size } ?: 0)) {
                    kidsGroups.forEach { group -> group.getOrNull(index)?.let { yield(it) } }
                }
            }.take(KIDS_LIVE_SAMPLED_CATEGORIES).toList()
        } else {
            val discovery = sequence {
                for (index in 0 until (discoveryGroups.maxOfOrNull { it.size } ?: 0)) {
                    discoveryGroups.forEach { group -> group.getOrNull(index)?.let { yield(it) } }
                }
            }.take(LIVE_DISCOVERY_PROBES)
                // A category of loops or scenery has nothing to discover: look a little further.
                .filter { key -> categorySample(key).any { LiveRecommendations.discoverable(it, key.first in labelling) } }
                .take(2).toList()
            (preferred.take(2) + discovery).distinct()
        }
        sampledCategories.forEach { key -> candidates += categorySample(key) }
        if (kidsViewer && candidates.isEmpty() && !refresh) return@withAccountRead emptyList()
        if (refresh) {
            // Optional discovery cannot hold Home behind a slow source, and never queries EPG.
            val filters = listOf(LibraryFilter(providerId = providerId)).takeUnless { kidsViewer }.orEmpty() +
                sampledCategories.map { (id, category) ->
                    LibraryFilter(providerId = id, categoryRemoteId = category)
                }
            val refreshed = arrayOfNulls<List<MediaEntry>>(filters.size)
            withTimeoutOrNull(3_000L) {
                coroutineScope {
                    filters.mapIndexed { index, filter ->
                        async {
                            val fresh = try {
                                // An all-provider read already owns the shared provider budget.
                                if (filter.providerId == null) {
                                    mediaInternal(ContentType.LIVE, filter, 120, includeLocked)
                                } else providerUiReadBudget.withPermit {
                                    mediaInternal(ContentType.LIVE, filter,
                                        if (filter.categoryRemoteId == null) 120 else 40, includeLocked)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
                                emptyList()
                            }
                            // Keep completed samples even if another source exhausts the budget.
                            refreshed[index] = fresh
                        }
                    }.awaitAll()
                }
            }
            // Network completion order must not shuffle ties between otherwise equal channels.
            refreshed.filterNotNull().forEach { candidates += it.filter(::admitted) }
        }
        val refreshedGuide = mutableMapOf<String, List<Program>>()
        val refreshedHistory = mutableMapOf<String, Program>()
        if (refresh) {
            val shortlist = LiveRecommendations.rank(candidates.associateBy(MediaEntry::id).values.toList(),
                now = System.currentTimeMillis(), includeLocked = includeLocked, limit = 24)
            // Initial publication is local. Programme enrichment shares a separate, bounded budget.
            withTimeoutOrNull(2_000L) {
                coroutineScope {
                    val current = async {
                        try {
                            refreshedGuide.putAll(currentPrograms(shortlist))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
                        }
                    }
                    val history = signals.filter { it.lastPlayedAt != null && it.lastPlayedAt in (now - 7 * 86_400_000L)..now }
                        .sortedByDescending { it.lastPlayedAt }.take(6).map { entry ->
                            async {
                                val provider = providers.first { it.id == entry.providerId }
                                if (!provider.supportsRemotePrograms()) return@async
                                val at = checkNotNull(entry.lastPlayedAt)
                                try {
                                    val programme = remoteProgramsForEntry(provider, entry, at, at + 1)
                                        .firstOrNull { it.isNow(at) }
                                    if (programme != null) synchronized(refreshedHistory) {
                                        refreshedHistory[entry.id] = programme
                                    }
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
                                }
                            }
                        }
                    current.await()
                    history.awaitAll()
                }
            }
        }
        requireAccountReadAuthority(authority)
        providers.forEach(::requireCurrentRevision)
        // Re-read user controls after optional I/O so hiding/unfavoriting applies immediately.
        val current = database.withStoredUserState(candidates.filter { it.providerId in providerIds }
            .associateBy(MediaEntry::id).values.toList()).filter(::admitted)
        val programs = buildMap {
            current.groupBy(MediaEntry::providerId).forEach { (id, entries) ->
                val guide = database.currentAndNextPrograms(id, entries.map { it.programChannelId() })
                entries.forEach { put(it.id, refreshedGuide[it.id] ?: guide[it.programChannelId()].orEmpty()) }
            }
        }
        val watchedPrograms = buildMap {
            putAll(refreshedHistory)
            current.filter { it.lastPlayedAt != null && it.lastPlayedAt in (now - 90 * 86_400_000L)..now }
                .groupBy(MediaEntry::providerId).forEach { (id, entries) ->
                    val viewedAt = entries.groupBy { it.programChannelId() }
                        .mapValues { (_, channels) -> channels.maxOf { checkNotNull(it.lastPlayedAt) } }
                    val guide = database.programsAtViewingTimes(id, viewedAt)
                    entries.forEach { entry -> guide[entry.programChannelId()]?.let { if (!containsKey(entry.id)) put(entry.id, it) } }
                }
        }
        LiveRecommendations.rank(current, programs = programs, watchedPrograms = watchedPrograms,
            now = System.currentTimeMillis(), includeLocked = includeLocked,
            limit = limit.coerceAtMost(30)).withTrackObservations()
    }

    suspend fun librarySnapshotPage(
        type: ContentType,
        filter: LibraryFilter,
        pageSize: Int,
        includeLocked: Boolean = true,
    ): LibrarySnapshotPage = withAccountRead { authority ->
        val providers = database.providers()
        val targetProvider = providers.canonicalLibraryTargetProvider(filter)
        if (targetProvider.canPageRemotely(type, filter)) {
            checkNotNull(targetProvider)
            val remote = withProviderReadTimeout(providerUiReadTimeoutMs) {
                remoteClient(targetProvider).remoteCatalogSnapshot(
                    type = type,
                    filter = filter.copy(providerId = targetProvider.id),
                    pageSize = pageSize,
                    includeLocked = includeLocked,
                    includeStale = false,
                )
            }
            requireCurrentRevision(targetProvider)
            val accepted = cacheRemoteMedia(
                remote.media.items,
                targetProvider.id,
                targetProvider.configurationRevision,
                authority = authority,
            ).withTrackObservations()
            return@withAccountRead LibrarySnapshotPage(
                categories = remote.categories,
                media = LibraryMediaPage(
                    items = accepted,
                    nextCursor = remote.media.nextCursor.takeIf(String::isNotBlank),
                ),
            )
        }
        repeat(MAX_LIBRARY_SNAPSHOT_RESTARTS + 1) {
            val snapshot = coroutineScope {
                val categories = async { categoriesInternal(filter.providerId, type) }
                val media = async {
                    libraryMediaPageReadInternal(
                        type = type,
                        filter = filter,
                        pageSize = pageSize,
                        includeLocked = includeLocked,
                        cacheRemoteResult = false,
                    )
                }
                categories.await() to media.await()
            }
            val categories = snapshot.first
            val media = snapshot.second
            if (catalogSnapshotsAgree(categories.catalogGenerations, media.catalogGenerations)) {
                val acceptedItems = cacheAcceptedCatalogMedia(media.page.items, authority)
                return@withAccountRead LibrarySnapshotPage(
                    categories = categories.items,
                    media = media.page.copy(items = acceptedItems.withTrackObservations()),
                )
            }
        }
        throw LibrarySnapshotChangedException()
    }

    /**
     * Returns a compact catalog subset already stored on this device without contacting a
     * provider. Root browse routes use it as an immediate, stale-while-revalidate bootstrap;
     * [librarySnapshotPage] remains the authoritative refresh and replaces these rows when it
     * completes.
     */
    suspend fun cachedLibraryBootstrapPage(
        type: ContentType,
        filter: LibraryFilter,
        pageSize: Int,
        includeLocked: Boolean = true,
    ): LibrarySnapshotPage = withOwnedRead {
        // Cached rows are a browse bootstrap, not an independent search index.
        // A query waits for its authoritative source instead of briefly showing
        // a different locally matched and ordered result set.
        if (filter.query.isNotBlank()) {
            return@withOwnedRead LibrarySnapshotPage(emptyList(), LibraryMediaPage(emptyList(), null))
        }
        val media = database.queryMedia(type, filter, pageSize, includeLocked).withTrackObservations()
        LibrarySnapshotPage(
            categories = database.categoriesForMedia(media),
            media = LibraryMediaPage(
                items = media,
                nextCursor = null,
            ),
        )
    }

    suspend fun libraryMediaPage(
        type: ContentType,
        filter: LibraryFilter,
        pageSize: Int,
        cursor: String = "",
        includeLocked: Boolean = true,
    ): LibraryMediaPage = libraryMediaPageReadInternal(
        type = type,
        filter = filter,
        pageSize = pageSize,
        cursor = cursor,
        includeLocked = includeLocked,
        cacheRemoteResult = true,
    ).page.let { page -> page.copy(items = page.items.withTrackObservations()) }

    private suspend fun libraryMediaPageReadInternal(
        type: ContentType,
        filter: LibraryFilter,
        pageSize: Int,
        cursor: String = "",
        includeLocked: Boolean,
        cacheRemoteResult: Boolean,
    ): LibraryMediaPageRead = withContext(Dispatchers.IO) {
        if (pageSize <= 0) {
            return@withContext LibraryMediaPageRead(LibraryMediaPage(emptyList(), null), emptyMap())
        }
        val providers = database.providers()
        val targetProvider = providers.canonicalLibraryTargetProvider(filter)
        if (targetProvider.canPageRemotely(type, filter)) {
            checkNotNull(targetProvider)
            val authority = captureAccountReadAuthority()
            val page: RemoteMediaPage = try {
                withProviderReadTimeout(providerUiReadTimeoutMs) {
                    remoteClient(targetProvider).remoteMediaPage(
                        type = type,
                        filter = filter.copy(providerId = targetProvider.id),
                        cursor = cursor,
                        pageSize = pageSize,
                        includeLocked = includeLocked,
                        includeStale = false,
                    )
                }
            } catch (error: HttpException) {
                if (cursor.isNotBlank() && error.statusCode == 409 && error.errorCode == "stale_cursor") {
                    throw LibrarySnapshotChangedException()
                }
                throw error
            }
            return@withContext LibraryMediaPageRead(
                page = LibraryMediaPage(
                    items = if (cacheRemoteResult) {
                        cacheRemoteMedia(page.items, targetProvider.id, targetProvider.configurationRevision, authority = authority)
                    } else {
                        requireCurrentRevision(targetProvider)
                        database.withStoredUserState(page.items)
                    },
                    nextCursor = page.nextCursor.takeIf(String::isNotBlank),
                ),
                catalogGenerations = page.catalogGeneration?.let { mapOf(targetProvider.id to it) }.orEmpty(),
            )
        }
        if (cursor.isNotBlank()) {
            return@withContext LibraryMediaPageRead(LibraryMediaPage(emptyList(), null), emptyMap())
        }
        val media = mediaReadInternal(type, filter, pageSize, includeLocked, cacheRemoteResult)
        LibraryMediaPageRead(
            page = LibraryMediaPage(items = media.items, nextCursor = null),
            catalogGenerations = media.catalogGenerations,
        )
    }

    suspend fun cachedMedia(id: String): MediaEntry? = withOwnedRead {
        currentPendingSearchMedia(id)?.entry?.let { return@withOwnedRead it.withTrackObservations() }
        database.mediaById(id)?.let { database.withCurrentExactWorkContext(listOf(it)).single() }?.withTrackObservations()
    }

    suspend fun refreshUserState(entries: List<MediaEntry>): List<MediaEntry> = withOwnedRead {
        database.withCurrentExactWorkContext(
            database.withStoredUserState(database.withStoredRootMetadata(entries)),
        ).withTrackObservations()
    }

    /** Local, account-owned history keyed by the exact requested provider edition. */
    internal suspend fun cachedWatchHistory(entries: List<MediaEntry>): Map<String, MediaWatchHistory> = withOwnedRead {
        database.cachedWatchHistory(entries)
    }

    internal suspend fun cachedSeriesDetails(mediaId: String): CachedSeriesDetails? = withOwnedRead {
        database.cachedSeriesDetails(mediaId)?.let { cached ->
            cached.copy(details = cached.details.copy(series = cached.details.series.withTrackObservations()))
        }
    }

    /** Recover the saved selected-provider target without awaiting its complete episode list. */
    internal suspend fun recoverSavedSeriesEpisode(mediaId: String): CachedSeriesDetails? = withOwnedRead {
        val boundary = personalizationBoundary.value
        database.cachedSavedSeriesEpisodeDetails(mediaId)?.let { return@withOwnedRead it }
        val target = database.savedSeriesEpisodeTarget(mediaId) ?: return@withOwnedRead null
        val snapshot = currentProviderMediaClient(mediaId) ?: return@withOwnedRead null
        if (snapshot.configurationRevision != target.snapshot.providerConfigurationRevision ||
            snapshot.entry.providerId != target.series.providerId || snapshot.entry.remoteId != target.series.remoteId) {
            return@withOwnedRead null
        }
        val client = snapshot.client as? RemoteCatalogProviderClient ?: return@withOwnedRead null
        val episode = withProviderReadTimeout(providerUiReadTimeoutMs) {
            listOfNotNull(client.remoteSeriesEpisode(target.series, target.snapshot.mediaId))
        }.singleOrNull() ?: return@withOwnedRead null
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(boundary)
            val recovered = database.cacheRecoveredSeriesEpisode(target, episode, boundary.namespace)
            if (recovered.materialized) {
                videoTrackObservations.recordTrustedCatalogObservations(listOf(episode))
                markChanged(RepositoryInvalidation.PERSONALIZATION)
            }
            recovered.cached?.let { result ->
                result.copy(details = result.details.copy(series = result.details.series.withTrackObservations()))
            }
        }
    }

    /**
     * All enabled owned providers participate, independently of the current library/search filter.
     * A movie's copies keep the last catalog order this process saw for it.
     */
    internal suspend fun cachedSeriesVersions(mediaId: String, includeLocked: Boolean = true): List<MediaEntry> =
        withOwnedRead {
            val entry = database.mediaById(mediaId)?.takeIf { it.type in VERSIONED_MEDIA_TYPES }
                ?: return@withOwnedRead emptyList()
            val versions = database.withCurrentExactWorkContext(database.exactWorkMediaVersions(entry.id))
                .filter { !it.hidden && (includeLocked || !it.locked) }.withTrackObservations()
            if (entry.type == ContentType.MOVIE) versions.inCatalogVersionOrder(movieVersionOrders.order(entry.id))
            else versions
        }

    /**
     * Exact copies of a series or a movie. A movie's copies keep the catalog's best-first order. A
     * catalog that cannot list a movie's copies (an older server answers 400, 404 or 405) simply
     * has none to add: unlike series, movies never fall back to reading a whole catalog.
     */
    suspend fun seriesVersions(mediaId: String, includeLocked: Boolean = true): List<MediaEntry> = withAccountRead { authority ->
        val boundary = authority.boundary
        val entry = database.mediaById(mediaId)?.takeIf { it.type in VERSIONED_MEDIA_TYPES }
            ?: return@withAccountRead emptyList()
        val movie = entry.type == ContentType.MOVIE
        val providers = database.providers().enabledLibraryProviders()
        val cachedMatches = database.exactWorkMediaVersions(entry.id)
        val remoteProviders = providers.filter { it.isCatalogServer() &&
            (it.id == entry.providerId || it.lastSyncAt == null ||
                System.currentTimeMillis() - it.lastSyncAt > it.syncIntervalHours.coerceAtLeast(1) * 3_600_000L) }
        suspend fun exactVersions(client: RemoteCatalogProviderClient, anchor: MediaEntry, provider: ProviderProfile): List<MediaEntry> {
            val snapshot = client.remoteSeriesVersionsSnapshot(anchor, includeLocked)
            currentCoroutineContext().ensureActive()
            snapshot.anchor?.let { selectedRoot ->
                val evidence = database.mergeRemoteExactWorkRoots(listOf(selectedRoot), boundary.namespace,
                    provider.configurationRevision, requirePublicationAuthority = { requireAccountReadAuthority(authority) })
                if (selectedRoot.id in evidence.rejectedRootIds) throw SeriesIdentityChangedException()
                if (evidence.changed) markChanged(RepositoryInvalidation.PERSONALIZATION)
            }
            return snapshot.items
        }
        /** A movie's copies from one catalog, or none when that catalog cannot list them. */
        suspend fun movieVersions(client: RemoteCatalogProviderClient, anchor: MediaEntry, provider: ProviderProfile): List<MediaEntry> =
            try {
                exactVersions(client, anchor, provider)
            } catch (error: HttpException) {
                if (error.statusCode !in MOVIE_VERSIONS_UNSUPPORTED_STATUSES) throw error
                emptyList()
            } catch (error: AccountCatalogHttpException) {
                if (error.statusCode !in MOVIE_VERSIONS_UNSUPPORTED_STATUSES) throw error
                emptyList()
            } catch (_: UnsupportedOperationException) {
                emptyList()
            }
        val results = coroutineScope {
            remoteProviders.map { provider ->
                async {
                    try {
                        val remote = withProviderReadTimeout(providerUiReadTimeoutMs) {
                            val client = remoteClient(provider)
                            if (movie) {
                                val anchor = if (provider.id == entry.providerId) entry
                                    else cachedMatches.firstOrNull { it.providerId == provider.id }
                                // A foreign catalog cannot resolve another provider's id, and a
                                // whole movie catalog is far too large to read for this list.
                                when {
                                    anchor == null -> emptyList()
                                    anchor.id == entry.id -> movieVersions(client, anchor, provider)
                                    else -> listOf(anchor) + movieVersions(client, anchor, provider)
                                }
                            } else if (provider.id == entry.providerId) {
                                try {
                                    exactVersions(client, entry, provider)
                                } catch (error: HttpException) {
                                    if (error.statusCode !in setOf(404, 405)) throw error
                                    // Rolling upgrades still discover the complete series catalog.
                                    client.remoteMediaSnapshot(ContentType.SERIES, limit = Int.MAX_VALUE,
                                        includeLocked = includeLocked, includeStale = false).items
                                } catch (error: AccountCatalogHttpException) {
                                    if (error.statusCode !in setOf(404, 405)) throw error
                                    client.remoteMediaSnapshot(ContentType.SERIES, limit = Int.MAX_VALUE,
                                        includeLocked = includeLocked, includeStale = false).items
                                } catch (_: UnsupportedOperationException) {
                                    client.remoteMediaSnapshot(ContentType.SERIES, limit = Int.MAX_VALUE,
                                        includeLocked = includeLocked, includeStale = false).items
                                }
                            } else {
                                val anchor = cachedMatches.firstOrNull { it.providerId == provider.id }
                                if (anchor != null) {
                                    try {
                                        exactVersions(client, anchor, provider) + anchor
                                    } catch (error: Exception) {
                                        if (error is CancellationException) throw error
                                        if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
                                        client.remoteMediaSnapshot(ContentType.SERIES, limit = Int.MAX_VALUE,
                                            includeLocked = includeLocked, includeStale = false).items
                                    }
                                } else {
                                    // A foreign server cannot resolve another provider's id. Read all
                                    // its series pages rather than inheriting the bounded Search cap.
                                    client.remoteMediaSnapshot(ContentType.SERIES, limit = Int.MAX_VALUE,
                                        includeLocked = includeLocked, includeStale = false).items
                                }
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        requireAccountReadAuthority(authority)
                        // Discovery needs only the final matching versions below. Avoid decorating
                        // every unrelated catalog row during bounded cache admission.
                        cacheRemoteMedia(remote, provider.id, provider.configurationRevision, hydrateResult = false, authority = authority)
                        VersionsProviderRead(order = remote.map(MediaEntry::id))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: StaleAccountGenerationException) {
                        throw error
                    } catch (error: Exception) {
                        VersionsProviderRead(error = error)
                    }
                }
            }.map { it.await() }
        }
        requireAccountReadAuthority(authority)
        val currentEntry = database.mediaById(mediaId)?.takeIf { it.type == entry.type }
            ?: return@withAccountRead emptyList()
        providers.forEach { requireCurrentRevision(it) }
        val failures = results.map(VersionsProviderRead::error)
        val matched = database.withCurrentExactWorkContext(database.exactWorkMediaVersions(currentEntry.id))
            .filter { !it.hidden && (includeLocked || !it.locked) }.withTrackObservations()
        val versions = if (movie) {
            // The selected movie's own catalog leads; any other catalog's copies follow it.
            val order = remoteProviders.zip(results)
                .sortedBy { (provider, _) -> if (provider.id == entry.providerId) 0 else 1 }
                .flatMap { (_, read) -> read.order }
            if (order.isNotEmpty()) movieVersionOrders.remember(currentEntry.id, order)
            matched.inCatalogVersionOrder(movieVersionOrders.order(currentEntry.id))
        } else matched
        if (failures.isNotEmpty() && failures.all { it != null } && versions.isEmpty()) {
            throw checkNotNull(failures.first())
        }
        if (failures.any { it != null }) {
            _warnings.emit(RepositoryWarning(if (movie) "Some providers are unavailable; showing cached versions."
                else "Some providers are unavailable; showing cached series versions."))
        }
        versions
    }

    suspend fun media(id: String): MediaEntry? = withAccountRead { authority ->
        // The search response already authorizes this exact offer. Do not make a second request
        // or wait for SQLite admission when the viewer opens it while search continues.
        currentPendingSearchMedia(id)?.entry?.let { return@withAccountRead it.withTrackObservations() }
        val cached = database.mediaById(id)
        if (cached != null && isRecentlyAcceptedSearchMedia(cached)) {
            return@withAccountRead database.withCurrentExactWorkContext(listOf(cached)).single().withTrackObservations()
        }
        val provider = providerForMediaId(id)
        if (provider?.isCatalogServer() == true) {
            // Episodes are fetched from the series endpoint and do not have a media-detail route.
            if (cached?.type == ContentType.EPISODE) {
                return@withAccountRead database.withCurrentExactWorkContext(listOf(cached)).single().withTrackObservations()
            }
            val remote = try {
                remoteClient(provider).remoteMediaById(id, cached)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
                requireAccountReadAuthority(authority)
                requireCurrentRevision(provider)
                if (cached != null) {
                    Log.w(TAG, "Remote media detail failed; using the cached snapshot (${error.javaClass.simpleName})")
                    return@withAccountRead database.withCurrentExactWorkContext(listOf(cached)).single().withTrackObservations()
                }
                throw error
            }
            requireCurrentRevision(provider)
            if (remote != null) {
                val merged = cacheRemoteMedia(
                    listOf(remote),
                    provider.id,
                    provider.configurationRevision,
                    authority = authority,
                ).single()
                // Details reads a title seconds before its Play. This fresh answer authorizes that
                // start like a Search result does, instead of a second fetch delaying the picture.
                if (merged.streamUrl.isNotBlank()) {
                    rememberRecentSearchMedia(listOf(merged), mapOf(provider.id to provider), authority)
                }
                return@withAccountRead database.withCurrentExactWorkContext(listOf(merged)).single().withTrackObservations()
            }
            if (database.deleteMediaSnapshot(id, provider.id, provider.configurationRevision)) {
                markChanged(RepositoryInvalidation.CATALOG)
            }
            return@withAccountRead null
        }
        cached?.let { database.withCurrentExactWorkContext(listOf(it)).single() }?.withTrackObservations()
    }

    suspend fun resumeMedia(type: ContentType, providerId: Long?, limit: Int, includeLocked: Boolean = true): List<MediaEntry> =
        withOwnedRead {
            resumeMediaInternal(type, providerId, limit, includeLocked).withTrackObservations()
        }

    suspend fun localPersonalizedFeed(
        includeLocked: Boolean = true,
        limit: Int = 30,
        providerId: Long? = null,
        preferAuthoritativeRecommendations: Boolean = false,
    ): PersonalizedFeed = withAccountRead { authority ->
        // A cached shelf is an owned WAL read, just like cached media and saved playback. Sync
        // may hold the account monitor while waiting for a writer; it must not gate this read.
        try {
            val local = database.localPersonalizedFeed(includeLocked, limit, providerId = providerId)
            mergePersonalizedFeeds(
                local, cachedProviderRecommendationFeeds(
                    includeLocked, limit, providerId, authority.boundary.namespace,
                ),
                limit, providerId, includeLocked, database.engagedRecommendationMediaIds(providerId),
                preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
            ).withTrackObservations()
        } catch (error: Exception) {
            // A concurrent owner switch may reject a scoped DB lookup before the normal final
            // authority check. Report that as stale work, never as another owner's empty feed.
            requireAccountReadAuthority(authority)
            throw error
        }
    }

    suspend fun remotePersonalizedFeed(
        includeLocked: Boolean = true,
        limit: Int = 30,
        providerId: Long? = null,
        forceRemote: Boolean = false,
        preferAuthoritativeRecommendations: Boolean = false,
    ): PersonalizedFeed = withOwnedRead {
        val boundary = personalizationBoundary.value
        val remoteFeeds = withTimeoutOrNull(PERSONALIZED_FEED_REMOTE_BUDGET_MS) {
            aggregateProviderFeeds(includeLocked, limit, providerId, cursor = null, forceRemote = forceRemote, boundary = boundary)
        } ?: synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(boundary)
            cachedProviderRecommendationFeeds(includeLocked, limit, providerId).map { it.copy(refreshFailed = true) }
                .ifEmpty { listOf(PersonalizedFeed(System.currentTimeMillis(), emptyList(),
                    profileId = boundary.namespace, refreshFailed = true)) }
        }
        // Reconcile current local progress even when HTTP was skipped, shared or returned 304.
        timedSynchronized(personalizationAccountLock, "IptvRepository.remotePersonalizedFeed") synchronized@ {
            requirePersonalizationBoundaryLocked(boundary)
            val local = database.localPersonalizedFeed(includeLocked, limit, providerId = providerId)
            mergePersonalizedFeeds(local, remoteFeeds, limit, providerId, includeLocked,
                database.engagedRecommendationMediaIds(providerId),
                preferAuthoritativeRecommendations = preferAuthoritativeRecommendations).withTrackObservations()
        }
    }

    suspend fun remotePersonalizedFeedPage(
        cursor: String,
        includeLocked: Boolean = true,
        limit: Int = 30,
        providerId: Long? = null,
        preferAuthoritativeRecommendations: Boolean = false,
    ): PersonalizedFeed = withOwnedRead {
        val boundary = personalizationBoundary.value
        require(cursor.isNotBlank()) { "Recommendation cursor cannot be blank" }
        val remoteFeeds = try {
            withTimeoutOrNull(PERSONALIZED_FEED_REMOTE_BUDGET_MS) {
                aggregateProviderFeeds(includeLocked, limit, providerId, cursor, boundary = boundary)
            } ?: throw ProviderException("Recommendation page timed out")
        } catch (error: AccountCatalogHttpException) {
            if (error.statusCode == 409 && error.errorCode == "stale_cursor") {
                throw RecommendationSnapshotChangedException()
            }
            throw error
        } catch (error: HttpException) {
            if (error.statusCode == 409 && error.errorCode == "stale_cursor") {
                throw RecommendationSnapshotChangedException()
            }
            throw error
        }
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(boundary)
            mergePersonalizedFeeds(
                local = PersonalizedFeed(System.currentTimeMillis(), emptyList()),
                remoteFeeds = remoteFeeds,
                limit = limit,
                providerId = providerId,
                includeLocked = includeLocked,
                excludedRecommendationMediaIds = database.engagedRecommendationMediaIds(providerId),
                preferAuthoritativeRecommendations = preferAuthoritativeRecommendations,
            ).withTrackObservations()
        }
    }

    /** Compatibility convenience; UI should publish [localPersonalizedFeed] before this refresh. */
    suspend fun personalizedFeed(
        includeLocked: Boolean = true,
        limit: Int = 30,
        providerId: Long? = null,
    ): PersonalizedFeed = remotePersonalizedFeed(includeLocked, limit, providerId)

    /**
     * Recommendation rows for one browse tab, read from the account's catalog server. The body is
     * cached per account and query like Home's, so the tab paints its last rows offline and then
     * revalidates with an ETag. It never replaces the shared Home snapshot.
     *
     * [onFetched] receives a changed body's rows as soon as they are read, before this device saves
     * them; the Fire Stick spent 11.6 s on that save at launch on 2026-11-13. Opening a card that is
     * not saved yet reads its details from the server.
     */
    suspend fun browseFeed(
        contentType: ContentType,
        includeLocked: Boolean,
        providerId: Long?,
        onFetched: (suspend (PersonalizedFeed) -> Unit)? = null,
    ): BrowseFeedRead = withOwnedRead {
        val boundary = personalizationBoundary.value
        if (!boundary.namespace.isAccountPersonalizationNamespace()) return@withOwnedRead BrowseFeedRead.Unsupported
        val provider = browseFeedProvider(providerId) ?: return@withOwnedRead BrowseFeedRead.Unsupported
        val scope = PersonalizationScope(provider.id, boundary.namespace)
        val queryKey = browseFeedQueryKey(contentType, includeLocked, provider.configurationRevision)
        val cached = synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(boundary)
            database.accountHomeCache(scope, queryKey)
        }
        val outcome = try {
            // Stored rows are already on screen, so this read can take longer than Home's.
            withTimeoutOrNull(BROWSE_FEED_REMOTE_BUDGET_MS) {
                recommendationNetworkPermits.withPermit {
                    // Wrapped so a provider without the layout (null) differs from a timeout.
                    Result.success(
                        remoteClient(provider).browseFeedSnapshot(
                            contentType = contentType,
                            includeLocked = includeLocked,
                            limit = BROWSE_FEED_ROW_LIMIT,
                            cached = cached?.let { PersonalizedFeedHttpCache(it.etag, it.responseBody) },
                        ),
                    )
                }
            } ?: return@withOwnedRead BrowseFeedRead.Failed("Recommendations are taking too long")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
            val status = when (error) {
                is HttpException -> error.statusCode
                is AccountCatalogHttpException -> error.statusCode
                else -> null
            }
            // A server that predates the browse layout may reject its parameters.
            if (status == 400) return@withOwnedRead BrowseFeedRead.Unsupported
            Log.w(TAG, "Browse feed unavailable (${error.javaClass.simpleName}${status?.let { " HTTP $it" }.orEmpty()})")
            return@withOwnedRead BrowseFeedRead.Failed("Recommendations could not refresh")
        }
        val remote = outcome.getOrNull() ?: return@withOwnedRead BrowseFeedRead.Unsupported
        if (!remote.notModified && onFetched != null) {
            onFetched(remote.feed.copy(profileId = boundary.namespace))
        }
        timedSynchronized(personalizationAccountLock, "IptvRepository.browseFeed.publish") synchronized@ {
            requirePersonalizationBoundaryLocked(boundary, remote.feed.profileId)
            requireCurrentRevision(provider)
            val feed = remote.feed.copy(profileId = boundary.namespace)
            // The stored body's media rows were committed with it; do not rewrite them.
            if (remote.notModified) return@synchronized BrowseFeedRead.Loaded(feed)
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                val sections = cacheRemoteFeed(feed, provider, BROWSE_FEED_ROW_LIMIT, reconcileContinuation = false)
                remote.httpCache
                    ?.takeIf { it.responseBody.toByteArray(Charsets.UTF_8).size <= MAX_HOME_BODY_BYTES }
                    ?.let { cache ->
                        database.replaceAccountHomeCache(
                            scope, queryKey, AccountHomeCacheEntry(cache.etag, cache.responseBody, System.currentTimeMillis()),
                        )
                    }
                db.setTransactionSuccessful()
                BrowseFeedRead.Loaded(feed.copy(sections = sections))
            } finally {
                db.endTransaction()
            }
        }
    }

    /** The last browse rows stored for this account, for a first paint before revalidation. */
    suspend fun storedBrowseFeed(
        contentType: ContentType,
        includeLocked: Boolean,
        providerId: Long?,
    ): StoredBrowseFeed? = withOwnedRead {
        val boundary = personalizationBoundary.value
        if (!boundary.namespace.isAccountPersonalizationNamespace()) return@withOwnedRead null
        val provider = browseFeedProvider(providerId) ?: return@withOwnedRead null
        val scope = PersonalizationScope(provider.id, boundary.namespace)
        val cached = synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(boundary)
            database.accountHomeCache(
                scope, browseFeedQueryKey(contentType, includeLocked, provider.configurationRevision),
            )
        } ?: return@withOwnedRead null
        remoteClient(provider).parseStoredBrowseFeed(cached.responseBody)
            ?.let { feed -> StoredBrowseFeed(feed.copy(profileId = boundary.namespace), cached.storedAt) }
    }

    private suspend fun browseFeedProvider(providerId: Long?): ProviderProfile? {
        val enabled = database.providers()
            .enabledLibraryProviders()
            .filter { it.isCatalogServer() && (providerId == null || it.id == providerId) }
        if (providerId != null || enabled.size < 2) return enabled.firstOrNull()
        val aliases = catalogProviderAliases(enabled)
        return enabled.firstOrNull { provider -> aliases[provider.id] == provider.id }
    }

    /**
     * Movie or series genres of the catalog that serves the browse rows, in its order; null when
     * there is no such catalog or it cannot browse by genre.
     */
    suspend fun mediaGenres(type: ContentType, providerId: Long?, includeLocked: Boolean): List<MediaGenre>? =
        withOwnedRead {
            val provider = browseFeedProvider(providerId) ?: return@withOwnedRead null
            withProviderReadTimeout(providerUiReadTimeoutMs) {
                LiveRead(remoteClient(provider).mediaGenres(type, includeLocked))
            }.value.also { requireCurrentRevision(provider) }
        }

    /** One page of a genre's titles from the same catalog; they join the local cache like a library page. */
    suspend fun genreMediaPage(
        type: ContentType,
        genre: String,
        providerId: Long?,
        cursor: String,
        pageSize: Int,
        includeLocked: Boolean,
        sort: SortMode,
    ): LibraryMediaPage = withAccountRead { authority ->
        val provider = browseFeedProvider(providerId)
            ?: return@withAccountRead LibraryMediaPage(emptyList(), null)
        val page = withProviderReadTimeout(providerUiReadTimeoutMs) {
            remoteClient(provider).genreMediaPage(type, genre, cursor, pageSize, includeLocked, sort)
        }
        LibraryMediaPage(
            items = cacheRemoteMedia(page.items, provider.id, provider.configurationRevision, authority = authority),
            nextCursor = page.nextCursor.takeIf(String::isNotBlank),
        )
    }

    suspend fun search(query: String, providerId: Long? = null, limit: Int = 300, includeLocked: Boolean = true): List<MediaEntry> =
        withOwnedRead {
            searchInternal(query, providerId, limit, includeLocked).withTrackObservations()
        }

    /**
     * Search pages are useful before cache admission, progress reconciliation and edition lookup.
     * Each provider keeps its relevance order and can publish without waiting for another source.
     * Cancellation closes publication immediately; admitted offers remain usable during navigation.
     */
    fun searchSnapshots(
        query: String,
        providerId: Long? = null,
        limit: Int = 300,
        includeLocked: Boolean = true,
    ): Flow<SearchSnapshot> {
        val requestedBoundary = personalizationBoundary.value
        return channelFlow<Result<SearchSnapshot>> {
            val searchContext = currentCoroutineContext()
            val authority = captureAccountReadAuthority()
            if (authority.boundary != requestedBoundary) throw CancellationException("Stale requested search boundary")
            if (query.isBlank() || limit <= 0) {
                send(Result.success(SearchSnapshot(emptyList(), isComplete = true)))
                return@channelFlow
            }
            val profiles = database.providers().enabledLibraryProviders().filter { providerId == null || it.id == providerId }
            val providerOrder = profiles.map(ProviderProfile::id)
            val profilesById = profiles.associateBy(ProviderProfile::id)
            val itemsByProvider = linkedMapOf<Long, LinkedHashMap<String, MediaEntry>>()
            val publicationLock = Mutex()
            val failures = mutableListOf<Exception>()
            var complete = false

            suspend fun publish(provider: ProviderProfile, incoming: List<MediaEntry>) {
                searchContext.ensureActive()
                requireAccountReadAuthority(authority)
                requireCurrentRevision(provider)
                val refreshed = database.withStoredUserState(incoming)
                publicationLock.withLock {
                    searchContext.ensureActive()
                    val items = itemsByProvider.getOrPut(provider.id) { linkedMapOf() }
                    refreshed.forEach { entry ->
                        if (!entry.isVisibleSearchCandidate(includeLocked)) items.remove(entry.id)
                        else items[entry.id] = entry
                    }
                    requireAccountReadAuthority(authority)
                    requireCurrentRevision(provider)
                    val visible = balancedProviderOrderItems(itemsByProvider.values.flatMap { it.values }, providerOrder, limit)
                    rememberRecentSearchMedia(visible, profilesById, authority)
                    send(Result.success(SearchSnapshot(visible, isComplete = complete)))
                }
            }

            val reads = profiles.map { provider ->
                launch {
                    try {
                        if (!provider.isCatalogServer()) {
                            val local = database.searchAll(query, provider.id, SEARCH_MAX_SCANNED_CANDIDATES, includeLocked)
                                .filter { it.isVisibleSearchCandidate(includeLocked) }.take(limit)
                            publish(provider, database.withCurrentExactWorkContext(local))
                            return@launch
                        }
                        val client = remoteClient(provider)
                        var cursor = ""
                        var generation: Long? = null
                        val seenCursors = mutableSetOf<String>()
                        val seenIds = mutableSetOf<String>()
                        val acceptedIds = mutableSetOf<String>()
                        var scanned = 0
                        var pages = 0
                        do {
                            // A small first page paints results fast; larger later pages finish a
                            // broad query in a few round trips instead of two dozen.
                            val pageSize = if (cursor.isBlank()) SEARCH_FIRST_PAGE_SIZE else SEARCH_NEXT_PAGE_SIZE
                            val page = withProviderReadTimeout(providerUiReadTimeoutMs) {
                                providerUiReadBudget.withPermit {
                                    client.remoteSearchPage(query, cursor,
                                        minOf(pageSize, SEARCH_MAX_SCANNED_CANDIDATES - scanned), includeLocked, includeStale = false)
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            requireAccountReadAuthority(authority)
                            requireCurrentRevision(provider)
                            if (cursor.isNotBlank() && generation != null && page.catalogGeneration != generation) {
                                throw LibrarySnapshotChangedException()
                            }
                            if (cursor.isBlank()) generation = page.catalogGeneration
                            require(page.items.all { it.providerId == provider.id && it.id.substringBefore(':') == provider.id.toString() }) {
                                "Search response crossed its provider boundary"
                            }
                            val catalogOwner = database.providerOwnerNamespaceFor(authority.boundary.namespace)
                            if (page.items.any {
                                    val owner = it.metadata[CatalogServerProviderClient.METADATA_ACCOUNT_NAMESPACE]
                                    owner != null && owner != catalogOwner
                                }) throw StaleAccountGenerationException()
                            scanned += page.items.size
                            pages += 1
                            val fresh = page.items.filter { seenIds.add(it.id) }
                            val accepted = database.withCurrentRemoteMediaState(fresh)
                                .filter { it.isVisibleSearchCandidate(includeLocked) }
                                .take((limit - acceptedIds.size).coerceAtLeast(0))
                                .withTrackObservations()
                            accepted.forEach { acceptedIds += it.id }
                            currentCoroutineContext().ensureActive()
                            requireAccountReadAuthority(authority)
                            requireCurrentRevision(provider)
                            rememberSearchMedia(accepted, provider, authority)
                            publish(provider, accepted)
                            cursor = page.nextCursor
                            if (cursor.isNotBlank() && !seenCursors.add(cursor)) {
                                throw ProviderException("Search repeated a pagination cursor")
                            }
                        } while (cursor.isNotBlank() && acceptedIds.size < limit &&
                            scanned < SEARCH_MAX_SCANNED_CANDIDATES && pages < SEARCH_MAX_SCANNED_CANDIDATES / SEARCH_FIRST_PAGE_SIZE)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (error is StaleAccountGenerationException || error.isCatalogAuthorizationFailure()) throw error
                        val changedSnapshot = error is LibrarySnapshotChangedException ||
                            error is AccountCatalogHttpException && error.statusCode == 409 && error.errorCode == "stale_cursor" ||
                            error is HttpException && error.statusCode == 409 && error.errorCode == "stale_cursor"
                        publicationLock.withLock {
                            if (changedSnapshot) {
                                itemsByProvider.remove(provider.id)
                                synchronized(searchMediaLock) {
                                    val invalid = pendingSearchMedia.values.filter {
                                        it.entry.providerId == provider.id && it.authority == authority &&
                                            it.configurationRevision == provider.configurationRevision
                                    }.map { it.entry.id }
                                    invalid.forEach { pendingSearchMedia.remove(it); searchMediaToPersist.remove(it) }
                                    recentSearchMedia.entries.removeAll {
                                        it.value.entry.providerId == provider.id && it.value.authority == authority &&
                                            it.value.configurationRevision == provider.configurationRevision
                                    }
                                }
                                searchContext.ensureActive()
                                requireAccountReadAuthority(authority)
                                send(Result.success(SearchSnapshot(
                                    balancedProviderOrderItems(itemsByProvider.values.flatMap { it.values }, providerOrder, limit),
                                    isComplete = false,
                                )))
                            }
                            failures += error
                        }
                    }
                }
            }
            reads.forEach { it.join() }
            currentCoroutineContext().ensureActive()
            requireAccountReadAuthority(authority)
            profiles.forEach(::requireCurrentRevision)
            publicationLock.withLock {
                if (failures.isNotEmpty()) {
                    // Ordinary page failures follow all successful/reset snapshots through the
                    // channel. Throwing here could cancel it before those buffered values arrive.
                    send(Result.failure(ProviderException("Some search results could not be loaded. Try again.")))
                } else {
                    complete = true
                    send(Result.success(SearchSnapshot(
                        balancedProviderOrderItems(itemsByProvider.values.flatMap { it.values }, providerOrder, limit),
                        isComplete = true,
                    )))
                }
            }
        }.flowOn(Dispatchers.IO).map { it.getOrThrow() }
    }

    private fun MediaEntry.isVisibleSearchCandidate(includeLocked: Boolean): Boolean =
        !hidden && !userHidden && (includeLocked || !locked) && !SEARCH_DECORATION_TITLE.matches(name.trim())

    private fun rememberSearchMedia(
        entries: List<MediaEntry>,
        provider: ProviderProfile,
        authority: AccountReadAuthority,
    ) {
        synchronized(searchMediaLock) {
            val newIds = entries.map(MediaEntry::id).distinct().count { it !in pendingSearchMedia }
            if (pendingSearchMedia.size + newIds > MAX_PENDING_SEARCH_MEDIA) {
                // A prolonged writer/storage failure must not grow memory forever. Stop admitting
                // new pages with Retry instead of revoking an offer the viewer can already select.
                throw ProviderException("Search storage is busy. Please try again.")
            }
            entries.forEach { entry ->
                pendingSearchMedia[entry.id] = PendingSearchMedia(entry, authority, provider.configurationRevision, searchMediaSequence.incrementAndGet())
                searchMediaToPersist.remove(entry.id)
                searchMediaToPersist.add(entry.id)
            }
            // Successful admission removes entries. Do not evict a still-visible offer merely
            // because another provider responded while the SQLite writer was occupied.
        }
        searchPersistenceWakeups.trySend(Unit)
    }

    private fun rememberRecentSearchMedia(
        entries: List<MediaEntry>,
        profiles: Map<Long, ProviderProfile>,
        authority: AccountReadAuthority,
    ) {
        val now = SystemClock.elapsedRealtime()
        synchronized(searchMediaLock) {
            recentSearchMedia.entries.removeAll { now - it.value.publishedAtElapsedMs >= RECENT_SEARCH_MEDIA_TTL_MS }
            entries.forEach { entry ->
                val profile = profiles[entry.providerId]?.takeIf { it.isCatalogServer() } ?: return@forEach
                recentSearchMedia.remove(entry.id)
                recentSearchMedia[entry.id] = RecentSearchMedia(entry, authority, profile.configurationRevision, now)
            }
            while (recentSearchMedia.size > MAX_RECENT_SEARCH_MEDIA) {
                recentSearchMedia.remove(recentSearchMedia.keys.first())
            }
        }
    }

    /**
     * A recently displayed Search response already resolved this offer. Cache admission must not
     * turn the next click into a mandatory second metadata request. The durable row supplies all
     * current user/progress state; the 10-minute grant supplies only its original authority.
     */
    private fun isRecentlyAcceptedSearchMedia(current: MediaEntry): Boolean {
        val accepted = synchronized(searchMediaLock) { recentSearchMedia[current.id] } ?: return false
        val age = SystemClock.elapsedRealtime() - accepted.publishedAtElapsedMs
        val usable = try {
            requireAccountReadAuthority(accepted.authority)
            database.requireProviderConfigurationRevision(current.providerId, accepted.configurationRevision)
            age >= 0L && age < RECENT_SEARCH_MEDIA_TTL_MS && compatiblePlaybackProgressSnapshots(
                accepted.entry.playbackProgressSourceSnapshot(providerConfigurationRevision = accepted.configurationRevision),
                current.playbackProgressSourceSnapshot(providerConfigurationRevision = accepted.configurationRevision),
            )
        } catch (error: CancellationException) {
            false
        } catch (error: ProviderSyncSupersededException) {
            false
        } catch (error: IllegalStateException) {
            false
        }
        if (!usable) synchronized(searchMediaLock) {
            if (recentSearchMedia[current.id] === accepted) recentSearchMedia.remove(current.id)
        }
        return usable
    }

    private fun currentPendingSearchMedia(id: String): PendingSearchMedia? {
        val pending = synchronized(searchMediaLock) { pendingSearchMedia[id] } ?: return null
        try {
            requireAccountReadAuthority(pending.authority)
            database.requireProviderConfigurationRevision(pending.entry.providerId, pending.configurationRevision)
        } catch (error: Exception) {
            synchronized(searchMediaLock) {
                if (pendingSearchMedia[id] == pending) {
                    pendingSearchMedia.remove(id)
                    searchMediaToPersist.remove(id)
                }
            }
            // A new authorized request may still use its own durable row. In-flight playback
            // separately verifies the authority captured before provider resolution.
            return null
        }
        val latest = database.withCurrentRemoteMediaState(listOf(pending.entry)).single()
        val pendingRoots = if (latest.type == ContentType.MOVIE) {
            val profiles = database.providers().filter(ProviderProfile::enabled).associateBy(ProviderProfile::id)
            synchronized(searchMediaLock) { pendingSearchMedia.values.toList() }
                .filter { it.authority == pending.authority &&
                    profiles[it.entry.providerId]?.configurationRevision == it.configurationRevision }
                .map(PendingSearchMedia::entry)
                .let(database::withCurrentRemoteMediaState)
        } else emptyList()
        val current = database.withPendingSearchPlaybackState(latest, pendingRoots)
        requireAccountReadAuthority(pending.authority)
        database.requireProviderConfigurationRevision(current.providerId, pending.configurationRevision)
        return pending.copy(entry = current)
    }

    private suspend fun persistPendingSearchMedia() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = synchronized(searchMediaLock) {
                val next = searchMediaToPersist.lastOrNull()?.let(pendingSearchMedia::get)
                    ?: return
                searchMediaToPersist.toList().asReversed().mapNotNull(pendingSearchMedia::get)
                    .filter { it.authority == next.authority && it.entry.providerId == next.entry.providerId &&
                        it.configurationRevision == next.configurationRevision }
                    .take(SEARCH_CACHE_BATCH_SIZE)
                    .also { entries -> entries.forEach { searchMediaToPersist.remove(it.entry.id) } }
            }
            val first = batch.first()
            try {
                requireAccountReadAuthority(first.authority)
                database.requireProviderConfigurationRevision(first.entry.providerId, first.configurationRevision)
                val entries = batch.map(PendingSearchMedia::entry)
                val persistenceContext = currentCoroutineContext()
                val progressChanged = database.upsertMediaSnapshots(entries, first.configurationRevision,
                    expectedPersonalizationNamespace = first.authority.boundary.namespace,
                    requirePublicationAuthority = {
                        persistenceContext.ensureActive()
                        requireAccountReadAuthority(first.authority)
                    })
                videoTrackObservations.recordTrustedCatalogMediaObservations(entries)
                if (progressChanged) markChanged(RepositoryInvalidation.PERSONALIZATION)
                synchronized(searchMediaLock) {
                    batch.forEach { accepted ->
                        if (pendingSearchMedia[accepted.entry.id] == accepted) pendingSearchMedia.remove(accepted.entry.id)
                    }
                }
            } catch (error: Exception) {
                // Cache failure does not revoke a server-authorized result. Account and provider
                // checks still run at every read; a failed write is never a catalog fallback.
                if (error is CancellationException) currentCoroutineContext().ensureActive()
                Log.w(TAG, "Search cache admission failed (${error.javaClass.simpleName})")
            }
            yield()
        }
    }

    /** Durable user actions admit their one selected offer, independently of the bulk cache queue. */
    private suspend fun admitPendingSearchMedia(mediaId: String, expectedBoundary: PersonalizationBoundary? = null) {
        // Persist the raw accepted DTO. A read-only projected checkpoint is presentation state,
        // not a new source event; the transaction must reconcile its real durable provenance.
        val pending = synchronized(searchMediaLock) { pendingSearchMedia[mediaId] } ?: return
        requireAccountReadAuthority(pending.authority)
        if (expectedBoundary != null && pending.authority.boundary != expectedBoundary) {
            throw CancellationException("Stale requested search mutation")
        }
        val mutationContext = currentCoroutineContext()
        val changed = database.upsertMediaSnapshots(listOf(pending.entry), pending.configurationRevision,
            expectedPersonalizationNamespace = pending.authority.boundary.namespace,
            requirePublicationAuthority = {
                mutationContext.ensureActive()
                requireAccountReadAuthority(pending.authority)
            })
        synchronized(searchMediaLock) {
            val current = pendingSearchMedia[mediaId]
            if (current?.token == pending.token) {
                pendingSearchMedia.remove(mediaId)
                searchMediaToPersist.remove(mediaId)
            }
        }
        if (changed) markChanged(RepositoryInvalidation.PERSONALIZATION)
    }

    private fun requireCurrentPlaybackProgressSourceSnapshot(id: String, expected: PlaybackProgressSourceSnapshot) {
        val pending = currentPendingSearchMedia(id)
        if (pending == null) {
            database.requirePlaybackProgressSourceSnapshot(id, expected)
            return
        }
        val current = pending.entry.playbackProgressSourceSnapshot(
            providerConfigurationRevision = pending.configurationRevision,
        )
        if (!compatiblePlaybackProgressSnapshots(expected, current)) throw PlaybackProgressSourceChangedException()
    }

    private fun requirePlayableProviderSnapshot(snapshot: ProviderMediaClientSnapshot) {
        val authority = snapshot.searchAuthority
        if (authority == null) {
            database.requirePlayableMediaSnapshot(snapshot.entry, snapshot.workIdentity)
            return
        }
        requireAccountReadAuthority(authority)
        val current = currentPendingSearchMedia(snapshot.entry.id)?.entry
            ?: database.mediaById(snapshot.entry.id) ?: error("Media item is no longer available")
        check(!current.hidden && !current.userHidden && (snapshot.entry.locked || !current.locked)) { "Media visibility changed while playback was loading" }
        check(compatiblePlaybackProgressSnapshots(
            snapshot.entry.playbackProgressSourceSnapshot(providerConfigurationRevision = snapshot.configurationRevision),
            current.playbackProgressSourceSnapshot(providerConfigurationRevision = snapshot.configurationRevision),
        )) { "Media changed while playback was loading" }
        val currentRoot = if (current.type == ContentType.EPISODE) {
            current.metadata["series_id"]?.let(database::mediaById)
        } else current
        check(snapshot.workIdentity == null || currentRoot == null ||
            compatibleExactMediaWorkSnapshot(snapshot.workIdentity, currentRoot.exactMediaWorkIdentity())) {
            "Media changed while playback was loading"
        }
        requireAccountReadAuthority(authority)
        database.requireProviderConfigurationRevision(snapshot.entry.providerId, snapshot.configurationRevision)
    }

    internal suspend fun recordSelectableSubtitleTracks(
        mediaId: String,
        streamUri: String,
        languages: Iterable<String?>,
        verificationScope: String = SUBTITLE_SCOPE_MEDIA,
    ): SubtitleTrackObservation? = withContext(Dispatchers.IO) {
        subtitleTrackObservations.recordSelectable(mediaId, streamUri, languages, verificationScope)
    }

    internal suspend fun recordObservedVideoTrack(
        mediaId: String,
        streamUri: String,
        width: Int,
        height: Int,
        parentSeriesMediaId: String?,
        serverMediaId: String,
        expectedBoundary: PersonalizationBoundary,
        verificationScope: String = VIDEO_TRACK_SCOPE_MEDIA,
        audio: List<MeasuredAudioTrack>? = null,
        subtitles: List<MeasuredSubtitleTrack>? = null,
    ): List<VideoTrackObservation> = withContext(Dispatchers.IO) {
        val observations = buildList {
            videoTrackObservations.recordSelectedTrack(mediaId, streamUri, width, height, verificationScope)?.let(::add)
            parentSeriesMediaId
                ?.takeIf { parentId -> parentId.isNotBlank() && parentId != mediaId }
                ?.let { parentId ->
                    videoTrackObservations.recordSelectedTrack(
                        mediaId = parentId,
                        streamUri = streamUri,
                        width = width,
                        height = height,
                        verificationScope = VIDEO_TRACK_SCOPE_OBSERVED_EPISODE,
                    )
                }
                ?.let(::add)
        }
        if (
            serverMediaId.isBlank() || '/' in serverMediaId || '\\' in serverMediaId
        ) {
            return@withContext observations
        }
        val provider = providerForMediaId(mediaId)
        if (provider?.isCatalogServer() != true) return@withContext observations
        val boundaryIsCurrent = synchronized(personalizationAccountLock) {
            val account = personalizationAccount
            val namespace = account?.namespace ?: LEGACY_PERSONALIZATION_NAMESPACE
            val epoch = account?.epoch ?: 0L
            namespace == expectedBoundary.namespace && epoch == expectedBoundary.epoch
        }
        if (!boundaryIsCurrent) return@withContext observations
        try {
            remoteClient(provider).pushVideoTrackObservation(
                serverMediaId = serverMediaId,
                width = width,
                height = height,
                expectedNamespace = expectedBoundary.namespace,
                source = verificationScope.takeIf { it == dev.mohamed.openiptv.domain.MEDIA3_MANIFEST_SOURCE ||
                    it == dev.mohamed.openiptv.domain.MEDIA3_SINGLE_RENDITION_SOURCE }.orEmpty(),
                audio = audio,
                subtitles = subtitles,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Playback and the device-local observation remain valid when the catalog is offline.
            Log.w(TAG, "Video track observation sync failed (${error.javaClass.simpleName})")
        }
        observations
    }

    /**
     * Reports one header-only read of a catalog copy (Other versions) as MEDIA3_HEADER_READ. It is
     * not a playback observation, so nothing is stored on the device; the catalog returns it with
     * the copy from then on. False when it was not sent or the catalog refused it.
     */
    internal suspend fun reportHeaderReadTracks(
        mediaId: String,
        serverMediaId: String,
        tracks: MeasuredTracks,
        expectedBoundary: PersonalizationBoundary,
    ): Boolean = withContext(Dispatchers.IO) {
        val width = tracks.width?.takeIf { it > 0 } ?: return@withContext false
        val height = tracks.height?.takeIf { it > 0 } ?: return@withContext false
        if (serverMediaId.isBlank() || '/' in serverMediaId || '\\' in serverMediaId) return@withContext false
        val provider = providerForMediaId(mediaId)?.takeIf { it.isCatalogServer() } ?: return@withContext false
        val boundaryIsCurrent = synchronized(personalizationAccountLock) {
            val account = personalizationAccount
            (account?.namespace ?: LEGACY_PERSONALIZATION_NAMESPACE) == expectedBoundary.namespace &&
                (account?.epoch ?: 0L) == expectedBoundary.epoch
        }
        if (!boundaryIsCurrent) return@withContext false
        try {
            remoteClient(provider).pushVideoTrackObservation(
                serverMediaId = serverMediaId,
                width = width,
                height = height,
                expectedNamespace = expectedBoundary.namespace,
                source = MEDIA3_HEADER_READ_SOURCE,
                audio = tracks.audio,
                subtitles = tracks.subtitles,
            )
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Header read report failed (${error.javaClass.simpleName})")
            false
        }
    }

    suspend fun currentPrograms(channels: List<MediaEntry>): Map<String, List<Program>> = withOwnedRead {
        buildMap {
            channels.groupBy(MediaEntry::providerId).forEach { (providerId, entries) ->
                val byChannel = database.currentAndNextPrograms(providerId, entries.map { it.programChannelId() })
                val now = System.currentTimeMillis()
                val provider = database.provider(providerId)
                val remoteByEntry = if (provider?.supportsRemotePrograms() == true) {
                    // One catalog read covers every channel; per-channel reads stay the fallback.
                    remoteNowNextForEntries(provider, entries) ?: remoteProgramsForEntries(
                        provider = provider,
                        entries = entries.take(REMOTE_CURRENT_PROGRAM_LIMIT),
                        fromAt = now - CURRENT_PROGRAM_LOOKBACK_MS,
                        toAt = now + CURRENT_PROGRAM_LOOKAHEAD_MS,
                    )
                } else {
                    emptyMap()
                }
                entries.forEach { entry ->
                    val cached = byChannel[entry.programChannelId()].orEmpty()
                    val remote = remoteByEntry[entry.id].orEmpty().currentAndNext(now)
                    put(entry.id, remote.mergeProgramFallback(cached))
                }
            }
        }
    }

    /**
     * Now and next from one catalog read per provider, without per-channel requests. Channels it
     * cannot answer (another source, an older catalog, no current guide) are absent.
     */
    suspend fun bulkNowNextPrograms(channels: List<MediaEntry>): Map<String, List<Program>> = withOwnedRead {
        buildMap {
            channels.groupBy(MediaEntry::providerId).forEach { (providerId, entries) ->
                val provider = database.provider(providerId)?.takeIf { it.supportsRemotePrograms() } ?: return@forEach
                remoteNowNextForEntries(provider, entries)?.let(::putAll)
            }
        }
    }

    suspend fun guidePrograms(channels: List<MediaEntry>, fromAt: Long, toAt: Long): Map<String, List<Program>> = withOwnedRead {
        buildMap {
            channels.groupBy(MediaEntry::providerId).forEach { (providerId, entries) ->
                val byChannel = database.programsForChannels(providerId, entries.map { it.programChannelId() }, fromAt, toAt)
                val provider = database.provider(providerId)
                val remoteByEntry = if (provider?.supportsRemotePrograms() == true) {
                    remoteProgramsForEntries(provider, entries, fromAt, toAt)
                } else {
                    emptyMap()
                }
                entries.forEach { entry ->
                    val cached = byChannel[entry.programChannelId()].orEmpty()
                    val remote = remoteByEntry[entry.id].orEmpty()
                    put(entry.id, remote.mergeProgramFallback(cached))
                }
            }
        }
    }

    suspend fun programs(entry: MediaEntry, fromAt: Long, toAt: Long): List<Program> = withOwnedRead {
        val boundary = personalizationBoundary.value
        val cached = database.programsForChannel(entry.providerId, entry.programChannelId(), fromAt, toAt)
        val provider = database.provider(entry.providerId)
        val remote = if (provider?.supportsRemotePrograms() == true) {
            try {
                remoteProgramsForEntry(provider, entry, fromAt, toAt)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (cached.isEmpty()) throw error
                Log.w(TAG, "Remote EPG fetch failed; using cached programme data (${error.javaClass.simpleName})")
                emptyList()
            }
        } else {
            emptyList()
        }
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(boundary)
            remote.mergeProgramFallback(cached)
        }
    }

    /**
     * Resolves [mediaId] for playback; with [program], that programme from the channel's catch-up
     * archive. [archiveStartAt] opens the archive at a later minute of [program] instead of its start
     * (a seek on a stream whose own timeline cannot be trusted); the spec's catch-up context keeps
     * the programme's own times.
     */
    suspend fun playback(
        mediaId: String,
        program: Program? = null,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
        archiveStartAt: Long? = null,
    ): PlaybackSpec = withAccountRead { authority ->
        if (expectedSnapshot != null) requireCurrentPlaybackProgressSourceSnapshot(mediaId, expectedSnapshot)
        val snapshot = currentProviderMediaClient(mediaId) ?: error("Media item is no longer available")
        requireAccountReadAuthority(authority)
        if (snapshot.accountBoundary != authority.boundary) throw CancellationException("Stale playback snapshot")
        resolveProviderPlayback(snapshot, program, authority, archiveStartAt).also {
            if (expectedSnapshot != null) requireCurrentPlaybackProgressSourceSnapshot(mediaId, expectedSnapshot)
        }
    }

    /** Repair only the failed episode's collection, retaining the original account/work intent. */
    suspend fun refreshEpisodePlayback(current: PlaybackSpec): PlaybackSpec = withOwnedRead {
        val seriesId = requireNotNull(current.parentSeriesMediaId)
        val expected = requireNotNull(current.progressSourceSnapshot)
        require(expected.rootMediaId == seriesId) { "Playback intent crossed its original series" }
        requireCurrentPlaybackProgressSourceSnapshot(current.mediaId, expected)
        val series = seriesDetails(seriesId, forceRefresh = true)
            ?: error("This series is no longer available")
        val queue = series.seasons.values.flatten()
        val selected = queue.indexOfFirst { it.id == current.mediaId }
        require(selected >= 0) { "This episode is no longer available from the provider" }
        val resolved = playback(current.mediaId, expectedSnapshot = expected)
        current.copy(
            uri = resolved.uri,
            headers = resolved.headers,
            mimeType = resolved.mimeType,
            artworkUri = resolved.artworkUri,
            episodeQueue = queue,
            episodeQueueComplete = true,
            selectedEpisodeIndex = selected,
            segments = queue[selected].segments,
        )
    }

    /** Validate a cached retry without fetching optional provider data or resolving its URL again. */
    suspend fun requirePlaybackProgressSourceSnapshot(
        mediaId: String,
        expectedSnapshot: PlaybackProgressSourceSnapshot,
    ) = withOwnedRead {
        requireCurrentPlaybackProgressSourceSnapshot(mediaId, expectedSnapshot)
    }

    /**
     * Fetches optional playback regions independently of stream resolution. A caller should start
     * playback first and treat an empty result or lookup failure as no segment UI.
     */
    suspend fun mediaSegments(mediaId: String): List<MediaSegment> = withOwnedRead {
        val snapshot = currentProviderMediaClient(mediaId) ?: return@withOwnedRead emptyList()
        val segments = snapshot.client.mediaSegments(snapshot.entry)
        database.requireProviderConfigurationRevision(
            snapshot.entry.providerId,
            snapshot.configurationRevision,
        )
        segments
    }

    /** Resolves preview playback through the same provider path without recording a play event. */
    internal suspend fun discoveryPreviewPlayback(mediaId: String): PlaybackSpec = withContext(Dispatchers.IO) {
        // A channel named by a sports event or fixture may not be cached yet; read it once.
        val snapshot = currentProviderMediaClient(mediaId)
            ?: media(mediaId)?.let { currentProviderMediaClient(mediaId) }
            ?: error("Media item is no longer available")
        val key = DiscoveryPreviewPlaybackCacheKey(
            mediaId = mediaId,
            providerId = snapshot.entry.providerId,
            providerConfigurationRevision = snapshot.configurationRevision,
            accountBoundary = snapshot.accountBoundary,
            mediaWorkIdentity = snapshot.workIdentity,
            seasonNumber = snapshot.entry.metadata["season_number"]?.toIntOrNull(),
            episodeNumber = snapshot.entry.metadata["episode_number"]?.toIntOrNull(),
        )
        discoveryPreviewPlaybackCache.resolve(key) {
            resolveProviderPlayback(snapshot, program = null)
        }.also { synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(snapshot.accountBoundary)
            requirePlayableProviderSnapshot(snapshot)
        } }.let { spec ->
            // A show's (or an episode's) observation target is the whole series. The catalog takes only
            // played or header-read tracks there and refuses a preview sample with 422.
            if (snapshot.entry.type == ContentType.EPISODE || snapshot.entry.type == ContentType.SERIES) {
                spec.copy(videoObservationServerMediaId = "")
            } else {
                spec
            }
        }
    }

    private suspend fun resolveProviderPlayback(
        snapshot: ProviderMediaClientSnapshot,
        program: Program?,
        readAuthority: AccountReadAuthority? = null,
        archiveStartAt: Long? = null,
    ): PlaybackSpec {
        val entry = snapshot.entry
        // Every provider builds its timeshift URL from the programme's start, so a later start
        // is asked for as that programme beginning later.
        val archiveProgram = program?.withArchiveStart(archiveStartAt)
        val spec = snapshot.client.resolvePlayback(entry, archiveProgram)
        if (readAuthority != null) requireAccountReadAuthority(readAuthority)
        else synchronized(personalizationAccountLock) { requirePersonalizationBoundaryLocked(snapshot.accountBoundary) }
        database.requireProviderConfigurationRevision(
            entry.providerId,
            snapshot.configurationRevision,
        )
        requirePlayableProviderSnapshot(snapshot)
        val durableProgressAllowed = playbackAllowsDurableProgress(program)
        return spec.copy(
            favorite = entry.favorite,
            favoriteSupported = entry.type == ContentType.LIVE || entry.type == ContentType.MOVIE,
            // A LIVE catalog label is only a hint. Player runtime capabilities decide whether
            // this is a true rolling stream or a finite, resumable asset.
            startPositionMs = playbackStartPosition(entry, program),
            resumeCheckpointMs = entry.resumePositionMs.takeIf { durableProgressAllowed } ?: 0L,
            // Catch-up programmes currently share their channel's media row. Persisting against
            // that row would mix unrelated programmes and corrupt the channel's history.
            durableProgressAllowed = durableProgressAllowed,
            progressSourceSnapshot = entry.playbackProgressSourceSnapshot(
                providerConfigurationRevision = snapshot.configurationRevision,
            ).let { captured ->
                snapshot.workIdentity?.let { work -> captured.copy(
                    canonicalTitle = work.title, year = work.year, externalIds = work.externalIds,
                ) } ?: captured
            },
            catalogInteractionOrigin = entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
                ?.takeIf { it.isNotBlank() && !entry.isLive && durableProgressAllowed && readAuthority != null }
                ?.let { serverId ->
                    RecommendationPlaybackOrigin(
                        providerId = entry.providerId, profileId = snapshot.accountBoundary.namespace,
                        itemId = "", localMediaId = entry.id, canonicalWorkId = "",
                        playableMediaId = serverId, deliveryId = "",
                        parentSeriesMediaId = entry.metadata["series_id"],
                    )
                },
            videoObservationServerMediaId = entry.metadata[
                CatalogServerProviderClient.METADATA_PARENT_SERVER_ID
            ] ?: entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID].orEmpty(),
            // Whatever the provider, the player shows the programme's own timeline and offers Go live.
            catchup = if (program != null && archiveProgram != null && !spec.isLive) {
                CatchupContext(
                    channelId = entry.id,
                    channelName = entry.name,
                    program = program,
                    streamStartAt = archiveProgram.startAt,
                )
            } else {
                null
            },
        )
    }

    /** Reads the show's episodes over the network and replaces its cached list; see [SeriesEpisodeRead]. */
    suspend fun seriesDetails(mediaId: String, forceRefresh: Boolean = false): SeriesDetails? =
        seriesDetails(mediaId, SeriesEpisodeRead.of(forceRefresh))

    /**
     * Replaces a cached show's list with [read] (the server's stored collection for every caller) and
     * returns the new list only when its cached rows changed, such as with a newly aired episode.
     */
    /** Re-reads a saved list; returns it only when episodes were added or removed, else just re-dates it. */
    internal suspend fun revalidateSeriesDetails(mediaId: String, read: SeriesEpisodeRead): SeriesDetails? =
        seriesDetails(mediaId, read, skipUnchanged = true)

    internal suspend fun seriesDetails(
        mediaId: String,
        read: SeriesEpisodeRead,
        skipUnchanged: Boolean = false,
    ): SeriesDetails? = withOwnedRead {
        val snapshot = currentProviderMediaClient(mediaId) ?: return@withOwnedRead null
        snapshot.client.readSeriesDetails(snapshot.entry, read) { details ->
            // Rewriting a long show's list holds the account lock and the writer for seconds.
            // A background re-read that finds the same episodes only needs its date moved. Filler
            // labels count too, so an anime list cached before the server labelled it gains them.
            if (skipUnchanged && database.savedEpisodeKeys(snapshot.entry) ==
                details.seasons.values.flatten().mapTo(HashSet()) { Triple(it.id, it.seasonNumber, it.episodeNumber) } &&
                database.savedEpisodeFillerLabels(snapshot.entry) == details.seasons.values.flatten()
                    .associate { it.id to episodeFillerSignature(it.metadata) }.filterValues(String::isNotEmpty)
            ) {
                database.touchSeriesListFetchedAt(snapshot.entry, System.currentTimeMillis())
                return@withOwnedRead null
            }
            admitPendingSearchMedia(mediaId, snapshot.accountBoundary)
            timedSynchronized(personalizationAccountLock, "IptvRepository.seriesDetails.publish") synchronized@ {
                requirePersonalizationBoundaryLocked(snapshot.accountBoundary)
                val responseEpisodes = details.seasons.values.flatten()
                val responseSegments = responseEpisodes.associate { episode -> episode.id to episode.segments }
                val progressChanged = database.cacheVerifiedSeriesDetails(
                    snapshot.entry, details, snapshot.configurationRevision, snapshot.accountBoundary.namespace,
                )
                if (progressChanged) markChanged(RepositoryInvalidation.PERSONALIZATION)
                videoTrackObservations.recordTrustedCatalogObservations(responseEpisodes)
                // Re-read the materialized episode rows so every entry path (Search, Series, and
                // Continue Watching) sees the same locally reconciled progress instead of the
                // provider's stateless episode payload.
                details.copy(
                    series = database.withCurrentExactWorkContext(listOf(database.mediaById(snapshot.entry.id) ?: details.series))
                        .single().withTrackObservations(),
                    seasons = database.episodeQueue(snapshot.entry)
                        .map { episode ->
                            videoTrackObservations.overlay(
                                episode.copy(segments = responseSegments[episode.id].orEmpty()),
                            )
                        }
                        .groupBy(Episode::seasonNumber)
                        .toSortedMap(),
                )
            }
        }
    }

    suspend fun toggleFavorite(
        mediaId: String,
        recommendationOrigin: RecommendationPlaybackOrigin? = null,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): Boolean = withContext(Dispatchers.IO) {
        admitPendingSearchMedia(mediaId, expectedBoundary)
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            val origin = recommendationOrigin?.takeIf { candidate ->
                candidate.localMediaId == mediaId || candidate.parentSeriesMediaId == mediaId
            }
            val observedAt = System.currentTimeMillis()
            val materializedNamespace = expectedBoundary.namespace
            val accountNamespace = materializedNamespace.takeIf(String::isAccountPersonalizationNamespace)
            val media = database.mediaById(mediaId)
            val provider = media?.let { database.provider(it.providerId) }
            val serverMediaId = media?.metadata
                ?.get(CatalogServerProviderClient.METADATA_SERVER_ID)
                ?.trim()
                .orEmpty()
            val accountFavorite = if (
                accountNamespace != null &&
                media != null &&
                provider?.isCatalogServer() == true &&
                accountCatalogAccess()?.activeNamespace(provider.serverUrl) == accountNamespace &&
                serverMediaId.isNotBlank() && '/' !in serverMediaId && '\\' !in serverMediaId
            ) {
                val eventId = UUID.randomUUID().toString()
                val favoriteFactory: (Boolean) -> AccountFavoriteMutation = { favorite ->
                    AccountFavoriteMutation(
                        scope = PersonalizationScope(media.providerId, accountNamespace),
                        mediaId = mediaId,
                        serverMediaId = serverMediaId,
                        operation = if (favorite) AccountFavoriteOperation.PUT else AccountFavoriteOperation.DELETE,
                        eventId = eventId,
                        installationId = personalizationIdentityStore.installationId,
                        sessionId = personalizationSession.id,
                        eventAt = observedAt,
                    )
                }
                favoriteFactory
            } else {
                null
            }
            val favorite = database.toggleFavorite(
                id = mediaId,
                interactionCreatedAt = observedAt,
                personalizationNamespace = materializedNamespace,
                favoriteInteraction = origin?.takeIf { accountFavorite == null }?.let { attributedOrigin ->
                    {
                        attributedOrigin.requireValidPlaybackOrigin()
                        val session = personalizationSession
                        recommendationFavoriteEvent(
                            installationId = personalizationIdentityStore.installationId,
                            sessionId = session.id,
                            origin = attributedOrigin,
                            occurredAt = session.favoriteAt(
                                personalizationExposureKey(attributedOrigin.deliveryId, attributedOrigin.itemId),
                                observedAt,
                            ),
                        )
                    }
                },
                accountFavoriteMutation = accountFavorite,
            )
            if (accountFavorite != null) {
                enqueuePersonalizationSync(
                    PersonalizationScope(checkNotNull(media).providerId, checkNotNull(accountNamespace)),
                )
            } else if (favorite && origin != null) {
                enqueuePersonalizationSync(PersonalizationScope(origin.providerId, origin.profileId))
            }
            favorite
        }.also { markChanged(RepositoryInvalidation.PERSONALIZATION) }
    }

    suspend fun setChannelHidden(
        mediaId: String,
        hidden: Boolean,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): Boolean = withContext(Dispatchers.IO) {
        admitPendingSearchMedia(mediaId, expectedBoundary)
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            val media = database.mediaById(mediaId) ?: error("Channel is no longer available")
            require(media.type == ContentType.LIVE) { "Only Live TV channels can be hidden" }
            if (media.userHidden == hidden) return@synchronized hidden
            val provider = database.provider(media.providerId) ?: error("Channel provider is no longer available")
            val accountNamespace = expectedBoundary.namespace.takeIf(String::isAccountPersonalizationNamespace)
            val preferenceNamespace = expectedBoundary.namespace
            val serverMediaId = media.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
                ?.trim()
                .orEmpty()
            val queuesAccountSync = accountNamespace != null &&
                provider.isCatalogServer() &&
                serverMediaId.isNotBlank() && '/' !in serverMediaId && '\\' !in serverMediaId
            val preference = HiddenChannelPreference(
                scope = PersonalizationScope(media.providerId, preferenceNamespace),
                mediaId = media.id,
                serverMediaId = serverMediaId,
                hidden = hidden,
                changedAt = System.currentTimeMillis(),
                eventId = UUID.randomUUID().toString(),
            )
            database.writeHiddenChannelPreference(preference, queueAccountSync = queuesAccountSync)
            if (queuesAccountSync) {
                enqueuePersonalizationSync(
                    PersonalizationScope(media.providerId, checkNotNull(accountNamespace)),
                )
            }
            hidden
        }.also {
            markChanged(RepositoryInvalidation.CATALOG, RepositoryInvalidation.PERSONALIZATION)
        }
    }

    suspend fun updateHistory(
        mediaId: String,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
        playedAt: Long = System.currentTimeMillis(),
        expectedBoundary: PersonalizationBoundary? = null,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): Boolean = historyWriteLock.withLock {
        withContext(Dispatchers.IO) {
            if (expectedBoundary != null && personalizationBoundary.value != expectedBoundary) return@withContext false
            admitPendingSearchMedia(mediaId, expectedBoundary)
            val accepted = synchronized(personalizationAccountLock) {
                if (expectedBoundary != null && _personalizationBoundary.value != expectedBoundary) {
                    return@synchronized false
                }
                val namespace = personalizationAccount?.namespace ?: LEGACY_PERSONALIZATION_NAMESPACE
                val write = database.updateHistory(
                    mediaId,
                    positionMs,
                    durationMs,
                    ended,
                    playedAt,
                    namespace,
                    expectedSnapshot,
                ) ?: return@synchronized false
                if (!write.applied) return@synchronized false
                scheduleProgressWrite(write)
                true
            }
            if (accepted) markChanged(RepositoryInvalidation.PERSONALIZATION)
            accepted
        }
    }

    suspend fun updateSubtitlePreference(
        preference: SubtitlePreference,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ): Boolean = withContext(Dispatchers.IO) {
        admitPendingSearchMedia(preference.mediaId, expectedBoundary)
        enqueueSubtitlePreference(preference, expectedBoundary)
    }

    /** Catalog subtitle translation for titles that came from a signed-in OpenIPTV catalog. */
    internal val subtitleTranslations: SubtitleTranslationService = object : SubtitleTranslationService {
        override suspend fun start(
            mediaId: String,
            namespace: String,
            request: SubtitleTranslationRequest,
        ): SubtitleTranslation = subtitleTranslationCall(mediaId, namespace) { client, serverMediaId ->
            client.startSubtitleTranslation(request.copy(serverMediaId = serverMediaId), namespace)
        }

        override suspend fun status(mediaId: String, namespace: String, id: String): SubtitleTranslation =
            subtitleTranslationCall(mediaId, namespace) { client, _ -> client.subtitleTranslation(id, namespace) }

        override suspend fun content(mediaId: String, namespace: String, id: String): String =
            subtitleTranslationCall(mediaId, namespace) { client, _ -> client.subtitleTranslationContent(id, namespace) }

        override suspend fun saved(
            mediaId: String,
            namespace: String,
            targetLanguage: String,
        ): List<SubtitleTranslation> = subtitleTranslationCall(mediaId, namespace) { client, serverMediaId ->
            client.savedSubtitleTranslations(serverMediaId, targetLanguage, namespace)
        }

        override suspend fun translateCues(
            mediaId: String,
            namespace: String,
            request: dev.mohamed.openiptv.subtitle.SubtitleCueTranslationRequest,
        ): dev.mohamed.openiptv.subtitle.SubtitleCueTranslations =
            subtitleTranslationCall(mediaId, namespace) { client, serverMediaId ->
                client.translateSubtitleCues(request.copy(serverMediaId = serverMediaId), namespace)
            }

        override suspend fun savedCues(
            mediaId: String,
            namespace: String,
            trackKey: String,
            targetLanguage: String,
        ): dev.mohamed.openiptv.subtitle.SubtitleCueTranslations =
            subtitleTranslationCall(mediaId, namespace) { client, serverMediaId ->
                client.savedSubtitleCueTranslations(serverMediaId, trackKey, targetLanguage, namespace)
            }
    }

    /** True when [mediaId] came from a signed-in catalog, so its subtitles can be translated there. */
    internal fun subtitleTranslationAvailable(mediaId: String, namespace: String): Boolean =
        runCatching { subtitleTranslationTarget(mediaId, namespace) != null }.getOrDefault(false)

    private fun subtitleTranslationTarget(mediaId: String, namespace: String): Pair<ProviderProfile, String>? {
        if (!namespace.isAccountPersonalizationNamespace()) return null
        val media = database.mediaById(mediaId) ?: return null
        val provider = database.provider(media.providerId)?.takeIf { it.isCatalogServer() } ?: return null
        if (accountCatalogAccess()?.activeNamespace(provider.serverUrl) != namespace) return null
        val serverMediaId = media.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]?.trim()
            ?.takeIf { it.isNotBlank() && it.length <= 512 && '/' !in it && '\\' !in it }
            ?: return null
        return provider to serverMediaId
    }

    private suspend fun <T> subtitleTranslationCall(
        mediaId: String,
        namespace: String,
        call: suspend (RemoteCatalogProviderClient, String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val (provider, serverMediaId) = subtitleTranslationTarget(mediaId, namespace)
            ?: throw SubtitleTranslationException(
                SubtitleTranslationErrorCode.UNAVAILABLE,
                "Sign in to your OpenIPTV account to translate subtitles.",
            )
        if (personalizationBoundary.value.namespace != namespace) throw StaleAccountGenerationException()
        call(remoteClient(provider), serverMediaId)
    }

    internal fun enqueueAdoptedSubtitlePreference(
        preference: SubtitlePreference,
        stillCurrent: () -> Boolean,
    ): Boolean = enqueueSubtitlePreference(preference, personalizationBoundary.value, stillCurrent)

    private fun enqueueSubtitlePreference(
        preference: SubtitlePreference,
        expectedBoundary: PersonalizationBoundary,
        stillCurrent: () -> Boolean = { true },
    ): Boolean {
        val scope = synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            // Adoption runs off Main and may wait behind a catalog write. Do not let that old
            // preference replace an outbox entry for a choice made while it was waiting.
            if (!stillCurrent()) return@synchronized null
            if (
                !expectedBoundary.namespace.isAccountPersonalizationNamespace() ||
                preference.namespace != expectedBoundary.namespace
            ) return@synchronized null
            if (!preference.isAccountSyncable()) return@synchronized null
            val media = database.mediaById(preference.mediaId) ?: return@synchronized null
            val provider = database.provider(media.providerId) ?: return@synchronized null
            if (
                !provider.isCatalogServer() ||
                accountCatalogAccess()?.activeNamespace(provider.serverUrl) != expectedBoundary.namespace
            ) return@synchronized null
            database.queueSubtitlePreference(preference)
        }
        scope?.let(::enqueuePersonalizationSync)
        return scope != null
    }

    suspend fun startOver(
        mediaId: String,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): WatchProgressRestore? = mutateWatchProgress(expectedBoundary, mediaId) {
        if (expectedSnapshot != null) requireCurrentPlaybackProgressSourceSnapshot(mediaId, expectedSnapshot)
        database.startOver(mediaId, accountNamespace = expectedBoundary.namespace, expectedSnapshot = expectedSnapshot)
    }

    suspend fun markWatched(
        mediaId: String,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): WatchProgressRestore? = mutateWatchProgress(expectedBoundary, mediaId) {
        if (expectedSnapshot != null) requireCurrentPlaybackProgressSourceSnapshot(mediaId, expectedSnapshot)
        database.markWatched(mediaId, accountNamespace = expectedBoundary.namespace, expectedSnapshot = expectedSnapshot)
    }

    suspend fun removeFromFeed(
        mediaId: String,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): WatchProgressRestore? = mutateWatchProgress(expectedBoundary, mediaId) {
        if (expectedSnapshot != null) requireCurrentPlaybackProgressSourceSnapshot(mediaId, expectedSnapshot)
        database.removeFromFeed(mediaId, accountNamespace = expectedBoundary.namespace, expectedSnapshot = expectedSnapshot)
    }

    suspend fun restoreWatchProgress(
        restore: WatchProgressRestore,
        expectedBoundary: PersonalizationBoundary = personalizationBoundary.value,
    ) {
        historyWriteLock.withLock {
            withContext(Dispatchers.IO) {
                synchronized(personalizationAccountLock) {
                    requirePersonalizationBoundaryLocked(expectedBoundary)
                    restore.sourceSnapshot?.let { database.requirePlaybackProgressSourceSnapshot(restore.mediaId, it) }
                    database.restoreWatchProgress(
                        restore,
                        accountNamespace = expectedBoundary.namespace,
                    )?.let(::scheduleProgressWrite)
                }
                markChanged(RepositoryInvalidation.PERSONALIZATION)
            }
        }
    }

    private suspend fun mutateWatchProgress(
        expectedBoundary: PersonalizationBoundary,
        mediaId: String,
        mutation: () -> Pair<WatchProgressRestore, ProgressWriteResult>?,
    ): WatchProgressRestore? = historyWriteLock.withLock {
        withContext(Dispatchers.IO) {
            admitPendingSearchMedia(mediaId, expectedBoundary)
            val restore = synchronized(personalizationAccountLock) {
                requirePersonalizationBoundaryLocked(expectedBoundary)
                val (restore, result) = mutation() ?: return@synchronized null
                scheduleProgressWrite(result)
                restore
            } ?: return@withContext null
            markChanged(RepositoryInvalidation.PERSONALIZATION)
            restore
        }
    }

    suspend fun scheduleRecording(entry: MediaEntry, program: Program, expectedBoundary: PersonalizationBoundary = personalizationBoundary.value): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val archiveSupported = currentProviderClient(entry.providerId)
            .supportsProgramArchivePlayback(entry, program)
        requireSchedulableRecordingProgram(archiveSupported, program.endAt, now)
        val intent = scheduledRecordingPlaybackIntent(
            hasCatchup = archiveSupported,
            programStartAt = program.startAt,
            nowMillis = now,
        )
        val window = scheduledRecordingWindow(intent, program, now)
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            scheduleRecordingInternal(
                Recording(
                    mediaId = entry.id,
                    title = "${entry.name} — ${program.title}",
                    sourceUri = "",
                    playbackIntent = intent,
                    program = scheduledRecordingProgramSnapshot(archiveSupported, program),
                    startAt = window.startAt,
                    endAt = window.endAt,
                ),
            )
        }
    }

    suspend fun startRecordingNow(entry: MediaEntry, durationMinutes: Int = 60, expectedBoundary: PersonalizationBoundary = personalizationBoundary.value): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        synchronized(personalizationAccountLock) {
            requirePersonalizationBoundaryLocked(expectedBoundary)
            scheduleRecordingInternal(
                Recording(
                    mediaId = entry.id,
                    title = entry.name,
                    sourceUri = "",
                    playbackIntent = RecordingPlaybackIntent.LIVE,
                    startAt = now,
                    endAt = now + durationMinutes.coerceIn(1, 24 * 60) * 60_000L,
                ),
            )
        }
    }

    suspend fun cancelRecording(recording: Recording): Boolean = withContext(Dispatchers.IO) {
        if (recording.accountNamespace != activeRecordingNamespace()) return@withContext false
        if (database.recording(recording.id) == null) return@withContext false
        val cancelled = synchronized(personalizationAccountLock) {
            if (recording.accountNamespace != activeRecordingNamespace()) return@synchronized false
            database.transitionRecording(
                id = recording.id,
                expected = setOf(RecordingStatus.SCHEDULED, RecordingStatus.RECORDING),
                status = RecordingStatus.CANCELLED,
                // Preserve atomically even when the pre-transition read was blank: output creation may
                // checkpoint between this method's read and the compare-and-set update.
                preservePendingDestination = true,
                accountNamespace = recording.accountNamespace,
            )
        }
        cancelled.also { cancelled ->
            if (cancelled) {
                workManager.cancelUniqueWork(RecordingWorker.workName(recording.id))
                markChanged(RepositoryInvalidation.RECORDINGS)
                val cancelledRow = database.recording(recording.id)
                if (cancelledRow?.pendingDestinationUri?.isNotBlank() == true) {
                    enqueueRecordingWork(cancelledRow, ExistingWorkPolicy.REPLACE)
                }
            }
        }
    }

    suspend fun recordings(): List<Recording> = withOwnedRead { database.recordings() }

    suspend fun resolveRecordingPlayback(recording: Recording): PlaybackSpec = withContext(Dispatchers.IO) {
        if (recording.accountNamespace != activeRecordingNamespace()) throw StaleAccountGenerationException()
        resolveRecordingPlaybackFresh(recording, ::playback)
    }

    suspend fun stats(): Map<String, Long> = withOwnedRead { database.stats() }

    /** RecordingWorker's out-of-band writes affect only the recordings surface. */
    fun notifyDatabaseChanged() {
        markChanged(RepositoryInvalidation.RECORDINGS)
    }

    private suspend fun mediaInternal(
        type: ContentType,
        filter: LibraryFilter,
        limit: Int,
        includeLocked: Boolean,
        cacheRemoteResult: Boolean = true,
    ): List<MediaEntry> = mediaReadInternal(type, filter, limit, includeLocked, cacheRemoteResult).items

    private suspend fun mediaReadInternal(
        type: ContentType,
        filter: LibraryFilter,
        limit: Int,
        includeLocked: Boolean,
        cacheRemoteResult: Boolean,
    ): LibraryMediaRead {
        if (limit <= 0) return LibraryMediaRead(emptyList(), emptyMap())
        val providers = database.providers()
        filter.providerId?.let { providerId ->
            val provider = providers.firstOrNull { it.id == providerId }
                ?: return LibraryMediaRead(emptyList(), emptyMap())
            return mediaForProvider(provider, type, filter, limit, includeLocked, cacheRemoteResult).toLibraryMediaRead()
        }
        filter.categoryProviderId?.let { categoryProviderId ->
            val provider = providers.firstOrNull { it.id == categoryProviderId }
                ?: return LibraryMediaRead(emptyList(), emptyMap())
            return mediaForProvider(
                provider,
                type,
                filter.copy(providerId = categoryProviderId),
                limit,
                includeLocked,
                cacheRemoteResult,
            ).toLibraryMediaRead()
        }
        val enabled = providers.enabledLibraryProviders()
        val reads = aggregateProviderReads(
            providers = enabled,
            reduceItems = { retained, incoming ->
                retainBoundedCatalogMediaReads(
                    retained = retained,
                    incoming = incoming,
                    filter = filter,
                    providers = enabled,
                    limit = limit,
                )
            },
        ) { provider ->
            listOf(
                mediaForProvider(
                    provider,
                    type,
                    filter.copy(providerId = provider.id),
                    limit,
                    includeLocked,
                    cacheRemoteResult,
                ),
            )
        }
        val distinctItems = reads.flatMap(CatalogRead<MediaEntry>::items).distinctBy(MediaEntry::id)
        return LibraryMediaRead(
            items = if (filter.query.isNotBlank() || filter.sortMode == SortMode.PROVIDER_ORDER) {
                balancedProviderOrderItems(distinctItems, enabled.map(ProviderProfile::id), limit)
            } else {
                distinctItems.sortedForFilter(filter, enabled).take(limit)
            },
            catalogGenerations = reads.catalogGenerations(),
        )
    }

    private suspend fun mediaForProvider(
        provider: ProviderProfile,
        type: ContentType,
        filter: LibraryFilter,
        limit: Int,
        includeLocked: Boolean,
        cacheRemoteResult: Boolean,
    ): CatalogRead<MediaEntry> {
        if (!provider.isCatalogServer()) {
            return CatalogRead(provider.id, database.queryMedia(type, filter, limit, includeLocked), null)
        }
        if (type == ContentType.EPISODE || filter.favoritesOnly ||
            (filter.sortMode == SortMode.RECENTLY_WATCHED && filter.query.isBlank())
        ) {
            return CatalogRead(provider.id, database.queryMedia(type, filter, limit, includeLocked), null)
        }
        val authority = captureAccountReadAuthority()
        val remote = withProviderReadTimeout(providerUiReadTimeoutMs) {
            remoteClient(provider).remoteMediaSnapshot(
                type = type,
                filter = filter,
                limit = limit,
                includeLocked = includeLocked,
                includeStale = false,
            )
        }
        val items = if (cacheRemoteResult) {
            cacheRemoteMedia(remote.items, provider.id, provider.configurationRevision, authority = authority)
        } else {
            requireCurrentRevision(provider)
            database.withStoredUserState(remote.items)
        }
        return CatalogRead(provider.id, items, remote.catalogGeneration)
    }

    private suspend fun resumeMediaInternal(type: ContentType, providerId: Long?, limit: Int, includeLocked: Boolean): List<MediaEntry> {
        if (limit <= 0) return emptyList()
        if (providerId != null) return database.resumeMedia(type, providerId, limit, includeLocked)
        return database.providers()
            .enabledLibraryProviders()
            .flatMap { provider -> database.resumeMedia(type, provider.id, limit, includeLocked) }
            .distinctBy(MediaEntry::id)
            .sortedWith(compareByDescending<MediaEntry> { it.lastPlayedAt ?: 0L }.thenBy { it.name.lowercase() })
            .take(limit)
    }

    private suspend fun aggregateProviderFeeds(
        includeLocked: Boolean,
        limit: Int,
        providerId: Long?,
        cursor: String?,
        forceRemote: Boolean = false,
        boundary: PersonalizationBoundary = personalizationBoundary.value,
    ): List<PersonalizedFeed> {
        if (limit <= 0) return emptyList()
        val enabledProviders = database.providers()
            .enabledLibraryProviders()
            .filter { it.isCatalogServer() && (providerId == null || it.id == providerId) }
        val providers = if (providerId != null || enabledProviders.size < 2) {
            enabledProviders
        } else {
            val aliases = catalogProviderAliases(enabledProviders)
            enabledProviders.filter { provider -> aliases[provider.id] == provider.id }
        }
        val owners = cursor?.let(::recommendationCursorOwners)?.associateBy { it.providerId }
        val pageProviders = if (owners != null) {
            providers.filter { provider -> owners[provider.id]?.configurationRevision == provider.configurationRevision }
                .also { if (it.size != owners.size) throw RecommendationSnapshotChangedException() }
        } else {
            // Never broadcast an opaque server cursor to unrelated catalog servers.
            if (cursor != null && providers.size != 1) throw RecommendationSnapshotChangedException()
            providers
        }
        if (pageProviders.isEmpty()) return emptyList()
        return coroutineScope {
            pageProviders.map { provider ->
                async {
                    val request = RecommendationRequestKey(
                        provider.id, provider.configurationRevision, boundary.namespace, boundary.epoch,
                        includeLocked, limit.coerceIn(1, MAX_REMOTE_FEED_SECTION_LIMIT), owners?.get(provider.id)?.serverCursor ?: cursor,
                    )
                    recommendationRequests.load(request) {
                        // Bound the shared worker too: a cancelled caller must not leave an
                        // unbounded network operation running in the application scope.
                        withTimeoutOrNull(PERSONALIZED_FEED_REMOTE_BUDGET_MS) {
                            refreshProviderRecommendationFeed(provider, request, forceRemote, boundary)
                        } ?: if (request.cursor == null) {
                            recommendationRefreshFailure(provider, request, boundary)
                        } else {
                            throw ProviderException("Recommendation page timed out")
                        }
                    }
                }
            }.mapNotNull { it.await() }
        }
    }

    private suspend fun refreshProviderRecommendationFeed(
        provider: ProviderProfile,
        request: RecommendationRequestKey,
        forceRemote: Boolean,
        boundary: PersonalizationBoundary,
    ): PersonalizedFeed? {
        val scope = PersonalizationScope(provider.id, boundary.namespace)
        val queryKey = recommendationQueryKey(request.includeLocked, request.limit, provider.configurationRevision)
        val cursor = request.cursor
        try {
            if (cursor == null && !forceRemote) {
                synchronized(personalizationAccountLock) {
                    requirePersonalizationBoundaryLocked(boundary)
                    requireCurrentRevision(provider)
                    val refresh = database.recommendationRefreshState(scope)
                    val stored = database.lastCompleteRecommendationSnapshot(scope)
                    val now = System.currentTimeMillis()
                    if (refresh != null && (
                        (stored != null && refresh.canReuse(queryKey, stored.snapshot.snapshotId,
                            stored.snapshot.expiresAt, now)) || refresh.shouldBackOff(queryKey, now)
                    )) {
                        return cachedRecommendationFeed(provider, request.includeLocked, request.limit)
                            ?.copy(refreshFailed = refresh.validatedAt == 0L)
                            ?: PersonalizedFeed(now, emptyList(), profileId = boundary.namespace, refreshFailed = true)
                    }
                }
            }
            val cachedHttp = synchronized(personalizationAccountLock) {
                requirePersonalizationBoundaryLocked(boundary)
                if (cursor == null && boundary.namespace.isAccountPersonalizationNamespace()) {
                    database.accountHomeCache(scope, queryKey)?.let { cached ->
                        PersonalizedFeedHttpCache(cached.etag, cached.responseBody)
                    }
                } else null
            }
            val remote = recommendationNetworkPermits.withPermit {
                remoteClient(provider).personalizedFeedSnapshot(
                    includeLocked = request.includeLocked, limit = request.limit,
                    cursor = cursor, cached = cachedHttp,
                )
            }
            return timedSynchronized(personalizationAccountLock, "IptvRepository.refreshProviderRecommendationFeed.publish") synchronized@ {
                requirePersonalizationBoundaryLocked(boundary, remote.feed.profileId)
                requireCurrentRevision(provider)
                val feed = remote.feed.copy(profileId = boundary.namespace)
                val now = System.currentTimeMillis()
                val stored = if (cursor == null) database.lastCompleteRecommendationSnapshot(scope) else null
                val storedRefresh = if (cursor == null) database.recommendationRefreshState(scope) else null
                if (cursor == null && remote.notModified && stored != null &&
                    storedRefresh?.queryKey == queryKey && storedRefresh.snapshotId == feed.snapshotId &&
                    stored.snapshot.snapshotId == feed.snapshotId && stored.snapshot.feedRevision == feed.feedRevision
                ) {
                    // Query-specific HTTP bodies outlive the single stored shelf snapshot.
                    // Only skip writes when this query still owns the committed shelves.
                    // Do not rewrite hundreds of identical media rows or replace the snapshot.
                    database.replaceRecommendationRefreshState(scope, RecommendationRefreshState(
                        queryKey, feed.snapshotId, now, now,
                        if (feed.stale || (feed.expiresAt ?: 0L) <= now) RECOMMENDATION_FAILURE_BACKOFF_MS else 0L,
                    ))
                    return@synchronized cachedRecommendationFeed(provider, request.includeLocked, request.limit)
                }
                val completeSnapshot = if (cursor == null) feed.toCachedRecommendationSnapshotOrNull(provider.id) else null
                val db = database.writableDatabase
                db.beginTransaction()
                try {
                    val reconciled = feed.copy(sections = cacheRemoteFeed(
                        feed, provider, request.limit, reconcileContinuation = cursor == null,
                    ))
                    if (completeSnapshot != null) database.replaceRecommendationSnapshot(completeSnapshot)
                    if (cursor == null) {
                        // Persist the validator only after the body has validated and all data
                        // has committed. Oversized optional HTTP caches must not reject a feed.
                        if (completeSnapshot != null && boundary.namespace.isAccountPersonalizationNamespace()) {
                            remote.httpCache?.takeIf { it.responseBody.toByteArray(Charsets.UTF_8).size <= MAX_HOME_BODY_BYTES }
                                ?.let { cache -> database.replaceAccountHomeCache(scope, queryKey,
                                    AccountHomeCacheEntry(cache.etag, cache.responseBody, now)) }
                        }
                        database.replaceRecommendationRefreshState(scope, RecommendationRefreshState(
                            queryKey, feed.snapshotId, if (completeSnapshot != null && !feed.stale) now else 0L,
                            now, if (completeSnapshot == null || feed.stale || (feed.expiresAt ?: 0L) <= now)
                                RECOMMENDATION_FAILURE_BACKOFF_MS else 0L,
                        ))
                    }
                    db.setTransactionSuccessful()
                    // A cursor response is a PAGE, not a replacement snapshot or the cached first page.
                    if (cursor != null || completeSnapshot != null) {
                        reconciled.withRecommendationCursorOwner(provider.id, provider.configurationRevision)
                    } else {
                        // No complete ranking snapshot yet: keep last-known recommendations,
                        // but always use current progress, which was reconciled above.
                        cachedRecommendationFeed(provider, request.includeLocked, request.limit) ?: reconciled
                    }
                } finally {
                    db.endTransaction()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is StaleAccountGenerationException) throw error
            if (error.isCatalogAuthorizationFailure()) {
                synchronized(personalizationAccountLock) {
                    requirePersonalizationBoundaryLocked(boundary)
                    requireCurrentRevision(provider)
                    database.clearRejectedAccountRecommendationCaches(PersonalizationScope(provider.id, boundary.namespace))
                }
                throw error
            }
            if (cursor != null) throw error
            val status = when (error) {
                is HttpException -> " HTTP ${error.statusCode}"
                is AccountCatalogHttpException -> " HTTP ${error.statusCode}"
                else -> ""
            }
            Log.w(TAG, "Remote feed unavailable; using the last complete snapshot (${error.javaClass.simpleName}$status)")
            return recommendationRefreshFailure(provider, request, boundary)
        }
    }

    private fun Exception.isCatalogAuthorizationFailure(): Boolean = when (this) {
        is AccountReauthenticationRequired -> true
        is HttpException -> statusCode == 401 || statusCode == 403
        is AccountCatalogHttpException -> statusCode == 401 || statusCode == 403
        is AuthException -> !retryable
        else -> false
    }

    private fun recommendationRefreshFailure(
        provider: ProviderProfile,
        request: RecommendationRequestKey,
        boundary: PersonalizationBoundary,
    ): PersonalizedFeed = synchronized(personalizationAccountLock) {
        requirePersonalizationBoundaryLocked(boundary)
        requireCurrentRevision(provider)
        val now = System.currentTimeMillis()
        database.replaceRecommendationRefreshState(
            PersonalizationScope(provider.id, boundary.namespace),
            RecommendationRefreshState(
                recommendationQueryKey(request.includeLocked, request.limit, provider.configurationRevision),
                "", 0L, now, RECOMMENDATION_FAILURE_BACKOFF_MS,
            ),
        )
        cachedRecommendationFeed(provider, request.includeLocked, request.limit)?.copy(refreshFailed = true)
            ?: PersonalizedFeed(now, emptyList(), profileId = boundary.namespace, refreshFailed = true)
    }

    private fun cachedProviderRecommendationFeeds(
        includeLocked: Boolean,
        limit: Int,
        providerId: Long?,
        namespace: String = activePersonalizationNamespace(),
    ): List<PersonalizedFeed> = database.providers()
        .enabledLibraryProviders()
        .filter { it.isCatalogServer() && (providerId == null || it.id == providerId) }
        .mapNotNull { provider -> cachedRecommendationFeed(provider, includeLocked, limit, namespace) }

    private fun cachedRecommendationFeed(
        provider: ProviderProfile,
        includeLocked: Boolean,
        limit: Int,
        namespace: String = activePersonalizationNamespace(),
    ): PersonalizedFeed? {
        val scope = PersonalizationScope(provider.id, namespace)
        val ratings = database.contentRatingOverrides(scope)
        return database.lastCompleteRecommendationSnapshot(scope)?.materializeRecommendationFeed(
            includeLocked = includeLocked,
            limit = limit,
            resolveMedia = database::mediaById,
            isSuppressed = { canonicalWorkId ->
                ratings["work:$canonicalWorkId"]?.let { it == RecommendationFeedbackType.NOT_MY_THING || it == RecommendationFeedbackType.NOT_INTERESTED }
                    ?: (database.recommendationSuppression(scope, canonicalWorkId) != null)
            },
        )?.let { feed -> feed.copy(sections = feed.sections.map { section ->
            section.copy(items = section.items.filterNot { item ->
                val serverId = (item.parentSeries ?: item.media).metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
                ratings["media:$serverId"] in setOf(RecommendationFeedbackType.NOT_MY_THING, RecommendationFeedbackType.NOT_INTERESTED)
            })
        }) }?.withRecommendationCursorOwner(provider.id, provider.configurationRevision)
    }

    private fun cacheRemoteFeed(
        feed: PersonalizedFeed,
        provider: ProviderProfile,
        requestedLimit: Int,
        reconcileContinuation: Boolean,
    ): List<FeedSection> {
        val incomingItems = feed.sections.flatMap(FeedSection::items)
        val invalidRootIds = incomingItems.map { it.parentSeries ?: it.media }.distinctBy(MediaEntry::id)
            .mapNotNull { root ->
                val current = database.mediaById(root.id) ?: return@mapNotNull null
                if (compatiblePlaybackProgressSnapshots(root.playbackProgressSourceSnapshot(),
                        current.playbackProgressSourceSnapshot())) null else root.id
            }.toSet()
        // A delayed recommendation snapshot cannot relabel a root already corrected by the
        // current catalog or revive its old episode URL/progress. Missing facts may still enrich.
        val allItems = incomingItems.filter { (it.parentSeries ?: it.media).id !in invalidRootIds }
        val remoteLimit = requestedLimit.coerceIn(1, MAX_REMOTE_FEED_SECTION_LIMIT)
        val continuationItems = feed.sections
            .firstOrNull { it.id == CONTINUATION_SECTION_ID }
            ?.items.orEmpty()
        if (reconcileContinuation) {
            database.reconcileRemoteContinuationSnapshot(
                providerId = provider.id,
                presentRootIds = continuationItems.filter { (it.parentSeries ?: it.media).id !in invalidRootIds }
                    .mapTo(mutableSetOf()) { it.parentSeries?.id ?: it.media.id },
                generatedAt = feed.generatedAt,
                snapshotComplete = continuationItems.size < remoteLimit,
                accountNamespace = feed.profileId,
            )
        }
        val snapshots = allItems.flatMap { item -> listOfNotNull(item.media, item.parentSeries) }
            .distinctBy(MediaEntry::id)
        videoTrackObservations.recordTrustedCatalogMediaObservations(snapshots)
        database.upsertMediaSnapshots(snapshots, provider.configurationRevision,
            expectedPersonalizationNamespace = feed.profileId)
        allItems.mapNotNull { item -> item.progress?.copy(mediaId = item.media.id) }
            .groupBy(WatchProgress::mediaId)
            .values.forEach { versions ->
                val progress = versions.maxWith(compareBy<WatchProgress> { it.playedAt }.thenBy { it.eventId })
                database.importRemoteProgress(progress, accountNamespace = feed.profileId)
            }
        allItems.filter { it.parentSeries != null && it.episode != null }
            .distinctBy { it.media.id }.forEach { item ->
                val parent = item.parentSeries
                val episode = item.episode
                if (parent != null && episode != null) {
                    database.upsertSeriesEpisodes(
                        parent, mapOf(episode.seasonNumber to listOf(episode)),
                        provider.configurationRevision, completeSnapshot = false,
                    )
                }
            }
        val currentMedia = snapshots.associate { it.id to (database.mediaById(it.id) ?: it) }
        val exactRoots = database.withCurrentExactWorkContext(allItems.map {
            val root = it.parentSeries ?: it.media
            currentMedia[root.id] ?: root
        }.distinctBy(MediaEntry::id)).associateBy(MediaEntry::id)
        val progressIds = allItems.flatMap { item ->
            listOfNotNull(item.media.id, (item.sourceOrigin ?: item.progress?.sourceOrigin)?.mediaId)
        }.distinct()
        val progressById = progressIds.associateWith(database::watchProgress)
        val originsById = progressIds.associateWith(database::playbackSourceOrigin)
        // Read only when a NEXT card has no origin; this runs under the account lock and the writer.
        val latestByParent = mutableMapOf<String, WatchProgress?>()
        return feed.sections.map { section ->
            section.copy(
                items = section.items.mapNotNull { item ->
                    if ((item.parentSeries ?: item.media).id in invalidRootIds) return@mapNotNull null
                    val parent = item.parentSeries?.let { currentMedia[it.id] ?: it }
                    val media = currentMedia[item.media.id] ?: item.media
                    val localProgress = progressById[media.id]
                    val remoteOrigin = item.sourceOrigin ?: item.progress?.sourceOrigin
                    val retainedOrigin = retainedContinuationOrigin(item, originsById)
                    val sourceOrigin = when {
                        retainedOrigin == null -> remoteOrigin
                        remoteOrigin == null -> retainedOrigin
                        retainedOrigin.playedAt > remoteOrigin.playedAt ||
                            (retainedOrigin.playedAt == remoteOrigin.playedAt && retainedOrigin.eventId > remoteOrigin.eventId) -> retainedOrigin
                        retainedOrigin.eventId == remoteOrigin.eventId &&
                            retainedOrigin.evidence in setOf(PlaybackOriginEvidence.LOCAL, PlaybackOriginEvidence.RETAINED) -> retainedOrigin
                        else -> remoteOrigin
                    }?.let { chosen ->
                        if (remoteOrigin != null && remoteOrigin.evidence == PlaybackOriginEvidence.REMOTE &&
                            remoteOrigin.eventId == chosen.eventId && remoteOrigin.providerId == chosen.providerId &&
                            remoteOrigin.mediaId == chosen.mediaId) {
                            chosen.copy(available = chosen.available && remoteOrigin.available)
                        } else chosen
                    }
                    if (localProgress?.removed == true) return@mapNotNull null
                    if (section.id == CONTINUATION_SECTION_ID && item.progress != null &&
                        item.continuationType == dev.mohamed.openiptv.domain.FeedContinuationType.CONTINUE &&
                        localProgress == null) return@mapNotNull null
                    if (section.id == CONTINUATION_SECTION_ID &&
                        item.continuationType == dev.mohamed.openiptv.domain.FeedContinuationType.NEXT) {
                        val anchor = remoteOrigin?.mediaId?.let(progressById::get)
                            ?: parent?.let { latestByParent.getOrPut(it.id) { database.latestEpisodeProgress(it) } }
                        val newerAnchor = remoteOrigin == null || (anchor != null &&
                            (anchor.playedAt > remoteOrigin.playedAt ||
                                (anchor.playedAt == remoteOrigin.playedAt && anchor.eventId >= remoteOrigin.eventId)))
                        // Cached/old feed NEXT cannot resurrect a newer removal or start-over.
                        if (newerAnchor && anchor != null && (anchor.removed || !anchor.completed)) return@mapNotNull null
                    }
                    if (localProgress?.completed == true && item.continuationType == dev.mohamed.openiptv.domain.FeedContinuationType.CONTINUE) {
                        return@mapNotNull null
                    }
                    // Only this episode and the next; playback loads the full list once it opens.
                    val queue = if (parent != null && media.type == ContentType.EPISODE) {
                        database.episodeWithNext(media)
                    } else {
                        item.episode?.let(::listOf).orEmpty()
                    }
                    item.copy(
                        media = media,
                        parentSeries = parent,
                        progress = localProgress?.copy(sourceOrigin = originsById[media.id]?.takeIf {
                            it.eventId == localProgress.eventId && it.playedAt == localProgress.playedAt
                        }),
                        sourceOrigin = sourceOrigin,
                        exactWorkRootIds = exactRoots[(parent ?: media).id]?.exactWorkRootIds(),
                        episodeQueue = queue,
                    )
                },
            )
        }
    }

    private suspend fun searchInternal(query: String, providerId: Long?, limit: Int, includeLocked: Boolean): List<MediaEntry> {
        if (query.isBlank() || limit <= 0) return emptyList()
        val providers = database.providers()
        providerId?.let { selectedId ->
            val provider = providers.firstOrNull { it.id == selectedId } ?: return emptyList()
            return searchForProvider(provider, query, limit, includeLocked)
        }
        val enabled = providers.enabledLibraryProviders()
        val providerOrder = enabled.map(ProviderProfile::id)
        val reads = aggregateProviderReads(
            providers = enabled,
            reduceItems = { retained, incoming ->
                retainProviderOrderCandidates(retained, incoming, providerOrder, limit)
            },
        ) { provider ->
            listOf(CatalogRead(provider.id, searchForProvider(provider, query, limit, includeLocked), null))
        }
        // Separate providers have separate relevance orders. Preserve each
        // source's order and use the existing bounded provider allocation.
        return balancedProviderOrderItems(
            reads.flatMap(CatalogRead<MediaEntry>::items).distinctBy(MediaEntry::id),
            providerOrder,
            limit,
        )
    }

    private suspend fun searchForProvider(provider: ProviderProfile, query: String, limit: Int, includeLocked: Boolean): List<MediaEntry> {
        if (!provider.isCatalogServer()) return database.withCurrentExactWorkContext(
            database.searchAll(query, provider.id, limit, includeLocked))
        val authority = captureAccountReadAuthority()
        val remote = withProviderReadTimeout(providerUiReadTimeoutMs) {
            remoteClient(provider).remoteSearch(query, limit, includeLocked = includeLocked, includeStale = false)
        }
        return database.withCurrentExactWorkContext(cacheRemoteMedia(remote, provider.id, provider.configurationRevision, authority = authority)
            .take(limit))
    }

    private suspend fun cacheRemoteMedia(
        entries: List<MediaEntry>,
        providerId: Long,
        configurationRevision: Long,
        hydrateResult: Boolean = true,
        authority: AccountReadAuthority,
    ): List<MediaEntry> {
        val persistenceContext = currentCoroutineContext()
        fun requireAuthority() {
            persistenceContext.ensureActive()
            requireAccountReadAuthority(authority)
        }
        requireAuthority()
        val catalogOwner = database.providerOwnerNamespaceFor(authority.boundary.namespace)
        if (entries.any {
                val owner = it.metadata[CatalogServerProviderClient.METADATA_ACCOUNT_NAMESPACE]
                owner != null && owner != catalogOwner
            }) throw StaleAccountGenerationException()
        database.requireProviderConfigurationRevision(providerId, configurationRevision)
        // Snapshot admission has the same authority guards as the search cache. Never wait for
        // SQLite with the account monitor held; allow episode/checkpoint writers between pages.
        entries.chunked(REMOTE_MEDIA_CACHE_BATCH_SIZE).forEach { batch ->
            val progressChanged = database.upsertMediaSnapshots(batch, configurationRevision,
                expectedPersonalizationNamespace = authority.boundary.namespace,
                requirePublicationAuthority = ::requireAuthority)
            videoTrackObservations.recordTrustedCatalogMediaObservations(batch)
            if (progressChanged) markChanged(RepositoryInvalidation.PERSONALIZATION)
            yield()
        }
        requireAuthority()
        val result = if (hydrateResult) {
            database.withStoredUserState(database.withStoredRootMetadata(entries)).withTrackObservations()
        } else entries
        requireAuthority()
        database.requireProviderConfigurationRevision(providerId, configurationRevision)
        return result
    }

    private suspend fun <T> aggregateProviderReads(
        providers: List<ProviderProfile>,
        reduceItems: (retained: List<T>, incoming: List<T>) -> List<T> = { retained, incoming ->
            retained + incoming
        },
        read: suspend (ProviderProfile) -> List<T>,
    ): List<T> {
        val batch = aggregateProviderReadsConcurrently(
            providers = providers,
            timeoutMs = providerUiReadTimeoutMs,
            budget = providerUiReadBudget,
            reduceItems = reduceItems,
            read = read,
        )
        batch.failureTypes.forEach { failureType ->
            Log.w(TAG, "Provider read failed ($failureType); continuing aggregate view")
        }
        if (batch.failureTypes.isEmpty()) return batch.items
        if (batch.failureTypes.size == providers.size) {
            error("No enabled provider could be reached")
        }
        _warnings.emit(
            RepositoryWarning("Some providers are unavailable; showing results from the providers that responded."),
        )
        return batch.items
    }

    private fun retainBoundedCatalogMediaReads(
        retained: List<CatalogRead<MediaEntry>>,
        incoming: List<CatalogRead<MediaEntry>>,
        filter: LibraryFilter,
        providers: List<ProviderProfile>,
        limit: Int,
    ): List<CatalogRead<MediaEntry>> = if (filter.query.isNotBlank() || filter.sortMode == SortMode.PROVIDER_ORDER) {
        retainProviderOrderCandidates(retained, incoming, providers.map(ProviderProfile::id), limit)
    } else {
        val reads = retained + incoming
        val selectedIds = reads
            .flatMap(CatalogRead<MediaEntry>::items)
            .distinctBy(MediaEntry::id)
            .sortedForFilter(filter, providers)
            .take(limit)
            .mapTo(mutableSetOf(), MediaEntry::id)
        reads.map { read ->
            read.copy(items = read.items.filter { entry -> selectedIds.remove(entry.id) })
        }
    }

    private fun retainProviderOrderCandidates(
        retained: List<CatalogRead<MediaEntry>>,
        incoming: List<CatalogRead<MediaEntry>>,
        providerOrder: List<Long>,
        limit: Int,
    ): List<CatalogRead<MediaEntry>> = buildList {
        addAll(retained)
        incoming.forEach { read ->
            val retainedItemCounts = this
                .groupBy(CatalogRead<MediaEntry>::providerId)
                .mapValues { (_, providerReads) -> providerReads.sumOf { it.items.size } }
            val retainedCount = providerOrderCandidateItemCount(
                retainedItemCountsByProvider = retainedItemCounts,
                incomingProviderId = read.providerId,
                incomingItemCount = read.items.size,
                providerOrder = providerOrder,
                limit = limit,
            )
            add(read.copy(items = read.items.take(retainedCount)))
        }
    }

    private fun providerForMediaId(id: String): ProviderProfile? {
        val providerId = id.substringBefore(':').toLongOrNull() ?: return database.mediaById(id)?.let { database.provider(it.providerId) }
        return database.provider(providerId)
    }

    private suspend fun remoteClient(provider: ProviderProfile): RemoteCatalogProviderClient {
        val configuration = currentProviderConfiguration(provider.id)
            ?: error("Provider is no longer available")
        if (configuration.profile.configurationRevision != provider.configurationRevision) {
            throw ProviderSyncSupersededException()
        }
        return providerFactory.create(configuration.profile, configuration.secrets) as? RemoteCatalogProviderClient
            ?: error("${provider.type.label} does not support server-backed library reads")
    }

    private fun requireCurrentRevision(provider: ProviderProfile) {
        database.requireProviderConfigurationRevision(provider.id, provider.configurationRevision)
    }

    private fun CatalogRead<MediaEntry>.toLibraryMediaRead(): LibraryMediaRead = LibraryMediaRead(
        items = items,
        catalogGenerations = catalogGeneration?.let { mapOf(providerId to it) }.orEmpty(),
    )

    private fun <T> List<CatalogRead<T>>.catalogGenerations(): Map<Long, Long> =
        mapNotNull { read -> read.catalogGeneration?.let { read.providerId to it } }.toMap()

    private fun catalogSnapshotsAgree(
        categoryGenerations: Map<Long, Long>,
        mediaGenerations: Map<Long, Long>,
    ): Boolean = categoryGenerations.keys.intersect(mediaGenerations.keys).all { providerId ->
        categoryGenerations[providerId] == mediaGenerations[providerId]
    }

    private suspend fun cacheAcceptedCatalogMedia(entries: List<MediaEntry>, authority: AccountReadAuthority): List<MediaEntry> {
        if (entries.isEmpty()) return entries
        val providers = database.providers().associateBy(ProviderProfile::id)
        val acceptedById = entries.groupBy(MediaEntry::providerId).flatMap { (providerId, providerEntries) ->
            val provider = providers[providerId]
            if (provider?.isCatalogServer() == true) {
                cacheRemoteMedia(providerEntries, providerId, provider.configurationRevision, authority = authority)
            } else {
                providerEntries
            }
        }.associateBy(MediaEntry::id)
        return entries.map { acceptedById[it.id] ?: it }
    }

    // This device's latest look at a live channel overrides an older catalog off-air mark.
    private fun MediaEntry.withTrackObservations(): MediaEntry =
        dev.mohamed.openiptv.playback.LiveOffAirMarks.shared.overlay(
            videoTrackObservations.overlay(subtitleTrackObservations.overlay(this)),
        )

    private fun List<MediaEntry>.withTrackObservations(): List<MediaEntry> = map { it.withTrackObservations() }

    private fun PersonalizedFeed.withTrackObservations(): PersonalizedFeed = copy(
        sections = sections.map { section ->
            section.copy(
                items = section.items.map { item ->
                    item.copy(
                        media = item.media.withTrackObservations(),
                        parentSeries = item.parentSeries?.withTrackObservations(),
                    )
                },
            )
        },
    )

    private suspend fun List<ProviderProfile>.canonicalLibraryTargetProvider(
        filter: LibraryFilter,
    ): ProviderProfile? = when {
        filter.providerId != null -> firstOrNull { it.id == filter.providerId }
        filter.categoryProviderId != null -> firstOrNull { it.id == filter.categoryProviderId }
        else -> {
            val enabled = enabledLibraryProviders()
            if (enabled.size < 2) {
                enabled.singleOrNull()
            } else {
                val aliases = catalogProviderAliases(enabled)
                enabled.filter { provider -> aliases[provider.id] == provider.id }.singleOrNull()
            }
        }
    }

    private fun ProviderProfile?.canPageRemotely(type: ContentType, filter: LibraryFilter): Boolean =
        this?.isCatalogServer() == true &&
            type != ContentType.EPISODE &&
            !filter.favoritesOnly &&
            (filter.sortMode != SortMode.RECENTLY_WATCHED || filter.query.isNotBlank())

    fun cancelRequests(scope: ProviderRequestScope) = providerFactory.cancelRequests(scope)

    fun releaseScope(scope: ProviderRequestScope) = providerFactory.releaseScope(scope)

    private fun syncLockFor(providerId: Long): Mutex = synchronized(syncLocksGuard) {
        syncLocks.getOrPut(providerId) { Mutex() }
    }

    private fun accountSyncLockFor(scope: PersonalizationScope): Mutex = synchronized(accountSyncLocksGuard) {
        accountSyncLocks.getOrPut(scope) { Mutex() }
    }

    private fun ProviderProfile.isCatalogServer(): Boolean = type == ProviderType.CATALOG_SERVER

    private fun FeedItem.personalizationScope(): PersonalizationScope {
        val providerId = media.providerId
        require(database.provider(providerId)?.isCatalogServer() == true) {
            "Recommendation interactions require a catalog-server provider"
        }
        require(canonicalWorkId.isNotBlank()) { "Recommendation is missing its canonical work id" }
        val namespace = personalizationNamespace.takeIf { it.isAccountPersonalizationNamespace() }
            ?: activePersonalizationNamespace()
        return PersonalizationScope(providerId, namespace)
    }

    private fun FeedItem.personalizationEvent(
        scope: PersonalizationScope,
        eventId: String,
        type: PersonalizationInteractionType,
        occurredAt: Long,
        context: Map<String, String>,
    ): PersonalizationInteractionEvent = PersonalizationInteractionEvent(
        scope = scope,
        eventId = eventId,
        installationId = personalizationIdentityStore.installationId,
        sessionId = personalizationSession.id,
        canonicalWorkId = canonicalWorkId,
        playableMediaId = media.metadata[CatalogServerProviderClient.METADATA_SERVER_ID]
            ?.takeIf(String::isNotBlank),
        deliveryId = deliveryId.takeIf(String::isNotBlank),
        snapshotId = snapshotId.takeIf(String::isNotBlank),
        algorithmVersion = algorithmVersion.takeIf(String::isNotBlank),
        sectionId = sectionId.takeIf(String::isNotBlank),
        rank = rank,
        type = type,
        occurredAt = occurredAt,
        context = context,
    )

    private fun RecommendationPlaybackOrigin.requireValidPlaybackOrigin() {
        require(isActivePersonalizationNamespace(profileId)) {
            "Recommendation playback crossed the account boundary"
        }
        require(database.provider(providerId)?.isCatalogServer() == true) {
            "Recommendation playback requires a catalog-server provider"
        }
        require((canonicalWorkId.isBlank() && deliveryId.isBlank() && itemId.isBlank()) ||
            (canonicalWorkId.isNotBlank() && deliveryId.isNotBlank() && itemId.isNotBlank())) {
            "Playback contains partial recommendation attribution"
        }
        require(!playableMediaId.isNullOrBlank() || !offerId.isNullOrBlank()) {
            "Recommendation playback is missing its playable target"
        }
    }

    private fun List<MediaEntry>.sortedForFilter(filter: LibraryFilter, providers: List<ProviderProfile>): List<MediaEntry> {
        val providerOrder = providers.mapIndexed { index, provider -> provider.id to index }.toMap()
        return when (filter.sortMode) {
            SortMode.PROVIDER_ORDER -> sortedWith(
                compareBy<MediaEntry> { providerOrder[it.providerId] ?: Int.MAX_VALUE }
                    .thenBy { it.channelNumber ?: Int.MAX_VALUE }
                    .thenBy { it.name.lowercase() },
            )
            SortMode.NAME_ASC -> sortedBy { it.name.lowercase() }
            SortMode.NAME_DESC -> sortedByDescending { it.name.lowercase() }
            SortMode.NEWEST -> sortedWith(compareByDescending<MediaEntry> { it.addedAt ?: 0L }.thenBy { it.name.lowercase() })
            SortMode.RATING -> sortedWith(compareByDescending<MediaEntry> { it.rating ?: 0.0 }.thenBy { it.name.lowercase() })
            SortMode.RECENTLY_WATCHED -> sortedWith(compareByDescending<MediaEntry> { it.lastPlayedAt ?: 0L }.thenBy { it.name.lowercase() })
        }
    }

    private suspend fun remoteProgramsForEntries(provider: ProviderProfile, entries: List<MediaEntry>, fromAt: Long, toAt: Long): Map<String, List<Program>> {
        val liveEntries = entries.filter(MediaEntry::isLive)
        if (liveEntries.isEmpty()) return emptyMap()
        val client = currentProviderClient(provider.id)
        return coroutineScope {
            liveEntries
                .associate { entry ->
                    entry.id to async {
                        try {
                            remoteProgramsForEntry(provider, entry, fromAt, toAt, client)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: ProviderReadTimeoutException) {
                            Log.w(TAG, "Remote EPG fetch timed out; continuing without programme context")
                            emptyList()
                        } catch (error: Exception) {
                            Log.w(TAG, "Remote EPG fetch failed (${error.javaClass.simpleName}); continuing without programme context")
                            emptyList()
                        }
                    }
                }
                .mapValues { (_, deferred) -> deferred.await() }
        }
    }

    /** Bulk now/next, or null when the catalog cannot serve it and per-channel reads must answer. */
    private suspend fun remoteNowNextForEntries(provider: ProviderProfile, entries: List<MediaEntry>): Map<String, List<Program>>? {
        val liveEntries = entries.filter(MediaEntry::isLive)
        if (liveEntries.isEmpty()) return emptyMap()
        val availabilityKey = provider.id to provider.configurationRevision
        if (!nowNextAvailability.available(availabilityKey)) return null
        val boundary = personalizationBoundary.value
        val programs = try {
            var answered = false
            withTimeoutOrNull(providerUiReadTimeoutMs) {
                currentProviderClient(provider.id).nowNextPrograms(liveEntries).also { answered = true }
            }.also { if (!answered) throw ProviderReadTimeoutException() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Bulk now/next unavailable (${error.javaClass.simpleName}); reading channels one by one")
            nowNextAvailability.recordFailure(availabilityKey, error)
            return null
        } ?: return null
        nowNextAvailability.recordSuccess(availabilityKey)
        database.requireProviderConfigurationRevision(provider.id, provider.configurationRevision)
        synchronized(personalizationAccountLock) { requirePersonalizationBoundaryLocked(boundary) }
        return programs
    }

    private suspend fun remoteProgramsForEntry(
        provider: ProviderProfile,
        entry: MediaEntry,
        fromAt: Long,
        toAt: Long,
        client: ProviderClient? = null,
    ): List<Program> {
        val sharedWindow = coalescedGuideWindow(fromAt, toAt)
        val boundary = personalizationBoundary.value
        val key = GuideRequestKey(
            providerId = provider.id,
            configurationRevision = provider.configurationRevision,
            mediaId = entry.id,
            window = sharedWindow,
            accountBoundary = boundary,
        )
        return guideRequests.load(key) {
            val programs = withTimeoutOrNull(providerUiReadTimeoutMs) {
                withRemoteProgramPermit(remoteProgramSemaphore) {
                    (client ?: currentProviderClient(provider.id))
                        .programs(entry, sharedWindow.fromAt, sharedWindow.toAt)
                        .orEmpty()
                }
            } ?: throw ProviderReadTimeoutException()
            database.requireProviderConfigurationRevision(provider.id, provider.configurationRevision)
            synchronized(personalizationAccountLock) { requirePersonalizationBoundaryLocked(boundary) }
            programs
        }
            .also { synchronized(personalizationAccountLock) { requirePersonalizationBoundaryLocked(boundary) } }
            .filter { program -> program.endAt > fromAt && program.startAt < toAt }
    }

    private fun ProviderProfile.supportsRemotePrograms(): Boolean = type == ProviderType.CATALOG_SERVER
    private fun MediaEntry.programChannelId(): String = epgChannelId.ifBlank { remoteId }

    private fun List<Program>.currentAndNext(now: Long = System.currentTimeMillis()): List<Program> =
        asSequence()
            .filter { it.endAt > now }
            .sortedWith(compareBy<Program> { it.startAt }.thenBy { it.endAt })
            .take(2)
            .toList()

    private fun List<Program>.mergeProgramFallback(fallback: List<Program>): List<Program> {
        if (isEmpty()) return fallback
        if (fallback.isEmpty()) return this
        return (this + fallback)
            .distinctBy { "${it.channelId}:${it.startAt}:${it.endAt}:${it.title}" }
            .sortedWith(compareBy<Program> { it.startAt }.thenBy { it.endAt })
    }

    private fun scheduleRecordingInternal(recording: Recording): Long {
        val owned = recording.copy(accountNamespace = activeRecordingNamespace())
        val id = database.saveRecording(owned, owned.accountNamespace)
        enqueueRecordingWork(owned.copy(id = id), ExistingWorkPolicy.REPLACE)
        markChanged(RepositoryInvalidation.RECORDINGS)
        return id
    }

    private fun enqueueRecordingWork(recording: Recording, policy: ExistingWorkPolicy) {
        val delay = if (recording.status == RecordingStatus.SCHEDULED) {
            max(0L, recording.startAt - System.currentTimeMillis())
        } else {
            0L
        }
        val needsNetwork = recording.status == RecordingStatus.SCHEDULED ||
            recording.status == RecordingStatus.RECORDING
        val request = OneTimeWorkRequestBuilder<RecordingWorker>()
            .setInputData(Data.Builder()
                .putLong(RecordingWorker.KEY_RECORDING_ID, recording.id)
                .putString(RecordingWorker.KEY_ACCOUNT_NAMESPACE, recording.accountNamespace)
                .build())
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (needsNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RECORDING_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(RecordingWorker.TAG)
            .build()
        workManager.enqueueUniqueWork(RecordingWorker.workName(recording.id), policy, request)
    }

    private fun refreshProviders() { _providers.value = database.providers() }

    private fun String.identityUrl(): String = trim().trimEnd('/')

    private fun markChanged(vararg changes: RepositoryInvalidation) {
        invalidations.mark(*changes)
    }

    companion object {
        private const val TAG = "OpenIPTV/Sync"
        /** Lets the new viewer's first screen load before the replay competes for the database. */
        private const val DEFERRED_PROGRESS_RECONCILE_DELAY_MS = 4_000L
        private const val DEFERRED_PROGRESS_RECONCILE_PAUSE_MS = 40L
        private const val DEFERRED_RECONCILE_PENDING_KEY = "deferred_progress_reconcile_pending"
        private const val SYNC_BACKOFF_SECONDS = 30L
        private const val PROGRESS_BACKOFF_SECONDS = 15L
        private const val PERSONALIZATION_BACKOFF_SECONDS = 30L
        private const val MAX_PERSONALIZATION_BATCHES_PER_RUN = 10
        private const val MAX_ACCOUNT_SYNC_BATCHES_PER_RUN = 10
        private const val ACCOUNT_SYNC_ITEMS_PER_KIND = 20
        private const val ACCOUNT_PULL_PLAYBACK_POLL_MS = 5_000L
        private const val ACCOUNT_PROGRESS_PAGE_SIZE = 500
        private const val MAX_ACCOUNT_PROGRESS_PAGES_PER_RUN = 100
        private const val ACCOUNT_HIDDEN_CHANNEL_PAGE_SIZE = 500
        private const val MAX_ACCOUNT_HIDDEN_CHANNEL_PAGES_PER_RUN = 100
        private val SUBTITLE_ENDPOINT_REPROBE_DELAY_MS = TimeUnit.HOURS.toMillis(24)
        private const val PROGRESS_REMOTE_COALESCE_SECONDS = 30L
        private const val RECORDING_BACKOFF_SECONDS = 60L
        internal const val PROVIDER_UI_READ_TIMEOUT_MS = 25_000L
        private const val MAX_CONCURRENT_PROVIDER_UI_READS = 4
        private const val SEARCH_FIRST_PAGE_SIZE = 50
        private const val SEARCH_NEXT_PAGE_SIZE = 250
        private const val SEARCH_CACHE_BATCH_SIZE = 4
        private const val REMOTE_MEDIA_CACHE_BATCH_SIZE = 32
        private const val MAX_PENDING_SEARCH_MEDIA = 4_800
        private const val MAX_RECENT_SEARCH_MEDIA = 1_200
        private const val RECENT_SEARCH_MEDIA_TTL_MS = 10 * 60 * 1_000L
        private const val SEARCH_MAX_SCANNED_CANDIDATES = 1_200
        private val SEARCH_DECORATION_TITLE = Regex("^#{3,}.*#{3,}$")
        private val providerUiReadBudget = ProviderReadConcurrencyBudget(MAX_CONCURRENT_PROVIDER_UI_READS)
        private const val GUIDE_REQUEST_SUCCESS_TTL_MS = 15_000L
        private const val GUIDE_REQUEST_ORPHAN_GRACE_MS = 350L
        private const val MAX_GUIDE_REQUEST_CACHE_ENTRIES = 128
        private const val CURRENT_PROGRAM_LOOKAHEAD_MS = 12 * 3_600_000L
        private val remoteProgramSemaphore = Semaphore(4)
        private val recommendationNetworkPermits = Semaphore(4)
        internal const val REMOTE_CURRENT_PROGRAM_LIMIT = 24
        private const val CURRENT_PROGRAM_LOOKBACK_MS = 6 * 3_600_000L
        private const val MAX_LIBRARY_SNAPSHOT_RESTARTS = 1
        private const val PERSONALIZED_FEED_REMOTE_BUDGET_MS = 12_000L
        private const val MAX_REMOTE_FEED_SECTION_LIMIT = 50
        private const val MAX_FOOTBALL_FIXTURES = 5_000
        private const val MAX_SPORTS_EVENTS = 80
        fun syncWorkName(providerId: Long) = "provider-sync-$providerId"
        fun periodicWorkName(providerId: Long) = "provider-periodic-sync-$providerId"
    }
}

/** The next target's older checkpoint must not hide its show's newer actual source witness. */
internal fun retainedContinuationOrigin(
    item: FeedItem,
    originsById: Map<String, PlaybackSourceOrigin?>,
): PlaybackSourceOrigin? = listOfNotNull(
    originsById[item.media.id],
    item.sourceOrigin?.mediaId?.let(originsById::get),
    item.progress?.sourceOrigin?.mediaId?.let(originsById::get),
).maxWithOrNull(compareBy<PlaybackSourceOrigin> { it.playedAt }.thenBy { it.eventId }.thenBy { it.evidence.ordinal })

/**
 * Combines bounded provider feeds without allowing one provider, row, or duplicate offer to spend
 * another provider's display budget. Continue Watching is globally recent and always claims a work
 * before discovery rows, while discovery preserves each provider's server-ranked order and limit.
 * A merged discovery row can contain up to limit items per provider: its composite cursor advances
 * every fetched provider page, so applying another global limit would permanently skip overflow.
 */
internal fun mergePersonalizedFeeds(
    local: PersonalizedFeed,
    remoteFeeds: List<PersonalizedFeed>,
    limit: Int,
    providerId: Long? = null,
    includeLocked: Boolean = true,
    excludedRecommendationMediaIds: Set<String> = emptySet(),
    preferAuthoritativeRecommendations: Boolean = false,
): PersonalizedFeed {
    val safeLimit = limit.coerceAtLeast(0)
    val eligible: (FeedItem) -> Boolean = { item ->
        (providerId == null || item.media.providerId == providerId) &&
            !item.media.hidden &&
            !item.media.userHidden &&
            item.parentSeries?.hidden != true &&
            item.parentSeries?.userHidden != true &&
            (includeLocked || !(item.media.locked || item.parentSeries?.locked == true))
    }
    val remoteSections = remoteFeeds.flatMap(PersonalizedFeed::sections)
    val localById = local.sections.groupBy(FeedSection::id)
    val remoteById = remoteSections.groupBy(FeedSection::id)
    val discoveredSectionIds = (
        remoteSections.map(FeedSection::id) + local.sections.map(FeedSection::id)
        ).distinct()
    val sectionIds = buildList {
        if (CONTINUATION_SECTION_ID in discoveredSectionIds) add(CONTINUATION_SECTION_ID)
        discoveredSectionIds.filterTo(this) { it != CONTINUATION_SECTION_ID }
    }
    val primaryDisplayedIdentityKeys = mutableSetOf<String>()
    // TV needs original ranked items before aggregate copies can claim their identities.
    // Default callers retain the legacy claim order; output row order is unchanged for both.
    val claimOrder = if (preferAuthoritativeRecommendations) {
        sectionIds.sortedBy { it == "personalized" }
    } else sectionIds
    val sections = claimOrder.mapNotNull { id ->
        val matchingRemote = remoteById[id].orEmpty()
        val matchingLocal = localById[id].orEmpty()
        val matchingSections = matchingRemote + matchingLocal
        val displayedIdentityKeys = if (matchingSections.any { section -> section.semantic != null }) {
            mutableSetOf()
        } else {
            primaryDisplayedIdentityKeys
        }
        fun claim(item: FeedItem): Boolean {
            val keys = item.personalizedFeedIdentityKeys()
            if (keys.any(displayedIdentityKeys::contains)) return false
            displayedIdentityKeys += keys
            return true
        }
        val title = matchingSections
            .firstNotNullOfOrNull { section -> section.title.takeIf(String::isNotBlank) }
            .orEmpty()
        val remoteItems = matchingRemote.flatMap(FeedSection::items).filter(eligible)
        val localItems = matchingLocal.flatMap(FeedSection::items).filter(eligible)
        val ordered = if (id == CONTINUATION_SECTION_ID) {
            selectContinuationItems(remoteItems + localItems, safeLimit)
        } else {
            remoteItems.fairlyInterleavedRecommendations(remoteItems.size)
        }
        val displayedCounts = mutableMapOf<Long, Int>()
        val items = ordered.asSequence()
            .filter { item ->
                id == CONTINUATION_SECTION_ID ||
                    (item.media.id !in excludedRecommendationMediaIds &&
                        item.parentSeries?.id !in excludedRecommendationMediaIds)
            }
            .filter { item ->
                // Continue Watching has one global recency budget. Discovery keeps each provider's
                // fetched page, including providers whose final page has no continuation cursor.
                val budget = if (id == CONTINUATION_SECTION_ID) 0L else item.media.providerId
                val count = displayedCounts[budget] ?: 0
                if (count >= safeLimit) {
                    false
                } else if (id == CONTINUATION_SECTION_ID) {
                    // The exact-work selector already chose the actual offer. Opaque backend
                    // ids/provider roots cannot independently claim another version of it.
                    displayedIdentityKeys += item.personalizedFeedIdentityKeys()
                    displayedCounts[budget] = count + 1
                    true
                } else if (claim(item)) {
                    displayedCounts[budget] = count + 1
                    true
                } else false
            }
            .toList()
        FeedSection(
            id = id,
            title = title,
            items = items,
            nextCursor = mergeRecommendationCursors(matchingRemote.mapNotNull(FeedSection::nextCursor)),
            semantic = matchingSections.firstNotNullOfOrNull(FeedSection::semantic),
        ).takeIf { items.isNotEmpty() || matchingRemote.isNotEmpty() }
    }.let { sections ->
        if (preferAuthoritativeRecommendations) sections.sortedBy { sectionIds.indexOf(it.id) } else sections
    }
    // A top-level snapshot id is meaningful only inside one provider boundary. Every card retains
    // its own id/version when multiple provider feeds are combined.
    val singleProviderFeed = remoteFeeds.singleOrNull()
    return PersonalizedFeed(
        generatedAt = remoteFeeds.maxOfOrNull(PersonalizedFeed::generatedAt) ?: local.generatedAt,
        sections = sections,
        profileId = remoteFeeds.map(PersonalizedFeed::profileId).distinct().singleOrNull()
            ?: local.profileId,
        snapshotId = singleProviderFeed?.snapshotId.orEmpty(),
        feedRevision = singleProviderFeed?.feedRevision.orEmpty(),
        algorithmVersion = singleProviderFeed?.algorithmVersion.orEmpty(),
        expiresAt = remoteFeeds.mapNotNull(PersonalizedFeed::expiresAt).minOrNull(),
        stale = remoteFeeds.any(PersonalizedFeed::stale) || (remoteFeeds.isEmpty() && local.stale),
        refreshFailed = remoteFeeds.any(PersonalizedFeed::refreshFailed),
    )
}

private fun FeedItem.personalizedFeedIdentityKeys(): List<String> = buildList(2) {
    canonicalWorkId.takeIf(String::isNotBlank)?.let { add("work:$it") }
    add("media:${parentSeries?.id ?: media.id}")
}

internal fun List<FeedItem>.fairlyInterleavedRecommendations(limit: Int): List<FeedItem> {
    if (limit <= 0 || isEmpty()) return emptyList()
    val queues = groupBy { item -> item.media.providerId }
        .values
        .map(::ArrayDeque)
    return buildList(minOf(limit, size)) {
        while (size < limit && queues.any(ArrayDeque<FeedItem>::isNotEmpty)) {
            queues.forEach { queue ->
                if (size < limit) queue.removeFirstOrNull()?.let(::add)
            }
        }
    }
}

internal fun providerSyncFailureMessage(error: Throwable): String =
    HttpClient.redact(error.message ?: error.javaClass.simpleName)

internal const val RESUME_CONTEXT_REWIND_MS = 10_000L

internal fun contextualResumePositionMs(positionMs: Long): Long =
    (positionMs.coerceAtLeast(0L) - RESUME_CONTEXT_REWIND_MS).coerceAtLeast(0L)

internal fun playbackStartPosition(entry: MediaEntry, program: Program?): Long =
    if (program == null) contextualResumePositionMs(entry.resumePositionMs) else 0L

internal fun playbackAllowsDurableProgress(program: Program?): Boolean = program == null

/** This programme's archive opened at [startAt], a later moment inside it; otherwise from its own start. */
internal fun Program.withArchiveStart(startAt: Long?): Program =
    startAt?.takeIf { it > this.startAt && it < endAt }?.let { copy(startAt = it) } ?: this

internal fun scheduledRecordingPlaybackIntent(
    hasCatchup: Boolean,
    programStartAt: Long,
    nowMillis: Long,
): RecordingPlaybackIntent = if (hasCatchup && programStartAt <= nowMillis) {
    RecordingPlaybackIntent.PROGRAM_CATCHUP
} else {
    RecordingPlaybackIntent.LIVE
}

internal fun scheduledRecordingProgramSnapshot(
    archiveSupported: Boolean,
    program: Program,
): Program? = program.takeIf { archiveSupported }

internal fun requireSchedulableRecordingProgram(
    archiveSupported: Boolean,
    programEndAt: Long,
    nowMillis: Long,
) {
    if (programEndAt <= nowMillis && !archiveSupported) {
        throw ProviderException(
            "This provider cannot record a programme that has already ended. Choose a current or future programme instead.",
        )
    }
}

internal data class ScheduledRecordingWindow(val startAt: Long, val endAt: Long)

internal fun scheduledRecordingWindow(
    intent: RecordingPlaybackIntent,
    program: Program,
    nowMillis: Long,
): ScheduledRecordingWindow = if (intent == RecordingPlaybackIntent.PROGRAM_CATCHUP) {
    val duration = (program.endAt - program.startAt).coerceIn(60_000L, MAX_RECORDING_WINDOW_MS)
    ScheduledRecordingWindow(nowMillis, nowMillis + duration)
} else {
    ScheduledRecordingWindow(program.startAt, program.endAt)
}

/**
 * Resolve immediately before an attempt starts. New recording rows intentionally contain no
 * resolved URI or authentication headers: providers are free to rotate signed playback tokens
 * between enqueue, execution, and WorkManager retries.
 */
internal suspend fun resolveRecordingPlaybackFresh(
    recording: Recording,
    resolve: suspend (mediaId: String, program: Program?) -> PlaybackSpec,
): PlaybackSpec = when (recording.playbackIntent) {
    RecordingPlaybackIntent.LEGACY_SOURCE -> PlaybackSpec(
        mediaId = recording.mediaId,
        title = recording.title,
        uri = recording.sourceUri.ifBlank { error("Legacy recording source is unavailable") },
        headers = recording.headers,
        isLive = true,
    )
    RecordingPlaybackIntent.LIVE -> resolve(recording.mediaId, null)
    RecordingPlaybackIntent.PROGRAM_CATCHUP -> resolve(
        recording.mediaId,
        checkNotNull(recording.program) { "Recording programme snapshot is unavailable" },
    )
}

private const val MAX_RECORDING_WINDOW_MS = 24 * 60 * 60_000L

/** Playback started during an account pull; the pull stays due and runs after playback. */
private class AccountPullOvertakenByPlaybackException : Exception()

internal fun accountProgressDigestKey(scope: PersonalizationScope): String = "${scope.providerId}|${scope.profileId}"

/**
 * A fingerprint of everything an account progress import reads: the local basis (see
 * [IptvDatabase.accountProgressImportBasis]) and every remote item in order. Items are data
 * classes, so equal snapshots print equally; any difference, even a harmless one, only costs a
 * full import.
 */
internal fun accountProgressSnapshotDigest(basis: String, pages: List<AccountProgressPage>): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    digest.update("v1|$basis".toByteArray(Charsets.UTF_8))
    pages.forEach { page ->
        page.items.forEach { item ->
            digest.update(0x0A)
            digest.update(item.toString().toByteArray(Charsets.UTF_8))
        }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
}

/**
 * A pass at least daily compares every row with local state (remoteProgressNotYetApplied), which
 * bounds anything the digest's basis does not capture.
 */
internal const val ACCOUNT_PROGRESS_FULL_IMPORT_MAX_AGE_MS = 24L * 3_600_000L

/** Whether [stored] ("digest@savedAtMs") records [digest] imported in full recently enough. */
internal fun accountProgressImportCurrent(stored: String?, digest: String, now: Long = System.currentTimeMillis()): Boolean {
    val savedDigest = stored?.substringBefore('@') ?: return false
    val savedAt = stored.substringAfter('@', "").toLongOrNull() ?: return false
    return savedDigest == digest && now - savedAt in 0 until ACCOUNT_PROGRESS_FULL_IMPORT_MAX_AGE_MS
}

/**
 * The local rows a favorites response names, when its media covers every favorite id. A catalog
 * server's local id derives from its (type, remote id), so each server id has exactly this row.
 */
internal fun favoriteCandidateMediaIds(snapshot: AccountFavoriteSnapshot): Set<String>? {
    val covered = snapshot.media.mapNotNullTo(hashSetOf()) { it.metadata[CatalogServerProviderClient.METADATA_SERVER_ID] }
    return if (covered.containsAll(snapshot.serverMediaIds)) snapshot.media.mapTo(linkedSetOf(), MediaEntry::id) else null
}
