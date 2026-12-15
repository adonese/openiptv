package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeldFeedRefreshTest {
    @Test
    fun theRowBeingBrowsedStaysWhenTheServerSendsNewerRows() {
        // 2026-11-13: the viewer was on "New series for you" when today's rows replaced it.
        val shown = BrowseFeedState(published = true).receive(
            listOf(section("new_for_you", "audacity", "kafes", "ripley")),
            holdShown = true,
        )

        val refreshed = shown.receive(listOf(section("new_for_you", "shogun", "ripley", "fallout")), holdShown = true)

        assertEquals(listOf("audacity", "kafes", "ripley"), refreshed.works("new_for_you"))
        assertEquals(listOf("shogun", "ripley", "fallout"), refreshed.pending!!.works("new_for_you"))
    }

    @Test
    fun theHeldRowsShowWhenTheTabIsOpenedAgain() {
        val held = BrowseFeedState(published = true)
            .receive(listOf(section("new_for_you", "audacity")), holdShown = true)
            .receive(listOf(section("new_for_you", "shogun")), holdShown = true)

        val reopened = held.releasePending()

        assertEquals(listOf("shogun"), reopened.works("new_for_you"))
        assertNull(reopened.pending)
    }

    @Test
    fun aRefreshThatMovesNoCardShowsAtOnceWithFreshCardData() {
        val shown = BrowseFeedState(published = true)
            .receive(listOf(section("new_for_you", "audacity", "kafes")), holdShown = true)

        val refreshed = shown.receive(
            listOf(FeedSection("new_for_you", "New series for you", listOf(item("audacity", "Audacity (2025)"), item("kafes")))),
            holdShown = true,
        )

        assertEquals("Audacity (2025)", refreshed.sections.single().items.first().media.name)
        assertNull(refreshed.pending)
    }

    @Test
    fun firstRowsAndRowsNobodyIsLookingAtShowAtOnce() {
        val first = BrowseFeedState().receive(listOf(section("new_for_you", "audacity")), holdShown = true)
        assertEquals(listOf("audacity"), first.works("new_for_you"))
        assertEquals(true, first.published)

        // The viewer went to Home from the menu; the Series tab is not on screen.
        val away = first.receive(listOf(section("new_for_you", "shogun")), holdShown = false)
        assertEquals(listOf("shogun"), away.works("new_for_you"))
        assertNull(away.pending)
    }

    @Test
    fun heldCardsTakeFreshDataAndContinueWatchingStaysCurrent() {
        val shown = listOf(
            section(CONTINUE_WATCHING_SECTION_ID, "lost"),
            section("your_genres", "fringe", "dark"),
        )
        val incoming = listOf(
            section(CONTINUE_WATCHING_SECTION_ID, "pitt", "lost"),
            FeedSection("your_genres", "Top picks for you", listOf(item("severance"), item("dark", "Dark (2017)"))),
        )

        val held = heldFeedRefresh(shown, incoming)

        assertEquals(listOf("pitt", "lost"), held.works(CONTINUE_WATCHING_SECTION_ID))
        assertEquals(listOf("fringe", "dark"), held.works("your_genres"))
        assertEquals("Dark (2017)", held.single { it.id == "your_genres" }.items[1].media.name)
    }

    @Test
    fun releasedRowsKeepTheNewestContinueWatching() {
        val shown = listOf(section(CONTINUE_WATCHING_SECTION_ID, "pitt"), section("your_genres", "fringe"))
        val pending = listOf(section(CONTINUE_WATCHING_SECTION_ID, "lost"), section("your_genres", "severance"))

        val released = releasedFeedRefresh(shown, pending)

        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "your_genres"), released.map(FeedSection::id))
        assertEquals(listOf("pitt"), released.works(CONTINUE_WATCHING_SECTION_ID))
        assertEquals(listOf("severance"), released.works("your_genres"))
    }

    @Test
    fun notInterestedRemovesTheTitleFromHeldRowsToo() {
        val held = BrowseFeedState(published = true)
            .receive(listOf(section("new_for_you", "audacity", "kafes")), holdShown = true)
            .receive(listOf(section("new_for_you", "kafes", "shogun")), holdShown = true)

        val filtered = held.withoutCanonicalWork("kafes")

        assertEquals(listOf("audacity"), filtered.works("new_for_you"))
        assertEquals(listOf("shogun"), filtered.pending!!.works("new_for_you"))
    }

    @Test
    fun homeHoldsANewerRefreshAndReleasesItWithItsCursor() {
        val shown = ContinuationFeedState().finishLoad(
            7L,
            listOf(section(CONTINUE_WATCHING_SECTION_ID, "lost"), section("picks_for_you", "fringe", "dark")),
            nextCursor = "old-page-two",
        )

        val held = shown.finishHeldLoad(
            7L,
            listOf(section(CONTINUE_WATCHING_SECTION_ID, "pitt", "lost"), section("picks_for_you", "severance")),
            nextCursor = "new-page-two",
        )

        assertEquals(listOf("pitt", "lost"), held.sections.works(CONTINUE_WATCHING_SECTION_ID))
        assertEquals(listOf("fringe", "dark"), held.sections.works("picks_for_you"))
        assertEquals("old-page-two", held.nextCursor)

        val reopened = held.releasePending()
        assertEquals(listOf("pitt", "lost"), reopened.sections.works(CONTINUE_WATCHING_SECTION_ID))
        assertEquals(listOf("severance"), reopened.sections.works("picks_for_you"))
        assertEquals("new-page-two", reopened.nextCursor)
        assertNull(reopened.pendingSections)
    }

    @Test
    fun homeShowsAtOnceWhenNothingWouldMove() {
        val shown = ContinuationFeedState().finishLoad(7L, listOf(section("picks_for_you", "fringe")))
        val sameCards = shown.finishHeldLoad(
            7L, listOf(section(CONTINUE_WATCHING_SECTION_ID, "lost"), section("picks_for_you", "fringe")),
        )
        assertEquals(listOf(CONTINUE_WATCHING_SECTION_ID, "picks_for_you"), sameCards.sections.map(FeedSection::id))
        assertNull(sameCards.pendingSections)

        // Only Continue watching on screen so far: the first recommendation rows show at once.
        val firstPicks = ContinuationFeedState()
            .finishLoad(7L, listOf(section(CONTINUE_WATCHING_SECTION_ID, "lost")))
            .finishHeldLoad(7L, listOf(section(CONTINUE_WATCHING_SECTION_ID, "lost"), section("picks_for_you", "fringe")))
        assertEquals(listOf("fringe"), firstPicks.sections.works("picks_for_you"))
        assertNull(firstPicks.pendingSections)
    }

    @Test
    fun anotherProviderDropsHeldHomeRows() {
        val held = ContinuationFeedState()
            .finishLoad(7L, listOf(section("picks_for_you", "fringe")))
            .finishHeldLoad(7L, listOf(section("picks_for_you", "severance")))

        assertEquals(listOf("severance"), held.beginLoad(7L).pendingSections!!.works("picks_for_you"))
        assertNull(held.beginLoad(9L).pendingSections)
        assertNull(held.failLoad(9L, "failed").pendingSections)
    }

    private fun BrowseFeedState.works(sectionId: String) = sections.works(sectionId)

    private fun List<FeedSection>.works(sectionId: String) =
        single { it.id == sectionId }.items.map(FeedItem::canonicalWorkId)

    private fun section(id: String, vararg works: String) = FeedSection(id, id, works.map { item(it) })

    private fun item(work: String, name: String = work) = FeedItem(
        id = "profile:$work",
        continuationType = FeedContinuationType.START,
        media = MediaEntry(
            id = "7:series:$work",
            providerId = 7L,
            remoteId = work,
            type = ContentType.SERIES,
            categoryRemoteId = "",
            name = name,
        ),
        canonicalWorkId = work,
    )
}
