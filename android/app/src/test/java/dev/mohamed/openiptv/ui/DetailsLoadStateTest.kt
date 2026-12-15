package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.core.M3U_DIRECT_PLAYBACK_METADATA
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.exactMediaWorkVersions
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.SeriesDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailsLoadStateTest {
    @Test
    fun versionsLoadIndependentlyAndRejectStaleRouteOrAccountReplies() {
        val entry = media("show", ContentType.SERIES)
        val other = entry.copy(id = "other")
        val request = DetailsLoadRequest(entry.id, accountBoundaryEpoch = 4L)
        val state = AppUiState(route = AppRoute.Details(entry.id), accountBoundaryEpoch = 4L,
            details = DetailsState(entry = entry, seriesLoading = true, seriesVersionsLoading = true))
        val loaded = requireNotNull(state.applySeriesVersionsResult(request, listOf(other)))
        assertEquals(listOf(other), loaded.details.seriesVersions)
        assertTrue(loaded.details.seriesLoading)
        assertFalse(loaded.details.seriesVersionsLoading)
        val failedEpisodes = requireNotNull(loaded.applySeriesDetailsFailure(request, "Episodes offline"))
        assertEquals(listOf(other), failedEpisodes.details.seriesVersions)
        val failedVersions = requireNotNull(loaded.applySeriesVersionsFailure(request, "Versions offline"))
        assertEquals(listOf(other), failedVersions.details.seriesVersions)
        assertTrue(failedVersions.details.seriesLoading)
        assertNull(state.copy(route = AppRoute.Details(other.id)).applySeriesVersionsResult(request, listOf(other)))
        assertNull(state.copy(accountBoundaryEpoch = 5L).applySeriesVersionsResult(request, listOf(other)))
        val priorRequest = request.copy(seriesVersionsRequestId = 1L)
        val reopened = state.copy(details = state.details.copy(seriesVersionsRequestId = 2L))
        assertNull(reopened.applySeriesVersionsResult(priorRequest, listOf(other)))
        assertNull(reopened.applySeriesVersionsFailure(priorRequest, "Old retry failed"))
    }

    @Test
    fun versionNavigationImmediatelyUsesTheAlreadyDiscoveredCard() {
        val entry = media("show", ContentType.SERIES)
        val other = entry.copy(id = "other", name = "Other source")
        val state = AppUiState(details = DetailsState(entry = entry, seriesVersions = listOf(other)))
        val opened = state.prepareDetailsNavigation(other.id)
        assertEquals(other, opened.details.entry)
        assertFalse(opened.details.loading)
        assertTrue(opened.details.seriesVersionsLoading)
    }

    @Test
    fun backPublishesTheRestoredSourceAndKeepsItsVersionFocusPending() {
        val source = media("source", ContentType.SERIES)
        val other = media("other", ContentType.SERIES)
        val departing = AppUiState(
            route = AppRoute.Details(other.id),
            details = DetailsState(
                entry = other, series = SeriesDetails(other, emptyMap()),
                seriesQueueComplete = true, seriesVersions = listOf(source),
            ),
        )

        val restored = departing.prepareDetailsRouteTransition(AppRoute.Details(source.id))
        assertEquals(AppRoute.Details(source.id), restored.route)
        assertEquals(source, restored.details.entry)
        assertNull(restored.details.series)
        assertTrue(restored.details.seriesLoading)
        assertTrue(restored.details.seriesVersionsLoading)
        val pendingFocus = seriesVersionFocusKey(other.id)
        assertFalse(shouldDiscardDetailsJourneyFocus(
            pendingFocus, emptySet(), restored.details.seriesLoading, restored.details.seriesVersionsLoading,
        ))

        val loaded = requireNotNull(restored.applySeriesVersionsResult(
            DetailsLoadRequest(source.id), listOf(other),
        ))
        assertEquals(listOf(other), loaded.details.seriesVersions)
        assertFalse(shouldDiscardDetailsJourneyFocus(
            pendingFocus, setOf(seriesVersionFocusKey(other.id)),
            loaded.details.seriesLoading, loaded.details.seriesVersionsLoading,
        ))
    }

    @Test
    fun missingRestoredSourceWaitsForTheCardAndThenForItsVersions() {
        val source = media("source", ContentType.SERIES)
        val other = media("other", ContentType.SERIES)
        val departing = AppUiState(
            route = AppRoute.Details(other.id),
            details = DetailsState(entry = other, seriesVersions = emptyList()),
        )

        val restored = departing.prepareDetailsRouteTransition(AppRoute.Details(source.id))
        assertNull(restored.details.entry)
        assertTrue(restored.details.loading)
        val firstCard = requireNotNull(restored.applyDetailsEntryResult(DetailsLoadRequest(source.id), source))
        assertEquals(source, firstCard.details.entry)
        assertFalse(firstCard.details.loading)
        assertTrue(firstCard.details.seriesVersionsLoading)
        val pendingFocus = seriesVersionFocusKey(other.id)
        assertFalse(shouldDiscardDetailsJourneyFocus(
            pendingFocus, emptySet(), firstCard.details.seriesLoading, firstCard.details.seriesVersionsLoading,
        ))

        val failedVersions = requireNotNull(firstCard.applySeriesVersionsFailure(
            DetailsLoadRequest(source.id), "Provider offline",
        ))
        assertTrue(shouldDiscardDetailsJourneyFocus(
            pendingFocus, emptySet(), failedVersions.details.seriesLoading, failedVersions.details.seriesVersionsLoading,
        ))
    }

    @Test
    fun playerBackAndMetadataRefreshRetainTheMatchingCompleteDetails() {
        val source = media("source", ContentType.SERIES)
        val other = media("other", ContentType.SERIES)
        val details = DetailsState(
            entry = source, series = SeriesDetails(source, emptyMap()),
            seriesQueueComplete = true, seriesVersions = listOf(other),
        )
        val playing = AppUiState(route = AppRoute.Player, details = details)
        val restored = playing.prepareDetailsRouteTransition(AppRoute.Details(source.id))
        assertEquals(details, restored.details)
        assertTrue(playing.canResumeDetailsAfterPlayer(restored.route))
        val refreshed = requireNotNull(restored.applyDetailsEntryResult(
            DetailsLoadRequest(source.id), source.copy(plot = "Fresh metadata"),
        ))
        assertEquals(listOf(other), refreshed.details.seriesVersions)
        assertFalse(refreshed.details.seriesVersionsLoading)
        assertEquals(details.series, refreshed.details.series)
    }

    @Test
    fun freshWitnessCorrectionHoldsDiscoveryAndDropsOldVersionsWithoutReloadingEpisodes() {
        val source = media("source", ContentType.SERIES).copy(
            name = "Bad Sisters", year = 2022,
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"),
        )
        val other = media("other", ContentType.SERIES).copy(
            id = "8:series:other", providerId = 8, name = "Bad Sisters", year = 2022,
            metadata = mapOf("tmdb_id" to "124008"),
        )
        val oldSource = source.withContext(10, setOf(source.exactMediaWorkIdentity()))
        assertEquals(listOf(other), exactMediaWorkVersions(oldSource, listOf(other)))
        val series = SeriesDetails(oldSource, emptyMap())
        val prior = AppUiState(
            route = AppRoute.Details(source.id), library = LibraryState(items = listOf(other)),
            details = DetailsState(entry = oldSource, series = series,
                seriesQueueComplete = true, seriesVersions = listOf(other)),
        )
        val conflict = source.copy(name = "Malas hermanas",
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001")).exactMediaWorkIdentity()
        val fresh = source.withContext(11, setOf(source.exactMediaWorkIdentity(), conflict))
        assertEquals(oldSource.exactMediaWorkIdentity(), fresh.exactMediaWorkIdentity())

        val corrected = requireNotNull(prior.applyDetailsEntryResult(DetailsLoadRequest(source.id), fresh))

        assertTrue(corrected.details.seriesVersions.isEmpty())
        assertTrue(corrected.details.seriesVersionsLoading)
        assertFalse(corrected.details.seriesLoading)
        assertEquals(series, corrected.details.series)
        assertTrue(corrected.details.seriesQueueComplete)
        // A denial of alias equivalence does not forbid intentionally opening this original offer.
        assertEquals(other, corrected.prepareDetailsRouteTransition(AppRoute.Details(other.id)).details.entry)
    }

    @Test
    fun indexedLocalAuthorityCorrectionAlsoInvalidatesVersionsWithTheSameIdentity() {
        val source = media("source", ContentType.SERIES).copy(name = "Bad Sisters", year = 2022)
        val other = media("other", ContentType.SERIES).copy(name = source.name, year = source.year)
        val old = source.withExactWorkRootIds(setOf(source.id, other.id))
        val fresh = source.withExactWorkRootIds(setOf(source.id))
        val prior = AppUiState(
            route = AppRoute.Details(source.id),
            details = DetailsState(entry = old, series = SeriesDetails(old, emptyMap()),
                seriesQueueComplete = true, seriesVersions = listOf(other)),
        )
        assertEquals(old.exactMediaWorkIdentity(), fresh.exactMediaWorkIdentity())
        val corrected = requireNotNull(prior.applyDetailsEntryResult(DetailsLoadRequest(source.id), fresh))
        assertTrue(corrected.details.seriesVersions.isEmpty())
        assertTrue(corrected.details.seriesVersionsLoading)
        assertFalse(corrected.details.seriesLoading)
    }

    @Test
    fun correctedVersionContextRejectsPriorSuccessAndFailureBeforeTheNewChildStarts() {
        val source = media("source", ContentType.SERIES).copy(name = "Bad Sisters", year = 2022)
        val other = media("other", ContentType.SERIES).copy(name = source.name, year = source.year)
        val old = source.withExactWorkRootIds(setOf(source.id, other.id))
        val fresh = source.withExactWorkRootIds(setOf(source.id))
        val request = DetailsLoadRequest(source.id, seriesVersionsRequestId = 9L,
            seriesVersionsMatchContext = old.exactMediaWorkMatchContext())
        val prior = AppUiState(route = AppRoute.Details(source.id),
            details = DetailsState(entry = old, seriesVersions = listOf(other), seriesVersionsRequestId = 9L))
        val corrected = requireNotNull(prior.applyDetailsEntryResult(DetailsLoadRequest(source.id), fresh))

        assertNull(corrected.applySeriesVersionsResult(request, listOf(other)))
        assertNull(corrected.applySeriesVersionsFailure(request, "Old context failed"))
        val newRequest = request.copy(seriesVersionsMatchContext = fresh.exactMediaWorkMatchContext())
        val completed = requireNotNull(corrected.applySeriesVersionsResult(newRequest, emptyList()))
        assertTrue(completed.details.seriesVersions.isEmpty())
        assertFalse(completed.details.seriesVersionsLoading)
    }

    @Test
    fun discoveryArrivalPublishesCurrentWitnessesBeforeDroppingAnInvalidOffer() {
        val source = media("source", ContentType.SERIES).copy(name = "Bad Sisters", year = 2022,
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
        val other = media("other", ContentType.SERIES).copy(
            id = "8:series:other", providerId = 8, name = source.name, year = source.year,
            metadata = mapOf("tmdb_id" to "124008"))
        val old = source.withContext(10, setOf(source.exactMediaWorkIdentity()))
        val conflict = source.copy(name = "Malas hermanas",
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt1234567"))
        val fresh = source.withContext(11, setOf(source.exactMediaWorkIdentity(), conflict.exactMediaWorkIdentity()))
        val request = DetailsLoadRequest(source.id, seriesVersionsRequestId = 9L,
            seriesVersionsMatchContext = old.exactMediaWorkMatchContext())
        val prior = AppUiState(route = AppRoute.Details(source.id),
            details = DetailsState(entry = old, series = SeriesDetails(old, emptyMap()),
                seriesQueueComplete = true, seriesVersions = listOf(other),
                seriesVersionsLoading = true, seriesVersionsRequestId = 9L))

        val published = requireNotNull(prior.applySeriesVersionsResult(request, listOf(other), currentEntry = fresh))

        assertEquals(fresh, published.details.entry)
        assertTrue(published.details.seriesVersions.isEmpty())
        assertFalse(published.details.seriesVersionsLoading)
        assertEquals(prior.details.series, published.details.series)
        assertTrue(published.details.seriesQueueComplete)
    }

    @Test
    fun discoveryArrivalUsesNewLocalAuthorityToPublishANewlyValidOffer() {
        val source = media("source", ContentType.SERIES).copy(name = "Bad Sisters", year = 2022)
        val other = media("other", ContentType.SERIES).copy(
            id = "8:series:other", providerId = 8, name = source.name, year = source.year)
        val old = source.withExactWorkRootIds(setOf(source.id))
        val fresh = source.withExactWorkRootIds(setOf(source.id, other.id))
        val discovered = other.withExactWorkRootIds(setOf(source.id, other.id))
        val request = DetailsLoadRequest(source.id, seriesVersionsRequestId = 9L,
            seriesVersionsMatchContext = old.exactMediaWorkMatchContext())
        val prior = AppUiState(route = AppRoute.Details(source.id),
            details = DetailsState(entry = old, seriesVersionsLoading = true, seriesVersionsRequestId = 9L))

        val published = requireNotNull(prior.applySeriesVersionsResult(request, listOf(discovered), currentEntry = fresh))

        assertEquals(fresh, published.details.entry)
        assertEquals(listOf(discovered), published.details.seriesVersions)
        assertFalse(published.details.seriesVersionsLoading)
        // A repeated current-root publication must not reattach the old selected A-only proof.
        val rebased = request.copy(seriesVersionsMatchContext = fresh.exactMediaWorkMatchContext())
        assertEquals(published, published.applySeriesVersionsResult(rebased, listOf(discovered), currentEntry = fresh))
        assertNull(published.applySeriesVersionsResult(request, emptyList(), currentEntry = old))
    }

    @Test
    fun discoveryArrivalRefusesAKnownDifferentShowAtTheSameSelectedRootId() {
        val lost = media("reused", ContentType.SERIES).copy(name = "Lost", year = 2004,
            metadata = mapOf("tmdb_id" to "4607"))
        val dark = lost.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        val request = DetailsLoadRequest(lost.id, seriesVersionsRequestId = 9L,
            seriesVersionsMatchContext = lost.exactMediaWorkMatchContext())
        val prior = AppUiState(route = AppRoute.Details(lost.id),
            details = DetailsState(entry = lost, seriesVersionsLoading = true, seriesVersionsRequestId = 9L))
        assertNull(prior.applySeriesVersionsResult(request, emptyList(), currentEntry = dark))
    }

    @Test
    fun anEpochOnlyContextRefreshKeepsUsableVersionsAndEpisodes() {
        val source = media("source", ContentType.SERIES).copy(name = "Bad Sisters", year = 2022)
        val other = media("other", ContentType.SERIES).copy(
            id = "8:series:other", providerId = 8, name = source.name, year = source.year,
        )
        val old = source.withContext(10, setOf(source.exactMediaWorkIdentity()))
        val fresh = source.withContext(11, setOf(source.exactMediaWorkIdentity()))
        val prior = AppUiState(
            route = AppRoute.Details(source.id),
            details = DetailsState(entry = old, series = SeriesDetails(old, emptyMap()),
                seriesQueueComplete = true, seriesVersions = listOf(other)),
        )
        val refreshed = requireNotNull(prior.applyDetailsEntryResult(DetailsLoadRequest(source.id), fresh))
        assertEquals(listOf(other), refreshed.details.seriesVersions)
        assertFalse(refreshed.details.seriesVersionsLoading)
        assertFalse(refreshed.details.seriesLoading)
        assertEquals(prior.details.series, refreshed.details.series)
    }

    @Test
    fun queueEnrichmentKeepsPlaybackAndNewerProgressAndRejectsOldAttempts() {
        val show = media("show", ContentType.SERIES)
        val current = Episode("current", 7, show.remoteId, 1, 2, "Current", "https://example.invalid/2",
            resumePositionMs = 40_000L, lastPlayedAt = 100L)
        val next = current.copy(id = "next", episodeNumber = 3, resumePositionMs = 0L)
        val playback = PlaybackSpec(current.id, "Current", uri = current.streamUrl,
            startPositionMs = 35_000L, episodeQueue = listOf(current), selectedEpisodeIndex = 0,
            playbackAttempt = 10L, progressAccountEpoch = 1L)
        val state = AppUiState(route = AppRoute.Player, currentPlayback = playback,
            details = DetailsState(entry = show, seriesLoading = true))
        val series = SeriesDetails(show, mapOf(1 to listOf(current.copy(resumePositionMs = 0L, lastPlayedAt = 50L), next)))
        val enriched = state.applyPlaybackSeriesDetails(playback, series)
        assertEquals(playback.uri, enriched.currentPlayback?.uri)
        assertEquals(35_000L, enriched.currentPlayback?.startPositionMs)
        assertEquals(40_000L, enriched.currentPlayback?.episodeQueue?.first()?.resumePositionMs)
        assertTrue(enriched.currentPlayback!!.episodeQueueComplete)
        assertFalse(enriched.details.seriesLoading)
        assertEquals(state, state.applyPlaybackSeriesDetails(playback.copy(playbackAttempt = 9), series))
        assertEquals(state, state.applyPlaybackSeriesDetails(playback.copy(progressAccountEpoch = 0), series))
    }

    @Test
    fun completeDiskSnapshotCanRefreshWithoutLosingItsUsableQueue() {
        val entry = media("series", ContentType.SERIES)
        val state = AppUiState(route = AppRoute.Details(entry.id), details = DetailsState(entry = entry))
        val result = requireNotNull(state.applySeriesDetailsResult(DetailsLoadRequest(entry.id),
            SeriesDetails(entry, emptyMap()), completeSnapshot = true, refreshing = true))
        assertTrue(result.details.seriesQueueComplete)
        assertTrue(result.details.seriesLoading)
        assertTrue(requireNotNull(result.applySeriesDetailsFailure(DetailsLoadRequest(entry.id), "Offline")).details.seriesQueueComplete)
    }

    @Test
    fun openingLibraryCardShowsDetailsBeforeRemoteRequestCompletes() {
        val entry = media("series", ContentType.SERIES)
        val state = AppUiState(library = LibraryState(type = ContentType.SERIES, items = listOf(entry)))
        val opened = state.prepareDetailsNavigation(entry.id)
        assertEquals(entry, opened.details.entry)
        assertFalse(opened.details.loading)
        assertTrue(opened.details.seriesLoading)
        assertNull(opened.prepareDetailsNavigation("unrelated").details.entry)
    }

    @Test
    fun metadataRefreshAndEpisodeFailureKeepCachedEpisodesVisible() {
        val entry = media("series", ContentType.SERIES)
        val series = SeriesDetails(entry, emptyMap())
        val state = AppUiState(route = AppRoute.Details(entry.id), details = DetailsState(entry = entry, series = series))
        val refreshed = requireNotNull(state.applyDetailsEntryResult(DetailsLoadRequest(entry.id), entry.copy(plot = "Updated")))
        assertEquals(series, refreshed.details.series)
        assertFalse(refreshed.details.seriesLoading)
        val failed = requireNotNull(refreshed.applySeriesDetailsFailure(DetailsLoadRequest(entry.id), "Offline"))
        assertEquals(series, failed.details.series)
        assertFalse(failed.details.loading)
    }

    @Test
    fun onlyFreshSeriesDetailsCertifyTheEpisodeQueue() {
        val entry = media("series", ContentType.SERIES)
        val request = DetailsLoadRequest(entry.id)
        val series = SeriesDetails(entry, emptyMap())
        val loading = AppUiState(
            route = AppRoute.Details(entry.id),
            details = DetailsState(entry = entry, seriesLoading = true),
        )

        val cached = requireNotNull(loading.applySeriesDetailsResult(request, series))
        assertFalse(cached.details.seriesQueueComplete)
        val fresh = requireNotNull(cached.applySeriesDetailsResult(request, series, completeSnapshot = true))
        assertTrue(fresh.details.seriesQueueComplete)
        val failedRefresh = requireNotNull(fresh.applySeriesDetailsFailure(request, "Offline"))
        assertTrue(failedRefresh.details.seriesQueueComplete)
        val unavailable = requireNotNull(fresh.applySeriesDetailsResult(request, null))
        assertFalse(unavailable.details.seriesQueueComplete)
    }

    @Test
    fun continuationEpisodeCacheKeepsLoadingThroughTheParallelMetadataRefresh() {
        val entry = media("show", ContentType.SERIES)
        val request = DetailsLoadRequest(entry.id)
        val episode = Episode(
            id = "7:episode:current", providerId = 7, seriesRemoteId = entry.remoteId,
            seasonNumber = 4, episodeNumber = 7, name = "Current episode",
            streamUrl = "https://example.invalid/current.mp4",
        )
        val partial = SeriesDetails(entry, mapOf(4 to listOf(episode)))
        val loading = AppUiState(
            route = AppRoute.Details(entry.id),
            details = DetailsState(entry = entry, seriesLoading = true),
        )

        val cached = requireNotNull(loading.applySeriesDetailsResult(request, partial))
        val metadata = requireNotNull(cached.applyDetailsEntryResult(request, entry.copy(plot = "Updated")))
        assertEquals(partial, metadata.details.series)
        assertTrue("A single continuation episode is not the full catalog", metadata.details.seriesLoading)
        assertFalse(metadata.details.seriesQueueComplete)

        val full = SeriesDetails(
            entry,
            mapOf(
                1 to listOf(episode.copy(id = "7:episode:pilot", seasonNumber = 1, episodeNumber = 1)),
                4 to listOf(episode),
            ),
        )
        val fresh = requireNotNull(metadata.applySeriesDetailsResult(request, full, completeSnapshot = true))
        assertEquals(full, fresh.details.series)
        assertFalse(fresh.details.seriesLoading)
        assertTrue(fresh.details.seriesQueueComplete)
    }

    @Test
    fun playerBackMustReloadAnIncompleteEpisodeCacheEvenAfterLoadingStops() {
        val entry = media("show", ContentType.SERIES)
        val request = DetailsLoadRequest(entry.id)
        val cached = AppUiState(
            route = AppRoute.Details(entry.id),
            details = DetailsState(entry = entry, series = SeriesDetails(entry, emptyMap())),
        )
        assertFalse(cached.copy(route = AppRoute.Player).canResumeDetailsAfterPlayer(AppRoute.Details(entry.id)))
        val failed = requireNotNull(cached.applySeriesDetailsFailure(request, "Offline"))
        assertFalse(failed.copy(route = AppRoute.Player).canResumeDetailsAfterPlayer(AppRoute.Details(entry.id)))
        val reopened = failed.prepareDetailsNavigation(entry.id)
        assertTrue(reopened.details.seriesLoading)
        assertNull(reopened.details.seriesError)
    }

    @Test
    fun detailsResultAppliesOnlyToMatchingDetailsRoute() {
        val entry = media("bbc", ContentType.LIVE)
        val request = DetailsLoadRequest(entry.id)
        val program = program("bbc")
        val state = AppUiState(route = AppRoute.Details(entry.id), details = DetailsState(loading = true))

        val loaded = state.applyDetailsResult(request, entry, programs = listOf(program), series = null)

        requireNotNull(loaded)
        assertFalse(loaded.details.loading)
        assertEquals(entry, loaded.details.entry)
        assertEquals(listOf(program), loaded.details.programs)
    }

    @Test
    fun aChannelsWholeGuideIsPublishedAndAFailedReadKeepsTheLastOne() {
        val entry = media("bbc", ContentType.LIVE)
        val request = DetailsLoadRequest(entry.id)
        val week = (0 until 200).map { index ->
            program("bbc").copy(id = "7:bbc:$index", startAt = index * 3_600_000L, endAt = (index + 1) * 3_600_000L)
        }
        val opened = AppUiState(route = AppRoute.Details(entry.id), details = DetailsState(entry = entry))
        assertFalse(opened.details.programsLoaded)

        val loaded = requireNotNull(opened.applyDetailsPrograms(request, week))
        assertEquals(week, loaded.details.programs)
        assertTrue(loaded.details.programsLoaded)

        val failed = requireNotNull(loaded.applyDetailsPrograms(request, null))
        assertEquals(week, failed.details.programs)
        assertTrue(requireNotNull(opened.applyDetailsPrograms(request, null)).details.programsLoaded)
        assertNull(opened.copy(route = AppRoute.Home).applyDetailsPrograms(request, week))
    }

    @Test
    fun playerBackReadsAChannelScheduleAgainWhenItHadNotAnswered() {
        val entry = media("bbc", ContentType.LIVE)
        val route = AppRoute.Details(entry.id)
        val unread = AppUiState(route = AppRoute.Player, details = DetailsState(entry = entry))

        assertFalse(unread.canResumeDetailsAfterPlayer(route))
        assertTrue(
            unread.copy(details = unread.details.copy(programsLoaded = true)).canResumeDetailsAfterPlayer(route),
        )
    }

    @Test
    fun staleDetailsResultIsIgnoredAfterRouteChanges() {
        val entry = media("bbc", ContentType.LIVE)
        val request = DetailsLoadRequest(entry.id)
        val state = AppUiState(route = AppRoute.Home, details = DetailsState(loading = true))

        assertNull(state.applyDetailsResult(request, entry, programs = emptyList(), series = null))
        assertFalse(state.isDetailsLoadActive(request))
    }

    @Test
    fun staleDetailsResultIsIgnoredAfterDifferentDetailsItemOpens() {
        val oldEntry = media("old", ContentType.MOVIE)
        val request = DetailsLoadRequest(oldEntry.id)
        val state = AppUiState(route = AppRoute.Details("7:movie:new"), details = DetailsState(loading = true))

        assertNull(state.applyDetailsResult(request, oldEntry, programs = emptyList(), series = null))
        assertFalse(state.isDetailsLoadActive(request))
    }

    @Test
    fun activeDetailsRequestMatchesRequestedMediaId() {
        val request = DetailsLoadRequest("7:movie:active")
        val state = AppUiState(route = AppRoute.Details("7:movie:active"))

        assertTrue(state.isDetailsLoadActive(request))
    }

    @Test
    fun playerBackCanResumeCompleteMatchingDetailsWithoutReloading() {
        val entry = media("series", ContentType.SERIES)
        val route = AppRoute.Details(entry.id)
        val loaded = AppUiState(
            route = AppRoute.Player,
            details = DetailsState(
                entry = entry, series = SeriesDetails(entry, emptyMap()), seriesQueueComplete = true,
            ),
        )

        assertTrue(loaded.canResumeDetailsAfterPlayer(route))
        assertFalse(loaded.canResumeDetailsAfterPlayer(AppRoute.Details("7:series:other")))
        assertFalse(loaded.copy(details = loaded.details.copy(seriesLoading = true)).canResumeDetailsAfterPlayer(route))
    }

    @Test
    fun playerBackCanReuseMovieAndDirectM3uDetailsWithoutAnEpisodeQueue() {
        val movie = media("movie", ContentType.MOVIE)
        val direct = media("direct", ContentType.SERIES).copy(
            metadata = mapOf(M3U_DIRECT_PLAYBACK_METADATA to "true"),
        )
        for (entry in listOf(movie, direct)) {
            val loaded = AppUiState(route = AppRoute.Player, details = DetailsState(entry = entry))
            assertTrue(loaded.canResumeDetailsAfterPlayer(AppRoute.Details(entry.id)))
        }
    }

    @Test
    fun detailsFailureStopsLoadingAndRemainsRetryableOnTheMatchingRoute() {
        val request = DetailsLoadRequest("7:movie:failed")
        val loading = AppUiState(
            route = AppRoute.Details(request.mediaId),
            details = DetailsState(loading = true),
        )

        val failed = loading.applyDetailsLoadFailure(request, "Unable to load item details")

        requireNotNull(failed)
        assertFalse(failed.details.loading)
        assertEquals("Unable to load item details", failed.details.error)
        assertNull(failed.details.entry)
        assertNull(
            loading.copy(route = AppRoute.Home)
                .applyDetailsLoadFailure(request, "Stale failure"),
        )
    }

    @Test
    fun seriesFailurePreservesTheLoadedEntryAndCanBeReplacedByRetryResult() {
        val entry = media("series", ContentType.SERIES)
        val request = DetailsLoadRequest(entry.id)
        val loading = AppUiState(
            route = AppRoute.Details(entry.id),
            details = DetailsState(loading = true),
        )
        val entryLoaded = requireNotNull(loading.applyDetailsEntryResult(request, entry))

        val failed = requireNotNull(entryLoaded.applySeriesDetailsFailure(request, "Unable to load episodes"))
        val series = SeriesDetails(entry, emptyMap())
        val retried = requireNotNull(
            failed.copy(details = failed.details.copy(seriesLoading = true, seriesError = null))
                .applySeriesDetailsResult(request, series, completeSnapshot = true),
        )

        assertEquals(entry, failed.details.entry)
        assertFalse(failed.details.seriesLoading)
        assertEquals("Unable to load episodes", failed.details.seriesError)
        assertEquals(series, retried.details.series)
        assertNull(retried.details.seriesError)
        assertFalse(retried.details.seriesLoading)
    }

    @Test
    fun directM3uSeriesDoesNotWaitForAnEpisodeCatalogThatCannotExist() {
        val entry = media("direct-entry", ContentType.SERIES).copy(
            streamUrl = "https://example.invalid/direct-entry.mp4",
            metadata = mapOf(M3U_DIRECT_PLAYBACK_METADATA to "true"),
        )
        val request = DetailsLoadRequest(entry.id)
        val loading = AppUiState(
            route = AppRoute.Details(entry.id),
            details = DetailsState(loading = true),
        )

        val loaded = loading.applyDetailsEntryResult(request, entry)

        requireNotNull(loaded)
        assertFalse(loaded.details.loading)
        assertFalse(loaded.details.seriesLoading)
        assertNull(loaded.details.seriesError)
    }

    private fun MediaEntry.withContext(revision: Long, witnesses: Set<ExactMediaWorkIdentity>) = copy(
        metadata = metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
            revision, id, providerId, exactMediaWorkIdentity(), setOf(id), witnesses,
        ).metadataJson()),
    )

    private fun media(remoteId: String, type: ContentType): MediaEntry =
        MediaEntry(
            id = "7:${type.name.lowercase()}:$remoteId",
            providerId = 7,
            remoteId = remoteId,
            type = type,
            name = remoteId,
        )

    private fun program(channelId: String): Program =
        Program(
            id = "7:$channelId:now",
            providerId = 7,
            channelId = channelId,
            title = "Now",
            startAt = 1_000L,
            endAt = 2_000L,
        )
}
