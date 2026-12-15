package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class TvLeadingShelfRevealTest {
    private fun shelf(key: String, vararg cards: String, reveal: Boolean = false) = TvBrowseShelf(
        key = key,
        title = key,
        items = cards.map { card ->
            TvBrowseItem(
                key = card,
                entry = MediaEntry(id = card, providerId = 1L, remoteId = card, type = ContentType.MOVIE, name = card),
                displayTitle = card,
                metadata = "",
            )
        },
        revealWhenAdded = reveal,
    )

    private val sports = shelf("sports", "cricket", "t20")
    private val picks = shelf("picks", "beef", "bear")
    private val drawn = listOf(sports, picks).map { it.key to it.items.first().key }
    private val continueWatching = shelf("continue", "office", "curb", reveal = true)
    private val withContinueWatching = listOf(continueWatching, sports, picks)

    /** Home drew Live sports first; Continue watching arrived above it while focus sat on its first card. */
    @Test
    fun lateContinueWatchingTakesTheViewerWhoHasNotMovedYet() {
        assertEquals(
            TvLeadingShelfReveal.SCROLL_AND_FOCUS,
            tvLeadingShelfReveal(drawn, withContinueWatching, focusedCardKey = "cricket", listAtTop = true,
                restorePending = false),
        )
    }

    @Test
    fun lateContinueWatchingIsScrolledIntoViewWhenFocusIsOutsideTheList() {
        assertEquals(
            TvLeadingShelfReveal.SCROLL,
            tvLeadingShelfReveal(drawn, withContinueWatching, focusedCardKey = null, listAtTop = true,
                restorePending = false),
        )
        assertEquals(
            TvLeadingShelfReveal.NONE,
            tvLeadingShelfReveal(drawn, withContinueWatching, focusedCardKey = null, listAtTop = false,
                restorePending = false),
        )
    }

    /** Rows never move under a viewer who is browsing: another card, another row, or Back restoring one. */
    @Test
    fun browsingViewerKeepsTheirRows() {
        listOf("t20", "beef").forEach { focused ->
            assertEquals(
                TvLeadingShelfReveal.NONE,
                tvLeadingShelfReveal(drawn, withContinueWatching, focusedCardKey = focused, listAtTop = true,
                    restorePending = false),
            )
        }
        assertEquals(
            TvLeadingShelfReveal.NONE,
            tvLeadingShelfReveal(drawn, withContinueWatching, focusedCardKey = "cricket", listAtTop = true,
                restorePending = true),
        )
    }

    @Test
    fun onlyANewlyAddedMarkedShelfIsRevealed() {
        // First drawing, an unmarked shelf, and a Continue watching that was already on screen.
        assertEquals(TvLeadingShelfReveal.NONE,
            tvLeadingShelfReveal(null, withContinueWatching, "cricket", listAtTop = true, restorePending = false))
        assertEquals(TvLeadingShelfReveal.NONE,
            tvLeadingShelfReveal(drawn, listOf(shelf("favorites", "lost"), sports, picks), "cricket",
                listAtTop = true, restorePending = false))
        val alreadyDrawn = withContinueWatching.map { it.key to it.items.first().key }
        assertEquals(TvLeadingShelfReveal.NONE,
            tvLeadingShelfReveal(alreadyDrawn, withContinueWatching, "office", listAtTop = true,
                restorePending = false))
        // Continue watching that arrives lower down is not the top row; nothing moves.
        assertEquals(TvLeadingShelfReveal.NONE,
            tvLeadingShelfReveal(drawn, listOf(sports, continueWatching, picks), "cricket", listAtTop = true,
                restorePending = false))
    }
}
