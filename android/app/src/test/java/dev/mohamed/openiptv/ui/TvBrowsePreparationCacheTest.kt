package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvBrowsePreparationCacheTest {
    @Test
    fun retainsTheLastProjectionPerSurfaceAndEvictsTheLeastRecentlyUsed() {
        val cache = TvBrowsePreparationCache(maxEntries = 2)
        val movies = Any()
        cache.put("movies", listOf(1), movies)
        cache.put("series", listOf(2), Any())
        cache.get("movies")
        cache.put("live", listOf(3), Any())
        assertSame(movies, cache.get("movies")?.projection)
        assertNull(cache.get("series"))
        assertEquals(2, cache.size)
    }

    @Test
    fun inputsMatchByIdentityOrValue() {
        val items = listOf("a", "b")
        assertTrue(sameTvBrowseInputs(listOf(items, 1L), listOf(items, 1L)))
        assertTrue(sameTvBrowseInputs(listOf(listOf("a", "b")), listOf(listOf("a", "b"))))
        assertFalse(sameTvBrowseInputs(listOf(items), listOf(listOf("a"))))
        assertFalse(sameTvBrowseInputs(listOf(items), listOf(items, null)))
    }

    @Test
    fun relockFiltersStaleCardsBeforeChoosingShelvesAndFocusedArtwork() {
        fun card(id: String, locked: Boolean) = TvBrowseItem(
            key = id,
            entry = MediaEntry(
                id = id, providerId = 1L, remoteId = id, type = ContentType.MOVIE,
                name = id, locked = locked,
            ),
            displayTitle = id,
            metadata = "",
        )
        val publicCard = card("public", locked = false)
        val lockedCard = card("locked", locked = true)
        val publicShelf = TvBrowseShelf("public", "Public", listOf(publicCard))
        val shelves = listOf(
            TvBrowseShelf("locked", "Locked", listOf(lockedCard)),
            TvBrowseShelf("mixed", "Mixed", listOf(lockedCard, publicCard)),
            publicShelf,
            TvBrowseShelf("empty", "Empty", emptyList()),
        )

        val restricted = tvBrowseShelvesForVisibility(shelves, lockedContentVisible = false)
        assertEquals(listOf("mixed", "public"), restricted.map { it.key })
        assertEquals(listOf(publicCard), restricted.first().items)
        assertSame(publicShelf, restricted.last())
        assertEquals(2, shelves[1].items.size)
        assertEquals(shelves.take(3), tvBrowseShelvesForVisibility(shelves, lockedContentVisible = true))
    }

    @Test
    fun relockAlsoHidesSeriesArtworkWhenOnlyTheContinuationParentIsLocked() {
        val episode = MediaEntry(
            id = "episode", providerId = 1L, remoteId = "episode", type = ContentType.EPISODE,
            name = "Episode", locked = false,
        )
        val parent = episode.copy(id = "series", remoteId = "series", type = ContentType.SERIES, locked = true)
        val discovery = FeedItem(
            "continue", FeedContinuationType.CONTINUE, episode, parentSeries = parent,
        ).continuationDiscoveryEntry(seriesTitle = "Locked series")
        val shelf = TvBrowseShelf(
            "continue", "Continue watching",
            listOf(TvBrowseItem("continue", discovery, "Locked series", "")),
        )

        assertEquals(episode.id, discovery.id)
        assertTrue(discovery.locked)
        assertTrue(tvBrowseShelvesForVisibility(listOf(shelf), lockedContentVisible = false).isEmpty())
        assertEquals(listOf(shelf), tvBrowseShelvesForVisibility(listOf(shelf), lockedContentVisible = true))
    }

    @Test
    fun restoredTabsStayFreshLongerThanTabNavigation() {
        val refreshedAt = 1_000L
        val afterWatching = refreshedAt + 3 * 60_000L
        assertEquals(
            RestoredRouteLoadDecision.REFRESH_STALE_SNAPSHOT,
            restoredRouteLoadDecision(true, refreshedAt, afterWatching),
        )
        assertEquals(
            RestoredRouteLoadDecision.USE_FRESH_SNAPSHOT,
            restoredRouteLoadDecision(true, refreshedAt, afterWatching, RESTORED_ROUTE_SNAPSHOT_FRESHNESS_MS),
        )
    }
}
