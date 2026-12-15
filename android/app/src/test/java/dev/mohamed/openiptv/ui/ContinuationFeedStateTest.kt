package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentation
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.WatchProgressRestore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinuationFeedStateTest {
    @Test
    fun cancellingPageForTabNavigationKeepsFreshSnapshotAndMakesLoadMoreUsableAgain() {
        val section = FeedSection("recommended_for_you", "Recommended for you",
            listOf(movieItem("retained")), nextCursor = "page-two")
        val ready = ContinuationFeedState().finishLoad(7L, listOf(section), nextCursor = "page-two")
        val loadingPage = ready.beginLoadMore()
        assertTrue(loadingPage.loadingMore)

        val returned = loadingPage.interruptLoadMore()

        assertEquals(ready.sections, returned.sections)
        assertEquals("page-two", returned.nextCursor)
        assertFalse("Reusing a fresh snapshot must not leave an abandoned page spinner", returned.loadingMore)
        assertTrue(personalizedFeedSnapshotIsFresh(returned, 7L, 1_000L, 2_000L))
        assertTrue(returned.beginLoadMore().loadingMore)
    }

    @Test
    fun recentPersonalizedSnapshotSkipsRedundantRouteRefresh() {
        val state = ContinuationFeedState(loadedProviderId = 7L)

        assertTrue(
            personalizedFeedSnapshotIsFresh(
                state = state,
                providerId = 7L,
                refreshedAtElapsedRealtime = 100_000L,
                nowElapsedRealtime = 130_000L,
            ),
        )
        assertFalse(
            personalizedFeedSnapshotIsFresh(
                state = state,
                providerId = 9L,
                refreshedAtElapsedRealtime = 100_000L,
                nowElapsedRealtime = 130_000L,
            ),
        )
        assertFalse(
            personalizedFeedSnapshotIsFresh(
                state = state,
                providerId = 7L,
                refreshedAtElapsedRealtime = 100_000L,
                nowElapsedRealtime = 160_001L,
            ),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cachedAndRemoteContinuationPublishBeforeDelayedGenericRows() = runTest {
        val releaseRemote = CompletableDeferred<Unit>()
        val releaseGenericRows = CompletableDeferred<Unit>()
        val publications = mutableListOf<String>()

        val load = launch {
            loadHomeSlicesIndependently(
                feedLoad = {
                    publications += "local-feed"
                    releaseRemote.await()
                    publications += "remote-feed"
                },
                genericRowsLoad = {
                    releaseGenericRows.await()
                    publications += "generic-rows"
                },
            )
        }

        runCurrent()
        assertEquals(listOf("local-feed"), publications)
        releaseRemote.complete(Unit)
        runCurrent()
        assertEquals(listOf("local-feed", "remote-feed"), publications)
        assertTrue(load.isActive)

        releaseGenericRows.complete(Unit)
        load.join()
        assertEquals(listOf("local-feed", "remote-feed", "generic-rows"), publications)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun savedHomeRowsPublishAndKeepTheirKeysBeforeHeldCatalogRows() = runTest {
        val releaseCatalog = CompletableDeferred<Unit>()
        val favorite = HomeRow("Favorite channels", listOf(media("favorite", ContentType.LIVE)), ContentType.LIVE)
        val catalog = HomeRow("Recently added movies", listOf(media("catalog", ContentType.MOVIE)), ContentType.MOVIE)
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        var state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, busy = true)
        var expectedRows = emptyList<HomeRow>()
        val load = launch {
            loadSavedHomeRowsFirst(
                savedRowsLoad = { listOf(favorite) },
                catalogRowsLoad = { releaseCatalog.await(); listOf(catalog) },
            ) { rows ->
                state.applyRowScreenCachedBootstrap(request, rows, expectedRows)?.let { published ->
                    state = published
                    expectedRows = rows
                }
            }
        }

        runCurrent()
        assertEquals(listOf(favorite), state.homeRows)
        assertTrue("Saved rows must be available while the independent catalog query is still held", load.isActive)
        assertTrue(state.busy)
        val favoriteKey = tvHomeRowSourceKeys(state.homeRows).single()
        releaseCatalog.complete(Unit)
        load.join()
        assertEquals(listOf(favorite, catalog), state.homeRows)
        assertEquals("Appending catalog shelves must preserve the already focused saved shelf", favoriteKey,
            tvHomeRowSourceKeys(state.homeRows).first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun heldCatalogBootstrapCannotOverwriteAnInterveningFavoriteMutation() = runTest {
        val releaseCatalog = CompletableDeferred<Unit>()
        val favorite = HomeRow("Favorite channels", listOf(media("favorite", ContentType.LIVE)), ContentType.LIVE)
        val request = RowScreenLoadRequest(AppRoute.Home, 7L)
        var state = AppUiState(route = AppRoute.Home, selectedProviderId = 7L, busy = true)
        var expectedRows = emptyList<HomeRow>()
        val load = launch {
            loadSavedHomeRowsFirst(
                savedRowsLoad = { listOf(favorite) },
                catalogRowsLoad = {
                    releaseCatalog.await()
                    listOf(HomeRow("Live now", listOf(media("catalog", ContentType.LIVE)), ContentType.LIVE))
                },
            ) { rows ->
                state.applyRowScreenCachedBootstrap(request, rows, expectedRows)?.let { published ->
                    state = published
                    expectedRows = rows
                }
            }
        }
        runCurrent()
        assertEquals(listOf(favorite), state.homeRows)
        val changed = favorite.copy(items = listOf(media("new-favorite", ContentType.LIVE)))
        state = state.copy(homeRows = listOf(changed))
        releaseCatalog.complete(Unit)
        load.join()
        assertEquals(listOf(changed), state.homeRows)
    }

    @Test
    fun feedFailureRetainsPublishedContinuationAndGenericRows() {
        val section = FeedSection("continue", "Continue watching", listOf(movieItem("movie")))
        val generic = HomeRow("Live now", listOf(media("live", ContentType.LIVE)))
        val state = AppUiState(
            route = AppRoute.Home,
            selectedProviderId = 7L,
            homeRows = listOf(generic),
            continuationFeed = ContinuationFeedState(
                sections = listOf(section),
                loadedProviderId = 7L,
            ).beginLoad(7L),
        )

        val failedFeed = state.continuationFeed.failLoad(7L, "Feed offline")
        val failedState = state.copy(continuationFeed = failedFeed)

        assertEquals(listOf(generic), failedState.homeRows)
        assertEquals(listOf(section), failedState.continuationFeed.sections)
        assertEquals("Feed offline", failedState.continuationFeed.error)
        assertFalse(failedState.continuationFeed.loading)
    }

    @Test
    fun localContinuationPublishesWhileRemoteRefreshRemainsInProgress() {
        val local = FeedSection("continue", "Continue watching", listOf(movieItem("movie")))

        val published = ContinuationFeedState(loading = true).publishLocal(7L, listOf(local))

        assertEquals(listOf(local), published.sections)
        assertTrue(published.loading)
        assertEquals(7L, published.loadedProviderId)

        val refreshed = published.finishLoad(7L, listOf(local.copy(title = "Keep watching")))
        assertFalse(refreshed.loading)
        assertEquals("Keep watching", refreshed.sections.single().title)
    }

    @Test
    fun repeatedRefreshAddsLocalContinuationWithoutReplacingPublishedRankedShelves() {
        val published = FeedSection("recommended_for_you", "For you", listOf(movieItem("remote")))
        val local = FeedSection("continue_watching", "Continue watching", listOf(movieItem("local")))
        val refreshing = ContinuationFeedState(
            sections = listOf(published),
            loadedProviderId = 7L,
        ).beginLoad(7L).publishLocal(7L, listOf(local))

        assertEquals(listOf(local, published), refreshing.sections)
        assertTrue(refreshing.loading)
    }

    @Test
    fun currentMovieProgressPublishesWhileRemoteWaitsAndSurvivesItsFailure() {
        val oldItem = movieItem("saved").copy(
            progress = WatchProgress("7:movie:saved", 20_000L, 120_000L, false, 100L),
        )
        val freshItem = oldItem.copy(
            media = oldItem.media.copy(resumePositionMs = 60_000L),
            progress = WatchProgress("7:movie:saved", 60_000L, 120_000L, false, 200L),
        )
        val oldContinuation = FeedSection("continue_watching", "Continue watching", listOf(oldItem))
        val freshContinuation = oldContinuation.copy(items = listOf(freshItem))
        val ranked = FeedSection("recommended_for_you", "For you", listOf(movieItem("ranked")),
            nextCursor = "ranked-page-two")
        val originalShelf = tvPrimaryPersonalizedShelves(listOf(ranked)).single()
        val originalFocusKeys = originalShelf.entries.map { it.focusKey }
        val refreshing = ContinuationFeedState(
            sections = listOf(oldContinuation, ranked), loadedProviderId = 7L, nextCursor = "ranked-page-two",
        ).beginLoad(7L).publishLocal(7L, listOf(freshContinuation))

        assertTrue("Local progress must appear while the remote request is still pending", refreshing.loading)
        assertEquals(listOf(freshContinuation, ranked), refreshing.sections)
        assertEquals(oldItem.id, refreshing.sections.first().items.single().id)
        assertEquals("1 min left", refreshing.sections.first().items.single().continuationProgressLabel())
        assertEquals("ranked-page-two", refreshing.nextCursor)
        assertEquals(originalFocusKeys, tvPrimaryPersonalizedShelves(refreshing.sections)
            .single { it.sectionId == originalShelf.sectionId }.entries.map { it.focusKey })

        val failed = refreshing.failLoad(7L, "Remote unavailable")
        assertFalse(failed.loading)
        assertEquals("Remote unavailable", failed.error)
        assertEquals(refreshing.sections, failed.sections)
        assertEquals("ranked-page-two", failed.nextCursor)
    }

    @Test
    fun completedOrRemovedContinuationDisappearsWithoutDroppingRankedShelves() {
        val continuation = FeedSection("continue_watching", "Continue watching", listOf(movieItem("finished")))
        val ranked = FeedSection("recommended_for_you", "For you", listOf(movieItem("ranked")))
        val refreshing = ContinuationFeedState(
            sections = listOf(continuation, ranked), loadedProviderId = 7L, nextCursor = "next",
        ).beginLoad(7L).publishLocal(7L, emptyList())

        assertEquals(listOf(ranked), refreshing.sections)
        assertEquals("next", refreshing.nextCursor)
        assertTrue(refreshing.loading)
        assertEquals(listOf(ranked), refreshing.failLoad(7L, "Remote unavailable").sections)
    }

    @Test
    fun localContinuationRefreshCannotRetainAnotherProvidersPublishedSnapshot() {
        val previous = FeedSection("recommended_for_you", "For you", listOf(movieItem("old", 7L)))
        val current = FeedSection("continue_watching", "Continue watching", listOf(movieItem("current", 9L)))
        val published = ContinuationFeedState(
            sections = listOf(previous), loadedProviderId = 7L, nextCursor = "old-provider-page",
        ).beginLoad(9L).publishLocal(9L, listOf(current))

        assertEquals(listOf(current), published.sections)
        assertEquals(9L, published.loadedProviderId)
        assertEquals(null, published.nextCursor)
    }

    @Test
    fun recommendationPageAppendsNewCardsAndAdvancesCursor() {
        val first = FeedSection(
            "new_for_you",
            "New for you",
            listOf(movieItem("first")),
            nextCursor = "page-2",
        )
        val duplicate = movieItem("first")
        val second = movieItem("second")
        val state = ContinuationFeedState(
            sections = listOf(first),
            loadedProviderId = 7L,
            nextCursor = "page-2",
            loadingMore = true,
        )

        val appended = state.appendPage(
            providerId = 7L,
            pageSections = listOf(
                FeedSection(
                    "new_for_you",
                    "New for you",
                    listOf(duplicate, second),
                    nextCursor = "page-3",
                ),
            ),
        )

        assertEquals(listOf("first", "second"), appended.sections.single().items.map { it.media.remoteId })
        assertEquals("page-3", appended.nextCursor)
        assertFalse(appended.loadingMore)
    }

    @Test
    fun exhaustedRecommendationSectionAdvancesToTheNextRailCursor() {
        val state = ContinuationFeedState(
            sections = listOf(
                FeedSection(
                    "new_for_you",
                    "New for you",
                    listOf(movieItem("first")),
                    nextCursor = "new-page-2",
                ),
                FeedSection(
                    "because_you_watched",
                    "Because you watched",
                    listOf(movieItem("second")),
                    nextCursor = "because-page-2",
                ),
            ),
            loadedProviderId = 7L,
            nextCursor = "new-page-2",
            loadingMore = true,
        )

        val appended = state.appendPage(
            providerId = 7L,
            pageSections = listOf(
                FeedSection("new_for_you", "New for you", emptyList()),
            ),
        )

        assertEquals(listOf("first"), appended.sections.first().items.map { it.media.remoteId })
        assertEquals(null, appended.sections.first().nextCursor)
        assertEquals("because-page-2", appended.nextCursor)
        assertFalse(appended.loadingMore)
    }

    @Test
    fun primaryRailPaginationIgnoresSyntheticAndSemanticShelfCursors() {
        val sections = listOf(
            FeedSection(
                "personalized",
                "For you",
                listOf(movieItem("personalized")),
                nextCursor = "synthetic-page",
            ),
            FeedSection(
                "opaque-semantic-id",
                "Comedy",
                listOf(movieItem("comedy")),
                nextCursor = "semantic-page",
                semantic = FeedSectionSemantic("GENRE", "comedy", ContentType.MOVIE),
            ),
            FeedSection(
                "new_for_you",
                "New for you",
                listOf(movieItem("new")),
                nextCursor = "primary-page",
            ),
        )

        assertEquals("primary-page", sections.nextPrimaryRecommendationCursor())
    }

    @Test
    fun continuationSectionsAreProviderScopedParentalSafeAndOneCardPerSeries() {
        val series = media("series", ContentType.SERIES)
        val first = episodeItem("episode-1", series, providerId = 7L)
        val duplicateSeries = episodeItem("episode-2", series, providerId = 7L)
        val otherProvider = movieItem("other", providerId = 9L)
        val locked = movieItem("locked", providerId = 7L).let {
            it.copy(media = it.media.copy(locked = true))
        }
        val hidden = movieItem("hidden", providerId = 7L).let {
            it.copy(media = it.media.copy(hidden = true))
        }

        val visible = listOf(
            FeedSection("continue", "Continue watching", listOf(first, duplicateSeries, otherProvider, locked, hidden)),
        ).visibleContinuationSections(providerId = 7L, includeLocked = false)

        assertEquals(listOf(first), visible.single().items)
        assertTrue(listOf(FeedSection("locked", "Locked", listOf(locked))).visibleContinuationSections(7L).isEmpty())
        assertEquals(locked, listOf(FeedSection("locked", "Locked", listOf(locked))).visibleContinuationSections(7L, includeLocked = true).single().items.single())
    }

    @Test
    fun libraryDiscoveryShelvesRetainOnlyTheirMediaType() {
        val movie = movieItem("movie")
        val series = FeedItem(
            id = "feed:series",
            continuationType = FeedContinuationType.START,
            media = media("series", ContentType.SERIES),
        )
        val episodic = episodeItem("episode-2", media("show", ContentType.SERIES))
        val mixed = listOf(
            FeedSection("continue_watching", "Continue watching", listOf(movie, episodic)),
            FeedSection("recommended", "Recommended", listOf(series, movie)),
        )

        val movieSections = mixed.forLibraryType(ContentType.MOVIE)
        assertEquals(listOf(movie, movie), movieSections.flatMap(FeedSection::items))
        assertTrue(movieSections.all { section -> section.items.all { it.media.type == ContentType.MOVIE } })

        val seriesSections = mixed.forLibraryType(ContentType.SERIES)
        assertEquals(listOf(episodic, series), seriesSections.flatMap(FeedSection::items))
        assertTrue(
            seriesSections.all { section ->
                section.items.all { it.parentSeries != null || it.media.type == ContentType.SERIES }
            },
        )
        assertTrue(mixed.forLibraryType(ContentType.LIVE).isEmpty())
    }

    @Test
    fun normalizedSectionIdsProduceOneVisibleShelf() {
        val first = movieItem("first")
        val second = movieItem("second")

        val sections = listOf(
            FeedSection("continue_watching", "Continue watching", listOf(first)),
            FeedSection("continue_watching", "Continuation", listOf(second)),
        ).visibleContinuationSections(providerId = 7L)

        assertEquals(1, sections.size)
        assertEquals("continue_watching", sections.single().id)
        assertEquals("Continue watching", sections.single().title)
        assertEquals(listOf(first, second), sections.single().items)
    }

    @Test
    fun allProviderDiscoveryRowsInterleaveWithoutChangingEachProviderRank() {
        val firstProvider = (1..8).map { index -> movieItem("first-$index", providerId = 7L) }
        val secondProvider = (1..2).map { index -> movieItem("second-$index", providerId = 9L) }
        val thirdProvider = listOf(movieItem("third-1", providerId = 11L))

        val visible = listOf(
            FeedSection(
                "recommended_for_you",
                "Recommended",
                firstProvider + secondProvider + thirdProvider,
            ),
        ).visibleContinuationSections(providerId = null).single().items

        assertEquals(
            listOf(7L, 9L, 11L, 7L, 9L, 7L, 7L, 7L, 7L, 7L, 7L),
            visible.map { item -> item.media.providerId },
        )
        assertEquals(
            (1..8).map { index -> "first-$index" },
            visible.filter { item -> item.media.providerId == 7L }.map { item -> item.media.remoteId },
        )
    }

    @Test
    fun selectedProviderFilteringRetainsEveryFetchedRecommendation() {
        val earlierProvider = (1..30).map { index ->
            movieItem("earlier-$index", providerId = 7L).copy(canonicalWorkId = "earlier-work-$index")
        }
        val selectedProvider = (1..35).map { index ->
            movieItem("selected-$index", providerId = 9L).copy(canonicalWorkId = "selected-work-$index")
        }

        val visible = listOf(
            FeedSection("recommended_for_you", "Recommended", earlierProvider + selectedProvider),
        ).visibleContinuationSections(providerId = 9L).single().items

        assertEquals(35, visible.size)
        assertEquals((1..35).map { "selected-$it" }, visible.map { it.media.remoteId })
    }

    @Test
    fun multipleProviderPagesReachTheTvShelfBeyondBothFormerDisplayCaps() {
        fun page(start: Int, end: Int, cursor: String?) = listOf(FeedSection(
            "recommended_for_you",
            "Recommended",
            listOf(7L, 9L).flatMap { provider ->
                (start..end).map { index ->
                    movieItem("provider-$provider-title-$index", provider).copy(
                        continuationType = FeedContinuationType.START,
                        canonicalWorkId = "work-$provider-$index",
                    )
                }
            },
            nextCursor = cursor,
        ))
        val first = page(1, 30, "next").visibleContinuationSections(providerId = null)
        assertEquals(60, first.single().items.size)
        val state = ContinuationFeedState().finishLoad(null, first, "next")
            .appendPage(null, page(31, 45, null).visibleContinuationSections(providerId = null))
        val shelf = tvPrimaryPersonalizedShelves(state.sections).single()
        assertEquals(90, shelf.entries.size)
        assertEquals(first.single().items, shelf.entries.take(60).map { it.item })
        assertEquals(90, shelf.entries.map { it.focusKey }.distinct().size)
        assertTrue(state.nextCursor == null)
        assertEquals("provider-9-title-45", shelf.entries.last().item.media.remoteId)
    }

    @Test
    fun allProviderContinuationUsesGlobalRecencyAndDeduplicatesSeriesBeforeLimit() {
        val series = media("show", ContentType.SERIES, providerId = 7L)
        val olderEpisode = episodeItem("episode-1", series, providerId = 7L).copy(
            progress = WatchProgress("7:episode:episode-1", 10L, 100L, false, playedAt = 100L),
        )
        val newerEpisode = episodeItem("episode-2", series, providerId = 7L).copy(
            progress = WatchProgress("7:episode:episode-2", 20L, 100L, false, playedAt = 300L),
        )
        val otherProvider = movieItem("other", providerId = 9L).copy(
            progress = WatchProgress("9:movie:other", 10L, 100L, false, playedAt = 200L),
        )

        val visible = listOf(
            FeedSection("continue_watching", "Continue watching", listOf(olderEpisode, otherProvider, newerEpisode)),
        ).visibleContinuationSections(providerId = null).single().items

        assertEquals(listOf(newerEpisode, otherProvider), visible)
    }

    @Test
    fun discoveryDeduplicatesCanonicalWorksAcrossProviderOffersWithoutUnderfilling() {
        val firstOffer = movieItem("first-offer", providerId = 7L).copy(canonicalWorkId = "work-shared")
        val duplicateOffer = movieItem("duplicate-offer", providerId = 9L).copy(canonicalWorkId = "work-shared")
        val distinct = movieItem("distinct", providerId = 9L).copy(canonicalWorkId = "work-distinct")

        val visible = listOf(
            FeedSection("recommended_for_you", "Recommended", listOf(firstOffer, duplicateOffer, distinct)),
        ).visibleContinuationSections(providerId = null).single().items

        assertEquals(listOf(firstOffer, distinct), visible)
    }

    @Test
    fun discoveryDeduplicatesCanonicalWorksAcrossSemanticRows() {
        val shared = movieItem("shared", providerId = 7L).copy(canonicalWorkId = "work-shared")
        val duplicateOffer = movieItem("shared-offer", providerId = 9L).copy(canonicalWorkId = "work-shared")
        val distinct = movieItem("distinct", providerId = 9L).copy(canonicalWorkId = "work-distinct")

        val visible = listOf(
            FeedSection("because_you_watched", "Because you watched", listOf(shared)),
            FeedSection("explore", "Explore", listOf(duplicateOffer, distinct)),
        ).visibleContinuationSections(providerId = null)

        assertEquals(listOf(shared), visible[0].items)
        assertEquals(listOf(distinct), visible[1].items)
    }

    @Test
    fun optimisticHardNegativeRemovesEveryCanonicalDuplicateWithoutTouchingOtherWorks() {
        val first = movieItem("first", providerId = 7L).copy(canonicalWorkId = "work-shared")
        val duplicateRow = movieItem("duplicate-row", providerId = 7L).copy(canonicalWorkId = "work-shared")
        val duplicateProvider = movieItem("duplicate-provider", providerId = 9L).copy(canonicalWorkId = "work-shared")
        val retained = movieItem("retained", providerId = 9L).copy(canonicalWorkId = "work-retained")
        val state = ContinuationFeedState(
            sections = listOf(
                FeedSection("because_you_watched", "Because you watched", listOf(first, retained)),
                FeedSection("explore", "Explore", listOf(duplicateRow, duplicateProvider)),
            ),
        )

        val hidden = state.withoutCanonicalWork("work-shared")

        assertEquals(listOf(retained), hidden.sections.single().items)
    }

    @Test
    fun episodeActivationCarriesExactSeriesAndOrderedQueueContext() {
        val series = media("show", ContentType.SERIES).copy(name = "The Example Show", logoUrl = "https://art/show.jpg")
        val prior = episode("episode-1", 1, 1)
        val current = episode("episode-2", 1, 2).copy(
            segments = listOf(
                MediaSegment(MediaSegmentType.INTRO, startMs = 0L, endMs = 70_000L, source = "NORMALIZED_TEST"),
            ),
        )
        val next = episode("episode-3", 1, 3)
        val item = episodeItem("episode-2", series).copy(
            episode = current,
            episodeQueue = listOf(prior, current, next),
            progress = WatchProgress(current.id, 12_000L, 60_000L, completed = false, playedAt = 100L),
        )
        val base = PlaybackSpec(mediaId = current.id, title = current.name, uri = "https://stream/2",
            startPositionMs = 2_000L)

        val playback = base.withFeedEpisodeContext(item)

        assertEquals(current.id, playback.mediaId)
        assertEquals("The Example Show · S1 E2", playback.subtitle)
        assertEquals(listOf(prior, current, next), playback.episodeQueue)
        assertEquals(1, playback.selectedEpisodeIndex)
        assertEquals(current.segments, playback.segments)
        assertEquals(2_000L, playback.startPositionMs)
        assertEquals("The Example Show", playback.subtitleIdentity?.title)
        assertEquals(1, playback.subtitleIdentity?.seasonNumber)
        assertEquals(2, playback.subtitleIdentity?.episodeNumber)
        assertEquals(series.id, playback.parentSeriesMediaId)
    }

    @Test
    fun undoMessageCarriesRestoreTokenAndAction() {
        val restore = WatchProgressRestore(
            mediaId = "7:movie:movie",
            existed = true,
            positionMs = 30_000L,
            durationMs = 120_000L,
        )

        val message = undoFeedMessage("Removed from your feed", restore)

        assertEquals("Removed from your feed", message.text)
        assertEquals("Undo", message.actionLabel)
        assertEquals(FeedUndoAction.WatchProgress(restore), message.actionToken)
    }

    @Test
    fun inProgressAndNextEpisodesPlayDirectlyWhileShowsAndRewatchesOpenDetails() {
        assertEquals(ContinuationPrimaryAction.DETAILS, movieItem("start").copy(continuationType = FeedContinuationType.START).primaryAction())
        assertEquals(
            ContinuationPrimaryAction.DETAILS,
            FeedItem(
                id = "series",
                continuationType = FeedContinuationType.START,
                media = media("series", ContentType.SERIES),
            ).primaryAction(),
        )
        assertEquals(ContinuationPrimaryAction.PLAY, movieItem("continue").primaryAction())
        assertEquals(
            ContinuationPrimaryAction.PLAY,
            episodeItem("episode-14", media("lost", ContentType.SERIES)).primaryAction(),
        )
        assertEquals(
            ContinuationPrimaryAction.PLAY,
            episodeItem("episode-15", media("lost", ContentType.SERIES))
                .copy(continuationType = FeedContinuationType.NEXT)
                .primaryAction(),
        )
        assertEquals(
            ContinuationPrimaryAction.DETAILS,
            episodeItem("episode-17", media("lost", ContentType.SERIES))
                .copy(continuationType = FeedContinuationType.START)
                .primaryAction(),
        )
        assertEquals(
            ContinuationPrimaryAction.DETAILS,
            episodeItem("episode-16", media("lost", ContentType.SERIES))
                .copy(continuationType = FeedContinuationType.REWATCH)
                .primaryAction(),
        )

        val personalized = movieItem("personalized").copy(
            continuationType = FeedContinuationType.START,
            canonicalWorkId = "work-personalized",
            deliveryId = "delivery-personalized",
            allowedActions = setOf(RecommendationAction.PLAY, RecommendationAction.ALREADY_WATCHED),
        )
        assertEquals(ContinuationPrimaryAction.PLAY, personalized.primaryAction())
        assertEquals("PLAY", personalized.continuationActionLabel())
        assertTrue(personalized.canMarkWatched())
    }

    @Test
    fun aMovieStartedAFewSecondsInReadsLikeOneNotYetStarted() {
        // The smoke test's card: "1998 · 1h 59m · 1h 59m remaining · 0% watched".
        val mail = media("youve-got-mail", ContentType.MOVIE).copy(year = 1998, durationMs = 7_164_233L)
        val barelyStarted = FeedItem(
            id = "profile:mail",
            continuationType = FeedContinuationType.CONTINUE,
            media = mail.copy(resumePositionMs = 5_648L),
            progress = WatchProgress(mail.id, positionMs = 5_648L, durationMs = 7_164_233L, completed = false, playedAt = 1L),
        )

        assertEquals("", barelyStarted.continuationProgressLabel())
        assertEquals(null, barelyStarted.continuationDisplayEntry().continuationCardProgress())
        // The facts line names the runtime once.
        assertEquals("1998 · 1h 59m", barelyStarted.continuationDisplayEntry().cardSubtitle(program = null))
    }

    @Test
    fun anUnstartedContinuationNamesItsRuntimeOnceOnEveryCard() {
        // Second smoke pass: "1998 · 1h 59m · 1h 59m movie". The catalog had no runtime for the
        // film; only the checkpoint did.
        val mail = media("youve-got-mail", ContentType.MOVIE).copy(year = 1998)
        fun film(positionMs: Long) = FeedItem(
            id = "profile:mail",
            continuationType = FeedContinuationType.CONTINUE,
            media = mail.copy(resumePositionMs = positionMs),
            progress = WatchProgress(mail.id, positionMs = positionMs, durationMs = 7_164_233L, completed = false, playedAt = 1L),
        )
        fun runtimeMentions(vararg lines: String) = Regex("1h 59m").findAll(lines.joinToString(" · ")).count()
        for (positionMs in listOf(0L, 5_648L)) {
            val item = film(positionMs)
            val label = item.continuationProgressLabel()
            assertEquals("", label)
            // Home and phone cards use the context line; the Movies and Series rows the display entry.
            assertEquals(1, runtimeMentions(item.continuationContext(), label))
            assertEquals(1, runtimeMentions(item.continuationDisplayEntry().cardSubtitle(program = null), label))
        }
        // Started for real: the facts keep the runtime and the caption says what is left.
        val started = film(900_000L)
        assertEquals("1h 44m left", started.continuationProgressLabel())
        assertEquals(1, runtimeMentions(started.continuationContext(), started.continuationProgressLabel()))

        // An episode's context line has no runtime, so an unstarted or next episode names it once.
        val series = media("show", ContentType.SERIES).copy(name = "The Example Show")
        val next = episodeItem("episode-3", series).copy(
            continuationType = FeedContinuationType.NEXT,
            progress = WatchProgress("7:episode:episode-3", 0L, 45 * 60_000L, completed = false, playedAt = 1L),
        )
        assertEquals("45m episode", next.continuationProgressLabel())
        assertEquals(0, Regex("45m").findAll(next.continuationContext()).count())
        val barelyStartedEpisode = next.copy(
            continuationType = FeedContinuationType.CONTINUE,
            progress = WatchProgress("7:episode:episode-3", 10_000L, 45 * 60_000L, completed = false, playedAt = 1L),
        )
        assertEquals("45m episode", barelyStartedEpisode.continuationProgressLabel())
    }

    @Test
    fun anUnstartedContinuationDoesNotRepeatItsRowTitle() {
        // Third smoke pass: "1998 · 1h 59m · Continue watching" inside the Continue watching row.
        val mail = media("youve-got-mail", ContentType.MOVIE).copy(year = 1998)
        val barelyStarted = FeedItem(
            id = "profile:mail",
            continuationType = FeedContinuationType.CONTINUE,
            media = mail.copy(resumePositionMs = 5_648L),
            progress = WatchProgress(mail.id, positionMs = 5_648L, durationMs = 7_164_233L, completed = false, playedAt = 1L),
            reason = "Continue watching",
        )
        assertEquals("", barelyStarted.continuationSupportingText())
        val home = tvHomeBrowseAdapter(
            routeKey = "home:all",
            continuationSections = listOf(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue watching", listOf(barelyStarted))),
            rows = emptyList(),
            programs = emptyMap(),
        ).shelves.single().items.single()
        assertEquals("", home.supportingText)
        assertEquals(null, home.progress)

        // A next episode says how long it runs, not "Next episode"; without a runtime it says nothing.
        val series = media("show", ContentType.SERIES).copy(name = "The Example Show")
        val next = episodeItem("episode-3", series).copy(
            continuationType = FeedContinuationType.NEXT,
            progress = WatchProgress("7:episode:episode-3", 0L, 45 * 60_000L, completed = false, playedAt = 1L),
            reason = "Next episode",
        )
        assertEquals("45m episode", next.continuationSupportingText())
        assertEquals(
            "",
            next.copy(progress = null, episode = next.episode?.copy(durationMs = null)).continuationSupportingText(),
        )

        // A recommendation still explains itself.
        val pick = FeedItem(
            id = "profile:pick",
            continuationType = FeedContinuationType.START,
            media = media("pick", ContentType.MOVIE),
            reason = "Because you watched Heat",
        )
        assertEquals("Inspired by your viewing history", pick.continuationSupportingText())
    }

    @Test
    fun aCardAndDetailsSayTheTimeLeftTheSameWay() {
        val film = media("good-bad-ugly", ContentType.MOVIE).copy(durationMs = 9_710_612L, resumePositionMs = 886_233L)
        val item = FeedItem(
            id = "profile:gbu",
            continuationType = FeedContinuationType.CONTINUE,
            media = film,
            progress = WatchProgress(film.id, positionMs = 886_233L, durationMs = 9_710_612L, completed = false, playedAt = 1L),
        )

        assertEquals("2h 27m left", item.continuationProgressLabel())
        assertEquals("2h 27m left", film.movieTimeLeftLabel())
        assertEquals(item.continuationDisplayEntry().continuationCardProgress(), film.discoveryResumeFraction())
        // Whole minutes rounded down, never "0 min left", hours from 60 minutes.
        assertEquals("1 min left", timeLeftLabel(20_000L))
        assertEquals("59 min left", timeLeftLabel(59 * 60_000L + 59_000L))
        assertEquals("1h 0m left", timeLeftLabel(60 * 60_000L))
    }

    @Test
    fun continuationLabelsExposeExactEpisodeAndRemainingProgress() {
        val series = media("show", ContentType.SERIES).copy(name = "The Example Show")
        val item = episodeItem("episode-2", series).copy(
            progress = WatchProgress("7:episode:episode-2", 15 * 60_000L, 45 * 60_000L, completed = false, playedAt = 100L),
        )

        assertEquals("CONTINUE", item.continuationActionLabel())
        assertEquals("The Example Show", item.continuationTitle())
        assertEquals("S01 E02", item.continuationContext())
        assertEquals("30 min left", item.continuationProgressLabel())
        assertTrue(item.canStartOver())
        assertTrue(item.canMarkWatched())
        val freshStart = FeedItem(
            id = "fresh-start",
            continuationType = FeedContinuationType.START,
            media = media("new", ContentType.MOVIE),
        )
        assertFalse(freshStart.canStartOver())
        assertFalse(freshStart.canMarkWatched())
        assertFalse(freshStart.hasRestorableWatchState())
        // The film's context line already ends with its runtime, so the caption does not repeat it.
        val reasoned = freshStart.copy(
            media = freshStart.media.copy(durationMs = 90 * 60_000L),
            reason = "Because you watched The Example Show",
        )
        assertEquals("Inspired by your viewing history", reasoned.continuationProgressLabel())
        assertEquals(1, Regex("1h 30m").findAll(
            listOf(reasoned.continuationContext(), reasoned.continuationProgressLabel()).joinToString(" · "),
        ).count())
        // A runtime known only from the checkpoint joins the context line; the caption leaves it out.
        val checkpointOnly = reasoned.copy(
            media = freshStart.media,
            progress = WatchProgress(freshStart.media.id, positionMs = 0L, durationMs = 90 * 60_000L,
                completed = false, playedAt = 1L),
        )
        assertEquals("Inspired by your viewing history", checkpointOnly.continuationProgressLabel())
        assertEquals("1h 30m", checkpointOnly.continuationContext())
        assertEquals("", freshStart.copy(media = freshStart.media.copy(durationMs = 90 * 60_000L)).continuationProgressLabel())
        assertFalse(
            media("next", ContentType.EPISODE).let { playable ->
                FeedItem(
                    id = "next",
                    continuationType = FeedContinuationType.NEXT,
                    media = playable,
                ).canMarkWatched()
            },
        )
        assertFalse(
            FeedItem(
                id = "series",
                continuationType = FeedContinuationType.REWATCH,
                media = media("series", ContentType.SERIES),
            ).canStartOver(),
        )
    }

    @Test
    fun continuationTitleHidesProviderEditionCodes() {
        val item = movieItem("the-pitt").copy(
            media = media("the-pitt", ContentType.SERIES).copy(
                name = "MAX - The Pitt (2025) (US)",
            ),
        )

        assertEquals("The Pitt", item.continuationTitle())
    }

    @Test
    fun continuationEpisodeCaptionNormalizesProviderFilenameWithoutChangingPlayableIdentity() {
        val series = media("show", ContentType.SERIES).copy(name = "EN - The Example Show (2025)")
        val original = episodeItem("episode-2", series)
        val episode = original.episode!!.copy(name = "EN - The Example Show - S01E02 - A New Chapter 1080P")
        val item = original.copy(media = original.media.copy(name = episode.name), episode = episode)

        assertEquals("The Example Show", item.continuationTitle())
        assertEquals("S01 E02 · A New Chapter", item.continuationContext())
        assertEquals("Season 1 · Episode 2 · A New Chapter", item.continuationContext(compactEpisodeLabel = false))
        assertEquals(episode.id, item.continuationDisplayEntry().id)
        assertEquals(episode.name, item.continuationDisplayEntry().name)
    }

    @Test
    fun continuationEpisodeCaptionUsesPreparedTitlesAndIgnoresAPresentationForAnotherEpisodeName() {
        val series = media("show", ContentType.SERIES).copy(name = "EN - The Example Show (2025)")
        val original = episodeItem("episode-2", series)
        val episode = original.episode!!.copy(name = "EN - The Example Show - S01E02 - Provider Label")
        val item = original.copy(media = original.media.copy(name = episode.name), episode = episode)
        val prepared = MediaPresentation(
            rawTitle = episode.name,
            displayTitle = "A New Chapter",
            canonicalTitle = "A New Chapter",
        )

        assertEquals("S01 E02 · A New Chapter", item.continuationContext(prepared, seriesTitle = "The Example Show"))
        assertEquals(
            "S01 E02 · Provider Label",
            item.continuationContext(prepared.copy(rawTitle = "another episode"), seriesTitle = "The Example Show"),
        )
    }

    @Test
    fun structuredReasonsAreTruthfulAndNeverInterpolateLockedSeedTitles() {
        val recommendation = movieItem("recommendation").copy(
            continuationType = FeedContinuationType.START,
            reason = "Because you watched Locked Adult Title",
            reasonCode = dev.mohamed.openiptv.domain.RecommendationReasonCode.BECAUSE_YOU_WATCHED,
            reasonParameters = mapOf("seed_title" to "Locked Adult Title", "seed_work_id" to "locked-work"),
        )
        assertEquals("Inspired by your viewing history", recommendation.personalizedReasonLabel())
        assertFalse(recommendation.personalizedReasonLabel().contains("Locked Adult Title"))

        val genre = recommendation.copy(
            reasonCode = dev.mohamed.openiptv.domain.RecommendationReasonCode.BECAUSE_GENRE,
            reasonParameters = mapOf("genre" to "Drama"),
        )
        assertEquals("Because you enjoy Drama", genre.personalizedReasonLabel())

        assertEquals(
            "Inspired by your viewing history",
            recommendation.copy(reasonCode = null).personalizedReasonLabel(),
        )
    }

    @Test
    fun feedAccessUsesParentSeriesContextAndEitherLockSignal() {
        val parent = media("show", ContentType.SERIES).copy(name = "The Show")
        val item = episodeItem("episode-2", parent).let { feedItem ->
            feedItem.copy(media = feedItem.media.copy(locked = true))
        }

        val access = item.feedAccessEntry()

        assertEquals(parent.id, access.id)
        assertEquals("The Show", access.name)
        assertTrue(access.locked)
    }

    private fun movieItem(remoteId: String, providerId: Long = 7L): FeedItem = FeedItem(
        id = "feed:$providerId:$remoteId",
        continuationType = FeedContinuationType.CONTINUE,
        media = media(remoteId, ContentType.MOVIE, providerId).copy(
            durationMs = 120_000L,
            resumePositionMs = 30_000L,
        ),
    )

    private fun episodeItem(remoteId: String, series: MediaEntry, providerId: Long = 7L): FeedItem {
        val episodeNumber = remoteId.substringAfterLast('-').toIntOrNull() ?: 2
        val episode = episode(remoteId, 1, episodeNumber, providerId)
        return FeedItem(
            id = "feed:$providerId:$remoteId",
            continuationType = FeedContinuationType.CONTINUE,
            media = media(remoteId, ContentType.EPISODE, providerId).copy(name = episode.name),
            episode = episode,
            parentSeries = series.copy(providerId = providerId),
            episodeQueue = listOf(episode),
        )
    }

    private fun episode(remoteId: String, season: Int, number: Int, providerId: Long = 7L): Episode = Episode(
        id = "$providerId:episode:$remoteId",
        providerId = providerId,
        seriesRemoteId = "show",
        seasonNumber = season,
        episodeNumber = number,
        name = "Episode $number",
        streamUrl = "https://stream/$remoteId",
        durationMs = 45 * 60_000L,
    )

    private fun media(remoteId: String, type: ContentType, providerId: Long = 7L): MediaEntry = MediaEntry(
        id = "$providerId:${type.name.lowercase()}:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = type,
        name = remoteId,
    )
}
