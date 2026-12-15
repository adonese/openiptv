package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.*
import org.junit.Assert.*
import org.junit.Test

class LiveLibraryRecommendationsTest {
    private val now = 1_800_000_000_000L
    private fun channel(id: String, provider: Long = 1L) =
        MediaEntry(id, provider, id, ContentType.LIVE, name = id, categoryRemoteId = "news")

    @Test fun favoriteOutsideTheLoadedPageAppearsBeforeCatalogChannels() {
        val favorite = channel("saved").copy(favorite = true)
        val state = LibraryState(items = listOf(channel("first")), favoriteItems = listOf(favorite))
        assertEquals(favorite, liveLibraryRecommendations(state, now).first())
    }

    @Test fun explicitFiltersAndOtherLibrariesDoNotShowGlobalLivePicks() {
        val state = LibraryState(items = listOf(channel("live")))
        val filters = listOf(
            LibraryFilter(query = "news"), LibraryFilter(categoryRemoteId = "news"),
            LibraryFilter(favoritesOnly = true), LibraryFilter(showHidden = true),
        )
        filters.forEach { assertTrue(liveLibraryRecommendations(state.copy(filter = it), now).isEmpty()) }
        assertTrue(liveLibraryRecommendations(state.copy(type = ContentType.MOVIE), now).isEmpty())
    }

    @Test fun providerSelectionAndHiddenPreferencesApplyToFavoriteSeedsToo() {
        val visible = channel("visible")
        val other = channel("other", 2).copy(favorite = true)
        val hidden = channel("hidden").copy(favorite = true, userHidden = true)
        val state = LibraryState(filter = LibraryFilter(providerId = 1),
            items = listOf(visible, other), favoriteItems = listOf(hidden, other))
        assertEquals(listOf(visible), liveLibraryRecommendations(state, now))
    }
    @Test fun rankedProgrammesOutsideTheCatalogPageKeepTheirOrderAndCurrentControls() {
        val unseen = channel("programme-match")
        val recent = channel("recent")
        val hidden = channel("hidden").copy(userHidden = true)
        val state = LibraryState(items = listOf(channel("provider-first")),
            liveRecommendationItems = listOf(unseen, hidden, recent))
        assertEquals(listOf(unseen, recent), liveLibraryRecommendations(state, now))
        val app = AppUiState(route = AppRoute.Library(ContentType.LIVE), library = state)
        assertTrue(app.withFavorite(unseen.id, true).library.liveRecommendationItems.first().favorite)
    }

    @Test fun lateRecommendationsCannotCrossProviderOrFilterChanges() {
        val request = LibraryLoadRequest(ContentType.LIVE, null, LibraryFilter())
        val state = AppUiState(route = AppRoute.Library(ContentType.LIVE),
            library = LibraryState(loadedRequest = request))
        val pick = channel("pick")
        assertEquals(listOf(pick), state.applyLibraryLiveRecommendations(request, listOf(pick))?.library?.liveRecommendationItems)
        assertNull(state.copy(selectedProviderId = 2L).applyLibraryLiveRecommendations(request, listOf(pick)))
        assertNull(state.copy(library = state.library.copy(filter = LibraryFilter(query = "News")))
            .applyLibraryLiveRecommendations(request, listOf(pick)))
        assertNull(state.copy(route = AppRoute.Home).applyLibraryLiveRecommendations(request, listOf(pick)))
    }


    @Test fun kidsViewerNeverFallsBackToGenericLiveCards() {
        val news = channel("news-1").copy(favorite = true)
        val categories = listOf(
            Category(providerId = 1, remoteId = "news", name = "News", type = ContentType.LIVE),
            Category(providerId = 1, remoteId = "kids", name = "Kids & Family", type = ContentType.LIVE),
        )
        val empty = LibraryState(items = listOf(channel("news-2")), favoriteItems = listOf(news), categories = categories)
        // The ordinary viewer still gets the general ranking...
        assertTrue(liveLibraryRecommendations(empty, now).isNotEmpty())
        // ...but an empty Kids result stays empty instead of showing news or favourites.
        assertTrue(liveLibraryRecommendations(empty, now, kidsViewer = true).isEmpty())
        val cartoons = channel("toons").copy(categoryRemoteId = "kids")
        val withPicks = empty.copy(liveRecommendationItems = listOf(news, cartoons))
        assertEquals(listOf(cartoons), liveLibraryRecommendations(withPicks, now, kidsViewer = true))
    }
}
