package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection

/*
 * Recommendation rows on screen never change under the viewer. A background refresh that keeps
 * every row and card where it is only freshens card data, so it shows at once. Any other refresh
 * waits until the screen is next opened from the menu: on 2026-11-13 the Series tab replaced the
 * "New series for you" row the viewer was scrolling, 22 s after launch, with the server's newer
 * rows. Continue watching is exempt; it follows playback and is always current.
 */

/** Recommendation rows with cards, as row ids and card keys in screen order. */
private fun List<FeedSection>.rankedLayout(): List<Pair<String, List<String>>> =
    filter { it.id != CONTINUE_WATCHING_SECTION_ID && it.items.isNotEmpty() }
        .map { section -> section.id to section.items.map(FeedItem::tvPersonalizedFocusKey) }

/** True when a recommendation row with at least one card is on screen. */
internal fun List<FeedSection>.hasRankedItems(): Boolean =
    any { it.id != CONTINUE_WATCHING_SECTION_ID && it.items.isNotEmpty() }

/** Same recommendation rows with the same cards in the same order; card data may differ. */
internal fun sameRankedLayout(shown: List<FeedSection>, incoming: List<FeedSection>): Boolean =
    shown.rankedLayout() == incoming.rankedLayout()

/**
 * What stays on screen while [incoming] waits: [incoming]'s Continue watching, then the shown
 * recommendation rows with their cards in order. A card the same row of [incoming] still has
 * takes its fresh data; a card it lost stays until the screen is next opened.
 */
internal fun heldFeedRefresh(shown: List<FeedSection>, incoming: List<FeedSection>): List<FeedSection> {
    val continuation = incoming.firstOrNull { it.id == CONTINUE_WATCHING_SECTION_ID }
    val incomingById = incoming.associateBy(FeedSection::id)
    val ranked = shown.filter { it.id != CONTINUE_WATCHING_SECTION_ID }.map { section ->
        val fresh = incomingById[section.id]?.items?.associateBy(FeedItem::tvPersonalizedFocusKey)
            ?: return@map section
        section.copy(items = section.items.map { card -> fresh[card.tvPersonalizedFocusKey()] ?: card })
    }
    return listOfNotNull(continuation) + ranked
}

/**
 * Shows held rows when the screen is opened again: [pending]'s recommendation rows after the
 * shown Continue watching, which is newer than the one [pending] arrived with.
 */
internal fun releasedFeedRefresh(shown: List<FeedSection>, pending: List<FeedSection>): List<FeedSection> {
    val continuation = shown.firstOrNull { it.id == CONTINUE_WATCHING_SECTION_ID }
    return listOfNotNull(continuation) + pending.filter { it.id != CONTINUE_WATCHING_SECTION_ID }
}
