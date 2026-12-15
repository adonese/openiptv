package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LiveChannelGroup
import dev.mohamed.openiptv.domain.LiveChannels
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec

/**
 * The order the remote zaps through on Live TV: one entry per channel, as browse shows it. Divider
 * rows ("##### beIN #####") and empty event slots ("NO EVENT") are left out, and copies of one
 * channel (SD, HD, RAW, HEVC) within one collection count once, at the position of the first copy.
 * The playing copy stands for its channel, so the next zap never lands on another copy of what is
 * on screen. Channels known to be off air stay in the order; [nextLiveZapIndex] steps over them.
 */
internal fun liveZapOrder(
    entries: List<MediaEntry>,
    current: MediaEntry,
    collectionOf: (MediaEntry) -> String,
): List<MediaEntry> {
    val playable = entries.filter { it.isLive && (it.id == current.id || !LiveChannels.isPlaceholder(it.name)) }
    val withCurrent = if (playable.any { it.id == current.id }) playable else playable + current
    return LiveChannels.collapse(withCurrent, onScreen = setOf(current.id), collectionOf = collectionOf)
        .map { group -> group.representativeFor(current) }
}

private fun LiveChannelGroup.representativeFor(current: MediaEntry): MediaEntry =
    if (versions.any { it.id == current.id }) current else best

/**
 * The browse order of the loaded Live TV library: its category shelves (one card per channel, the
 * chosen country only), flattened top to bottom and left to right. Personal shelves (favorites,
 * Live for you) are not part of it; they span every country. Null when [current] is not among the
 * channels browse shows, e.g. a channel opened from search or another country.
 */
internal fun LibraryState.liveBrowseZapOrder(current: MediaEntry): List<MediaEntry>? {
    if (type != ContentType.LIVE || filter.query.isNotBlank()) return null
    val shown = tvLibraryBrowseShelves(
        type = ContentType.LIVE,
        entries = items,
        categories = categories,
        query = "",
        selectedCategoryRemoteId = filter.categoryRemoteId,
        selectedCategoryProviderId = filter.categoryProviderId,
        selectedProviderId = filter.providerId,
        categoryFills = currentCategoryFills().entries,
        collapseLiveVariants = true,
    ).flatMap(TvLibraryBrowseShelf::entries).distinctBy(MediaEntry::id)
    if (shown.isEmpty()) return null
    val prefixes = categories.associate { (it.providerId to it.remoteId) to it.prefix }
    val collectionOf = { entry: MediaEntry -> prefixes[entry.providerId to entry.categoryRemoteId].orEmpty() }
    val shownIds = shown.mapTo(HashSet(), MediaEntry::id)
    // The playing channel, or another copy of it, must be on a card; otherwise this is not its lineup.
    val onCard = current.id in shownIds || LiveChannels.collapse(shown + current, collectionOf = collectionOf)
        .any { group -> group.versions.any { it.id == current.id } && group.versions.any { it.id in shownIds } }
    return if (onCard) liveZapOrder(shown, current, collectionOf) else null
}

/**
 * The index the next zap lands on from [fromIndex], [direction] steps at a time, wrapping around.
 * Channels for which [skip] holds (known to be off air) are stepped over; null when nothing else
 * in [order] can be watched.
 */
internal fun nextLiveZapIndex(
    order: List<MediaEntry>,
    fromIndex: Int,
    direction: Int,
    skip: (MediaEntry) -> Boolean = { false },
): Int? {
    if (order.size < 2 || direction == 0) return null
    val step = if (direction > 0) 1 else -1
    val start = fromIndex.coerceIn(order.indices)
    val currentId = order[start].id
    var index = start
    repeat(order.size - 1) {
        index = (index + step).floorMod(order.size)
        val candidate = order[index]
        if (candidate.id != currentId && !skip(candidate)) return index
    }
    return null
}

/** Another copy of the playing channel takes the playing copy's place in the zap order. */
internal fun List<MediaEntry>.withCopyInPlaceOf(playingId: String, copy: MediaEntry): List<MediaEntry> = when {
    any { it.id == copy.id } -> this
    any { it.id == playingId } -> map { if (it.id == playingId) copy else it }
    else -> this + copy
}

/**
 * Where Back goes if [target], zapped to from this channel, fails: this channel when it played,
 * otherwise the channel this one would itself return to, so a run of dead channels keeps the last
 * channel that worked. Null when no channel has played in this player session (Back then closes
 * the player) or when that channel is [target] itself.
 */
internal fun PlaybackSpec.zapReturnChannelFor(target: MediaEntry, playedHere: Boolean): MediaEntry? {
    val returnTo = if (playedHere) channelList.firstOrNull { it.id == mediaId } else zapReturnChannel
    return returnTo?.takeIf { it.id != target.id }
}

private fun Int.floorMod(size: Int): Int = ((this % size) + size) % size
