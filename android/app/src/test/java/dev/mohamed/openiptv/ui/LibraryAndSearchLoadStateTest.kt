package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryAndSearchLoadStateTest {
    @Test
    fun liveLibraryLoadsUseBoundedInitialLimit() {
        assertEquals(1_000, libraryMediaLoadLimit(ContentType.LIVE))
        assertEquals(5_000, libraryMediaLoadLimit(ContentType.MOVIE))
        assertEquals(5_000, libraryMediaLoadLimit(ContentType.SERIES))
        assertEquals(60, libraryCachedBootstrapLimit(ContentType.LIVE))
        assertEquals(60, libraryCachedBootstrapLimit(ContentType.MOVIE))
        assertEquals(60, libraryCachedBootstrapLimit(ContentType.SERIES))
        assertEquals(8, LIBRARY_LIVE_PROGRAM_CONTEXT_LIMIT)
        assertTrue(LIBRARY_LIVE_PROGRAM_CONTEXT_LIMIT < LIVE_PROGRAM_CONTEXT_LIMIT)
    }

    @Test
    fun liveProgramContextPrioritizesFavoriteChannelsOutsideTheCatalogPage() {
        val favorite = media("favorite", ContentType.LIVE).copy(favorite = true)
        val catalog = media("catalog", ContentType.LIVE)
        val state = LibraryState(
            type = ContentType.LIVE,
            items = listOf(catalog),
            favoriteItems = listOf(favorite),
        )

        assertEquals(
            listOf(favorite.id, catalog.id),
            libraryLiveProgramContextChannels(state, limit = 2).map(MediaEntry::id),
        )
    }

    @Test
    fun remoteLibraryPagesAppendWithoutDuplicatingRows() {
        val first = media("first", ContentType.MOVIE)
        val second = media("second", ContentType.MOVIE)
        val initial = LibraryState(
            type = ContentType.MOVIE,
            filter = LibraryFilter(providerId = 7L),
            items = listOf(first),
            nextCursor = "500",
        )

        val (loading, request) = requireNotNull(initial.prepareMoreLoad(providerId = 7L))

        assertTrue(loading.loadingMore)
        assertNull(loading.prepareMoreLoad(providerId = 7L))

        val loaded = loading.applyMoreLoadResult(
            request = request,
            currentProviderId = 7L,
            loadedItems = listOf(first, second),
            newCursor = "1000",
        )

        requireNotNull(loaded)
        assertFalse(loaded.loadingMore)
        assertEquals(listOf(first, second), loaded.items)
        assertEquals("1000", loaded.nextCursor)
    }

    @Test
    fun partialRefreshKeepsPreviouslyLoadedPagesAndUsesTheNewCursor() {
        val first = media("first", ContentType.MOVIE)
        val later = media("later-page", ContentType.MOVIE)
        val request = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter(providerId = 7L))
        val published = LibraryState(
            type = request.type,
            filter = request.filter,
            items = listOf(first, later),
            loadedRequest = request,
            nextCursor = "old-later-page-cursor",
        )
        val updatedFirst = first.copy(name = "Updated first")
        val newItem = media("new", ContentType.MOVIE)

        val refreshed = requireNotNull(published.applyLoadResult(
            request, 7L, emptyList(), listOf(newItem, updatedFirst), emptyMap(),
            nextCursor = "new-first-page-cursor",
        ))

        assertEquals(listOf(updatedFirst, later, newItem), refreshed.items)
        assertEquals("new-first-page-cursor", refreshed.nextCursor)
        assertEquals(setOf(later.id), refreshed.pendingRefreshItemIds)
    }

    @Test
    fun refreshedLaterPagesUpdateRetainedTilesAndRemoveDeletedTitlesAtExhaustion() {
        val first = media("first", ContentType.MOVIE)
        val later = media("later-page", ContentType.MOVIE)
        val removed = media("removed", ContentType.MOVIE)
        val request = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter(providerId = 7L))
        val published = LibraryState(
            type = request.type,
            filter = request.filter,
            items = listOf(first, later, removed),
            loadedRequest = request,
        )
        val refreshed = requireNotNull(published.applyLoadResult(
            request, 7L, emptyList(), listOf(first), emptyMap(), nextCursor = "fresh-page-2",
        ))
        val (pageLoading, pageRequest) = requireNotNull(refreshed.prepareMoreLoad(7L))
        val updatedLater = later.copy(name = "Refreshed later title")
        val middle = requireNotNull(pageLoading.applyMoreLoadResult(
            pageRequest, 7L, listOf(updatedLater), "fresh-page-3",
        ))

        assertEquals(listOf(first, updatedLater, removed), middle.items)
        assertEquals(setOf(removed.id), middle.pendingRefreshItemIds)

        val (lastLoading, lastRequest) = requireNotNull(middle.prepareMoreLoad(7L))
        val finalItem = media("final", ContentType.MOVIE)
        val complete = requireNotNull(lastLoading.applyMoreLoadResult(
            lastRequest, 7L, listOf(finalItem), null,
        ))

        assertEquals(listOf(first, updatedLater, finalItem), complete.items)
        assertTrue(complete.pendingRefreshItemIds.isEmpty())
    }

    @Test
    fun completeRefreshRemovesMissingTitlesAndRetainsTheSurvivingOrder() {
        val removed = media("removed", ContentType.MOVIE)
        val first = media("first", ContentType.MOVIE)
        val second = media("second", ContentType.MOVIE)
        val request = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter(providerId = 7L))
        val published = LibraryState(
            type = request.type,
            filter = request.filter,
            items = listOf(removed, first, second),
            loadedRequest = request,
        )

        val refreshed = requireNotNull(published.applyLoadResult(
            request, 7L, emptyList(), listOf(second, first), emptyMap(),
        ))

        assertEquals(listOf(first, second), refreshed.items)
        assertNull(refreshed.nextCursor)
    }

    @Test
    fun changedFilterRefreshReplacesThePreviousLibraryInsteadOfMerging() {
        val previousRequest = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter(providerId = 7L))
        val currentRequest = previousRequest.copy(filter = previousRequest.filter.copy(query = "new"))
        val published = LibraryState(
            type = currentRequest.type,
            filter = currentRequest.filter,
            items = listOf(media("previous-filter", ContentType.MOVIE)),
            loadedRequest = previousRequest,
            pendingRefreshItemIds = setOf("previous-filter"),
        )
        val newItem = media("new-filter", ContentType.MOVIE)

        val refreshed = requireNotNull(published.applyLoadResult(
            currentRequest, 7L, emptyList(), listOf(newItem), emptyMap(), nextCursor = "next",
        ))

        assertEquals(listOf(newItem), refreshed.items)
        assertTrue(refreshed.pendingRefreshItemIds.isEmpty())
    }

    @Test
    fun changedProviderRefreshReplacesThePreviousLibraryInsteadOfMerging() {
        val previousRequest = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter(providerId = 7L))
        val currentRequest = previousRequest.copy(providerId = 8L, filter = LibraryFilter(providerId = 8L))
        val published = LibraryState(
            type = currentRequest.type,
            filter = currentRequest.filter,
            items = listOf(media("previous-provider", ContentType.MOVIE)),
            loadedRequest = previousRequest,
            pendingRefreshItemIds = setOf("previous-provider"),
        )
        val newItem = media("new-provider", ContentType.MOVIE).copy(providerId = 8L)

        val refreshed = requireNotNull(published.applyLoadResult(
            currentRequest, 8L, emptyList(), listOf(newItem), emptyMap(), nextCursor = "next",
        ))

        assertEquals(listOf(newItem), refreshed.items)
        assertTrue(refreshed.pendingRefreshItemIds.isEmpty())
    }

    @Test
    fun staleRemoteLibraryPageIsIgnoredAfterFilterChanges() {
        val initial = LibraryState(
            type = ContentType.MOVIE,
            filter = LibraryFilter(providerId = 7L),
            nextCursor = "500",
        )
        val (loading, request) = requireNotNull(initial.prepareMoreLoad(providerId = 7L))
        val changed = loading.copy(filter = loading.filter.copy(query = "avatar"))

        assertNull(changed.applyMoreLoadResult(request, 7L, listOf(media("avatar", ContentType.MOVIE)), null))
    }

    @Test
    fun catalogGenerationChangeKeepsTheShownRowsWhileTheFirstPageReloads() {
        val item = media("first", ContentType.MOVIE)
        val category = Category(providerId = 7L, remoteId = "new", name = "New", type = ContentType.MOVIE)
        val loadedRequest = LibraryLoadRequest(ContentType.MOVIE, 7L, LibraryFilter(providerId = 7L))
        val initial = LibraryState(
            type = ContentType.MOVIE,
            filter = LibraryFilter(providerId = 7L),
            categories = listOf(category),
            items = listOf(item),
            favoriteItems = listOf(item.copy(favorite = true)),
            programs = mapOf(item.id to listOf(program("p1"))),
            nextCursor = "bound-generation-cursor",
            loadedRequest = loadedRequest,
        )
        val (loading, request) = requireNotNull(initial.prepareMoreLoad(providerId = 7L))

        val retained = requireNotNull(loading.retainThroughChangedSnapshot(request, currentProviderId = 7L))

        assertEquals(listOf(category), retained.categories)
        assertEquals(listOf(item), retained.items)
        assertEquals(listOf(item.copy(favorite = true)), retained.favoriteItems)
        assertEquals(loadedRequest, retained.loadedRequest)
        assertEquals("bound-generation-cursor", retained.nextCursor)
        assertFalse(retained.loadingMore)
        assertNull(retained.loadMoreError)
        // The reload keeps the rows on screen and replaces them through the stable refresh.
        val (reloading, reloadRequest) = retained.prepareLoad(ContentType.MOVIE, 7L, SortMode.NAME_ASC)
        assertEquals(listOf(item), reloading.items)
        val refreshed = media("fresh", ContentType.MOVIE)
        val reloaded = requireNotNull(
            reloading.applyLoadResult(reloadRequest, 7L, listOf(category), listOf(refreshed), emptyMap(), nextCursor = "new-generation"),
        )
        assertEquals(listOf(item, refreshed), reloaded.items)
        assertEquals(setOf(item.id), reloaded.pendingRefreshItemIds)
        assertEquals("new-generation", reloaded.nextCursor)
    }

    @Test
    fun staleGenerationSignalIsIgnoredAfterTheFilterChanges() {
        val initial = LibraryState(
            type = ContentType.MOVIE,
            filter = LibraryFilter(providerId = 7L),
            nextCursor = "bound-generation-cursor",
        )
        val (loading, request) = requireNotNull(initial.prepareMoreLoad(providerId = 7L))
        val changed = loading.copy(filter = loading.filter.copy(query = "avatar"))

        assertNull(changed.retainThroughChangedSnapshot(request, currentProviderId = 7L))
    }

    @Test
    fun restartingAnExpiredPageKeepsCurrentFiltersInsteadOfRestoringAnOlderTabCache() {
        val oldFilter = LibraryFilter(providerId = 7L, categoryRemoteId = "previous", categoryProviderId = 7L)
        val oldCache = LibraryState(
            type = ContentType.MOVIE,
            filter = oldFilter,
            items = listOf(media("old-category", ContentType.MOVIE)),
            loadedRequest = LibraryLoadRequest(ContentType.MOVIE, 7L, oldFilter),
        )
        val currentFilter = oldFilter.copy(categoryRemoteId = "selected", sortMode = SortMode.RATING)
        val current = oldCache.copy(
            filter = currentFilter,
            items = listOf(media("selected-category", ContentType.MOVIE)),
            loadedRequest = LibraryLoadRequest(ContentType.MOVIE, 7L, currentFilter),
            nextCursor = "expired-cursor",
        )
        val (loading, pageRequest) = requireNotNull(current.prepareMoreLoad(7L))
        val invalidated = requireNotNull(loading.retainThroughChangedSnapshot(pageRequest, 7L))

        val (_, restartedRequest) = libraryLoadBaseState(
            invalidated, oldCache, ContentType.MOVIE, 7L,
        ).prepareLoad(ContentType.MOVIE, 7L, SortMode.NAME_ASC)

        assertEquals(currentFilter, restartedRequest.filter)
        assertEquals("selected", restartedRequest.filter.categoryRemoteId)
        assertEquals(SortMode.RATING, restartedRequest.filter.sortMode)
    }

    @Test
    fun libraryLoadResultAppliesOnlyToMatchingRequest() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)
        val channel = media("bbc", ContentType.LIVE)
        val favorite = media("saved", ContentType.LIVE).copy(favorite = true)
        val category = Category(providerId = 7L, remoteId = "news", name = "News", type = ContentType.LIVE)

        val loaded = loading.applyLoadResult(
            request = request,
            currentProviderId = 7L,
            categories = listOf(category),
            items = listOf(channel),
            programs = emptyMap(),
            favoriteItems = listOf(favorite),
        )

        requireNotNull(loaded)
        assertFalse(loaded.loading)
        assertEquals(listOf(category), loaded.categories)
        assertEquals(listOf(channel), loaded.items)
        assertEquals(listOf(favorite), loaded.favoriteItems)
    }

    @Test
    fun cachedLibraryBootstrapPublishesContentWithoutCompletingTheRefresh() {
        val initial = LibraryState(type = ContentType.MOVIE)
        val (loading, request) = initial.prepareLoad(
            ContentType.MOVIE,
            providerId = 7L,
            defaultSort = SortMode.NEWEST,
        )
        val movie = media("cached", ContentType.MOVIE)
        val favorite = media("favorite", ContentType.MOVIE).copy(favorite = true)
        val category = Category(
            providerId = 7L,
            remoteId = "new",
            name = "New",
            type = ContentType.MOVIE,
        )

        val bootstrapped = loading.applyCachedBootstrap(
            request = request,
            currentProviderId = 7L,
            cachedCategories = listOf(category),
            cachedItems = listOf(movie),
            cachedFavoriteItems = listOf(favorite),
        )

        requireNotNull(bootstrapped)
        assertTrue(bootstrapped.loading)
        assertNull(bootstrapped.loadedRequest)
        assertEquals(listOf(category), bootstrapped.categories)
        assertEquals(listOf(movie), bootstrapped.items)
        assertEquals(listOf(favorite), bootstrapped.favoriteItems)

        val authoritative = bootstrapped.applyLoadResult(
            request = request,
            currentProviderId = 7L,
            categories = listOf(category),
            items = listOf(movie),
            programs = emptyMap(),
            favoriteItems = listOf(favorite),
            nextCursor = "next",
        )
        requireNotNull(authoritative)
        assertFalse(authoritative.loading)
        assertEquals(request, authoritative.loadedRequest)
        assertEquals("next", authoritative.nextCursor)
    }

    @Test
    fun cachedLibraryBootstrapCannotReplaceAnAlreadyPublishedSnapshot() {
        val request = LibraryLoadRequest(
            ContentType.MOVIE,
            providerId = 7L,
            filter = LibraryFilter(providerId = 7L),
        )
        val published = LibraryState(
            type = ContentType.MOVIE,
            filter = request.filter,
            items = listOf(media("fresh", ContentType.MOVIE)),
            loading = true,
            loadedRequest = request,
        )

        assertNull(
            published.applyCachedBootstrap(
                request = request,
                currentProviderId = 7L,
                cachedCategories = emptyList(),
                cachedItems = listOf(media("stale", ContentType.MOVIE)),
            ),
        )
    }

    @Test
    fun appLibraryLoadFailureIsIgnoredAfterRouteChanges() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, library = loading)

        assertNull(state.applyLibraryLoadFailure(request, "Library unavailable"))
    }

    @Test
    fun appLibraryLoadResultIsIgnoredAfterRouteChanges() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)
        val state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, library = loading)

        assertNull(state.applyLibraryLoadResult(request, emptyList(), listOf(media("bbc", ContentType.LIVE)), emptyMap()))
    }

    @Test
    fun staleLibraryResultIsIgnoredAfterFilterChanges() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)
        val changed = loading.copy(filter = loading.filter.copy(query = "sky"))

        assertNull(changed.applyLoadResult(request, currentProviderId = 7L, categories = emptyList(), items = listOf(media("bbc", ContentType.LIVE)), programs = emptyMap()))
    }

    @Test
    fun staleLibraryResultIsIgnoredAfterProviderChanges() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)

        assertNull(loading.applyLoadResult(request, currentProviderId = 8L, categories = emptyList(), items = listOf(media("bbc", ContentType.LIVE)), programs = emptyMap()))
    }

    @Test
    fun libraryLoadFailureClearsLoadingAndKeepsPersistentError() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)

        val failed = loading.applyLoadFailure(request, currentProviderId = 7L, message = "Library unavailable")

        requireNotNull(failed)
        assertFalse(failed.loading)
        assertEquals("Library unavailable", failed.error)
        assertEquals(emptyList<Category>(), failed.categories)
        assertEquals(emptyList<MediaEntry>(), failed.items)
        assertEquals(emptyMap<String, List<Program>>(), failed.programs)
    }

    @Test
    fun matchingLibraryRefreshFailureKeepsPublishedContent() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(providerId = 7L))
        val (firstLoading, firstRequest) = initial.prepareLoad(ContentType.LIVE, 7L, SortMode.NAME_ASC)
        val channel = media("bbc", ContentType.LIVE)
        val category = Category(providerId = 7L, remoteId = "news", name = "News", type = ContentType.LIVE)
        val published = requireNotNull(
            firstLoading.applyLoadResult(
                firstRequest,
                7L,
                listOf(category),
                listOf(channel),
                mapOf(channel.id to listOf(program("now"))),
            ),
        )
        val (refreshing, refreshRequest) = published.prepareLoad(ContentType.LIVE, 7L, SortMode.NAME_ASC)

        val failed = requireNotNull(refreshing.applyLoadFailure(refreshRequest, 7L, "Refresh unavailable"))

        assertEquals(listOf(category), failed.categories)
        assertEquals(listOf(channel), failed.items)
        assertEquals("Programme now", failed.programs[channel.id]?.single()?.title)
        assertEquals("Refresh unavailable", failed.error)
        assertFalse(failed.loading)
    }

    @Test
    fun changedLibraryFilterKeepsPublishedContentWhileReplacementLoads() {
        val channel = media("bbc", ContentType.LIVE)
        val publishedRequest = LibraryLoadRequest(
            ContentType.LIVE,
            providerId = 7L,
            filter = LibraryFilter(providerId = 7L),
        )
        val changedFilter = publishedRequest.filter.copy(query = "news")
        val published = LibraryState(
            type = ContentType.LIVE,
            filter = changedFilter,
            items = listOf(channel),
            loadedRequest = publishedRequest,
        )

        val (refreshing, request) = published.prepareLoad(ContentType.LIVE, 7L, SortMode.NAME_ASC)

        assertEquals(changedFilter, request.filter)
        assertEquals(listOf(channel), refreshing.items)
        assertTrue(refreshing.loading)
    }

    @Test
    fun staleLibraryFailureIsIgnoredAfterFilterChanges() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)
        val changed = loading.copy(filter = loading.filter.copy(query = "sky"))

        assertNull(changed.applyLoadFailure(request, currentProviderId = 7L, message = "Library unavailable"))
    }

    @Test
    fun staleLibraryFailureIsIgnoredAfterProviderChanges() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(query = "bbc"))
        val (loading, request) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)

        assertNull(loading.applyLoadFailure(request, currentProviderId = 8L, message = "Library unavailable"))
    }

    @Test
    fun prefixSelectionRetainsCompatibleCategoryAndClearsOnlyAnIncompatibleSelection() {
        val category = Category(
            providerId = 7L,
            remoteId = "news",
            name = "AR| News",
            type = ContentType.LIVE,
            prefix = "AR",
            description = "News",
        )
        val initial = LibraryState(
            type = ContentType.LIVE,
            filter = LibraryFilter(categoryRemoteId = category.remoteId, categoryProviderId = category.providerId),
            categories = listOf(category),
        )

        val compatible = initial.selectCategoryPrefix(LibraryCategoryPrefix(7L, "AR"))
        val incompatible = initial.selectCategoryPrefix(LibraryCategoryPrefix(7L, "UK"))
        val unfiltered = compatible.selectCategoryPrefix(null)

        assertEquals(category.remoteId, compatible.filter.categoryRemoteId)
        assertEquals(category.providerId, compatible.filter.categoryProviderId)
        assertNull(incompatible.filter.categoryRemoteId)
        assertNull(incompatible.filter.categoryProviderId)
        assertEquals(category.remoteId, unfiltered.filter.categoryRemoteId)
        assertEquals(category.providerId, unfiltered.filter.categoryProviderId)
    }

    @Test
    fun newLibraryTypeUsesDefaultSortAndProvider() {
        val initial = LibraryState(
            type = ContentType.LIVE,
            filter = LibraryFilter(query = "bbc", sortMode = SortMode.NAME_DESC),
            categoryPrefix = LibraryCategoryPrefix(providerId = 7L, value = "AR"),
        )
        val (loading, request) = initial.prepareLoad(ContentType.MOVIE, providerId = 7L, defaultSort = SortMode.RATING)

        assertEquals(ContentType.MOVIE, loading.type)
        assertEquals(ContentType.MOVIE, request.type)
        assertEquals(LibraryFilter(providerId = 7L, sortMode = SortMode.RATING), loading.filter)
        assertNull(loading.categoryPrefix)
    }

    @Test
    fun searchResultAppliesOnlyToMatchingQueryAndProvider() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Search, searchQuery = "shield", selectedProviderId = 7L, searchLoading = true)
        val result = media("shield", ContentType.SERIES)
        val programs = mapOf(result.id to listOf(program("p1")))

        val loaded = state.applySearchResult(request, listOf(result), programs)

        requireNotNull(loaded)
        assertFalse(loaded.searchLoading)
        assertEquals(listOf(result), loaded.searchResults)
        assertEquals(programs, loaded.searchPrograms)
        assertNull(loaded.searchError)
        assertEquals(request, loaded.loadedSearchRequest)
    }

    @Test
    fun searchFailureClearsLoadingAndKeepsPersistentErrorForMatchingQueryAndProvider() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Search, searchQuery = "shield", selectedProviderId = 7L, searchLoading = true)

        val failed = state.applySearchFailure(request, "Search unavailable")

        requireNotNull(failed)
        assertFalse(failed.searchLoading)
        assertEquals(emptyList<MediaEntry>(), failed.searchResults)
        assertEquals(emptyMap<String, List<Program>>(), failed.searchPrograms)
        assertEquals("Search unavailable", failed.searchError)
        assertEquals(request, failed.loadedSearchRequest)
        assertEquals("Search unavailable", failed.message?.text)
    }

    @Test
    fun matchingSearchRefreshFailureKeepsPublishedResults() {
        val oldRequest = SearchLoadRequest(query = "shield", providerId = 7L, id = 10L)
        val result = media("shield", ContentType.SERIES)
        val loaded = AppUiState(
            route = AppRoute.Search,
            searchQuery = oldRequest.query,
            selectedProviderId = oldRequest.providerId,
            searchResults = listOf(result),
            loadedSearchRequest = oldRequest,
        )
        val prepared = loaded.prepareSearchLoad(oldRequest.query, requestId = 11L)

        val failed = requireNotNull(prepared.state.applySearchFailure(requireNotNull(prepared.request), "Refresh unavailable"))

        assertEquals(listOf(result), failed.searchResults)
        assertEquals(oldRequest, failed.loadedSearchRequest)
        assertEquals("Refresh unavailable", failed.searchError)
        assertFalse(failed.searchLoading)
    }

    @Test
    fun loadedSearchRouteRefreshDoesNotReloadSameQueryAndProvider() {
        val request = SearchLoadRequest(query = "bbc", providerId = 7L)
        val state = AppUiState(
            route = AppRoute.Search,
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchResults = listOf(media("bbc", ContentType.LIVE)),
            loadedSearchRequest = request,
        )

        assertFalse(state.shouldStartSearchLoad("bbc"))
    }

    @Test
    fun forcedSearchRefreshReloadsSameQueryAndProvider() {
        val request = SearchLoadRequest(query = "bbc", providerId = 7L)
        val state = AppUiState(
            route = AppRoute.Search,
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchResults = listOf(media("bbc", ContentType.LIVE)),
            loadedSearchRequest = request,
        )

        assertTrue(state.shouldStartSearchLoad("bbc", force = true))
    }

    @Test
    fun searchRetryCanReloadFailedSameQuery() {
        val request = SearchLoadRequest(query = "bbc", providerId = 7L)
        val state = AppUiState(
            route = AppRoute.Search,
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchError = "Search unavailable",
            loadedSearchRequest = request,
        )

        assertFalse(state.shouldStartSearchLoad("bbc"))
        assertTrue(state.shouldStartSearchLoad("bbc", force = true))
    }

    @Test
    fun staleSearchFailureIsIgnoredAfterQueryChanges() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Search, searchQuery = "shields", selectedProviderId = 7L, searchLoading = true)

        assertNull(state.applySearchFailure(request, "Search unavailable"))
    }

    @Test
    fun staleSearchFailureIsIgnoredAfterRouteChanges() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Home, searchQuery = "shield", selectedProviderId = 7L, searchLoading = true)

        assertNull(state.applySearchFailure(request, "Search unavailable"))
    }

    @Test
    fun staleSearchResultIsIgnoredAfterRouteChanges() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Home, searchQuery = "shield", selectedProviderId = 7L, searchLoading = true)

        assertNull(state.applySearchResult(request, listOf(media("shield", ContentType.SERIES))))
    }

    @Test
    fun visibleSearchResultsFiltersLockedItemsBeforeTakingLimit() {
        val locked = media("locked", ContentType.MOVIE).copy(locked = true)
        val visible = media("visible", ContentType.MOVIE)
        val hidden = media("hidden", ContentType.MOVIE).copy(hidden = true)

        assertEquals(
            listOf(visible),
            listOf(locked, hidden, visible).visibleSearchResults(
                settings = AppSettings(adultContentHidden = true),
                parentalUnlocked = false,
                limit = 1,
            ),
        )
        assertEquals(
            listOf(locked),
            listOf(locked, visible).visibleSearchResults(
                settings = AppSettings(adultContentHidden = true),
                parentalUnlocked = true,
                limit = 1,
            ),
        )
    }

    @Test
    fun hiddenAndLockedCategoriesDoNotCreateUnopenableBrowseFilters() {
        val visible = Category(providerId = 7L, remoteId = "news", name = "News", type = ContentType.LIVE)
        val locked = Category(providerId = 7L, remoteId = "adult", name = "Adult", type = ContentType.LIVE, locked = true)
        val hidden = Category(providerId = 7L, remoteId = "hidden", name = "Hidden", type = ContentType.LIVE, hidden = true)

        assertEquals(listOf(visible), listOf(visible, locked, hidden).visibleCategories(includeLocked = false))
        assertEquals(listOf(visible, locked), listOf(visible, locked, hidden).visibleCategories(includeLocked = true))
    }

    @Test
    fun searchLoadClearsPreviousResultsBeforeLoading() {
        val previous = media("bbc", ContentType.LIVE)
        val state = AppUiState(
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchResults = listOf(previous),
            searchPrograms = mapOf(previous.id to listOf(program("p1"))),
            searchError = "Old error",
        )

        val prepared = state.prepareSearchLoad("shield")

        assertEquals(SearchLoadRequest(query = "shield", providerId = 7L), prepared.request)
        assertEquals("shield", prepared.state.searchQuery)
        assertTrue(prepared.state.searchLoading)
        assertEquals(emptyList<MediaEntry>(), prepared.state.searchResults)
        assertEquals(emptyMap<String, List<Program>>(), prepared.state.searchPrograms)
        assertNull(prepared.state.searchError)
        assertNull(prepared.state.loadedSearchRequest)
    }

    @Test
    fun blankSearchClearsResultsAndLoading() {
        val state = AppUiState(
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchResults = listOf(media("bbc", ContentType.LIVE)),
            searchPrograms = mapOf("7:live:bbc" to listOf(program("p1"))),
            searchLoading = true,
            searchError = "Old error",
        )

        val prepared = state.prepareSearchLoad("")

        assertNull(prepared.request)
        assertEquals("", prepared.state.searchQuery)
        assertFalse(prepared.state.searchLoading)
        assertEquals(emptyList<MediaEntry>(), prepared.state.searchResults)
        assertEquals(emptyMap<String, List<Program>>(), prepared.state.searchPrograms)
        assertNull(prepared.state.searchError)
        assertNull(prepared.state.loadedSearchRequest)
    }

    @Test
    fun providerChangeOnSearchInvalidatesResultsAndLoadsCurrentQuery() {
        val state = AppUiState(
            route = AppRoute.Search,
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchResults = listOf(media("bbc", ContentType.LIVE)),
            searchPrograms = mapOf("7:live:bbc" to listOf(program("p1"))),
            searchError = "Old error",
            loadedSearchRequest = SearchLoadRequest(query = "bbc", providerId = 7L),
        )

        val changed = state.withSelectedProvider(8L)

        assertEquals(8L, changed.selectedProviderId)
        assertTrue(changed.searchLoading)
        assertEquals(emptyList<MediaEntry>(), changed.searchResults)
        assertEquals(emptyMap<String, List<Program>>(), changed.searchPrograms)
        assertNull(changed.searchError)
        assertNull(changed.loadedSearchRequest)
    }

    @Test
    fun providerChangeOffSearchInvalidatesResultsWithoutStartingSearch() {
        val state = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            searchQuery = "bbc",
            searchResults = listOf(media("bbc", ContentType.LIVE)),
            searchPrograms = mapOf("7:live:bbc" to listOf(program("p1"))),
            searchError = "Old error",
            loadedSearchRequest = SearchLoadRequest(query = "bbc", providerId = 7L),
        )

        val changed = state.withSelectedProvider(8L)

        assertEquals(8L, changed.selectedProviderId)
        assertFalse(changed.searchLoading)
        assertEquals(emptyList<MediaEntry>(), changed.searchResults)
        assertEquals(emptyMap<String, List<Program>>(), changed.searchPrograms)
        assertNull(changed.searchError)
        assertNull(changed.loadedSearchRequest)
    }

    @Test
    fun providerChangeOnLibraryClearsStaleItemsAndCategory() {
        val item = media("bbc", ContentType.LIVE)
        val category = Category(providerId = 7L, remoteId = "news", name = "News", type = ContentType.LIVE)
        val state = AppUiState(
            route = AppRoute.Library(ContentType.LIVE),
            selectedProviderId = 7L,
            library = LibraryState(
                type = ContentType.LIVE,
                filter = LibraryFilter(providerId = 7L, categoryRemoteId = "news", categoryProviderId = 7L),
                categoryPrefix = LibraryCategoryPrefix(providerId = 7L, value = "AR"),
                categories = listOf(category),
                items = listOf(item),
                favoriteItems = listOf(item.copy(favorite = true)),
                pendingRefreshItemIds = setOf(item.id),
                programs = mapOf(item.id to listOf(program("p1"))),
                error = "Old error",
            ),
        )

        val changed = state.withSelectedProvider(8L)

        assertEquals(8L, changed.selectedProviderId)
        assertEquals(LibraryFilter(providerId = 8L), changed.library.filter)
        assertNull(changed.library.categoryPrefix)
        assertTrue(changed.library.loading)
        assertEquals(emptyList<Category>(), changed.library.categories)
        assertEquals(emptyList<MediaEntry>(), changed.library.items)
        assertEquals(emptyList<MediaEntry>(), changed.library.favoriteItems)
        assertTrue(changed.library.pendingRefreshItemIds.isEmpty())
        assertEquals(emptyMap<String, List<Program>>(), changed.library.programs)
        assertNull(changed.library.error)

        val (loading, request) = changed.library.prepareLoad(ContentType.LIVE, 8L, SortMode.NAME_ASC)
        val nextProviderItem = item.copy(id = "8:live:new", providerId = 8L, remoteId = "new")
        val bootstrapped = requireNotNull(loading.applyCachedBootstrap(
            request, currentProviderId = 8L, cachedCategories = emptyList(),
            cachedItems = listOf(nextProviderItem),
        ))
        assertEquals(listOf(nextProviderItem), bootstrapped.items)
        assertTrue(bootstrapped.favoriteItems.isEmpty())
    }

    @Test
    fun providerChangeOnGuideClearsStaleChannelsAndPrograms() {
        val item = media("bbc", ContentType.LIVE)
        val state = AppUiState(
            route = AppRoute.Guide,
            selectedProviderId = 7L,
            guide = GuideState(
                channels = listOf(item),
                programs = mapOf(item.id to listOf(program("p1"))),
                error = "Old error",
            ),
        )

        val changed = state.withSelectedProvider(8L)

        assertEquals(8L, changed.selectedProviderId)
        assertTrue(changed.guide.loading)
        assertEquals(emptyList<MediaEntry>(), changed.guide.channels)
        assertEquals(emptyMap<String, List<Program>>(), changed.guide.programs)
        assertNull(changed.guide.error)
    }

    @Test
    fun providerListUpdateDropsDisabledSelectedProviderThroughCleanupPath() {
        val item = media("bbc", ContentType.LIVE)
        val state = AppUiState(
            route = AppRoute.Library(ContentType.LIVE),
            selectedProviderId = 7L,
            providers = listOf(provider(7L)),
            library = LibraryState(type = ContentType.LIVE, items = listOf(item)),
        )

        val update = state.withAvailableProviders(listOf(provider(7L, enabled = false), provider(8L)))

        assertTrue(update.selectedProviderChanged)
        assertNull(update.state.selectedProviderId)
        assertEquals(2, update.state.providers.size)
        assertTrue(update.state.library.loading)
        assertEquals(emptyList<MediaEntry>(), update.state.library.items)
    }

    @Test
    fun staleSearchResultIsIgnoredAfterQueryChanges() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Search, searchQuery = "shields", selectedProviderId = 7L, searchLoading = true)

        assertNull(state.applySearchResult(request, listOf(media("shield", ContentType.SERIES))))
    }

    @Test
    fun staleSearchResultIsIgnoredAfterProviderChanges() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L)
        val state = AppUiState(route = AppRoute.Search, searchQuery = "shield", selectedProviderId = 8L, searchLoading = true)

        assertNull(state.applySearchResult(request, listOf(media("shield", ContentType.SERIES))))
    }

    @Test
    fun newerSearchRequestOwnsLoadingForTheSameQuery() {
        val oldRequest = SearchLoadRequest(query = "shield", providerId = 7L, id = 10L)
        val currentRequest = oldRequest.copy(id = 11L)
        val state = AppUiState(
            route = AppRoute.Search,
            searchQuery = "shield",
            selectedProviderId = 7L,
            searchLoading = true,
            activeSearchRequest = currentRequest,
        )

        assertNull(state.applySearchResult(oldRequest, listOf(media("old", ContentType.SERIES))))
        assertNull(state.applySearchFailure(oldRequest, "Old failure"))
        assertEquals(currentRequest, state.activeSearchRequest)
    }

    @Test
    fun interruptedSearchCanRestartWhenTheUserReturns() {
        val request = SearchLoadRequest(query = "shield", providerId = 7L, id = 10L)
        val searching = AppUiState(
            route = AppRoute.Home,
            searchQuery = request.query,
            selectedProviderId = request.providerId,
            searchLoading = true,
            activeSearchRequest = request,
        )

        val interrupted = searching.interruptActiveSearchLoad()

        assertFalse(interrupted.searchLoading)
        assertNull(interrupted.activeSearchRequest)
        assertTrue(interrupted.shouldStartSearchLoad(request.query))
    }

    @Test
    fun searchPublishesResultsBeforeOptionalProgrammeEnrichment() {
        val request = SearchLoadRequest(query = "bbc", providerId = 7L, id = 10L)
        val channel = media("bbc", ContentType.LIVE)
        val searching = AppUiState(
            route = AppRoute.Search,
            searchQuery = request.query,
            selectedProviderId = request.providerId,
            searchLoading = true,
            activeSearchRequest = request,
        )

        val published = requireNotNull(searching.applySearchResult(request, listOf(channel)))
        val enrichment = SearchProgramEnrichmentRequest(request, listOf(channel.id))
        val enriched = requireNotNull(
            published.applySearchProgramEnrichment(
                enrichment,
                mapOf(channel.id to listOf(program("now"))),
            ),
        )

        assertFalse(published.searchLoading)
        assertEquals(listOf(channel), published.searchResults)
        assertEquals(emptyMap<String, List<Program>>(), published.searchPrograms)
        assertEquals("Programme now", enriched.searchPrograms[channel.id]?.single()?.title)
        assertNull(
            published.copy(searchQuery = "cnn")
                .applySearchProgramEnrichment(enrichment, emptyMap()),
        )
    }

    @Test
    fun partialSearchKeepsCardsAndProgrammeContextWhenALaterPageFails() {
        val request = SearchLoadRequest("bbc", 7L, 91L)
        val channel = media("bbc", ContentType.LIVE)
        val movie = media("bbc-story", ContentType.MOVIE)
        val initial = AppUiState(route = AppRoute.Search, selectedProviderId = 7L)
            .prepareSearchLoad(request.query, request.id).state
        val first = requireNotNull(initial.applySearchResult(request, listOf(channel), isComplete = false))
        val enriched = requireNotNull(first.applySearchProgramEnrichment(
            SearchProgramEnrichmentRequest(request, listOf(channel.id)),
            mapOf(channel.id to listOf(program("now"))),
        ))
        val second = requireNotNull(enriched.applySearchResult(request, listOf(channel, movie), isComplete = false))
        val failed = requireNotNull(second.applySearchFailure(request, "Later page unavailable"))

        assertTrue(first.searchLoading)
        assertFalse(first.searchResultsComplete)
        assertEquals(request, first.activeSearchRequest)
        assertEquals(listOf(channel, movie), failed.searchResults)
        assertEquals("Programme now", failed.searchPrograms[channel.id]?.single()?.title)
        assertFalse(failed.searchLoading)
        assertEquals("Later page unavailable", failed.searchError)
        assertTrue(failed.shouldStartSearchLoad(request.query, force = true))
    }

    @Test
    fun interruptedPartialSearchRetainsCardsForReturnAndRejectsItsLatePage() {
        val request = SearchLoadRequest("shield", 7L, 92L)
        val entry = media("shield", ContentType.SERIES)
        val initial = AppUiState(route = AppRoute.Search, selectedProviderId = 7L)
            .prepareSearchLoad(request.query, request.id).state
        val first = requireNotNull(initial.applySearchResult(request, listOf(entry), isComplete = false))
        val interrupted = first.interruptActiveSearchLoad()

        assertEquals(listOf(entry), interrupted.searchResults)
        assertTrue(interrupted.shouldStartSearchLoad(request.query))
        assertNull(interrupted.applySearchResult(request, listOf(media("late", ContentType.SERIES))))
        assertNull(interrupted.applySearchFailure(request, "Late failure"))
        val resumed = interrupted.prepareSearchLoad(request.query, request.id + 1)
        assertEquals(listOf(entry), resumed.state.searchResults)
        assertEquals(request.id + 1, resumed.request?.id)
        assertNull(resumed.state.applySearchResult(request, listOf(entry)))
        val completed = requireNotNull(resumed.state.applySearchResult(requireNotNull(resumed.request), listOf(entry)))
        assertTrue(completed.searchResultsComplete)
        assertFalse(completed.shouldStartSearchLoad(request.query))
    }

    @Test
    fun replacingAPartialQueryRejectsItsRemainingPagesAndClearsItsCards() {
        val oldRequest = SearchLoadRequest("old", 7L, 93L)
        val initial = AppUiState(route = AppRoute.Search, selectedProviderId = 7L)
            .prepareSearchLoad(oldRequest.query, oldRequest.id).state
        val partial = requireNotNull(initial.applySearchResult(
            oldRequest, listOf(media("old", ContentType.MOVIE)), isComplete = false,
        ))
        val replacement = partial.prepareSearchLoad("new", 94L)

        assertTrue(replacement.state.searchResults.isEmpty())
        assertNull(replacement.state.applySearchResult(oldRequest, listOf(media("old-next", ContentType.MOVIE))))
        assertNull(replacement.state.applySearchFailure(oldRequest, "Old failure"))
        assertTrue(replacement.state.searchLoading)
        assertEquals(94L, replacement.state.activeSearchRequest?.id)
    }

    @Test
    fun liveLibraryPublishesItemsBeforeOptionalProgrammeEnrichment() {
        val initial = LibraryState(type = ContentType.LIVE, filter = LibraryFilter(providerId = 7L))
        val (loading, load) = initial.prepareLoad(ContentType.LIVE, providerId = 7L, defaultSort = SortMode.NAME_ASC)
        val channel = media("bbc", ContentType.LIVE)
        val state = AppUiState(
            route = AppRoute.Library(ContentType.LIVE),
            selectedProviderId = 7L,
            library = loading,
        )
        val published = requireNotNull(
            state.applyLibraryLoadResult(load, emptyList(), listOf(channel), emptyMap()),
        )
        val request = LibraryProgramEnrichmentRequest(load, listOf(channel.id))

        val enriched = requireNotNull(
            published.applyLibraryProgramEnrichment(
                request,
                mapOf(channel.id to listOf(program("now"))),
            ),
        )

        assertFalse(published.library.loading)
        assertEquals(listOf(channel), published.library.items)
        assertEquals(emptyMap<String, List<Program>>(), published.library.programs)
        assertEquals("Programme now", enriched.library.programs[channel.id]?.single()?.title)
        assertNull(
            published.copy(library = published.library.copy(filter = load.filter.copy(query = "cnn")))
                .applyLibraryProgramEnrichment(request, emptyMap()),
        )
    }

    @Test
    fun hidingAdultContentClearsASelectedLockedCategory() {
        val locked = Category(
            providerId = 7L,
            remoteId = "adult",
            name = "Adult",
            type = ContentType.LIVE,
            locked = true,
        )
        val state = LibraryState(
            type = ContentType.LIVE,
            filter = LibraryFilter(
                providerId = 7L,
                categoryRemoteId = locked.remoteId,
                categoryProviderId = locked.providerId,
                query = "news",
            ),
            categories = listOf(locked),
        )

        val changed = state.clearSelectedLockedCategory()

        assertNull(changed.filter.categoryRemoteId)
        assertNull(changed.filter.categoryProviderId)
        assertEquals(7L, changed.filter.providerId)
        assertEquals("news", changed.filter.query)
    }

    private fun media(remoteId: String, type: ContentType): MediaEntry =
        MediaEntry(
            id = "7:${type.name.lowercase()}:$remoteId",
            providerId = 7,
            remoteId = remoteId,
            type = type,
            name = remoteId,
        )

    private fun program(id: String): Program =
        Program(
            id = id,
            providerId = 7L,
            channelId = "bbc",
            title = "Programme $id",
            startAt = 1_000L,
            endAt = 2_000L,
        )

    private fun provider(id: Long, enabled: Boolean = true): ProviderProfile =
        ProviderProfile(
            id = id,
            name = "Provider $id",
            type = ProviderType.XTREAM,
            enabled = enabled,
        )
}
