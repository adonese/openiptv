package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class KnownSeriesResumeNavigationTest {
    private val provider = ProviderProfile(id = 7, configurationRevision = 3L,
        name = "Known show", type = ProviderType.CATALOG_SERVER)
    private val root = MediaEntry("7:series:show", 7, "show", ContentType.SERIES,
        name = "Known show", year = 2024, metadata = mapOf("tmdb_id" to "910046",
            CATALOG_EXACT_WORK_CONFIGURATION_REVISION to "3"))
    private val episode = Episode("7:episode:show-1", 7, "show", 1, 1, "Known episode",
        "https://known-resume.invalid/1.mp4", durationMs = 120_000L, resumePositionMs = 55_000L,
        lastPlayedAt = 1_000L, watchProgress = WatchProgress("7:episode:show-1",
            55_000L, 120_000L, false, 1_000L, eventId = "saved"))
    private val item = FeedItem("known", FeedContinuationType.CONTINUE,
        media = MediaEntry(episode.id, 7, "show-1", ContentType.EPISODE,
            name = episode.name, streamUrl = episode.streamUrl),
        episode = episode, parentSeries = root, progress = episode.watchProgress,
        personalizationNamespace = provider.ownerNamespace)

    private fun state(candidate: FeedItem = item, profile: ProviderProfile = provider) = AppUiState(
        initialized = true, providers = listOf(profile),
        library = LibraryState(type = ContentType.SERIES, items = listOf(root)),
        continuationFeed = ContinuationFeedState(sections = listOf(
            FeedSection("continue_watching", "Continue watching", listOf(candidate)))),
    )

    @Test
    fun knownSavedEpisodeIsPlayableWhileBothBackgroundCollectionsStillLoad() {
        val opened = state().prepareDetailsNavigation(root.id)
        assertEquals(root, opened.details.entry)
        assertEquals(episode, opened.details.series?.preferredEpisode())
        assertEquals(listOf(episode), opened.details.series?.seasons?.values?.flatten())
        assertFalse(opened.details.loading)
        assertFalse(opened.details.seriesQueueComplete)
        assertTrue(opened.details.seriesLoading)
        assertTrue(opened.details.seriesVersionsLoading)
    }

    @Test
    fun knownNextTargetDoesNotBorrowAnOlderEpisodeFromTheFeedQueue() {
        val next = episode.copy(id = "7:episode:show-2", episodeNumber = 2,
            streamUrl = "https://known-resume.invalid/2.mp4", resumePositionMs = 0,
            lastPlayedAt = null, watchProgress = null)
        val candidate = item.copy(continuationType = FeedContinuationType.NEXT,
            media = item.media.copy(id = next.id, remoteId = "show-2", streamUrl = next.streamUrl),
            episode = next, progress = null, episodeQueue = listOf(episode, next))
        val opened = state(candidate).prepareDetailsNavigation(root.id)
        assertEquals(next, opened.details.series?.preferredEpisode())
        assertFalse(opened.details.seriesQueueComplete)
    }

    @Test
    fun retainedCompleteOrLocallyUpdatedPartialSeriesKeepsItsCheckpoint() {
        val newer = episode.copy(resumePositionMs = 85_000L,
            watchProgress = episode.watchProgress?.copy(positionMs = 85_000L, playedAt = 2_000L))
        val retained = SeriesDetails(root, mapOf(1 to listOf(newer)))
        for (complete in listOf(false, true)) {
            val opened = state().copy(details = DetailsState(entry = root, series = retained,
                seriesQueueComplete = complete)).prepareDetailsNavigation(root.id)
            assertSame(retained, opened.details.series)
            assertEquals(complete, opened.details.seriesQueueComplete)
        }
    }

    @Test
    fun mismatchedOrUnavailableFeedTargetsNeverBecomeResume() {
        val invalid = listOf(
            item.copy(personalizationNamespace = "different-owner"),
            item.copy(parentSeries = root.copy(id = "7:series:other", remoteId = "other")),
            item.copy(parentSeries = root.copy(metadata = root.metadata + ("tmdb_id" to "different"))),
            item.copy(parentSeries = root.copy(metadata = root.metadata +
                (CATALOG_EXACT_WORK_CONFIGURATION_REVISION to "2"))),
            item.copy(episode = episode.copy(providerId = 8)),
            item.copy(episode = episode.copy(seriesRemoteId = "other")),
            item.copy(episode = episode.copy(id = "7:episode:other")),
            item.copy(episode = episode.copy(streamUrl = "")),
            item.copy(episode = episode.copy(watchProgress = episode.watchProgress?.copy(removed = true))),
            item.copy(episode = episode.copy(watchProgress = episode.watchProgress?.copy(mediaId = "other"))),
            item.copy(media = item.media.copy(hidden = true)),
            item.copy(media = item.media.copy(metadata = mapOf(CATALOG_EXACT_WORK_CONFIGURATION_REVISION to "2"))),
            item.copy(episode = null),
            item.copy(continuationType = FeedContinuationType.START),
        )
        invalid.forEach { candidate ->
            assertNull(candidate.toString(), state(candidate).prepareDetailsNavigation(root.id).details.series)
        }
        assertNull(state(profile = provider.copy(enabled = false)).prepareDetailsNavigation(root.id).details.series)
        assertNull(state(profile = provider.copy(configurationRevision = 4)).prepareDetailsNavigation(root.id).details.series)
    }

    @Test
    fun locallyAnnotatedCardMatchesTheFeedCohortWithoutLosingItsRoot() {
        val current = root.withExactWorkRootIds(setOf(root.id))
        val candidate = item.copy(exactWorkRootIds = setOf(root.id))
        val opened = state(candidate).copy(library = LibraryState(type = ContentType.SERIES,
            items = listOf(current))).prepareDetailsNavigation(root.id)
        assertEquals(current, opened.details.entry)
        assertEquals(episode, opened.details.series?.preferredEpisode())
        val conflicting = candidate.copy(exactWorkRootIds = setOf(root.id, "7:series:alternate"))
        assertNull(state(conflicting).copy(library = LibraryState(type = ContentType.SERIES,
            items = listOf(current))).prepareDetailsNavigation(root.id).details.series)
    }

    @Test
    fun currentRootDenialEvidenceCannotBeReplacedByAnOlderFeedContext() {
        val proof = CatalogExactWorkContext(10L, root.id, root.providerId,
            root.exactMediaWorkIdentity(), setOf(root.id), setOf(root.exactMediaWorkIdentity(),
                ExactMediaWorkIdentity(ContentType.SERIES, "known show", 2023, emptyMap())))
        val current = root.copy(metadata = root.metadata + (CATALOG_EXACT_WORK_CONTEXT to proof.metadataJson()))
        val opened = state().copy(library = LibraryState(type = ContentType.SERIES,
            items = listOf(current))).prepareDetailsNavigation(root.id)
        assertEquals(current, opened.details.entry)
        assertNull(opened.details.series)
    }

    @Test
    fun clearedAccountAndUnknownShowsDoNotReuseTheOldFeed() {
        assertNull(state().resetForPersonalizationBoundary().prepareDetailsNavigation(root.id).details.series)
        assertNull(state().prepareDetailsNavigation("7:series:unknown").details.series)
        assertNull(state().copy(continuationFeed = ContinuationFeedState())
            .prepareDetailsNavigation(root.id).details.series)
    }

    @Test
    fun viewerContinuationRequiresTheCapturedViewerNamespace() {
        val main = "acct-" + "1".repeat(48)
        val child = "acct-" + "2".repeat(48)
        val sibling = "acct-" + "3".repeat(48)
        val otherAccount = "acct-" + "4".repeat(48)
        // Viewers share the account-owned provider; only their personalization differs.
        val shared = provider.copy(ownerNamespace = main)
        fun viewing(viewer: String, progressOwner: String) =
            state(item.copy(personalizationNamespace = progressOwner), shared)
                .copy(viewerPersonalizationNamespace = viewer)
        assertEquals(episode, viewing(child, child).prepareDetailsNavigation(root.id).details.series?.preferredEpisode())
        listOf(main, sibling, otherAccount).forEach { owner ->
            assertNull(owner, viewing(child, owner).prepareDetailsNavigation(root.id).details.series)
        }
        assertEquals(episode, viewing(main, main).prepareDetailsNavigation(root.id).details.series?.preferredEpisode())
        assertNull(viewing(main, child).prepareDetailsNavigation(root.id).details.series)
        assertNull(viewing(child, child).resetForPersonalizationBoundary().viewerPersonalizationNamespace)
    }
}
