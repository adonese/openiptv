package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry

/*
 * UI state is compared structurally by StateFlow conflation, collectAsState and Compose keys.
 * Rebuilding an unchanged container with equal elements makes each of those comparisons walk it
 * completely (the continuation feed reaches every episode's metadata map) and invalidates
 * identity-keyed composition. Updates that touch one media item must keep every other container.
 */

/** Maps every element, returning this same list when no element changed identity. */
internal inline fun <T> List<T>.mapPreservingIdentity(transform: (T) -> T): List<T> {
    var mapped: ArrayList<T>? = null
    var index = 0
    for (item in this) {
        val next = transform(item)
        val out = mapped
        if (out != null) {
            out.add(next)
        } else if (next !== item) {
            mapped = ArrayList<T>(size).apply {
                addAll(this@mapPreservingIdentity.subList(0, index))
                add(next)
            }
        }
        index++
    }
    return mapped ?: this
}

/** Maps every value in iteration order, returning this same map when no value changed identity. */
internal inline fun <K, V> Map<K, V>.mapValuesPreservingIdentity(transform: (V) -> V): Map<K, V> {
    var changed = false
    val mapped = LinkedHashMap<K, V>(size)
    for ((key, value) in this) {
        val next = transform(value)
        if (next !== value) changed = true
        mapped[key] = next
    }
    return if (changed) mapped else this
}

/**
 * Applies [entry] to every visible media snapshot and [episode] to loaded series episodes.
 * Unchanged containers keep their identity, and this state is returned when nothing changed.
 */
internal fun AppUiState.withVisibleMediaUpdated(
    entry: (MediaEntry) -> MediaEntry,
    episode: ((Episode) -> Episode)? = null,
): AppUiState {
    val updatedHomeRows = homeRows.mapPreservingIdentity { row ->
        val items = row.items.mapPreservingIdentity(entry)
        if (items === row.items) row else row.copy(items = items)
    }
    val feedSections = continuationFeed.sections.mapPreservingIdentity { section ->
        val items = section.items.mapPreservingIdentity { item ->
            val media = entry(item.media)
            val parentSeries = item.parentSeries?.let(entry)
            if (media === item.media && parentSeries === item.parentSeries) {
                item
            } else {
                item.copy(media = media, parentSeries = parentSeries)
            }
        }
        if (items === section.items) section else section.copy(items = items)
    }
    val updatedFeed = if (feedSections === continuationFeed.sections) {
        continuationFeed
    } else {
        continuationFeed.copy(sections = feedSections)
    }
    val libraryItems = library.items.mapPreservingIdentity(entry)
    val libraryFavorites = library.favoriteItems.mapPreservingIdentity(entry)
    val libraryLivePicks = library.liveRecommendationItems.mapPreservingIdentity(entry)
    val updatedLibrary = if (libraryItems === library.items && libraryFavorites === library.favoriteItems &&
        libraryLivePicks === library.liveRecommendationItems) {
        library
    } else {
        library.copy(items = libraryItems, favoriteItems = libraryFavorites, liveRecommendationItems = libraryLivePicks)
    }
    val guideChannels = guide.channels.mapPreservingIdentity(entry)
    val updatedGuide = if (guideChannels === guide.channels) guide else guide.copy(channels = guideChannels)
    val updatedSearchResults = searchResults.mapPreservingIdentity(entry)
    val detailsEntry = details.entry?.let(entry)
    val series = details.series
    val updatedSeries = series?.let { loaded ->
        val seriesEntry = entry(loaded.series)
        val seasons = if (episode == null) {
            loaded.seasons
        } else {
            loaded.seasons.mapValuesPreservingIdentity { episodes -> episodes.mapPreservingIdentity(episode) }
        }
        if (seriesEntry === loaded.series && seasons === loaded.seasons) {
            loaded
        } else {
            loaded.copy(series = seriesEntry, seasons = seasons)
        }
    }
    val updatedDetails = if (detailsEntry === details.entry && updatedSeries === series) {
        details
    } else {
        details.copy(entry = detailsEntry, series = updatedSeries)
    }
    val updatedPreviousLiveChannel = previousLiveChannel?.let(entry)
    if (
        updatedHomeRows === homeRows && updatedFeed === continuationFeed && updatedLibrary === library &&
        updatedGuide === guide && updatedSearchResults === searchResults && updatedDetails === details &&
        updatedPreviousLiveChannel === previousLiveChannel
    ) {
        return this
    }
    return copy(
        homeRows = updatedHomeRows,
        continuationFeed = updatedFeed,
        library = updatedLibrary,
        guide = updatedGuide,
        searchResults = updatedSearchResults,
        details = updatedDetails,
        previousLiveChannel = updatedPreviousLiveChannel,
    )
}

/** True when both lists hold the same element instances in the same order. */
internal fun <T> List<T>.hasSameElementsAs(other: List<T>): Boolean {
    if (this === other) return true
    if (size != other.size) return false
    val mine = iterator()
    val theirs = other.iterator()
    while (mine.hasNext()) {
        if (mine.next() !== theirs.next()) return false
    }
    return true
}

/**
 * Replaces every section and card that equals its counterpart in [previous] with that published
 * instance, and returns [previous] itself when the feed is unchanged.
 *
 * Local-first and revalidated feeds are usually identical to what is already shown. Publishing
 * them as new-but-equal objects made Compose parameter checks keep the old instance and re-walk
 * every card, episode and metadata map on each later recomposition; sharing keeps those checks,
 * StateFlow conflation and collectAsState at identity cost. Equality is checked once, here.
 */
internal fun List<FeedSection>.sharingEqualWith(previous: List<FeedSection>): List<FeedSection> {
    if (this === previous || isEmpty() || previous.isEmpty()) return this
    val priorById = previous.associateBy(FeedSection::id)
    val shared = map { section ->
        val prior = priorById[section.id]
        when {
            prior == null -> section
            prior === section || prior == section -> prior
            else -> {
                val priorItems = prior.items.associateBy(FeedItem::id)
                val items = section.items.map { item -> priorItems[item.id]?.takeIf { it == item } ?: item }
                if (items.hasSameElementsAs(section.items)) section else section.copy(items = items)
            }
        }
    }
    return if (shared.hasSameElementsAs(previous)) previous else shared
}
