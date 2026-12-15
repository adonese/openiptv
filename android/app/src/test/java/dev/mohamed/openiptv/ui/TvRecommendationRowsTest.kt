package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentation
import org.junit.Assert.assertEquals
import org.junit.Test

class TvRecommendationRowsTest {
    private val identity: (FeedItem) -> List<String> = { listOf(it.canonicalWorkId) }

    @Test
    fun continueWatchingLeadsAndTheListFollowsThePersonalRows() {
        val rows = tvRecommendationRows(
            continuation = listOf(railEntry("continue_watching", item("lost"))),
            sections = listOf(
                section("because_you_watched:lost", "Because you watched Lost", "fringe", "dark"),
                section("your_genres", "Top picks for you", "hacks"),
                section("new_for_you", "New series for you", "audacity"),
                section("language:tr", "Turkish series", "kafes"),
            ),
            hasFavorites = true,
            identityKeys = identity,
        )

        assertEquals(
            listOf(
                "Continue watching", "Because you watched Lost", "Top picks for you", "My list",
                "New series for you", "Turkish series",
            ),
            rows.map(::title),
        )
    }

    @Test
    fun moviesUseTheSameRowsAsSeries() {
        val rows = tvRecommendationRows(
            continuation = listOf(railEntry("continue_watching", item("heat"))),
            sections = listOf(
                section("continue_watching", "Continue watching", "heat"),
                section("because_you_watched:heat", "Because you watched Heat", "collateral", "thief"),
                section("your_genres", "Top picks for you", "ronin"),
                section("new_for_you", "New movies for you", "civil-war"),
                section("language:fr", "French movies", "le-samourai"),
                section("explore", "Explore something different", "paddington"),
                section("diverse_popular", "Popular around the world", "rrr"),
            ),
            hasFavorites = true,
            identityKeys = identity,
        )

        assertEquals(
            listOf(
                "Continue watching", "Because you watched Heat", "Top picks for you", "My list",
                "New movies for you", "French movies", "Explore something different", "Popular around the world",
            ),
            rows.map(::title),
        )
    }

    @Test
    fun moviesWithoutPersonalRowsShowMyListRightAfterContinueWatching() {
        // What the server sent for movies on 2026-11-06: no Because you watched, no Top picks.
        val sections = listOf(
            section("continue_watching", "Continue watching", "gbu"),
            section("new_for_you", "New movies for you", "love"),
            section("language:ar", "Arabic movies", "minha"),
            section("language:es", "Spanish movies", "apocalipsis"),
            section("explore", "Explore something different", "paddington"),
            section("diverse_popular", "Popular around the world", "rrr"),
        )
        val continuation = listOf(railEntry("continue_watching", item("gbu")))

        assertEquals(
            listOf(
                "Continue watching", "My list", "New movies for you", "Arabic movies", "Spanish movies",
                "Explore something different", "Popular around the world",
            ),
            tvRecommendationRows(continuation, sections, hasFavorites = true, identityKeys = identity).map(::title),
        )
        // No movie favourites: no My list row.
        assertEquals(
            listOf(
                "Continue watching", "New movies for you", "Arabic movies", "Spanish movies",
                "Explore something different", "Popular around the world",
            ),
            tvRecommendationRows(continuation, sections, hasFavorites = false, identityKeys = identity).map(::title),
        )
    }

    @Test
    fun onlyMoviesAndSeriesHaveRecommendationRows() {
        val loaded = BrowseFeedState(published = true)
        val state = AppUiState(libraryBrowse = mapOf(ContentType.MOVIE to loaded))

        assertEquals(loaded, state.browseFeed(ContentType.MOVIE))
        // A tab not loaded yet starts supported, so TV skips its catalog page until the server answers.
        assertEquals(BrowseFeedState(), state.browseFeed(ContentType.SERIES))
        assertEquals(null, state.browseFeed(ContentType.LIVE))
        assertEquals(null, state.browseFeed(ContentType.EPISODE))
    }

    @Test
    fun withoutPersonalRowsTheListFollowsContinueWatching() {
        val rows = tvRecommendationRows(
            continuation = listOf(railEntry("continue_watching", item("lost"))),
            sections = listOf(
                section("new_for_you", "New series for you", "audacity"),
                section("diverse_popular", "Popular around the world", "taskmaster"),
            ),
            hasFavorites = true,
            identityKeys = identity,
        )

        assertEquals(
            listOf("Continue watching", "My list", "New series for you", "Popular around the world"),
            rows.map(::title),
        )
    }

    @Test
    fun aWorkAppearsOnceRowsAreCappedAndEmptyRowsAreDropped() {
        val rows = tvRecommendationRows(
            continuation = listOf(railEntry("continue_watching", item("lost"))),
            sections = listOf(
                // The server's own Continue watching is replaced by the local one.
                section("continue_watching", "Continue watching", "lost", "other"),
                section("because_you_watched:lost", "Because you watched Lost", "lost", "fringe", "dark", "oa"),
                section("explore", "Explore something different", "fringe"),
            ),
            hasFavorites = false,
            rowLimit = 2,
            identityKeys = identity,
        )

        assertEquals(listOf("Continue watching", "Because you watched Lost"), rows.map(::title))
        val recommended = rows[1] as TvRecommendationRow.Recommendations
        assertEquals(listOf("fringe", "dark"), recommended.entries.map { it.item.canonicalWorkId })
    }

    @Test
    fun favoritesKeepOneCardPerTitle() {
        val blackBird = series("black-bird-4k", "Black Bird", year = 2022)
        val blackBirdHd = series("black-bird-hd", "Black Bird", year = null)
        val oldShow = series("office-us", "The Office", year = 2005)
        val ukShow = series("office-uk", "The Office", year = 2001)

        val kept = listOf(blackBird, blackBirdHd, oldShow, ukShow)
            .map { it to presentation(it.name) }
            .distinctFavoriteWorks()
            .map { it.first.id }

        assertEquals(listOf(blackBird.id, oldShow.id, ukShow.id), kept)
    }

    private fun title(row: TvRecommendationRow): String = when (row) {
        TvRecommendationRow.Favorites -> "My list"
        is TvRecommendationRow.Recommendations -> row.title
    }

    private fun section(id: String, title: String, vararg works: String) =
        FeedSection(id = id, title = title, items = works.map(::item))

    private fun railEntry(sectionId: String, item: FeedItem) = TvPersonalizedRailEntry(sectionId, "", item)

    private fun item(work: String) = FeedItem(
        id = "profile:$work",
        continuationType = FeedContinuationType.START,
        media = series(work, work, year = null),
        canonicalWorkId = work,
    )

    private fun series(id: String, name: String, year: Int?) = MediaEntry(
        id = "7:series:$id",
        providerId = 7L,
        remoteId = id,
        type = ContentType.SERIES,
        categoryRemoteId = "",
        name = name,
        year = year,
    )

    private fun presentation(title: String) = MediaPresentation(
        rawTitle = title,
        displayTitle = title,
        canonicalTitle = title,
    )
}
