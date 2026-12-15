package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.LiveGenres
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.isLiveOffAir

/** The viewer's own channels: their best-ranked saved and recent channels, across countries. */
internal const val LIVE_TV_FOR_YOU = "for-you"

/** Channels the viewer saved, across countries. */
internal const val LIVE_TV_FAVORITES = "favorites"

internal const val LIVE_TV_PAGE_SIZE = 60

/** Pages the list asks for once focus is this close to the end of what it has. */
internal const val LIVE_TV_LOAD_MORE_THRESHOLD = 12

private const val LIVE_TV_HEALTH_STATUS = "openiptv:health_status"

internal fun String.isPersonalLiveTvCollection(): Boolean = this == LIVE_TV_FOR_YOU || this == LIVE_TV_FAVORITES

/** One list the Live TV tab can show. Personal lists span countries, so they have no region. */
data class LiveTvListKey(val region: String?, val collection: String)

data class LiveTvList(
    val channels: List<LiveChannel> = emptyList(),
    val nextCursor: String? = null,
    val total: Int = 0,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val loaded: Boolean = false,
    val loadedAt: Long = 0L,
)

/**
 * The TV Live TV tab: a country, a collection (the viewer's own channels or a genre), and the
 * lists already read for this visit, so walking the rail back and forth never refetches.
 */
data class LiveTvState(
    val providerId: Long? = null,
    /** Null until the catalog answers; false when it has no directory, so the tab keeps its category rows. */
    val supported: Boolean? = null,
    val directory: LiveDirectory? = null,
    val directoryLoading: Boolean = false,
    val directoryError: String? = null,
    val directoryLoadedAt: Long = 0L,
    val region: String? = null,
    val collection: String = LIVE_TV_FOR_YOU,
    /** The collection was chosen by the viewer this visit; a later load never moves it. */
    val collectionChosen: Boolean = false,
    val lists: Map<LiveTvListKey, LiveTvList> = emptyMap(),
) {
    fun keyFor(collection: String): LiveTvListKey =
        LiveTvListKey(if (collection.isPersonalLiveTvCollection()) null else region, collection)

    val currentKey: LiveTvListKey get() = keyFor(collection)
    val current: LiveTvList get() = lists[currentKey] ?: LiveTvList()

    fun list(collection: String): LiveTvList = lists[keyFor(collection)] ?: LiveTvList()

    fun withList(key: LiveTvListKey, update: (LiveTvList) -> LiveTvList): LiveTvState =
        copy(lists = lists + (key to update(lists[key] ?: LiveTvList())))

    /** Every channel any list holds, first occurrence kept. */
    fun allChannels(): Sequence<LiveChannel> = lists.values.asSequence().flatMap { it.channels.asSequence() }
}

/** A rail entry: the viewer's own lists first, then each genre the country carries. */
internal data class LiveTvRailEntry(
    val collection: String,
    val label: String,
    val count: Int? = null,
)

internal fun liveTvRailEntries(state: LiveTvState, kidsViewer: Boolean): List<LiveTvRailEntry> {
    val directory = state.directory ?: return emptyList()
    val region = directory.region(state.region)
    val genres = directory.genres
        .filter { !kidsViewer || it.id == LiveGenres.KIDS }
        .mapNotNull { genre ->
            val count = region?.genres?.get(genre.id) ?: 0
            if (count <= 0) null else LiveTvRailEntry(genre.id, genre.name, count)
        }
    if (kidsViewer) return genres
    return buildList {
        add(LiveTvRailEntry(LIVE_TV_FOR_YOU, "For you"))
        add(LiveTvRailEntry(LIVE_TV_FAVORITES, MY_LIST_LABEL))
        addAll(genres)
    }
}

/**
 * Where Live TV opens: the country the viewer chose before, else the one their own channels come
 * from most, else the catalog's largest.
 */
internal fun liveTvDefaultRegion(
    directory: LiveDirectory,
    saved: String?,
    personal: List<LiveChannel>,
): String? =
    directory.region(saved)?.id
        ?: personal.groupingBy(LiveChannel::region).eachCount().entries
            .sortedByDescending { it.value }
            .firstNotNullOfOrNull { directory.region(it.key)?.id }
        ?: directory.regions.firstOrNull()?.id

/** A kids viewer opens on Kids; anyone else on their own channels, or the country's first genre. */
internal fun liveTvDefaultCollection(state: LiveTvState, kidsViewer: Boolean): String {
    val entries = liveTvRailEntries(state, kidsViewer)
    if (kidsViewer) return entries.firstOrNull()?.collection ?: LiveGenres.KIDS
    val forYou = state.list(LIVE_TV_FOR_YOU)
    if (!forYou.loaded || forYou.channels.isNotEmpty()) return LIVE_TV_FOR_YOU
    return entries.firstOrNull { !it.collection.isPersonalLiveTvCollection() }?.collection ?: LIVE_TV_FOR_YOU
}

/**
 * The viewer's own copy leads: the one they saved, then the one they watched last; then a copy
 * that may be on air and is not known to fail. The catalog's order stays otherwise.
 */
internal fun LiveChannel.withPreferredStreams(now: Long): LiveChannel {
    val ordered = streams.sortedWith(
        compareByDescending<MediaEntry> { it.favorite }
            .thenByDescending { it.lastPlayedAt ?: 0L }
            .thenBy { if (it.isLiveOffAir(now)) 1 else 0 }
            .thenBy { if (it.metadata[LIVE_TV_HEALTH_STATUS].equals("error", ignoreCase = true)) 1 else 0 },
    )
    return if (ordered == streams) this else copy(streams = ordered)
}

/** Hidden copies leave the channel; a channel with every copy hidden leaves the list. */
internal fun List<LiveChannel>.visibleLiveChannels(showHidden: Boolean, now: Long): List<LiveChannel> =
    mapNotNull { channel ->
        val streams = if (showHidden) channel.streams else channel.streams.filterNot { it.userHidden || it.hidden }
        when {
            streams.isEmpty() -> null
            streams.size == channel.streams.size -> channel.withPreferredStreams(now)
            else -> channel.copy(streams = streams).withPreferredStreams(now)
        }
    }.distinctBy(LiveChannel::id)

internal fun LiveChannel.isFavorite(): Boolean = streams.any(MediaEntry::favorite)

/** A favorite change on any copy, applied wherever the channel is listed. */
internal fun LiveTvState.withStreamFavorite(mediaId: String, favorite: Boolean): LiveTvState {
    var changed: LiveChannel? = null
    val updated = lists.mapValues { (_, list) ->
        val channels = list.channels.map { channel ->
            if (channel.streams.none { it.id == mediaId }) channel
            else channel.copy(streams = channel.streams.map { if (it.id == mediaId) it.copy(favorite = favorite) else it })
                .also { changed = it }
        }
        if (channels == list.channels) list else list.copy(channels = channels)
    }
    val favoritesKey = keyFor(LIVE_TV_FAVORITES)
    val favorites = updated[favoritesKey]
    val withFavorites = when {
        favorites == null || !favorites.loaded -> updated
        favorite -> changed?.takeIf { channel -> favorites.channels.none { it.id == channel.id } }
            ?.let { channel -> updated + (favoritesKey to favorites.copy(channels = listOf(channel) + favorites.channels)) }
            ?: updated
        else -> updated + (
            favoritesKey to favorites.copy(channels = favorites.channels.filter { it.isFavorite() })
            )
    }
    return copy(lists = withFavorites)
}

/** Hiding a channel hides every copy of it; it leaves all lists at once. */
internal fun LiveTvState.withoutChannel(channelId: String): LiveTvState = copy(
    lists = lists.mapValues { (_, list) ->
        if (list.channels.none { it.id == channelId }) list
        else list.copy(channels = list.channels.filterNot { it.id == channelId }, total = (list.total - 1).coerceAtLeast(0))
    },
)

/** The channel a stream belongs to, from any list read this visit. */
internal fun LiveTvState.channelOf(mediaId: String): LiveChannel? =
    allChannels().firstOrNull { channel -> channel.streams.any { it.id == mediaId } }

/**
 * Channel up/down follows the list the channel was opened from: each channel's playing copy, in
 * list order. Null when no list on screen holds the stream.
 */
internal fun LiveTvState.zapLineup(entry: MediaEntry): List<MediaEntry>? {
    val list = current.channels.takeIf { channels -> channels.any { ch -> ch.streams.any { it.id == entry.id } } }
        ?: lists.values.firstOrNull { list -> list.channels.any { ch -> ch.streams.any { it.id == entry.id } } }?.channels
        ?: return null
    return list.map { channel -> channel.streams.firstOrNull { it.id == entry.id } ?: channel.best }
        .distinctBy(MediaEntry::id)
}

/** How long the programme on now has left: "12 min left", "1 h 5 min left". */
internal fun liveTvRemainingLabel(endAt: Long, now: Long): String {
    val minutes = ((endAt - now).coerceAtLeast(0L) + 59_999L) / 60_000L
    return when {
        minutes <= 0L -> "Ending"
        minutes < 60L -> "$minutes min left"
        minutes % 60L == 0L -> "${minutes / 60L} h left"
        else -> "${minutes / 60L} h ${minutes % 60L} min left"
    }
}
