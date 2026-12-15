package dev.mohamed.openiptv.domain

import dev.mohamed.openiptv.subtitle.SubtitleMediaIdentity

enum class ProviderType(val label: String) {
    XTREAM("Xtream Codes"),
    M3U("M3U / M3U8"),
    STALKER("Stalker / MAG"),
    JELLYFIN("Jellyfin"),
    CATALOG_SERVER("OpenIPTV server"),
}

enum class ContentType { LIVE, MOVIE, SERIES, EPISODE }

internal const val SEARCH_CATEGORY_NAMES_METADATA = "search:category_names"

enum class SortMode(val label: String) {
    PROVIDER_ORDER("Provider order"),
    NAME_ASC("A–Z"),
    NAME_DESC("Z–A"),
    NEWEST("Recently added"),
    RATING("Top rated"),
    RECENTLY_WATCHED("Recently watched"),
}

data class ProviderProfile(
    val id: Long = 0,
    val configurationRevision: Long = 0,
    val ownerNamespace: String = "legacy-v1",
    val name: String,
    val type: ProviderType,
    val serverUrl: String = "",
    val playlistUrl: String = "",
    val epgUrl: String = "",
    val userAgent: String = DEFAULT_USER_AGENT,
    val macAddress: String = "",
    val enabled: Boolean = true,
    val syncIntervalHours: Int = 6,
    val lastSyncAt: Long? = null,
    val lastSyncError: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    companion object { const val DEFAULT_USER_AGENT = "OpenIPTV/0.1 Android" }
}

data class ProviderSecrets(
    val username: String = "",
    val password: String = "",
    val accessToken: String = "",
    val userId: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
)

data class ProviderValidation(
    val valid: Boolean,
    val message: String,
    val accountSummary: String = "",
    /** Streams the provider account may play at once, when the provider reports it. */
    val maxConnections: Int? = null,
)

/** A reported simultaneous-stream limit; zero or negative means the provider did not say. */
internal fun Int?.knownConnectionLimit(): Int? = this?.takeIf { it > 0 }

data class Category(
    val id: Long = 0,
    val providerId: Long,
    val remoteId: String,
    val name: String,
    val type: ContentType,
    val sortOrder: Int = 0,
    val hidden: Boolean = false,
    val locked: Boolean = false,
    /** Optional server-curated parent used to project related channel categories into one shelf. */
    val groupId: String = "",
    val groupName: String = "",
    val groupSortOrder: Int? = null,
    /** Opaque provider taxonomy. This is not a standardized language or country code. */
    val prefix: String = "",
    /** Display-ready category text; [name] remains the raw identity/debug value. */
    val description: String = name.trim(),
    /** True for an additive server-owned facet; media still retains its provider category. */
    val synthetic: Boolean = false,
) {
    val displayLabel: String
        get() = description.trim().ifBlank { name.trim() }.ifBlank { "Untitled category" }
}

data class FootballFixtureChannel(
    /** Stable media id from the catalog server, retained for rollout/debug identity only. */
    val serverMediaId: String = "",
    /** Provider-native LIVE id used to build [localMediaId]. */
    val remoteId: String = "",
    /** Local provider-namespaced id accepted by the playback path. */
    val localMediaId: String,
    val name: String = "",
    /** Opaque backend provenance retained for forward compatibility. */
    val matchSource: String = "",
    val logoUrl: String = "",
) {
    val displayName: String get() = name.trim().ifBlank { "Watch channel" }
}

enum class FootballMatchStatus {
    UNKNOWN, SCHEDULED, LIVE, HALF_TIME, EXTRA_TIME, PENALTIES,
    FINISHED, POSTPONED, CANCELLED, SUSPENDED, ABANDONED;

    val inProgress: Boolean get() = this == LIVE || this == HALF_TIME || this == EXTRA_TIME || this == PENALTIES
    val concluded: Boolean get() = this == FINISHED || this == POSTPONED || this == CANCELLED || this == ABANDONED
}

data class FootballFixture(
    val id: String,
    val providerId: Long,
    val leagueId: String = "",
    val league: String,
    val kickoffAt: Long,
    val homeTeam: String,
    val awayTeam: String,
    /** Publisher/source label; this is not assumed to be a watchable channel. */
    val broadcaster: String,
    /** Every server-correlated watchable LIVE channel; an empty list remains a visible fixture. */
    val channels: List<FootballFixtureChannel> = emptyList(),
    val status: FootballMatchStatus = FootballMatchStatus.UNKNOWN,
    val homeScore: Int? = null,
    val awayScore: Int? = null,
    val matchClock: String = "",
    val statusUpdatedAt: Long? = null,
) {
    val matchTitle: String get() = "$homeTeam vs $awayTeam"
}

/**
 * A live or upcoming sports broadcast from the catalog's sports guide, with the channels that
 * carry it, best first. Times are epoch milliseconds.
 */
data class SportsEvent(
    val id: String,
    val providerId: Long,
    val title: String,
    val subtitle: String = "",
    val competition: String = "",
    val sport: String = "sports",
    val startAt: Long,
    val endAt: Long,
    /** The server's view when it answered; the client re-derives it from the clock. */
    val liveWhenRead: Boolean = false,
    val importance: Int = 0,
    val major: Boolean = false,
    val fixtureId: String = "",
    val homeTeam: String = "",
    val awayTeam: String = "",
    val homeScore: Int? = null,
    val awayScore: Int? = null,
    val matchClock: String = "",
    val channels: List<FootballFixtureChannel> = emptyList(),
) {
    fun isLiveAt(now: Long): Boolean = now in startAt until endAt || (liveWhenRead && now < endAt && now >= startAt - 60_000L)
    fun hasEndedAt(now: Long): Boolean = now >= endAt
}

data class MediaEntry(
    val id: String,
    val providerId: Long,
    val remoteId: String,
    val type: ContentType,
    val categoryRemoteId: String = "",
    val name: String,
    val streamUrl: String = "",
    val logoUrl: String = "",
    val backdropUrl: String = "",
    val plot: String = "",
    val cast: String = "",
    val director: String = "",
    val genre: String = "",
    val releaseDate: String = "",
    val year: Int? = null,
    val rating: Double? = null,
    val durationMs: Long? = null,
    val addedAt: Long? = null,
    val containerExtension: String = "",
    val epgChannelId: String = "",
    val channelNumber: Int? = null,
    val hasCatchup: Boolean = false,
    val catchupSource: String = "",
    val catchupDays: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val metadata: Map<String, String> = emptyMap(),
    val favorite: Boolean = false,
    /** Account/local preference layered over the provider-owned [hidden] catalog flag. */
    val userHidden: Boolean = false,
    val hidden: Boolean = false,
    val locked: Boolean = false,
    val resumePositionMs: Long = 0,
    val lastPlayedAt: Long? = null,
    /** Selected video-track dimensions positively observed by Media3, never provider-declared. */
    val observedVideoWidth: Int? = null,
    val observedVideoHeight: Int? = null,
    val videoTrackObservedAt: Long? = null,
    val videoTrackVerificationScope: String = "",
) {
    val isLive: Boolean get() = type == ContentType.LIVE
}

/**
 * Whether [program] has started inside this live channel's catch-up archive window at [now].
 * Once a programme has ended, a catalog [Program.hasArchive] of false withdraws the offer: the
 * catalog reads the provider's own per-programme archive flags.
 */
fun MediaEntry.archiveCovers(program: Program, now: Long = System.currentTimeMillis()): Boolean =
    isLive && hasCatchup && catchupDays > 0 && program.startAt < now &&
        program.startAt >= now - catchupDays * 86_400_000L &&
        (program.endAt > now || program.hasArchive != false)

data class Program(
    val id: String,
    val providerId: Long,
    val channelId: String,
    val title: String,
    val description: String = "",
    val startAt: Long,
    val endAt: Long,
    val iconUrl: String = "",
    val category: String = "",
    val episodeNumber: String = "",
    val rating: String = "",
    /** The catalog's per-programme archive flag; null when the source does not say. */
    val hasArchive: Boolean? = null,
) {
    fun isNow(now: Long = System.currentTimeMillis()): Boolean = now in startAt until endAt
    fun progress(now: Long = System.currentTimeMillis()): Float {
        val duration = (endAt - startAt).coerceAtLeast(1L)
        return ((now - startAt).toFloat() / duration).coerceIn(0f, 1f)
    }
}

data class Episode(
    val id: String,
    val providerId: Long,
    val seriesRemoteId: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val name: String,
    val streamUrl: String,
    val containerExtension: String = "",
    val plot: String = "",
    val imageUrl: String = "",
    val durationMs: Long? = null,
    val rating: Double? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Provider-normalized playback regions. Android never interprets vendor-specific ids. */
    val segments: List<MediaSegment> = emptyList(),
    /** Provider-specific, non-secret identity metadata needed after an episode is materialized. */
    val metadata: Map<String, String> = emptyMap(),
    /** Durable device/server progress merged after the provider episode snapshot is cached. */
    val resumePositionMs: Long = 0,
    val lastPlayedAt: Long? = null,
    /** Full progress preserves completed episodes whose resumable position is intentionally zero. */
    val watchProgress: WatchProgress? = null,
    /** Selected video-track dimensions positively observed by Media3, never provider-declared. */
    val observedVideoWidth: Int? = null,
    val observedVideoHeight: Int? = null,
    val videoTrackObservedAt: Long? = null,
    val videoTrackVerificationScope: String = "",
    /** Current parent proof from the same catalog response, before accepting playable URLs. */
    val currentSeriesRoot: MediaEntry? = null,
)

enum class MediaSegmentType {
    INTRO,
    RECAP,
    OUTRO,
    CREDITS,
    PREVIEW,
    COMMERCIAL,
}

data class MediaSegment(
    val type: MediaSegmentType,
    val startMs: Long,
    val endMs: Long,
    val source: String = "",
    val confidence: Double? = null,
)

enum class FeedContinuationType { CONTINUE, NEXT, START, REWATCH }

enum class RecommendationReasonCode {
    BECAUSE_YOU_WATCHED,
    BECAUSE_GENRE,
    SHARED_CAST,
    TOP_IN_GENRE,
    NEW_FOR_YOU,
    HIDDEN_GEM,
    EXPLORE,
    EDITORIAL,
    DIVERSE_POPULAR,
}

enum class RecommendationAction {
    PLAY,
    DETAILS,
    MORE_LIKE_THIS,
    NOT_INTERESTED,
    ALREADY_WATCHED,
}

/** Proof of the selected offer; projected progress alone does not prove playback there. */
enum class PlaybackOriginEvidence { INFERRED, REMOTE, RETAINED, LOCAL }

data class PlaybackSourceOrigin(
    val mediaId: String,
    val parentSeriesMediaId: String? = null,
    val providerId: Long,
    val eventId: String,
    val playedAt: Long,
    val available: Boolean = true,
    val evidence: PlaybackOriginEvidence = PlaybackOriginEvidence.REMOTE,
)

data class WatchProgress(
    /** Local, provider-namespaced media id. */
    val mediaId: String,
    val positionMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val playedAt: Long,
    /** Stable idempotency/tie-break key when supplied by the progress service. */
    val eventId: String = "",
    /** A server tombstone suppresses the item without pretending it was completed. */
    val removed: Boolean = false,
    val sourceOrigin: PlaybackSourceOrigin? = null,
    /** Verified current catalog root identity; transient input, persisted in root metadata. */
    val exactWorkRoot: MediaEntry? = null,
    /** Current target parent, distinct from the offer named by the immutable playback origin. */
    val exactWorkRootId: String? = exactWorkRoot?.id,
    /** Transient, non-playable target facts supplied by a canonical catalog checkpoint. */
    val episodeTarget: CanonicalEpisodeTarget? = null,
)

data class FeedItem(
    val id: String,
    val continuationType: FeedContinuationType,
    /** The playable card target: a movie or a materialized episode. */
    val media: MediaEntry,
    val episode: Episode? = null,
    val parentSeries: MediaEntry? = null,
    val progress: WatchProgress? = null,
    val reason: String = "",
    /** Populated when episode ordering is available; always contains [episode] as a fallback. */
    val episodeQueue: List<Episode> = episode?.let(::listOf).orEmpty(),
    /** Stable identity shared by equivalent provider offers. Empty for legacy continuation items. */
    val canonicalWorkId: String = "",
    val offerId: String = "",
    val deliveryId: String = "",
    val snapshotId: String = "",
    val feedRevision: String = "",
    val algorithmVersion: String = "",
    val sectionId: String = "",
    /** Stable zero-based recommendation-row position supplied by the ranking snapshot. */
    val rowIndex: Int? = null,
    val rank: Int? = null,
    val reasonCode: RecommendationReasonCode? = null,
    val reasonParameters: Map<String, String> = emptyMap(),
    val allowedActions: Set<RecommendationAction> = emptySet(),
    /** Opaque local partition; never a raw account subject or email address. */
    val personalizationNamespace: String = "default",
    /** Latest work activity, independent of an unplayed NEXT episode's progress. */
    val sourceOrigin: PlaybackSourceOrigin? = null,
    /** Complete owned-catalog matching roots, including an explicit singleton when ambiguous. */
    val exactWorkRootIds: Set<String>? = null,
)

/**
 * Credential-free attribution carried only while playback still belongs to a recommendation.
 * Stream URLs and request headers deliberately never enter this object or the interaction outbox.
 */
data class RecommendationPlaybackOrigin(
    val providerId: Long,
    val profileId: String,
    val itemId: String,
    val localMediaId: String,
    val parentSeriesMediaId: String? = null,
    val canonicalWorkId: String,
    val playableMediaId: String? = null,
    val offerId: String? = null,
    val deliveryId: String,
    val snapshotId: String? = null,
    val feedRevision: String? = null,
    val algorithmVersion: String? = null,
    val sectionId: String? = null,
    val rowIndex: Int? = null,
    val rank: Int? = null,
)

data class FeedSection(
    val id: String,
    val title: String,
    val items: List<FeedItem>,
    val nextCursor: String? = null,
    val semantic: FeedSectionSemantic? = null,
)

data class FeedSectionSemantic(
    val dimension: String,
    val value: String,
    val contentType: ContentType,
)

data class PersonalizedFeed(
    val generatedAt: Long,
    val sections: List<FeedSection>,
    val profileId: String = "default",
    val snapshotId: String = "",
    val feedRevision: String = "",
    val algorithmVersion: String = "",
    val expiresAt: Long? = null,
    val stale: Boolean = false,
    /** Transport failure is distinct from a ranking snapshot which has expired. */
    val refreshFailed: Boolean = false,
)

/** Opaque logical state used to undo a feed action with a new conflict timestamp. */
data class WatchProgressRestore(
    val mediaId: String,
    val existed: Boolean,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val completed: Boolean = false,
    val removed: Boolean = false,
    /** Undo may not restore a prior show's state after its provider ids/configuration are reused. */
    val sourceSnapshot: PlaybackProgressSourceSnapshot? = null,
)

data class PlaybackSpec(
    val mediaId: String,
    val title: String,
    val subtitle: String = "",
    val uri: String,
    val artworkUri: String = "",
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val isLive: Boolean = false,
    val favorite: Boolean = false,
    val favoriteSupported: Boolean = false,
    val startPositionMs: Long = 0,
    /** Durable checkpoint before automatic resume pre-roll; never lowered by startup alone. */
    val resumeCheckpointMs: Long = 0,
    val durableProgressAllowed: Boolean = true,
    /** One-off discovery playback must not create favorites, watch history, or recommendations. */
    val isOneOff: Boolean = false,
    /** Non-secret account boundary captured when this playback attempt is opened. */
    val progressAccountNamespace: String = "",
    val progressAccountEpoch: Long = -1L,
    val channelList: List<MediaEntry> = emptyList(),
    val selectedChannelIndex: Int = -1,
    val episodeQueue: List<Episode> = emptyList(),
    val selectedEpisodeIndex: Int = -1,
    /** True only when the episode queue came from a complete series-details snapshot. */
    val episodeQueueComplete: Boolean = false,
    /** The series' Skip filler switch was on when this opened: Next passes over skippable episodes. */
    val skipFillerEpisodes: Boolean = false,
    /** Optional and replaceable metadata; resolving it must never gate media playback. */
    val segments: List<MediaSegment> = emptyList(),
    /** Parent series card to receive episode-scoped runtime capability observations. */
    val parentSeriesMediaId: String? = null,
    /** The provider's name for the parent series of an episode; the player leads with it. */
    val seriesTitle: String = "",
    /** Catalog id that receives selected-track dimensions; episodes target their parent series. */
    val videoObservationServerMediaId: String = "",
    val playbackAttempt: Long = 0,
    val playbackAttemptStartedAt: Long = 0,
    val recommendationOrigin: RecommendationPlaybackOrigin? = null,
    /** Media-targeted engagement for ordinary catalog playback; contains no URLs or credentials. */
    val catalogInteractionOrigin: RecommendationPlaybackOrigin? = null,
    val subtitleIdentity: SubtitleMediaIdentity? = null,
    /** Frozen catalog work/coordinates; a reused provider id cannot relabel late player callbacks. */
    val progressSourceSnapshot: PlaybackProgressSourceSnapshot? = null,
    /** A live channel with a catch-up archive: its current programme can restart from the beginning. */
    val startOverAvailable: Boolean = false,
    /**
     * Set on a live channel reached by zapping: the last channel that played before it. If this
     * channel fails, Back returns there and the remote keeps zapping instead of closing the player.
     */
    val zapReturnChannel: MediaEntry? = null,
    /** SystemClock.elapsedRealtime() when the viewer asked for this playback; 0 when unknown. */
    val requestedElapsedMs: Long = 0L,
    /** Reached from the previous episode (credits card, autoplay or Next), not picked directly. */
    val nextEpisodeHandoff: Boolean = false,
    /** Set when a live channel's programme plays from its catch-up archive (catch-up or Start over). */
    val catchup: CatchupContext? = null,
) {
    val interactionOrigin: RecommendationPlaybackOrigin?
        get() = if (isOneOff || !durableProgressAllowed || isLive) null
            else recommendationOrigin ?: catalogInteractionOrigin
}

/**
 * One programme of a live channel replayed from its catch-up archive. The player shows the
 * programme's own timeline: its stream may begin later than the programme when a seek opened the
 * archive again at a later minute.
 */
data class CatchupContext(
    /** The live channel's media id. */
    val channelId: String,
    val channelName: String,
    /** The programme being replayed, with its guide times. */
    val program: Program,
    /** When the current stream begins: [Program.startAt], or a later minute after a seek re-opened the archive. */
    val streamStartAt: Long = program.startAt,
    /** The programme after it in the channel's guide, when known: the end offers it as Up next. */
    val nextProgram: Program? = null,
)

/** Activity anchor for one restored target whose preceding completed row may be absent. */
data class SeriesResumeTarget(val mediaId: String, val activityPlayedAt: Long, val activityEventId: String)

data class SeriesDetails(
    val series: MediaEntry,
    val seasons: Map<Int, List<Episode>>,
    val savedResumeTarget: SeriesResumeTarget? = null,
)

data class CatalogBundle(
    val categories: List<Category>,
    val media: List<MediaEntry>,
    val epgPrograms: List<Program> = emptyList(),
    val epgProgramsAuthoritative: Boolean = true,
    val preserveMediaTypes: Set<ContentType> = emptySet(),
) {
    fun requirePlayableMedia(providerLabel: String = "Provider"): CatalogBundle {
        require(media.isNotEmpty()) { "$providerLabel returned no playable channels, movies, or series" }
        return this
    }
}

enum class RecordingStatus { SCHEDULED, RECORDING, FINALIZING, COMPLETED, PARTIAL, FAILED, CANCELLED }

enum class RecordingPlaybackIntent { LEGACY_SOURCE, LIVE, PROGRAM_CATCHUP }

data class Recording(
    val id: Long = 0,
    val mediaId: String,
    val title: String,
    val sourceUri: String,
    val headers: Map<String, String> = emptyMap(),
    val playbackIntent: RecordingPlaybackIntent = RecordingPlaybackIntent.LEGACY_SOURCE,
    val program: Program? = null,
    val pendingDestinationUri: String = "",
    val finalizationStatus: RecordingStatus = RecordingStatus.COMPLETED,
    val destinationUri: String = "",
    val status: RecordingStatus = RecordingStatus.SCHEDULED,
    val startAt: Long,
    val endAt: Long,
    val bytesWritten: Long = 0,
    val error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val accountNamespace: String = "legacy-v1",
)

data class LibraryFilter(
    val providerId: Long? = null,
    val categoryRemoteId: String? = null,
    val categoryProviderId: Long? = null,
    val query: String = "",
    val favoritesOnly: Boolean = false,
    val showHidden: Boolean = false,
    val sortMode: SortMode = SortMode.PROVIDER_ORDER,
    /** Catalog-server category prefix (e.g. "AR") narrowing Live TV browsing to one collection. */
    val categoryPrefix: String? = null,
    /** Catalog-server Live TV: only channels with programmes in the catalog's imported guide. */
    val guideOnly: Boolean = false,
)

fun stableMediaId(providerId: Long, type: ContentType, remoteId: String): String =
    "$providerId:${type.name.lowercase()}:$remoteId"
