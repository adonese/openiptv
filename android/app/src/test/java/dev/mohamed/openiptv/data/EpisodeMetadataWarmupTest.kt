package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.SeriesDetails
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeMetadataWarmupTest {
    private val version = EpisodeMetadataWarmupPolicy.VERSION
    private val account = PersonalizationBoundary("acct-warmup", 3L)

    @Test
    fun selectionKeepsContinueWatchingFirstAndBoundsTheShowsItReads() = runTest {
        val history = EpisodeMetadataWarmupHistory(
            continueWatching = (1..30).map { "cw-$it" },
            recentlyPlayed = listOf("cw-2") + (1..30).map { "recent-$it" },
        )
        val read = mutableListOf<String>()

        val selected = selectEpisodeMetadataWarmupSeries(history) { id -> read += id; bare }

        val expected = (1..30).map { "cw-$it" } + (1..10).map { "recent-$it" }
        assertEquals(EpisodeMetadataWarmupPolicy.SERIES_LIMIT, selected.size)
        assertEquals(expected, selected)
        assertEquals("The bound applies before any cached list is read", expected, read)
    }

    @Test
    fun selectionSkipsEnrichedPartialEmptyAndMissingCaches() = runTest {
        val summaries = mapOf(
            "bare" to bare,
            "plot" to bare.copy(anyPlot = true),
            "tmdb" to bare.copy(anyExternalMetadata = true),
            "partial" to bare.copy(complete = false),
            "empty" to bare.copy(episodes = 0),
        )
        val history = EpisodeMetadataWarmupHistory(listOf("plot", "bare", "missing"), listOf("tmdb", "partial", "empty"))

        assertEquals(listOf("bare"), selectEpisodeMetadataWarmupSeries(history) { summaries[it] })
    }

    @Test
    fun onlyACompleteListOlderThanAFewHoursIsRevalidated() {
        val now = 10 * SERIES_EPISODES_REVALIDATE_AFTER_MS
        assertFalse("A partial list is fetched by Details anyway", seriesEpisodesRevalidationDue(null, now))
        assertFalse(seriesEpisodesRevalidationDue(now - SERIES_EPISODES_REVALIDATE_AFTER_MS + 1, now))
        assertTrue(seriesEpisodesRevalidationDue(now - SERIES_EPISODES_REVALIDATE_AFTER_MS, now))
        assertTrue("A clock set back must not freeze the list", seriesEpisodesRevalidationDue(now + 1, now))
        assertEquals(1L, requireNotNull(EpisodeMetadataCacheSummary.of(cached(1L, episode(1)))).fetchedAt)
    }

    @Test
    fun airingSelectionReadsOldListsOfTheNewestContinueWatchingShowsOnly() = runTest {
        val now = 10 * SERIES_EPISODES_REVALIDATE_AFTER_MS
        val old = bare.copy(fetchedAt = 1L, anyExternalMetadata = true)
        val summaries = mapOf(
            "old" to old,
            "fresh" to old.copy(fetchedAt = now - 1L),
            "partial" to old.copy(complete = false, fetchedAt = null),
            "finished-long-ago" to old,
        ) + (1..20).associate { "cw-$it" to old }
        val history = EpisodeMetadataWarmupHistory(
            continueWatching = listOf("old", "fresh", "partial", "missing") + (1..20).map { "cw-$it" },
            recentlyPlayed = listOf("finished-long-ago"),
        )
        val read = mutableListOf<String>()

        val selected = selectAiringEpisodesSeries(history, now) { id -> read += id; summaries[id] }

        assertEquals(listOf("old") + (1..8).map { "cw-$it" }, selected)
        assertEquals("The bound applies before any cached list is read", AiringEpisodesPolicy.SERIES_LIMIT, read.size)
    }

    @Test
    fun airingRevalidationRepeatsEveryRunFromTheStoredCollectionAndWaitsForPlayback() = runTest {
        val now = 10 * SERIES_EPISODES_REVALIDATE_AFTER_MS
        val source = catalogSource("a", "b").apply {
            listOf("a", "b").forEach { summaries[it] = bare.copy(fetchedAt = 1L) }
        }
        val pauses = mutableListOf<Long>()
        val runner = EpisodeMetadataWarmupRunner(source, AiringEpisodesMarkers, select = { history ->
            selectAiringEpisodesSeries(history, now, summary = source::cacheSummary)
        }) { pauses += it }

        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED, runner.run(account.namespace, captured))
        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED, runner.run(account.namespace, captured))
        assertEquals("Nothing marks the airing run done", listOf("a", "b", "a", "b"), source.refreshed)
        assertEquals(List(4) { SeriesEpisodeRead.SERVER_COLLECTION }, source.reads)
        assertEquals(List(2) { EpisodeMetadataWarmupPolicy.REQUEST_PAUSE_MS }, pauses)

        source.playing = true
        assertEquals(EpisodeMetadataWarmupOutcome.DEFERRED, runner.run(account.namespace, captured))
        assertEquals(4, source.refreshed.size)
    }

    @Test
    fun summaryReadsDescriptionsAndExternalMetadataFromTheCachedEpisodes() {
        val bareEpisode = episode(1)
        val described = episode(2).copy(plot = "A provider description")
        val enriched = episode(3).copy(metadata = mapOf(EpisodeExternalMetadataKeys.SOURCE to "tmdb"))
        val unrelated = episode(4).copy(metadata = mapOf("catalog_server_id" to "server-4"))

        val oldBare = requireNotNull(EpisodeMetadataCacheSummary.of(cached(1L, bareEpisode, unrelated)))
        assertTrue("An old complete cache without metadata needs the warm-up", oldBare.needsWarmup)
        assertTrue(requireNotNull(EpisodeMetadataCacheSummary.of(cached(1L, bareEpisode, described))).anyPlot)
        assertTrue(requireNotNull(EpisodeMetadataCacheSummary.of(cached(1L, bareEpisode, enriched))).anyExternalMetadata)
        assertFalse(requireNotNull(EpisodeMetadataCacheSummary.of(cached(null, bareEpisode))).needsWarmup)
        assertNull(EpisodeMetadataCacheSummary.of(null))
    }

    @Test
    fun refreshesCatalogServerShowsOnceAndNeverXtreamShows() = runTest {
        val source = FakeSource(account).apply {
            providers[1L] = EpisodeMetadataWarmupProviderState(ProviderType.CATALOG_SERVER, true, 7L)
            providers[2L] = EpisodeMetadataWarmupProviderState(ProviderType.XTREAM, true, 1L)
            histories[1L] = EpisodeMetadataWarmupHistory(listOf("server-a", "server-enriched"), listOf("server-b"))
            histories[2L] = EpisodeMetadataWarmupHistory(listOf("xtream-a"), emptyList())
            summaries += mapOf("server-a" to bare, "server-b" to bare, "xtream-a" to bare,
                "server-enriched" to bare.copy(anyExternalMetadata = true))
        }
        val markers = FakeMarkers()
        val pauses = mutableListOf<Long>()
        val runner = EpisodeMetadataWarmupRunner(source, markers) { pauses += it }
        val captured = listOf(EpisodeMetadataWarmupProvider(1L, 7L), EpisodeMetadataWarmupProvider(2L, 1L))

        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED, runner.run(account.namespace, captured))
        assertEquals(listOf("server-a", "server-b"), source.refreshed)
        assertEquals(listOf(EpisodeMetadataWarmupPolicy.REQUEST_PAUSE_MS), pauses)
        assertTrue(markers.completed(account.namespace, 1L, version))
        assertEquals(1, source.published)

        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED, runner.run(account.namespace, captured))
        assertEquals("A completed marker makes the warm-up run once", listOf("server-a", "server-b"), source.refreshed)
        assertEquals(1, source.published)
        assertEquals("A run captured for an account that is no longer current does nothing",
            EpisodeMetadataWarmupOutcome.ABORTED,
            runner.run("acct-other", captured))
    }

    @Test
    fun everyShowIsReadFromTheServersStoredCollectionWithoutAProviderRefresh() = runTest {
        val source = catalogSource("a", "b", "c")

        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED,
            EpisodeMetadataWarmupRunner(source, FakeMarkers()) {}.run(account.namespace, captured))
        assertEquals(listOf("a", "b", "c"), source.refreshed)
        assertEquals("refresh=true would make the server re-read the IPTV provider for every show",
            List(3) { SeriesEpisodeRead.SERVER_COLLECTION }, source.reads)
    }

    @Test
    fun anAccountOrProviderChangeMidRunAbortsWithoutSettingTheMarker() = runTest {
        val source = catalogSource("a", "b", "c")
        val markers = FakeMarkers()
        source.onRefresh = { if (source.refreshed.size == 1) source.boundary = account.copy(epoch = 4L) }

        assertEquals(EpisodeMetadataWarmupOutcome.ABORTED,
            EpisodeMetadataWarmupRunner(source, markers) {}.run(account.namespace, captured))
        assertEquals(listOf("a"), source.refreshed)
        assertTrue(markers.pending(account.namespace, 1L, version))
        assertEquals(0, markers.failedRuns(account.namespace, 1L, version))
        assertEquals("Rows already rewritten are still published", 1, source.published)

        val edited = catalogSource("a", "b", "c")
        edited.onRefresh = { edited.providers[1L] = edited.providers.getValue(1L).copy(configurationRevision = 8L) }
        assertEquals(EpisodeMetadataWarmupOutcome.ABORTED,
            EpisodeMetadataWarmupRunner(edited, markers) {}.run(account.namespace, captured))
        assertEquals(listOf("a"), edited.refreshed)
        assertTrue(markers.pending(account.namespace, 1L, version))
    }

    @Test
    fun aRepositoryBoundaryRejectionAbortsButAWorkerCancellationPropagates() = runTest {
        val markers = FakeMarkers()
        val stale = catalogSource("a", "b").apply { onRefresh = { throw CancellationException("Stale boundary") } }
        assertEquals(EpisodeMetadataWarmupOutcome.ABORTED,
            EpisodeMetadataWarmupRunner(stale, markers) {}.run(account.namespace, captured))
        val signedOut = catalogSource("a", "b").apply { onRefresh = { throw StaleAccountGenerationException() } }
        assertEquals(EpisodeMetadataWarmupOutcome.ABORTED,
            EpisodeMetadataWarmupRunner(signedOut, markers) {}.run(account.namespace, captured))
        assertTrue(markers.pending(account.namespace, 1L, version))
        assertEquals(0, markers.failedRuns(account.namespace, 1L, version))
    }

    @Test
    fun repeatedErrorsStopEarlyAndRetryOnALaterRunWithBoundedAttempts() = runTest {
        val source = catalogSource(*(1..10).map { "show-$it" }.toTypedArray()).apply {
            onRefresh = { throw IOException("offline") }
        }
        val markers = FakeMarkers()
        val runner = EpisodeMetadataWarmupRunner(source, markers) {}

        repeat(EpisodeMetadataWarmupPolicy.MAX_FAILED_RUNS) { run ->
            assertEquals(EpisodeMetadataWarmupOutcome.FAILED, runner.run(account.namespace, captured))
            assertEquals((run + 1) * EpisodeMetadataWarmupPolicy.MAX_CONSECUTIVE_ERRORS, source.refreshed.size)
            assertFalse(markers.completed(account.namespace, 1L, version))
        }
        assertFalse(markers.pending(account.namespace, 1L, version))
        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED, runner.run(account.namespace, captured))
        assertEquals("No request after the attempts are spent",
            EpisodeMetadataWarmupPolicy.MAX_FAILED_RUNS * EpisodeMetadataWarmupPolicy.MAX_CONSECUTIVE_ERRORS,
            source.refreshed.size)
    }

    @Test
    fun anIsolatedFailureDoesNotBlockTheMarkerButAllFailingDoes() = runTest {
        val markers = FakeMarkers()
        val partly = catalogSource("a", "gone", "b").apply {
            onRefresh = { if (refreshed.last() == "gone") throw IOException("not found") }
        }
        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED,
            EpisodeMetadataWarmupRunner(partly, markers) {}.run(account.namespace, captured))
        assertTrue(markers.completed(account.namespace, 1L, version))

        val fewer = FakeMarkers()
        val allFailing = catalogSource("a", "b").apply { onRefresh = { throw IOException("offline") } }
        assertEquals(EpisodeMetadataWarmupOutcome.FAILED,
            EpisodeMetadataWarmupRunner(allFailing, fewer) {}.run(account.namespace, captured))
        assertEquals(1, fewer.failedRuns(account.namespace, 1L, version))
    }

    @Test
    fun playbackDefersTheRunWithoutChargingAnAttempt() = runTest {
        val markers = FakeMarkers()
        val busy = catalogSource("a", "b").apply { playing = true }
        assertEquals(EpisodeMetadataWarmupOutcome.DEFERRED,
            EpisodeMetadataWarmupRunner(busy, markers) {}.run(account.namespace, captured))
        assertTrue(busy.refreshed.isEmpty())

        val started = catalogSource("a", "b").apply { onRefresh = { playing = true } }
        assertEquals(EpisodeMetadataWarmupOutcome.DEFERRED,
            EpisodeMetadataWarmupRunner(started, markers) {}.run(account.namespace, captured))
        assertEquals(listOf("a"), started.refreshed)
        assertTrue(markers.pending(account.namespace, 1L, version))
        assertEquals(0, markers.failedRuns(account.namespace, 1L, version))
    }

    @Test
    fun aProviderEditedSinceSchedulingIsLeftForALaterStartup() = runTest {
        val source = catalogSource("a").apply {
            providers[1L] = providers.getValue(1L).copy(configurationRevision = 9L)
        }
        val markers = FakeMarkers()
        assertEquals(EpisodeMetadataWarmupOutcome.COMPLETED,
            EpisodeMetadataWarmupRunner(source, markers) {}.run(account.namespace, captured))
        assertTrue(source.refreshed.isEmpty())
        assertTrue(markers.pending(account.namespace, 1L, version))
    }

    private val captured = listOf(EpisodeMetadataWarmupProvider(1L, 7L))

    private val bare = EpisodeMetadataCacheSummary(complete = true, episodes = 8, anyPlot = false, anyExternalMetadata = false)

    private fun catalogSource(vararg shows: String) = FakeSource(account).apply {
        providers[1L] = EpisodeMetadataWarmupProviderState(ProviderType.CATALOG_SERVER, true, 7L)
        histories[1L] = EpisodeMetadataWarmupHistory(shows.toList(), emptyList())
        shows.forEach { summaries[it] = bare }
    }

    private fun episode(number: Int) = Episode("ep-$number", 1L, "show", 1, number, "Episode $number", "")

    private fun cached(fetchedAt: Long?, vararg episodes: Episode) = CachedSeriesDetails(
        SeriesDetails(MediaEntry("show", 1L, "show", ContentType.SERIES, name = "Show"), mapOf(1 to episodes.toList())),
        fetchedAt,
    )

    private class FakeSource(var boundary: PersonalizationBoundary) : EpisodeMetadataWarmupSource {
        val providers = mutableMapOf<Long, EpisodeMetadataWarmupProviderState>()
        val histories = mutableMapOf<Long, EpisodeMetadataWarmupHistory>()
        val summaries = mutableMapOf<String, EpisodeMetadataCacheSummary>()
        val refreshed = mutableListOf<String>()
        val reads = mutableListOf<SeriesEpisodeRead>()
        var playing = false
        var published = 0
        var onRefresh: () -> Unit = {}

        override fun boundary() = boundary
        override fun provider(id: Long) = providers[id]
        override suspend fun history(providerId: Long, limit: Int) =
            histories[providerId] ?: EpisodeMetadataWarmupHistory(emptyList(), emptyList())
        override suspend fun cacheSummary(seriesMediaId: String) = summaries[seriesMediaId]
        override fun playbackActive() = playing
        override suspend fun refresh(seriesMediaId: String, read: SeriesEpisodeRead): Boolean {
            refreshed += seriesMediaId
            reads += read
            onRefresh()
            summaries[seriesMediaId] = summaries.getValue(seriesMediaId).copy(anyExternalMetadata = true)
            return true
        }
        override fun publishRefreshed() { published++ }
    }

    private class FakeMarkers : EpisodeMetadataWarmupMarkers {
        private val completed = mutableSetOf<String>()
        private val failed = mutableMapOf<String, Int>()
        private fun key(namespace: String, providerId: Long, version: Int) = "$version/$namespace/$providerId"
        override fun completed(namespace: String, providerId: Long, version: Int) = key(namespace, providerId, version) in completed
        override fun failedRuns(namespace: String, providerId: Long, version: Int) = failed[key(namespace, providerId, version)] ?: 0
        override fun markCompleted(namespace: String, providerId: Long, version: Int) { completed += key(namespace, providerId, version) }
        override fun recordFailedRun(namespace: String, providerId: Long, version: Int) {
            failed[key(namespace, providerId, version)] = failedRuns(namespace, providerId, version) + 1
        }
    }
}
