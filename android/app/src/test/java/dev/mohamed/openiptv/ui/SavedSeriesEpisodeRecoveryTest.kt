package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.CachedSeriesDetails
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_TAGS
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.SeriesResumeTarget
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedSeriesEpisodeRecoveryTest {
    private val root = MediaEntry("7:series:lost", 7L, "lost", ContentType.SERIES,
        name = "Lost (2004) [4K]", year = 2004, metadata = mapOf("tmdb_id" to "4607"))
    private val target = episode(1, 55_000L, 100L, "saved")
    private val provider = ProviderProfile(id = 7L, name = "Selected", type = ProviderType.CATALOG_SERVER,
        configurationRevision = 3L)
    private val initial = AppUiState(route = AppRoute.Details(root.id), selectedProviderId = 7L,
        providers = listOf(provider), accountBoundaryEpoch = 4L,
        details = DetailsState(entry = root, seriesLoading = true, seriesVersionsLoading = true,
            seriesVersionsRequestId = 8L, seriesVersions = listOf(root.copy(id = "8:series:lost", providerId = 8L))))
    private val request = DetailsLoadRequest(root.id, accountBoundaryEpoch = 4L)

    @Test
    fun aRecoveredTargetIsPlayableWhileFullEpisodesAndVersionsStayPending() {
        val selected = root.copy(favorite = true, plot = "Current metadata")
        val state = initial.copy(details = initial.details.copy(entry = selected))
        val result = requireNotNull(state.applyRecoveredSeriesEpisode(request, initial, cached(target)))
        assertEquals(selected, result.details.entry)
        assertEquals(target, result.details.series!!.preferredEpisode())
        assertEquals(target.streamUrl, result.details.series!!.preferredEpisode()!!.streamUrl)
        assertTrue(result.details.seriesLoading)
        assertFalse(result.details.seriesQueueComplete)
        assertTrue(result.details.seriesVersionsLoading)
        assertEquals(initial.details.seriesVersions, result.details.seriesVersions)
        assertEquals(8L, result.details.seriesVersionsRequestId)
    }

    @Test
    fun fullSnapshotTakesPrecedenceOverLateRecovery() {
        val full = SeriesDetails(root, mapOf(1 to listOf(target, episode(2, 0L, 0L, ""))))
        val complete = initial.copy(details = initial.details.copy(series = full,
            seriesQueueComplete = true, seriesLoading = false))
        assertNull(complete.applyRecoveredSeriesEpisode(request, initial, cached(target)))
        val returnedCompleteCache = cached(target).copy(fetchedAt = 123L)
        val pending = requireNotNull(initial.applyRecoveredSeriesEpisode(request, initial, returnedCompleteCache))
        assertTrue(pending.details.seriesLoading)
        assertFalse(pending.details.seriesQueueComplete)
    }

    @Test
    fun aFailedFullListDoesNotDiscardTheIndependentlyRecoveredSavedEpisode() {
        val failed = initial.copy(details = initial.details.copy(seriesLoading = false,
            seriesError = "Full list unavailable"))
        val result = requireNotNull(failed.applyRecoveredSeriesEpisode(request, initial, cached(target)))
        assertEquals(target, result.details.series!!.preferredEpisode())
        assertEquals("Full list unavailable", result.details.seriesError)
        assertFalse(result.details.seriesLoading)
        assertFalse(result.details.seriesQueueComplete)
        assertTrue(result.details.seriesVersionsLoading)
    }

    @Test
    fun staleRouteAccountProviderConfigurationAndVisibilityCannotPublish() {
        val stale = listOf(
            initial.copy(route = AppRoute.Player),
            initial.copy(route = AppRoute.Details("other")),
            initial.copy(accountBoundaryEpoch = 5L),
            initial.copy(selectedProviderId = null),
            initial.copy(providers = listOf(provider.copy(configurationRevision = 4L))),
            initial.copy(providers = listOf(provider.copy(enabled = false))),
            initial.copy(providers = listOf(provider.copy(ownerNamespace = "another-owner"))),
            initial.copy(settings = initial.settings.copy(adultContentHidden = !initial.settings.adultContentHidden)),
            initial.copy(parentalUnlocked = !initial.parentalUnlocked),
        )
        stale.forEach {
            assertNull(it.applyRecoveredSeriesEpisode(request, initial, cached(target)))
            val failed = it.copy(details = it.details.copy(seriesLoading = false,
                seriesError = "Full list unavailable"))
            assertNull(failed.applyRecoveredSeriesEpisode(request, initial, cached(target)))
        }
    }

    @Test
    fun currentRootAndReturnedAuthorityMustAgreeAndRejectKnownReuse() {
        listOf(root.copy(id = "other"), root.copy(providerId = 8L), root.copy(remoteId = "other"),
            root.copy(type = ContentType.MOVIE), root.copy(year = 2005),
            root.withExactWorkRootIds(setOf(root.id, "8:series:other")),
        ).forEach { wrong ->
            assertNull(initial.applyRecoveredSeriesEpisode(request, initial, cached(target, wrong)))
        }
        val reused = root.copy(year = 2005)
        val changed = initial.copy(details = initial.details.copy(entry = reused))
        assertNull(changed.applyRecoveredSeriesEpisode(request, initial, cached(target, reused)))
        val failedReuse = changed.copy(details = changed.details.copy(seriesLoading = false,
            seriesError = "Full list unavailable"))
        assertNull(failedReuse.applyRecoveredSeriesEpisode(request, initial, cached(target, reused)))
        // A semantic correction may advance while HTTP runs. Accept only its latest matching
        // owned cache; the captured original work still has to remain temporally compatible.
        val current = root.withExactWorkRootIds(setOf(root.id, "8:series:other"))
        val corrected = initial.copy(details = initial.details.copy(entry = current))
        assertTrue(corrected.applyRecoveredSeriesEpisode(request, initial, cached(target, current)) != null)
    }

    @Test
    fun recoveredRowsMustBindTheirExactProviderParentCoordinatesAndPlayableUrl() {
        listOf(target.copy(providerId = 8L), target.copy(seriesRemoteId = "another-show"),
            target.copy(seasonNumber = -1), target.copy(episodeNumber = 0), target.copy(streamUrl = ""),
            target.copy(watchProgress = target.watchProgress!!.copy(mediaId = "another-episode")),
            target.copy(watchProgress = target.watchProgress!!.copy(removed = true)),
        ).forEach { wrong ->
            assertNull(initial.applyRecoveredSeriesEpisode(request, initial, cached(wrong)))
        }
        val existing = initial.copy(details = initial.details.copy(series = SeriesDetails(root, mapOf(1 to listOf(target)))))
        assertNull(existing.applyRecoveredSeriesEpisode(request, existing,
            cached(target.copy(episodeNumber = 2))))
        val wrongQueueRoot = existing.copy(details = existing.details.copy(
            series = SeriesDetails(root.copy(year = 2005), mapOf(1 to listOf(target)))))
        assertNull(wrongQueueRoot.applyRecoveredSeriesEpisode(request, existing, cached(target)))
    }

    @Test
    fun aConcurrentLocalResetKeepsItsCurrentCheckpointAndUriWhenAnotherTargetArrives() {
        val prior = episode(1, 40_000L, 100L, "before")
        val captured = initial.copy(details = initial.details.copy(series = SeriesDetails(root, mapOf(1 to listOf(prior)))))
        val reset = prior.copy(streamUrl = "https://selected.invalid/current.mp4", resumePositionMs = 0L,
            watchProgress = prior.watchProgress!!.copy(positionMs = 0L, playedAt = 300L, eventId = "local-reset"))
        val current = captured.copy(details = captured.details.copy(series = SeriesDetails(root, mapOf(1 to listOf(reset)))))
        val nextTarget = episode(2, 55_000L, 200L, "next-saved")
        val recovered = CachedSeriesDetails(SeriesDetails(root, mapOf(1 to listOf(prior, nextTarget)),
            savedResumeTarget = SeriesResumeTarget(nextTarget.id, 200L, "next-saved")), null)
        val result = requireNotNull(current.applyRecoveredSeriesEpisode(request, captured, recovered))
        assertEquals(listOf(reset, nextTarget), result.details.series!!.seasons.getValue(1))
        assertTrue(result.details.seriesLoading)
    }

    @Test
    fun olderKnownEventsCannotUndoRowsButCanonicalSameEventClockNormalizationCan() {
        val future = episode(1, 55_000L, 1_000L, "same-event")
        val state = initial.copy(details = initial.details.copy(series = SeriesDetails(root, mapOf(1 to listOf(future)))))
        val older = future.copy(watchProgress = future.watchProgress!!.copy(playedAt = 500L, eventId = "older-event"))
        assertEquals(future, requireNotNull(state.applyRecoveredSeriesEpisode(request, state, cached(older)))
            .details.series!!.seasons.getValue(1).single())
        val canonical = future.copy(streamUrl = "https://selected.invalid/replacement.mp4", lastPlayedAt = 500L,
            watchProgress = future.watchProgress!!.copy(playedAt = 500L))
        val merged = requireNotNull(state.applyRecoveredSeriesEpisode(request, state, cached(canonical)))
            .details.series!!.seasons.getValue(1).single()
        assertEquals(future.streamUrl, merged.streamUrl)
        assertEquals(500L, merged.watchProgress!!.playedAt)
        assertEquals(500L, merged.lastPlayedAt)
        assertEquals("same-event", merged.watchProgress!!.eventId)
        val knownNext = episode(2, 0L, 0L, "").copy(watchProgress = null)
        assertEquals(knownNext, requireNotNull(initial.applyRecoveredSeriesEpisode(request, initial, cached(knownNext)))
            .details.series!!.preferredEpisode())
    }

    @Test
    fun aMissingCompletedRowCannotMakeAnOlderPartialEpisodeReplaceTheVerifiedNextTarget() {
        val older = episode(1, 40_000L, 100L, "older")
        val next = episode(3, 0L, 0L, "").copy(watchProgress = null, lastPlayedAt = null)
        val captured = initial.copy(details = initial.details.copy(series = SeriesDetails(root, mapOf(1 to listOf(older)))))
        val recovered = CachedSeriesDetails(SeriesDetails(root, mapOf(1 to listOf(older, next)),
            savedResumeTarget = SeriesResumeTarget(next.id, 200L, "completed-e2")), null)

        val result = requireNotNull(captured.applyRecoveredSeriesEpisode(request, captured, recovered))
        val series = requireNotNull(result.details.series)
        assertEquals(listOf(older, next), series.seasons.getValue(1))
        assertEquals(next, series.preferredEpisode())
        assertEquals("Play S1 E3", series.preferredEpisode()!!.primaryActionLabel())
        assertFalse(series.seasons.values.flatten().any { it.episodeNumber == 2 })
        assertTrue(result.details.seriesLoading)
        assertFalse(result.details.seriesQueueComplete)
    }

    @Test
    fun aDistinctNewerRenderedCheckpointSupersedesTheRecoveryHintByTimeThenEvent() {
        val old = episode(1, 40_000L, 100L, "older")
        val next = episode(3, 0L, 0L, "").copy(watchProgress = null, lastPlayedAt = null)
        val series = SeriesDetails(root, mapOf(1 to listOf(old, next)),
            savedResumeTarget = SeriesResumeTarget(next.id, 200L, "m-event"))
        val newer = episode(1, 60_000L, 300L, "newer-local")
        assertEquals(newer, series.copy(seasons = mapOf(1 to listOf(newer, next))).preferredEpisode())
        val sameTimeNewer = episode(1, 60_000L, 200L, "z-cloud")
        assertEquals(sameTimeNewer, series.copy(seasons = mapOf(1 to listOf(sameTimeNewer, next))).preferredEpisode())
        val sameTimeOlder = episode(1, 60_000L, 200L, "a-older")
        assertEquals(next, series.copy(seasons = mapOf(1 to listOf(sameTimeOlder, next))).preferredEpisode())
        val canonical = episode(3, 55_000L, 100L, "m-event")
        assertEquals(canonical, series.copy(seasons = mapOf(1 to listOf(old, canonical))).preferredEpisode())
        // The same event's canonical lower clock cannot mask a later distinct real checkpoint.
        val normalized = episode(3, 55_000L, 500L, "m-event")
        val later = episode(1, 60_000L, 750L, "newer-after-normalization")
        assertEquals(later, series.copy(seasons = mapOf(1 to listOf(later, normalized)),
            savedResumeTarget = SeriesResumeTarget(next.id, 1_000L, "m-event")).preferredEpisode())
    }

    @Test
    fun aMissingRemovedOrUnplayableHintCannotOverrideNormalCurrentEpisodeSelection() {
        val old = episode(1, 40_000L, 100L, "older")
        val next = episode(3, 0L, 0L, "").copy(watchProgress = null)
        val series = SeriesDetails(root, mapOf(1 to listOf(old, next)),
            savedResumeTarget = SeriesResumeTarget(next.id, 200L, "completed-e2"))
        assertEquals(old, series.copy(savedResumeTarget = SeriesResumeTarget("missing", 200L, "completed-e2")).preferredEpisode())
        val removed = next.copy(watchProgress = WatchProgress(next.id, 0L, 120_000L, false, 200L, "completed-e2", removed = true))
        assertEquals(old, series.copy(seasons = mapOf(1 to listOf(old, removed))).preferredEpisode())
        assertEquals(old, series.copy(seasons = mapOf(1 to listOf(old, next.copy(streamUrl = "")))).preferredEpisode())
    }

    @Test
    fun recoveryRequiresTheExplicitPresentTargetInsteadOfAnInferredPartialQueueDefault() {
        assertNull(initial.applyRecoveredSeriesEpisode(request, initial,
            cached(target).copy(details = cached(target).details.copy(savedResumeTarget = null))))
        val missing = cached(target).copy(details = cached(target).details.copy(
            savedResumeTarget = SeriesResumeTarget("missing", 100L, "saved")))
        assertNull(initial.applyRecoveredSeriesEpisode(request, initial, missing))
    }

    @Test
    fun aNewerSameWorkProofArrivesWithItsSavedTargetWithoutRestartingVersions() {
        val capturedRoot = root.withCatalogProof(10L).copy(
            streamUrl = "https://selected.invalid/retained-series.mp4", durationMs = 180_000L,
            headers = mapOf("X-Selected" to "4K"), plot = "Current selected description",
            favorite = false, userHidden = false, resumePositionMs = 55_000L, lastPlayedAt = 100L,
        ).let { it.copy(metadata = it.metadata + (MEDIA_PRESENTATION_TAGS to "4K|EN")) }
        val captured = initial.copy(details = initial.details.copy(entry = capturedRoot))
        val selected = capturedRoot.copy(favorite = true, userHidden = true,
            resumePositionMs = 0L, lastPlayedAt = 300L)
        val current = captured.copy(details = captured.details.copy(entry = selected))
        val returned = root.withCatalogProof(20L).copy(
            streamUrl = "https://selected.invalid/stale-root.mp4", durationMs = 1L,
            headers = mapOf("X-Selected" to "stale"), plot = "Older cache description",
        ).let { it.copy(metadata = it.metadata + (MEDIA_PRESENTATION_TAGS to "HD")) }

        val result = requireNotNull(current.applyRecoveredSeriesEpisode(request, captured, cached(target, returned)))
        val entry = requireNotNull(result.details.entry)
        assertEquals(20L, entry.catalogExactWorkContext()!!.revision)
        assertEquals(selected.streamUrl, entry.streamUrl)
        assertEquals(selected.durationMs, entry.durationMs)
        assertEquals(selected.headers, entry.headers)
        assertEquals(selected.plot, entry.plot)
        assertEquals("4K|EN", entry.metadata[MEDIA_PRESENTATION_TAGS])
        assertTrue(entry.favorite)
        assertTrue(entry.userHidden)
        assertEquals(0L, entry.resumePositionMs)
        assertEquals(300L, entry.lastPlayedAt)
        assertEquals(entry, result.details.series!!.series)
        assertEquals(target, result.details.series!!.preferredEpisode())
        assertTrue(result.details.seriesLoading)
        assertFalse(result.details.seriesQueueComplete)
        assertTrue(result.details.seriesVersionsLoading)
        assertEquals(captured.details.seriesVersions, result.details.seriesVersions)
        assertEquals(8L, result.details.seriesVersionsRequestId)
    }

    @Test
    fun changedMatchingFactsPublishTheTargetAndFilterOldAlternativesTogether() {
        val siblingId = "7:series:lost-hd"
        val capturedRoot = root.withCatalogProof(10L, setOf(root.id, siblingId))
        val sibling = root.copy(id = siblingId, remoteId = "lost-hd")
            .withCatalogProof(10L, setOf(root.id, siblingId))
        val captured = initial.copy(details = initial.details.copy(
            entry = capturedRoot, seriesVersions = listOf(sibling),
        ))
        val witness = root.exactMediaWorkIdentity().copy(year = 2017)
        val returned = root.withCatalogProof(20L, setOf(root.id),
            setOf(root.exactMediaWorkIdentity(), witness))

        val result = requireNotNull(captured.applyRecoveredSeriesEpisode(request, captured, cached(target, returned)))
        assertEquals(20L, result.details.entry!!.catalogExactWorkContext()!!.revision)
        assertEquals(target, result.details.series!!.preferredEpisode())
        assertEquals(target.streamUrl, result.details.series!!.preferredEpisode()!!.streamUrl)
        assertTrue(result.details.seriesVersions.isEmpty())
        assertFalse(result.details.seriesVersionsLoading)
        assertNull(result.details.seriesVersionsError)
        assertEquals(9L, result.details.seriesVersionsRequestId)
        assertTrue(result.details.seriesLoading)
        assertFalse(result.details.seriesQueueComplete)
    }

    @Test
    fun anOlderRecoveredProofCannotReplaceANewerCurrentProofEvenWhenFactsAgree() {
        val captured = initial.copy(details = initial.details.copy(entry = root.withCatalogProof(10L)))
        val newer = captured.copy(details = captured.details.copy(entry = root.withCatalogProof(30L)))
        assertNull(newer.applyRecoveredSeriesEpisode(request, captured, cached(target, root.withCatalogProof(20L))))
        assertNull(newer.applyRecoveredSeriesEpisode(request, captured, cached(target, root)))
        assertEquals(30L, newer.details.entry!!.catalogExactWorkContext()!!.revision)
        assertNull(newer.details.series)
        assertEquals(8L, newer.details.seriesVersionsRequestId)
    }

    @Test
    fun aCurrentMatchingCorrectionCannotBeReplacedByAnOlderWiderRecovery() {
        val siblingId = "7:series:lost-hd"
        val capturedRoot = root.withCatalogProof(10L, setOf(root.id, siblingId))
        val witness = root.exactMediaWorkIdentity().copy(year = 2017)
        val currentRoot = root.withCatalogProof(30L, setOf(root.id), setOf(root.exactMediaWorkIdentity(), witness))
        val captured = initial.copy(details = initial.details.copy(entry = capturedRoot))
        val corrected = captured.copy(details = captured.details.copy(
            entry = currentRoot, seriesVersions = emptyList(), seriesVersionsRequestId = 9L,
        ))
        assertNull(corrected.applyRecoveredSeriesEpisode(request, captured,
            cached(target, root.withCatalogProof(20L, setOf(root.id, siblingId)))))
        assertEquals(currentRoot, corrected.details.entry)
        assertTrue(corrected.details.seriesVersions.isEmpty())
        assertEquals(9L, corrected.details.seriesVersionsRequestId)
    }

    private fun MediaEntry.withCatalogProof(
        revision: Long,
        roots: Set<String> = setOf(id),
        witnesses: Set<dev.mohamed.openiptv.domain.ExactMediaWorkIdentity> = setOf(exactMediaWorkIdentity()),
    ): MediaEntry = copy(metadata = metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
        revision, id, providerId, exactMediaWorkIdentity(), roots, witnesses,
    ).metadataJson()))

    private fun cached(ep: Episode, selected: MediaEntry = root) =
        CachedSeriesDetails(SeriesDetails(selected, mapOf(ep.seasonNumber to listOf(ep)),
            savedResumeTarget = SeriesResumeTarget(ep.id, ep.watchProgress?.playedAt ?: 100L,
                ep.watchProgress?.eventId?.takeIf(String::isNotBlank) ?: "saved-activity")), null)

    private fun episode(number: Int, position: Long, playedAt: Long, event: String) = Episode(
        id = "7:episode:lost-1-" + number, providerId = 7L, seriesRemoteId = "lost",
        seasonNumber = 1, episodeNumber = number, name = "Episode " + number,
        streamUrl = "https://selected.invalid/episode-" + number + ".mp4", durationMs = 120_000L,
        resumePositionMs = position, lastPlayedAt = playedAt,
        watchProgress = WatchProgress("7:episode:lost-1-" + number, position, 120_000L, false, playedAt, event),
    )
}
