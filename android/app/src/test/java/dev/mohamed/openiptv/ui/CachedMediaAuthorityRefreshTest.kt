package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkMatchContext
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CachedMediaAuthorityRefreshTest {
    @Test
    fun correctedWitnessesDropTheStaleOfferWithoutReplacingTheEpisodeQueue() {
        val source = source().withContext(10L, setOf(source().exactMediaWorkIdentity()))
        val other = other()
        val prior = details(source, listOf(other))
        val conflict = source().copy(name = "Malas hermanas",
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt1234567"))
        val current = source().withContext(20L,
            setOf(source().exactMediaWorkIdentity(), conflict.exactMediaWorkIdentity()))

        val published = requireNotNull(prior.applyCachedDetailsAuthority(prior, current, listOf(other), 10L))

        assertEquals(current, published.details.entry)
        assertTrue(published.details.seriesVersions.isEmpty())
        assertSame(prior.details.series, published.details.series)
        assertSame(prior.details.programs, published.details.programs)
        assertEquals(prior.details.seriesQueueComplete, published.details.seriesQueueComplete)
        assertEquals(prior.details.seriesLoading, published.details.seriesLoading)
        assertEquals(prior.details.seriesError, published.details.seriesError)
        assertFalse(published.details.seriesVersionsLoading)
        assertNull(published.details.seriesVersionsError)
        val oldChild = DetailsLoadRequest(source.id, accountBoundaryEpoch = prior.accountBoundaryEpoch,
            seriesVersionsRequestId = 9L, seriesVersionsMatchContext = source.exactMediaWorkMatchContext())
        assertNull(published.applySeriesVersionsResult(oldChild, listOf(other)))
        assertNull(published.applySeriesVersionsFailure(oldChild, "Old response failed"))
    }

    @Test
    fun widenedCachedAuthorityAddsAValidOfferAndRetainsItsExplicitPlaybackUrl() {
        val source = source()
        val other = other()
        val prior = details(source.withExactWorkRootIds(setOf(source.id)), emptyList())
        val roots = setOf(source.id, other.id)
        val refreshed = requireNotNull(prior.applyCachedDetailsAuthority(prior,
            source.withExactWorkRootIds(roots), listOf(other.withExactWorkRootIds(roots)), 10L))

        assertEquals(listOf(other.id), refreshed.details.seriesVersions.map(MediaEntry::id))
        assertEquals(other.streamUrl, refreshed.details.seriesVersions.single().streamUrl)
        assertSame(prior.details.series, refreshed.details.series)
    }

    @Test
    fun checkpointAndEpochOnlyChangesLeaveTheExistingChildAndFocusSnapshotUntouched() {
        val source = source().withContext(10L, setOf(source().exactMediaWorkIdentity()))
        val prior = details(source, listOf(other())).copy(
            details = details(source, listOf(other())).details.copy(seriesVersionsLoading = true))
        val afterAction = prior.copy(details = prior.details.copy(entry = source.copy(favorite = true)))
        val checkpoint = source().copy(resumePositionMs = 50_000L, lastPlayedAt = 500L)
            .withContext(20L, setOf(source().exactMediaWorkIdentity()))

        val unchanged = afterAction.applyCachedDetailsAuthority(prior, checkpoint, emptyList(), 10L)

        assertSame(afterAction, unchanged)
        assertEquals(9L, unchanged!!.details.seriesVersionsRequestId)
        assertTrue(unchanged.details.seriesVersionsLoading)
        assertEquals(listOf(other()), unchanged.details.seriesVersions)
    }

    @Test
    fun detailsCorrectionRejectsAChangedRouteAccountFilterOrProviderConfiguration() {
        val source = source().withExactWorkRootIds(setOf(source().id, other().id))
        val prior = details(source, listOf(other()))
        val corrected = source().withExactWorkRootIds(setOf(source().id))
        val rejected = listOf(
            prior.copy(route = AppRoute.Home),
            prior.copy(accountBoundaryEpoch = prior.accountBoundaryEpoch + 1L),
            prior.copy(selectedProviderId = 8L),
            prior.copy(providers = prior.providers.map { it.copy(configurationRevision = 2L) }),
            prior.copy(providers = prior.providers.map { it.copy(ownerNamespace = "another-account") }),
            prior.copy(providers = prior.providers.map { it.copy(enabled = false) }),
        )
        rejected.forEach { current ->
            assertNull(current.toString(),
                current.applyCachedDetailsAuthority(prior, corrected, emptyList(), 10L))
        }
        val onlySyncTimeChanged = prior.copy(providers = prior.providers.map { it.copy(lastSyncAt = 500L) })
        assertTrue(requireNotNull(onlySyncTimeChanged.applyCachedDetailsAuthority(
            prior, corrected, emptyList(), 10L)).details.seriesVersions.isEmpty())
    }

    @Test
    fun detailsCorrectionRejectsANewerContextOrVersionsGenerationAndAKnownReusedRoot() {
        val source = source().withExactWorkRootIds(setOf(source().id, other().id))
        val prior = details(source, listOf(other()))
        val corrected = source().withExactWorkRootIds(setOf(source().id))
        val newer = prior.copy(details = prior.details.copy(entry = corrected))
        val newChild = prior.copy(details = prior.details.copy(seriesVersionsRequestId = 10L))
        assertNull(newer.applyCachedDetailsAuthority(prior, corrected, emptyList(), 11L))
        assertNull(newChild.applyCachedDetailsAuthority(prior, corrected, emptyList(), 11L))
        val reused = source().copy(name = "Dark", year = 2017,
            metadata = mapOf("tmdb_id" to "70523"))
        assertNull(prior.applyCachedDetailsAuthority(prior, reused, emptyList(), 10L))
    }

    @Test
    fun compatibleSourceEnrichmentCanPublishCachedAuthorityWithoutClaimingAnotherEdition() {
        val bare = source().copy(year = null, metadata = emptyMap())
        val prior = details(bare, emptyList())
        val enriched = source().withExactWorkRootIds(setOf(bare.id))
        val published = requireNotNull(prior.applyCachedDetailsAuthority(prior, enriched, emptyList(), 10L))
        assertEquals(bare.id, published.details.entry!!.id)
        assertEquals(bare.streamUrl, published.details.entry!!.streamUrl)
        assertSame(prior.details.series, published.details.series)
    }

    @Test
    fun pickerDropsAnInvalidMemberAndItsHistoryWhileKeepingTheOriginalAnchor() {
        val source = source()
        val other = other()
        val prior = picker(listOf(source, other))
        val refreshed = listOf(source.withExactWorkRootIds(setOf(source.id)),
            other.withExactWorkRootIds(setOf(other.id)))
        val editions = requireNotNull(currentSearchEditions(prior, refreshed))
        val sourceHistory = MediaWatchHistory("7:episode:played", 40_000L, 100_000L, false, 500L)
        val history = mapOf(source.id to sourceHistory,
            other.id to sourceHistory.copy(mediaId = "8:episode:played"))
        val published = requireNotNull(prior.applyCachedSearchEditions(prior, editions, history))

        assertEquals(prior.route, published.route)
        assertEquals(listOf(source.id), published.searchEditions.map(MediaEntry::id))
        assertEquals(mapOf(source.id to sourceHistory), published.searchEditionsWatchHistory)
        assertEquals(refreshed.first().exactMediaWorkMatchContext(),
            published.searchEditions.single().exactMediaWorkMatchContext())
    }

    @Test
    fun aConflictFreePickerKeepsIntentionalVersionsAndCurrentSharedProgress() {
        val source = source()
        val other = other()
        val prior = picker(listOf(source, other))
        val refreshed = listOf(source.copy(resumePositionMs = 55_000L), other.copy(resumePositionMs = 55_000L))
        val editions = requireNotNull(currentSearchEditions(prior, refreshed))
        val history = mapOf(other.id to MediaWatchHistory("8:episode:played", 55_000L, 100_000L, false, 600L))
        val published = requireNotNull(prior.applyCachedSearchEditions(prior, editions, history))

        assertEquals(listOf(source.id, other.id), published.searchEditions.map(MediaEntry::id))
        assertEquals(other.streamUrl, published.searchEditions.last().streamUrl)
        assertEquals(55_000L, published.searchEditions.last().resumePositionMs)
        assertEquals(history, published.searchEditionsWatchHistory)
    }

    @Test
    fun pickerPublicationRejectsStaleRoutesAccountsProvidersAndChangedMembers() {
        val prior = picker(listOf(source(), other()))
        val editions = prior.searchEditions
        val rejected = listOf(
            prior.copy(route = AppRoute.SearchEditions(other().id)),
            prior.copy(accountBoundaryEpoch = prior.accountBoundaryEpoch + 1L),
            prior.copy(selectedProviderId = 8L),
            prior.copy(providers = prior.providers.map { it.copy(configurationRevision = 2L) }),
            prior.copy(searchEditions = listOf(other(), source())),
            prior.copy(searchEditions = editions.map { it.copy(favorite = true) }),
        )
        rejected.forEach { current ->
            assertNull(current.toString(), current.applyCachedSearchEditions(prior, editions, emptyMap()))
        }
        assertNull(prior.applyCachedSearchEditions(prior,
            listOf(source().copy(id = "7:series:unrequested")), emptyMap()))
    }

    @Test
    fun aReusedSecondaryIdLeavesThePickerButAReusedAnchorCannotReplaceTheSelectedShow() {
        val source = source()
        val other = other()
        val prior = picker(listOf(source, other))
        fun MediaEntry.reused() = copy(name = "Dark", year = 2017,
            metadata = mapOf("tmdb_id" to "70523"))
        assertEquals(listOf(source.id),
            currentSearchEditions(prior, listOf(source, other.reused()))!!.map(MediaEntry::id))
        assertNull(currentSearchEditions(prior, listOf(source.reused(), other)))
    }

    private fun details(source: MediaEntry, versions: List<MediaEntry>): AppUiState {
        val episode = Episode("7:episode:source", 7L, source.remoteId, 2, 3,
            "Current episode", "https://source.invalid/2-3.mp4")
        return base().copy(route = AppRoute.Details(source.id), details = DetailsState(
            entry = source, series = SeriesDetails(source, mapOf(2 to listOf(episode))),
            seriesQueueComplete = true, seriesLoading = false, seriesError = null,
            seriesVersions = versions, seriesVersionsRequestId = 9L,
            seriesVersionsError = "Prior request failed",
        ))
    }

    private fun picker(entries: List<MediaEntry>): AppUiState =
        base().copy(route = AppRoute.SearchEditions(entries.first().id), searchEditions = entries)

    private fun base() = AppUiState(accountBoundaryEpoch = 4L, providers = listOf(
        ProviderProfile(id = 7L, configurationRevision = 1L, ownerNamespace = "fixture",
            name = "Source", type = ProviderType.M3U),
        ProviderProfile(id = 8L, configurationRevision = 1L, ownerNamespace = "fixture",
            name = "Other", type = ProviderType.M3U),
    ))

    private fun source() = MediaEntry("7:series:source", 7L, "source", ContentType.SERIES,
        name = "Bad Sisters", year = 2022, streamUrl = "https://source.invalid/series",
        metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))

    private fun other() = source().copy(id = "8:series:other", providerId = 8L,
        remoteId = "other", streamUrl = "https://other.invalid/series",
        metadata = mapOf("tmdb_id" to "124008"))

    private fun MediaEntry.withContext(revision: Long, witnesses: Set<ExactMediaWorkIdentity>) = copy(
        metadata = metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
            revision, id, providerId, exactMediaWorkIdentity(), setOf(id), witnesses,
        ).metadataJson()),
    )
}
