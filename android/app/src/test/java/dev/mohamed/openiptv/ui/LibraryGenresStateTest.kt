package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaGenre
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryGenresStateTest {
    private val genres = listOf(
        MediaGenre("drama", "Drama", 5123),
        MediaGenre("animation", "Animation", 300),
        MediaGenre("anime", "Anime", 250),
        MediaGenre("family", "Family", 120),
        MediaGenre("kids", "Kids", 80),
        MediaGenre("western", "Western", 0),
    )

    @Test
    fun theRailKeepsTheCatalogsOrderAndDropsEmptyGenres() {
        assertEquals(
            listOf("drama", "animation", "anime", "family", "kids"),
            libraryGenreRail(genres, kidsViewer = false).map(MediaGenre::id),
        )
    }

    @Test
    fun aKidsViewerBrowsesKidsFamilyAndAnimationOnly() {
        assertEquals(
            listOf("animation", "family", "kids"),
            libraryGenreRail(genres, kidsViewer = true).map(MediaGenre::id),
        )
    }

    @Test
    fun aChoiceTheRailNoLongerListsFallsBackToForYou() {
        val rail = libraryGenreRail(genres, kidsViewer = true)
        assertEquals("kids", LibraryGenresState(genres = genres, selected = "kids").shownGenre(rail))
        assertNull(LibraryGenresState(genres = genres, selected = "drama").shownGenre(rail))
        assertNull(LibraryGenresState(genres = genres).shownGenre(rail))
    }

    @Test
    fun aFurtherPageAddsOnlyNewTitlesAfterTheShownOnes() {
        val first = LibraryGenreTitles(loadingMore = true).withPage(listOf(movie("a"), movie("b")), "c1", more = false, now = 1L)
        val second = first.copy(loadingMore = true, loadMoreError = "failed")
            .withPage(listOf(movie("b"), movie("c")), null, more = true, now = 2L)

        assertEquals(listOf("a", "b", "c"), second.items.map(MediaEntry::remoteId))
        assertNull(second.nextCursor)
        assertNull(second.loadMoreError)
        assertFalse(second.loadingMore)
        assertTrue(second.loaded)
    }

    @Test
    fun aFirstPageReplacesTheTitles() {
        val shown = LibraryGenreTitles(items = listOf(movie("old")), loaded = true)
        val reread = shown.withPage(listOf(movie("new"), movie("new")), "next", more = false, now = 3L)

        assertEquals(listOf("new"), reread.items.map(MediaEntry::remoteId))
        assertEquals("next", reread.nextCursor)
        assertEquals(3L, reread.loadedAtElapsedMs)
    }

    @Test
    fun ownershipFollowsSourceLockAndAccount() {
        val state = LibraryGenresState(providerId = 7L, includeLocked = false, boundaryEpoch = 2L)
        assertTrue(state.ownedBy(7L, false, 2L))
        assertFalse(state.ownedBy(8L, false, 2L))
        assertFalse(state.ownedBy(7L, true, 2L))
        assertFalse(state.ownedBy(7L, false, 3L))
    }

    @Test
    fun theHeaderCountsMoviesAndSeries() {
        assertEquals("1 movie", libraryGenreCountLabel(ContentType.MOVIE, 1))
        assertEquals("42 movies", libraryGenreCountLabel(ContentType.MOVIE, 42))
        assertEquals("1 series", libraryGenreCountLabel(ContentType.SERIES, 1))
        assertEquals("42 series", libraryGenreCountLabel(ContentType.SERIES, 42))
    }

    private fun movie(id: String) = MediaEntry(
        id = "1:movie:$id",
        providerId = 1L,
        remoteId = id,
        type = ContentType.MOVIE,
        name = id,
    )
}
