package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CachedDetailsProgressRefreshTest {
    @Test
    fun movieCompletionClearsResumeAndRetainsConcurrentFavoriteAndCatalogFields() {
        val selected = root(ContentType.MOVIE).copy(resumePositionMs = 40_000L, lastPlayedAt = 100L)
        val initial = state(selected)
        val current = initial.withFavorite(selected.id, true)
        val cached = selected.copy(resumePositionMs = 0L, lastPlayedAt = 200L,
            streamUrl = "https://different.invalid/cache", durationMs = 80_000L, plot = "Changed cache")

        val refreshed = requireNotNull(current.applyCachedDetailsPersonalization(initial, cached))

        assertEquals(selected.copy(resumePositionMs = 0L, lastPlayedAt = 200L, favorite = true),
            refreshed.details.entry)
        assertSame(current.details.programs, refreshed.details.programs)
        assertEquals(current.details.seriesVersionsRequestId, refreshed.details.seriesVersionsRequestId)
        assertTrue(refreshed.details.seriesVersionsLoading)
        assertEquals(current.details.seriesVersionsError, refreshed.details.seriesVersionsError)
    }

    @Test
    fun aLocalStartOverOrCheckpointAfterTheReadCannotBeOverwritten() {
        val selected = root(ContentType.MOVIE).copy(resumePositionMs = 40_000L, lastPlayedAt = 100L)
        val initial = state(selected)
        val cached = selected.copy(resumePositionMs = 60_000L, lastPlayedAt = 200L)
        listOf(0L, 75_000L).forEach { position ->
            val current = initial.copy(details = initial.details.copy(
                entry = selected.copy(resumePositionMs = position, lastPlayedAt = 300L)))
            assertNull(current.applyCachedDetailsPersonalization(initial, cached))
            assertNull(current.applyCachedDetailsPersonalization(initial,
                cached.withExactWorkRootIds(setOf(selected.id)), versionsRequestId = 12L))
        }
    }

    @Test
    fun sameRootAuthorityCorrectionPreservesAnInterleavedFavoriteAndFreshCheckpoint() {
        val selected = root(ContentType.MOVIE).copy(resumePositionMs = 40_000L, lastPlayedAt = 100L)
            .withExactWorkRootIds(setOf("7:movie:source", "8:movie:other"))
        val initial = state(selected)
        val current = initial.withFavorite(selected.id, true)
        val cached = selected.copy(resumePositionMs = 0L, lastPlayedAt = 200L)
            .withExactWorkRootIds(setOf(selected.id))

        val refreshed = requireNotNull(current.applyCachedDetailsPersonalization(initial, cached,
            versionsRequestId = 12L))

        assertEquals(cached.copy(favorite = true), refreshed.details.entry)
        assertEquals(12L, refreshed.details.seriesVersionsRequestId)
        assertFalse(refreshed.details.seriesVersionsLoading)
    }

    @Test
    fun sharedEpisodeCompletionAndNewResumeKeepTheSelectedQueueAndVersionJobs() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val second = queue.seasons.getValue(2).single()
        val cached = queue.copy(seasons = mapOf(
            1 to listOf(withProgress(first, 100_000L, true, 200L, "first-new").copy(
                streamUrl = "https://different.invalid/first", durationMs = 90_000L)),
            2 to listOf(withProgress(second, 55_000L, false, 201L, "second-new")),
        ))
        val current = initial.withFavorite(queue.series.id, true)

        val refreshed = requireNotNull(current.applyCachedDetailsPersonalization(
            initial, queue.series, cached))
        val updated = refreshed.details.series!!

        assertTrue(updated.seasons.getValue(1).single().isWatched())
        assertEquals(second.id, updated.preferredEpisode()!!.id)
        assertEquals(55_000L, updated.seasons.getValue(2).single().resumePositionMs)
        assertEquals(first.streamUrl, updated.seasons.getValue(1).single().streamUrl)
        assertEquals(first.durationMs, updated.seasons.getValue(1).single().durationMs)
        assertEquals(queue.seasons.values.flatten().map(Episode::id),
            updated.seasons.values.flatten().map(Episode::id))
        assertSame(queue.series, updated.series)
        assertTrue(refreshed.details.entry!!.favorite)
        assertEquals(initial.details.seriesQueueComplete, refreshed.details.seriesQueueComplete)
        assertEquals(initial.details.seriesVersions, refreshed.details.seriesVersions)
        assertEquals(initial.details.seriesVersionsRequestId, refreshed.details.seriesVersionsRequestId)
        assertEquals(initial.details.seriesVersionsLoading, refreshed.details.seriesVersionsLoading)
    }

    @Test
    fun aLaterLocalEpisodeCheckpointOrWatchedActionRejectsTheEarlierQueueRead() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val cached = queue.copy(seasons = mapOf(
            1 to listOf(withProgress(first, 55_000L, false, 200L, "remote"))))
        listOf(false, true).forEach { completed ->
            val current = initial.applyEpisodePlaybackProgress(
                first.id, if (completed) 100_000L else 75_000L, 100_000L, completed, 300L)
            assertNull(current.applyCachedDetailsPersonalization(initial, queue.series, cached))
            assertNull(current.applyCachedDetailsPersonalization(initial,
                queue.series.withExactWorkRootIds(setOf(queue.series.id)),
                cached.copy(series = queue.series.withExactWorkRootIds(setOf(queue.series.id))),
                versionsRequestId = 12L))
        }
    }

    @Test
    fun partialCacheCannotReplaceCoordinatesOrAddEpisodesToTheSelectedQueue() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val second = queue.seasons.getValue(2).single()
        val fresh = withProgress(first, 55_000L, false, 200L, "fresh")
        val cached = queue.copy(seasons = mapOf(1 to listOf(fresh, second.copy(id = "unrequested"))))

        val refreshed = requireNotNull(initial.applyCachedDetailsPersonalization(initial, queue.series, cached))
        assertEquals(55_000L, refreshed.details.series!!.seasons.getValue(1).single().resumePositionMs)
        assertSame(second, refreshed.details.series!!.seasons.getValue(2).single())
        assertEquals(queue.seasons.values.flatten().map(Episode::id),
            refreshed.details.series!!.seasons.values.flatten().map(Episode::id))

        val foreign = listOf(
            fresh.copy(providerId = 8L),
            fresh.copy(seriesRemoteId = "another-parent"),
            fresh.copy(seasonNumber = 2),
            fresh.copy(episodeNumber = 2),
            fresh.copy(watchProgress = fresh.watchProgress!!.copy(mediaId = second.id)),
        )
        foreign.forEach { row ->
            assertSame(initial, initial.applyCachedDetailsPersonalization(initial, queue.series,
                queue.copy(seasons = mapOf(1 to listOf(row)))))
        }
    }

    @Test
    fun sameEventClockNormalizationIsAcceptedButAnOlderDifferentEventIsNot() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val canonical = withProgress(first, 0L, false, 50L, "m-event")
        val refreshed = requireNotNull(initial.applyCachedDetailsPersonalization(initial, queue.series,
            queue.copy(seasons = mapOf(1 to listOf(canonical)))))
        assertEquals(canonical.watchProgress, refreshed.details.series!!.seasons.getValue(1).single().watchProgress)

        val older = withProgress(first, 10_000L, false, 50L, "different")
        assertSame(initial, initial.applyCachedDetailsPersonalization(initial, queue.series,
            queue.copy(seasons = mapOf(1 to listOf(older)))))
    }

    @Test
    fun equalTimestampUsesEventOrderAndExplicitRemovalDoesNotBecomeWatched() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val older = withProgress(first, 10_000L, false, 100L, "a-event")
        assertSame(initial, initial.applyCachedDetailsPersonalization(initial, queue.series,
            queue.copy(seasons = mapOf(1 to listOf(older)))))

        val removed = withProgress(first, 0L, false, 100L, "z-event").let {
            it.copy(watchProgress = it.watchProgress!!.copy(removed = true))
        }
        val refreshed = requireNotNull(initial.applyCachedDetailsPersonalization(initial, queue.series,
            queue.copy(seasons = mapOf(1 to listOf(removed)))))
        val updated = refreshed.details.series!!.seasons.getValue(1).single()
        assertTrue(updated.watchProgress!!.removed)
        assertFalse(updated.isWatched())
    }

    @Test
    fun freshAuthorityCanClearInvalidatedProgressWithoutReplacingThePlayableOffer() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val corrected = queue.series.withExactWorkRootIds(setOf(queue.series.id))
        val cached = queue.copy(series = corrected, seasons = mapOf(
            1 to listOf(first.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null))))
        val refreshed = requireNotNull(initial.applyCachedDetailsPersonalization(initial, corrected,
            cached, versionsRequestId = 12L))
        val updated = refreshed.details.series!!.seasons.getValue(1).single()
        assertNull(updated.watchProgress)
        assertEquals(0L, updated.resumePositionMs)
        assertEquals(first.streamUrl, updated.streamUrl)
        assertEquals(12L, refreshed.details.seriesVersionsRequestId)
    }

    @Test
    fun authoritativeSameContextAbsenceClearsThePresentExactEpisodeCheckpoint() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val absent = first.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null)
        val cached = queue.copy(seasons = queue.seasons + (1 to listOf(absent)))

        val refreshed = requireNotNull(initial.applyCachedDetailsPersonalization(initial, queue.series, cached))
        val updated = refreshed.details.series!!.seasons.getValue(1).single()

        assertNull("An authoritative current row with no progress must clear the old projected checkpoint",
            updated.watchProgress)
        assertEquals(0L, updated.resumePositionMs)
        assertNull(updated.lastPlayedAt)
        assertEquals(first.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null), updated)
        assertEquals(queue.seasons.getValue(2).single(), refreshed.details.series!!.seasons.getValue(2).single())
        assertEquals(initial.details.seriesVersionsRequestId, refreshed.details.seriesVersionsRequestId)
        assertEquals(initial.details.seriesVersions, refreshed.details.seriesVersions)
        assertTrue(refreshed.details.seriesVersionsLoading)
    }

    @Test
    fun missingCachedRowAndInterveningLocalProgressDoNotProveDurableAbsence() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val missing = queue.copy(seasons = queue.seasons - 1)
        assertSame(initial, initial.applyCachedDetailsPersonalization(initial, queue.series, missing))
        val absent = queue.copy(seasons = queue.seasons +
            (1 to listOf(first.copy(resumePositionMs = 0L, lastPlayedAt = null, watchProgress = null))))
        val later = initial.applyEpisodePlaybackProgress(first.id, 75_000L, 100_000L, false, 300L)
        assertNull(later.applyCachedDetailsPersonalization(initial, queue.series, absent))
        val laterWatched = initial.applyEpisodePlaybackProgress(first.id, 100_000L, 100_000L, true, 300L)
        assertNull(laterWatched.applyCachedDetailsPersonalization(initial, queue.series, absent))
    }

    @Test
    fun routeAccountProviderAndKnownRootChangesCannotPublishTheCapturedCheckpoint() {
        val selected = root(ContentType.MOVIE).copy(resumePositionMs = 40_000L, lastPlayedAt = 100L)
        val initial = state(selected)
        val cached = selected.copy(resumePositionMs = 60_000L, lastPlayedAt = 200L)
        val rejected = listOf(
            initial.copy(route = AppRoute.Player),
            initial.copy(accountBoundaryEpoch = 5L),
            initial.copy(selectedProviderId = 8L),
            initial.copy(settings = initial.settings.copy(adultContentHidden = !initial.settings.adultContentHidden)),
            initial.copy(parentalUnlocked = !initial.parentalUnlocked),
            initial.copy(providers = initial.providers.map { it.copy(configurationRevision = 2L) }),
            initial.copy(providers = initial.providers.map { it.copy(ownerNamespace = "another-account") }),
            initial.copy(providers = initial.providers.map { it.copy(enabled = false) }),
            initial.copy(details = initial.details.copy(seriesVersionsRequestId = 12L)),
        )
        rejected.forEach { current -> assertNull(current.applyCachedDetailsPersonalization(initial, cached)) }
        val reused = cached.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        assertNull(initial.applyCachedDetailsPersonalization(initial, reused))
        assertNull(initial.applyCachedDetailsPersonalization(initial, cached.copy(remoteId = "reused")))
        val swapped = initial.copy(details = initial.details.copy(entry = selected.copy(remoteId = "reused")))
        assertNull(swapped.applyCachedDetailsPersonalization(initial, cached.copy(remoteId = "reused")))
    }

    @Test
    fun aChangedRenderedQueueOrReusedQueueRootCannotPublishTheRead() {
        val initial = seriesState()
        val queue = initial.details.series!!
        val first = queue.seasons.getValue(1).single()
        val changed = initial.copy(details = initial.details.copy(series = queue.copy(
            seasons = queue.seasons + (1 to listOf(first.copy(episodeNumber = 2))))))
        assertNull(changed.applyCachedDetailsPersonalization(initial, queue.series, queue))
        assertNull(initial.applyCachedDetailsPersonalization(initial, queue.series,
            queue.copy(series = queue.series.copy(providerId = 8L))))
        assertNull(initial.applyCachedDetailsPersonalization(initial, queue.series,
            queue.copy(series = queue.series.copy(remoteId = "reused"))))
        val wrongRoot = queue.series.copy(name = "Dark", year = 2017, metadata = mapOf("tmdb_id" to "70523"))
        val staleQueue = initial.copy(details = initial.details.copy(series = queue.copy(series = wrongRoot)))
        assertNull(staleQueue.applyCachedDetailsPersonalization(staleQueue, queue.series, queue))
        assertNull(staleQueue.applyCachedDetailsPersonalization(initial, queue.series, queue))
    }

    @Test
    fun unchangedCanonicalCachePreservesTheExistingUiSnapshot() {
        val initial = seriesState()
        assertSame(initial, initial.applyCachedDetailsPersonalization(initial,
            initial.details.entry!!, initial.details.series))
    }

    private fun root(type: ContentType) = MediaEntry(
        id = "7:" + type.name.lowercase() + ":source", providerId = 7L, remoteId = "source", type = type,
        name = "Checkpoint fixture", year = 2022, streamUrl = "https://chosen.invalid/original",
        durationMs = 100_000L, plot = "Selected catalog", metadata = mapOf("tmdb_id" to "124008"),
    )

    private fun state(entry: MediaEntry) = AppUiState(
        route = AppRoute.Details(entry.id), accountBoundaryEpoch = 4L,
        providers = listOf(ProviderProfile(id = 7L, name = "Selected", type = ProviderType.M3U,
            ownerNamespace = "fixture", configurationRevision = 1L)),
        details = DetailsState(entry = entry, seriesVersionsRequestId = 11L,
            seriesVersionsLoading = true, seriesVersionsError = "Held child"),
    )

    private fun seriesState(): AppUiState {
        val entry = root(ContentType.SERIES).withExactWorkRootIds(setOf("7:series:source", "8:series:other"))
        fun episode(season: Int) = Episode(
            id = "7:episode:source-" + season + "-1", providerId = 7L, seriesRemoteId = entry.remoteId,
            seasonNumber = season, episodeNumber = 1, name = "Season " + season,
            streamUrl = "https://chosen.invalid/" + season, durationMs = 100_000L,
        )
        val first = withProgress(episode(1), 40_000L, false, 100L, "m-event")
        val second = episode(2)
        return state(entry).copy(details = state(entry).details.copy(
            series = SeriesDetails(entry, mapOf(1 to listOf(first), 2 to listOf(second))),
            seriesQueueComplete = true,
        ))
    }

    private fun withProgress(episode: Episode, position: Long, completed: Boolean, playedAt: Long, event: String) =
        episode.copy(resumePositionMs = if (completed) 0L else position, lastPlayedAt = playedAt,
            watchProgress = WatchProgress(episode.id, position, 100_000L, completed, playedAt, event))
}
