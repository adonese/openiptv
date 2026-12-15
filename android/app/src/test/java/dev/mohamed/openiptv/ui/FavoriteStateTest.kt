package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteStateTest {
    @Test
    fun favoriteResultUpdatesVisibleCopiesAndTheActivePlayer() {
        val entry = MediaEntry(
            id = "1:movie:10",
            providerId = 1L,
            remoteId = "10",
            type = ContentType.MOVIE,
            name = "Movie",
        )
        val state = AppUiState(
            homeRows = listOf(HomeRow("Movies", listOf(entry))),
            library = LibraryState(
                type = ContentType.MOVIE,
                filter = LibraryFilter(providerId = entry.providerId),
                items = listOf(entry),
                loadedRequest = LibraryLoadRequest(
                    type = ContentType.MOVIE,
                    providerId = entry.providerId,
                    filter = LibraryFilter(providerId = entry.providerId),
                ),
            ),
            searchResults = listOf(entry),
            details = DetailsState(entry = entry),
            currentPlayback = PlaybackSpec(
                mediaId = entry.id,
                title = entry.name,
                uri = "https://media.invalid/movie.mp4",
            ),
        )

        val favorited = state.withFavorite(entry.id, true)

        assertTrue(favorited.homeRows.single().items.single().favorite)
        assertTrue(favorited.library.items.single().favorite)
        assertTrue(favorited.library.favoriteItems.single().favorite)
        assertTrue(favorited.searchResults.single().favorite)
        assertTrue(favorited.details.entry?.favorite == true)
        assertTrue(favorited.currentPlayback?.favorite == true)

        val removed = favorited.withFavorite(entry.id, false)
        assertFalse(removed.currentPlayback?.favorite == true)
        assertTrue(removed.library.favoriteItems.isEmpty())
    }
}
