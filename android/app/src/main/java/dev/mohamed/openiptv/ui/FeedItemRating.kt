package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import kotlinx.coroutines.flow.StateFlow

/**
 * The rating row of a card's long-press menu. A card rates its title — the series for an episode,
 * the film for a movie — with the same thumbs, and the same saved rating, as Details and the
 * player. It replaces the menu's separate "I like this" and "Not interested".
 */
data class FeedRatingState(
    /** The card this state belongs to; another card's menu ignores it. */
    val itemId: String = "",
    val target: MediaEntry? = null,
    val rating: ContentRating? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: Boolean = false,
)

internal interface FeedItemRatingController {
    val state: StateFlow<FeedRatingState>

    /** Reads the title's current rating for [item]'s menu. */
    fun load(item: FeedItem)

    /**
     * Saves [rating] for [item]'s title, or removes it when null. Not for me on a recommendation
     * also takes the card off the rows, with Undo.
     */
    fun rate(item: FeedItem, rating: ContentRating?)
}

/** The title a card rates: its series for an episode, otherwise the card's movie or series. */
internal fun FeedItem.ratingTarget(): MediaEntry? {
    val title = if (episode != null || media.type == ContentType.EPISODE) parentSeries else media
    return title?.takeIf { (it.type == ContentType.MOVIE || it.type == ContentType.SERIES) && it.canRateInCatalog() }
}

/** The thumbs row's heading for [item]'s title. */
internal fun FeedItem.ratingTitle(): String =
    if (ratingTarget()?.type == ContentType.SERIES) "Rate this show" else "Rate this movie"
