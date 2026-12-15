package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.domain.CatalogBundle
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveChannelPage
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaGenre
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderValidation
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.FootballMatchDetails
import dev.mohamed.openiptv.domain.SportsEvent
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitleTranslation
import dev.mohamed.openiptv.subtitle.SubtitleTranslationRequest

interface ProviderClient {
    suspend fun validate(): ProviderValidation
    suspend fun fetchCatalog(progress: (phase: String, current: Int, total: Int) -> Unit = { _, _, _ -> }): CatalogBundle
    /**
     * Whether this client can resolve a finite archive stream for [program] on [entry].
     *
     * Guide metadata and an entry's catch-up flag are not sufficient on their own: clients that
     * only know how to resolve the live stream must leave this false so a past programme is never
     * silently recorded from whatever happens to be live now.
     */
    fun supportsProgramArchivePlayback(entry: MediaEntry, program: Program): Boolean = false
    suspend fun resolvePlayback(entry: MediaEntry, program: Program? = null): PlaybackSpec
    /** Best-effort metadata lookup. Callers must not wait for this before starting playback. */
    suspend fun mediaSegments(entry: MediaEntry): List<MediaSegment> = emptyList()
    suspend fun seriesDetails(entry: MediaEntry): SeriesDetails? = null
    /** Explicit user refresh or repair after a confirmed missing playback resource. */
    suspend fun refreshSeriesDetails(entry: MediaEntry): SeriesDetails? = seriesDetails(entry)
    suspend fun programs(entry: MediaEntry, fromAt: Long, toAt: Long): List<Program>? = null
    /**
     * Now and next for many live channels in one read, keyed by entry id, or null when this source
     * has no such read and callers use [programs] per channel. Channels with nothing listed are absent.
     */
    suspend fun nowNextPrograms(entries: List<MediaEntry>): Map<String, List<Program>>? = null
    /** How many streams the account may play at once, or null when the provider does not say. */
    suspend fun connectionLimit(): Int? = null
}

/**
 * Writes one catalog replacement without retaining its media rows in memory.
 *
 * A category should be emitted before media that references it. Re-emitting the same category
 * updates its staged values, which lets single-pass providers finalize aggregate flags.
 */
typealias CatalogWriter = (
    insertCategory: (Category) -> Unit,
    insertMedia: (MediaEntry) -> Unit,
) -> Unit

interface StreamingProviderClient : ProviderClient {
    val preferIncomingWatchState: Boolean get() = false

    suspend fun syncCatalog(
        replaceCatalog: (writeCatalog: CatalogWriter) -> Unit,
        replacePrograms: (writeProgram: ((Program) -> Unit) -> Unit) -> Unit,
        progress: (phase: String, current: Int, total: Int) -> Unit = { _, _, _ -> },
    )
}

data class RemoteMediaPage(
    val items: List<MediaEntry>,
    val nextCursor: String,
    val catalogGeneration: Long?,
)

data class RemoteCategorySnapshot(
    val items: List<Category>,
    val catalogGeneration: Long?,
)

data class RemoteMediaSnapshot(
    val items: List<MediaEntry>,
    val catalogGeneration: Long?,
)

data class RemoteCatalogSnapshot(
    val categories: List<Category>,
    val media: RemoteMediaPage,
    val catalogGeneration: Long?,
)

data class PersonalizedFeedHttpCache(
    val etag: String,
    val responseBody: String,
)

data class RemotePersonalizedFeedSnapshot(
    val feed: PersonalizedFeed,
    val httpCache: PersonalizedFeedHttpCache? = null,
    val notModified: Boolean = false,
)

/** Durable, idempotent account favorite request. Authentication remains in AccountSession. */
data class AccountFavoriteWrite(
    val eventId: String,
    val installationId: String,
    val sessionId: String,
    val eventAt: Long,
    val favorite: Boolean,
)

data class AccountFavoriteWriteResult(
    val applied: Boolean,
)

/** A full snapshot is safe to use for removals only when the server returned fewer than its cap. */
data class AccountFavoriteSnapshot(
    val serverMediaIds: Set<String>,
    val complete: Boolean,
    val media: List<MediaEntry> = emptyList(),
)

/** The selected series or movie remains an evidence anchor even when no alternative is returned. */
data class RemoteSeriesVersionsSnapshot(
    val items: List<MediaEntry>,
    val anchor: MediaEntry? = null,
)

data class RemoteWatchProgress(
    val serverMediaId: String,
    val progress: WatchProgress,
)

data class AccountProgressPage(
    val items: List<RemoteWatchProgress>,
    val nextCursor: String,
    val snapshotRevision: String? = null,
    val unchanged: Boolean = false,
)

data class RemoteSubtitlePreference(
    val serverMediaId: String,
    val preference: SubtitlePreference,
)

/** Canonical account preference; hidden=false is a durable unhide tombstone. */
data class RemoteHiddenChannelPreference(
    val serverMediaId: String,
    val hidden: Boolean,
    val changedAt: Long,
    val eventId: String,
)

data class AccountHiddenChannelPage(
    val items: List<RemoteHiddenChannelPreference>,
    val nextCursor: String,
)

interface RemoteCatalogProviderClient : ProviderClient {
    /** The catalog's Live TV directory, or null when this catalog does not serve one (older servers). */
    suspend fun liveDirectory(includeLocked: Boolean): LiveDirectory? = null

    /** One page of a region's channels, optionally one genre; null without a directory. */
    suspend fun liveChannels(
        region: String,
        genre: String?,
        cursor: String?,
        limit: Int,
        includeLocked: Boolean,
    ): LiveChannelPage? = null

    /** The channels these local media belong to, in the order asked, each once. */
    suspend fun liveChannelsForMedia(entries: List<MediaEntry>, includeLocked: Boolean): List<LiveChannel>? = null

    /** One channel with every stream it has. */
    suspend fun liveChannel(id: String): LiveChannel? = null

    /**
     * Movie or series genres that hold titles, in the catalog's order (most titles first); null
     * when this catalog cannot browse by genre (older servers).
     */
    suspend fun mediaGenres(type: ContentType, includeLocked: Boolean): List<MediaGenre>? = null

    /** One page of a genre's titles, each title once; empty from a catalog without genres. */
    suspend fun genreMediaPage(
        type: ContentType,
        genre: String,
        cursor: String = "",
        pageSize: Int = 60,
        includeLocked: Boolean = true,
        sort: SortMode = SortMode.NEWEST,
    ): RemoteMediaPage = RemoteMediaPage(emptyList(), "", null)

    suspend fun footballFixtures(fromAt: Long, toAt: Long): List<FootballFixture> = emptyList()

    /** Live and upcoming sports broadcasts; empty from a server without the sports guide. */
    suspend fun sportsEvents(): List<SportsEvent> = emptyList()

    /** One match's timeline, statistics and line-ups; null where no match centre exists. */
    suspend fun footballMatch(fixtureId: String): FootballMatchDetails? = null

    /** Starts, or returns the saved, catalog translation of a subtitle file. */
    suspend fun startSubtitleTranslation(
        request: SubtitleTranslationRequest,
        expectedNamespace: String,
    ): SubtitleTranslation = throw UnsupportedOperationException("Subtitle translation is unavailable")

    suspend fun subtitleTranslation(id: String, expectedNamespace: String): SubtitleTranslation =
        throw UnsupportedOperationException("Subtitle translation is unavailable")

    /** The translated SRT text of a complete translation. */
    suspend fun subtitleTranslationContent(id: String, expectedNamespace: String): String =
        throw UnsupportedOperationException("Subtitle translation is unavailable")

    /** Complete translations saved for one title, newest first. */
    suspend fun savedSubtitleTranslations(
        serverMediaId: String,
        targetLanguage: String,
        expectedNamespace: String,
    ): List<SubtitleTranslation> = emptyList()

    /** Translates, and saves, a batch of a built-in track's lines. */
    suspend fun translateSubtitleCues(
        request: dev.mohamed.openiptv.subtitle.SubtitleCueTranslationRequest,
        expectedNamespace: String,
    ): dev.mohamed.openiptv.subtitle.SubtitleCueTranslations =
        throw UnsupportedOperationException("Subtitle translation is unavailable")

    /** The saved translated lines of one built-in track. */
    suspend fun savedSubtitleCueTranslations(
        serverMediaId: String,
        trackKey: String,
        targetLanguage: String,
        expectedNamespace: String,
    ): dev.mohamed.openiptv.subtitle.SubtitleCueTranslations =
        dev.mohamed.openiptv.subtitle.SubtitleCueTranslations("", emptyList())

    suspend fun remoteCategorySnapshot(
        type: ContentType? = null,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): RemoteCategorySnapshot

    suspend fun remoteCategories(
        type: ContentType? = null,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): List<Category> = remoteCategorySnapshot(type, includeLocked, includeStale).items

    suspend fun remoteMediaSnapshot(
        type: ContentType,
        filter: LibraryFilter = LibraryFilter(),
        limit: Int = 500,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): RemoteMediaSnapshot

    suspend fun remoteMedia(
        type: ContentType,
        filter: LibraryFilter = LibraryFilter(),
        limit: Int = 500,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): List<MediaEntry> = remoteMediaSnapshot(type, filter, limit, includeLocked, includeStale).items

    suspend fun remoteMediaPage(
        type: ContentType,
        filter: LibraryFilter = LibraryFilter(),
        cursor: String = "",
        pageSize: Int = 500,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): RemoteMediaPage

    suspend fun remoteCatalogSnapshot(
        type: ContentType,
        filter: LibraryFilter = LibraryFilter(),
        pageSize: Int = 100,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): RemoteCatalogSnapshot {
        val categories = remoteCategorySnapshot(type, includeLocked, includeStale)
        val media = remoteMediaPage(type, filter, pageSize = pageSize, includeLocked = includeLocked, includeStale = includeStale)
        if (
            categories.catalogGeneration != null &&
            media.catalogGeneration != null &&
            categories.catalogGeneration != media.catalogGeneration
        ) {
            throw ProviderException("Server catalog changed while loading")
        }
        return RemoteCatalogSnapshot(
            categories = categories.items,
            media = media,
            catalogGeneration = categories.catalogGeneration ?: media.catalogGeneration,
        )
    }

    suspend fun remoteSearch(
        query: String,
        limit: Int = 300,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): List<MediaEntry>

    /**
     * One server-ranked search page. A continuation belongs to the same query and visibility flags.
     * Callers must discard accumulated pages when the catalog generation changes or the cursor is
     * rejected; silently restarting a continuation would mix two different ranked snapshots.
     *
     * Clients without cursor support retain their existing bounded, single-response search.
     */
    suspend fun remoteSearchPage(
        query: String,
        cursor: String = "",
        pageSize: Int = 50,
        includeLocked: Boolean = true,
        includeStale: Boolean = false,
    ): RemoteMediaPage {
        if (query.isBlank() || pageSize <= 0 || cursor.isNotBlank()) {
            return RemoteMediaPage(emptyList(), "", null)
        }
        return RemoteMediaPage(
            remoteSearch(query, pageSize, includeLocked, includeStale).take(pageSize),
            nextCursor = "",
            catalogGeneration = null,
        )
    }

    suspend fun remoteMediaById(localMediaId: String, cachedEntry: MediaEntry? = null): MediaEntry?

    /** Exact copies of this series or movie from accessible sources, never genre recommendations. */
    suspend fun remoteSeriesVersions(entry: MediaEntry, includeLocked: Boolean = true): List<MediaEntry> =
        throw UnsupportedOperationException("Series versions are unavailable")

    suspend fun remoteSeriesVersionsSnapshot(entry: MediaEntry, includeLocked: Boolean = true): RemoteSeriesVersionsSnapshot =
        RemoteSeriesVersionsSnapshot(remoteSeriesVersions(entry, includeLocked))

    /** Cache-only lookup of one exact child under the selected series, independently of its list. */
    suspend fun remoteSeriesEpisode(series: MediaEntry, localEpisodeId: String): Episode? = null

    suspend fun personalizedFeed(includeLocked: Boolean = true, limit: Int = 30): PersonalizedFeed

    suspend fun personalizedFeedSnapshot(
        includeLocked: Boolean = true,
        limit: Int = 30,
        cursor: String? = null,
        cached: PersonalizedFeedHttpCache? = null,
    ): RemotePersonalizedFeedSnapshot = RemotePersonalizedFeedSnapshot(
        feed = personalizedFeed(includeLocked, limit).takeIf { cursor == null }
            ?: error("This provider does not support recommendation pagination"),
    )

    /**
     * Recommendation rows for one browse tab (series or movies only, no catalog shelves), or null
     * when this provider has no such layout; callers then use the shared feed.
     */
    suspend fun browseFeedSnapshot(
        contentType: ContentType,
        includeLocked: Boolean,
        limit: Int,
        cached: PersonalizedFeedHttpCache? = null,
    ): RemotePersonalizedFeedSnapshot? = null

    /** Reads a stored [browseFeedSnapshot] body for an offline first paint; null when unusable. */
    fun parseStoredBrowseFeed(raw: String): PersonalizedFeed? = null

    /** Returns the canonical server state accepted for this idempotent event. */
    suspend fun pushProgress(
        serverMediaId: String,
        progress: WatchProgress,
        expectedNamespace: String,
    ): WatchProgress

    suspend fun removeProgress(
        serverMediaId: String,
        progress: WatchProgress,
        expectedNamespace: String,
    ): WatchProgress

    suspend fun pushAccountFavorite(
        serverMediaId: String,
        write: AccountFavoriteWrite,
        expectedNamespace: String,
    ): AccountFavoriteWriteResult

    suspend fun accountFavorites(
        expectedNamespace: String,
        limit: Int = 500,
    ): AccountFavoriteSnapshot

    /** Returns canonical account history, including completed items and removal tombstones. */
    suspend fun accountProgress(
        expectedNamespace: String,
        cursor: String = "",
        limit: Int = 500,
        knownRevision: String? = null,
    ): AccountProgressPage

    suspend fun pushSubtitlePreference(
        serverMediaId: String,
        preference: SubtitlePreference,
        expectedNamespace: String,
    ): RemoteSubtitlePreference = throw UnsupportedOperationException("Subtitle preference sync is unavailable")

    suspend fun subtitlePreferences(
        expectedNamespace: String,
        limit: Int = 500,
    ): List<RemoteSubtitlePreference> = throw UnsupportedOperationException("Subtitle preference sync is unavailable")

    suspend fun hiddenChannelPreferences(
        expectedNamespace: String,
        cursor: String = "",
        limit: Int = 500,
    ): AccountHiddenChannelPage = throw UnsupportedOperationException("Hidden-channel sync is unavailable")

    /** Null lists are unknown and omitted; empty lists were measured to hold no tracks. */
    suspend fun pushVideoTrackObservation(
        serverMediaId: String,
        width: Int,
        height: Int,
        expectedNamespace: String,
        source: String = "",
        audio: List<dev.mohamed.openiptv.domain.MeasuredAudioTrack>? = null,
        subtitles: List<dev.mohamed.openiptv.domain.MeasuredSubtitleTrack>? = null,
    ): Unit = throw UnsupportedOperationException("Video track observation sync is unavailable")
}

class ProviderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal fun programArchiveUnavailable(): Nothing = throw ProviderException(
    "Programme archive playback is unavailable for this channel. Record a current or future programme instead.",
)
