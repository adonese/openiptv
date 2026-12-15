package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys
import dev.mohamed.openiptv.domain.EpisodeStillRendition
import dev.mohamed.openiptv.domain.airDate
import dev.mohamed.openiptv.domain.externalMetadataSource
import dev.mohamed.openiptv.domain.externalPlotLanguage
import dev.mohamed.openiptv.domain.externalStillUrl
import dev.mohamed.openiptv.domain.externalTitle
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import dev.mohamed.openiptv.ui.isWatched
import dev.mohamed.openiptv.ui.preferredEpisode
import dev.mohamed.openiptv.ui.primaryActionLabel
import dev.mohamed.openiptv.ui.progressFraction
import dev.mohamed.openiptv.ui.progressLabel
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaWatchHistoryPersistenceTest {
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase

    @Before
    fun setUp() {
        context = TempDatabaseContext(InstrumentationRegistry.getInstrumentation().targetContext)
        database = IptvDatabase(context)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteAll()
    }

    @Test
    fun latestPlayedEpisodeSharesEvidenceAcrossExactSeriesVersions() {
        val (clean, alternative) = catalog("original", "alternative")
        val otherProvider = catalog("original").single()
        val olderHighEpisode = episode(alternative, season = 3, number = 8)
        val latestLowerEpisode = episode(alternative, season = 1, number = 2)
        val otherEpisode = episode(otherProvider, season = 2, number = 4)
        database.upsertSeriesEpisodes(alternative, mapOf(3 to listOf(olderHighEpisode), 1 to listOf(latestLowerEpisode)))
        database.upsertSeriesEpisodes(otherProvider, mapOf(2 to listOf(otherEpisode)))
        database.updateHistory(olderHighEpisode.id, 40_000L, 100_000L, false, playedAt = 1_000L)
        database.updateHistory(latestLowerEpisode.id, 20_000L, 100_000L, false, playedAt = 3_000L)
        database.updateHistory(otherEpisode.id, 60_000L, 100_000L, false, playedAt = 2_000L)

        val history = database.cachedWatchHistory(listOf(clean, alternative, otherProvider))

        assertEquals(setOf(clean.id, alternative.id, otherProvider.id), history.keys)
        assertEquals(latestLowerEpisode.id, history.getValue(alternative.id).mediaId)
        assertEquals(1, history.getValue(alternative.id).episode?.seasonNumber)
        assertEquals(2, history.getValue(alternative.id).episode?.episodeNumber)
        assertEquals(20_000L, history.getValue(alternative.id).positionMs)
        assertEquals(latestLowerEpisode.id, history.getValue(otherProvider.id).mediaId)
        assertEquals(20_000L, history.getValue(otherProvider.id).positionMs)
        assertFalse(history.getValue(clean.id).available)
        assertFalse(history.getValue(otherProvider.id).available)
    }

    @Test
    fun nearEndCheckpointIsNotCompletedAndUnhydratedVersionsShareEvidence() {
        val (played, unplayed) = catalog("played", "unplayed")
        val episode = episode(played)
        database.upsertSeriesEpisodes(played, mapOf(1 to listOf(episode)))
        database.updateHistory(episode.id, 95_000L, 100_000L, false, playedAt = 1_000L)

        val nearEnd = database.cachedWatchHistory(listOf(played, unplayed))

        assertEquals(setOf(played.id, unplayed.id), nearEnd.keys)
        assertFalse(nearEnd.getValue(played.id).completed)
        assertEquals(95_000L, nearEnd.getValue(played.id).positionMs)
        database.updateHistory(episode.id, 100_000L, 100_000L, true, playedAt = 2_000L)
        assertTrue(database.cachedWatchHistory(listOf(played)).getValue(played.id).completed)
    }

    /**
     * 2026-11-14: The Rainmaker S2E3, stopped 16 s before its end, stayed in Continue watching as
     * "1 min left" after the server had counted it finished. Continue watching now uses the
     * server's 92% rule; the stored checkpoint itself is unchanged.
     */
    @Test
    fun checkpointInTheCreditsLeavesContinueWatchingLikeTheServer() {
        val show = catalog("credits-show", name = "Credits fixture").single()
        val finale = catalog("finale-show", name = "Finale fixture").single()
        val (film, halfway) = catalog("credits-film", "halfway-film", type = ContentType.MOVIE, name = "Film fixture")
        val (first, second, third) = (1..3).map { episode(show, number = it) }
        val onlyEpisode = episode(finale)
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(first, second, third)))
        database.upsertSeriesEpisodes(finale, mapOf(1 to listOf(onlyEpisode)))
        database.updateHistory(second.id, 95_000L, 100_000L, false, playedAt = 500L)
        database.updateHistory(first.id, 99_000L, 100_000L, false, playedAt = 1_000L)
        database.updateHistory(onlyEpisode.id, 92_000L, 100_000L, false, playedAt = 2_000L)
        database.updateHistory(film.id, 6_500_000L, 7_000_000L, false, playedAt = 3_000L)
        database.updateHistory(halfway.id, 3_500_000L, 7_000_000L, false, playedAt = 4_000L)

        val items = database.localPersonalizedFeed(includeLocked = true, limit = 10).sections.flatMap { it.items }

        // The show offers the first episode not also stopped in its credits; the finished finale
        // and the film stopped in its credits leave the row; the film at half stays.
        assertEquals(listOf(halfway.id, third.id), items.map { it.media.id })
        assertEquals(FeedContinuationType.NEXT, items.single { it.media.id == third.id }.continuationType)
        assertEquals(FeedContinuationType.CONTINUE, items.single { it.media.id == halfway.id }.continuationType)
        assertFalse(requireNotNull(database.watchProgress(first.id)).completed)
        assertEquals(99_000L, requireNotNull(database.watchProgress(first.id)).positionMs)
    }

    @Test
    fun movieHistorySharesCompletionAcrossExactProviderVersions() {
        val (watched, otherVersion) = catalog("watched", "other", type = ContentType.MOVIE)
        database.markWatched(watched.id, playedAt = 1_000L)

        val history = database.cachedWatchHistory(listOf(watched, otherVersion))

        assertEquals(setOf(watched.id, otherVersion.id), history.keys)
        val movie = history.getValue(watched.id)
        assertEquals(watched.id, movie.mediaId)
        assertTrue(movie.completed)
        assertEquals(0L, movie.positionMs)
        assertNull(movie.episode)
        assertTrue(movie.available)
    }

    @Test
    fun unavailableEpisodeRetainsSourceHistoryWithoutBecomingAResumeTarget() {
        val series = catalog("show").single()
        val played = episode(series, number = 4)
        val available = episode(series, number = 5)
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(played, available)))
        database.updateHistory(played.id, 40_000L, 100_000L, false, playedAt = 1_000L)
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(available)))

        assertEquals(listOf(available.id), database.episodeQueue(series).map(Episode::id))
        val history = database.cachedWatchHistory(listOf(series)).getValue(series.id)
        assertEquals(played.id, history.mediaId)
        assertEquals(4, history.episode?.episodeNumber)
        assertFalse(history.available)
        assertFalse(history.completed)
    }

    @Test
    fun inferredContinuationAbsenceRetainsHistoryButExplicitRemovalSuppressesIt() {
        val series = catalog("show").single()
        val played = episode(series)
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(played)))
        database.updateHistory(played.id, 40_000L, 100_000L, false, playedAt = 1_000L)
        database.reconcileRemoteContinuationSnapshot(
            providerId = series.providerId,
            presentRootIds = emptySet(),
            generatedAt = 2_000L,
            snapshotComplete = true,
        )

        assertTrue(requireNotNull(database.watchProgress(played.id)).removed)
        assertEquals(played.id, database.cachedWatchHistory(listOf(series)).getValue(series.id).mediaId)
        database.removeFromFeed(played.id, playedAt = 3_000L)
        assertTrue(database.cachedWatchHistory(listOf(series)).isEmpty())
    }

    @Test
    fun inferredFeedReconciliationDoesNotResurrectAnExplicitRemoteTombstone() {
        val series = catalog("show").single()
        val played = episode(series)
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(played)))
        val removed = WatchProgress(
            mediaId = played.id,
            positionMs = 40_000L,
            durationMs = 100_000L,
            completed = false,
            playedAt = 1_000L,
            eventId = "remote-removal",
            removed = true,
        )
        assertTrue(database.importRemoteProgress(removed))
        database.reconcileRemoteContinuationSnapshot(
            providerId = series.providerId,
            presentRootIds = emptySet(),
            generatedAt = 2_000L,
            snapshotComplete = true,
        )

        assertTrue(database.cachedWatchHistory(listOf(series)).isEmpty())
        assertTrue(database.importRemoteProgress(removed.copy(
            positionMs = 60_000L, playedAt = 3_000L, eventId = "new-playback", removed = false,
        )))
        assertEquals(60_000L, database.cachedWatchHistory(listOf(series)).getValue(series.id).positionMs)
    }

    @Test
    fun accountSwitchNeverExposesAnotherAccountsSourceOrHistory() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val sourceA = catalog("same-show").single()
        val episodeA = episode(sourceA)
        database.upsertSeriesEpisodes(sourceA, mapOf(1 to listOf(episodeA)))
        database.updateHistory(episodeA.id, 40_000L, 100_000L, false, playedAt = 1_000L, accountNamespace = accountA)

        database.switchPersonalizationUserState(accountB, false)
        assertTrue(database.cachedWatchHistory(listOf(sourceA)).isEmpty())
        val sourceB = catalog("same-show").single()
        val episodeB = episode(sourceB, number = 2)
        database.upsertSeriesEpisodes(sourceB, mapOf(1 to listOf(episodeB)))
        database.updateHistory(episodeB.id, 60_000L, 100_000L, false, playedAt = 2_000L, accountNamespace = accountB)
        assertEquals(setOf(sourceB.id), database.cachedWatchHistory(listOf(sourceA, sourceB)).keys)

        database.switchPersonalizationUserState(accountA, false)
        val restored = database.cachedWatchHistory(listOf(sourceA, sourceB))
        assertEquals(setOf(sourceA.id), restored.keys)
        assertEquals(episodeA.id, restored.getValue(sourceA.id).mediaId)
        assertEquals(40_000L, restored.getValue(sourceA.id).positionMs)
    }

    /** Details "Mark unwatched" reverses a watched episode through the owner/revision-checked Start over write. */
    @Test
    fun markUnwatchedReversesOnlyTheOwnedEpisodeAndKeepsItTheShowsContinueTarget() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val series = catalog("show").single()
        val first = episode(series, number = 1)
        val second = episode(series, number = 2)
        val third = episode(series, number = 3)
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(first, second, third)))
        database.markWatched(first.id, playedAt = 1_000L, accountNamespace = accountA)
        database.updateHistory(third.id, 30_000L, 100_000L, false, playedAt = 1_500L, accountNamespace = accountA)
        database.markWatched(second.id, playedAt = 2_000L, accountNamespace = accountA)
        val others = listOf(first.id, third.id)
        val untouched = others.associateWith { database.watchProgress(it) }
        val watched = requireNotNull(database.watchProgress(second.id))
        assertTrue(watched.completed)

        // Another account's write and a changed provider configuration cannot reverse it.
        assertThrows(IllegalStateException::class.java) {
            database.startOver(second.id, playedAt = 3_000L, accountNamespace = accountB)
        }
        val provider = requireNotNull(database.provider(series.providerId))
        val frozen = series.playbackProgressSourceSnapshot(second, provider.configurationRevision)
        database.saveProvider(provider.copy(name = "Renamed provider"))
        assertNull(database.startOver(second.id, playedAt = 3_001L, accountNamespace = accountA,
            expectedSnapshot = frozen))
        assertEquals(watched, database.watchProgress(second.id))

        val current = series.playbackProgressSourceSnapshot(second,
            requireNotNull(database.provider(series.providerId)).configurationRevision)
        val (restore, _) = requireNotNull(database.startOver(second.id, playedAt = 4_000L,
            accountNamespace = accountA, expectedSnapshot = current))
        assertTrue("Undo restores the completed state", restore.completed)
        val reversed = requireNotNull(database.watchProgress(second.id))
        assertFalse(reversed.completed)
        assertFalse("Unlike a feed removal, the reversal leaves no tombstone", reversed.removed)
        assertEquals(0L, reversed.positionMs)
        assertEquals(0L, requireNotNull(database.mediaById(second.id)).resumePositionMs)
        assertEquals(untouched, others.associateWith { database.watchProgress(it) })
        // Like Start over, the reversal is the show's newest event: Continue watching now points at it.
        val feed = database.localPersonalizedFeed(includeLocked = true, limit = 10)
        assertEquals(listOf(second.id), feed.sections.flatMap { it.items }.map { it.media.id })

        // The other account sees none of this history and cannot write to this account's episode.
        database.switchPersonalizationUserState(accountB, false)
        assertTrue(database.cachedWatchHistory(listOf(series)).isEmpty())
        assertNull(runCatching {
            database.startOver(second.id, playedAt = 5_000L, accountNamespace = accountB)
        }.getOrNull())
        database.switchPersonalizationUserState(accountA, false)
        val restored = requireNotNull(database.watchProgress(second.id))
        assertFalse(restored.completed)
        assertEquals(0L, restored.positionMs)
        assertEquals(4_000L, restored.playedAt)
        assertTrue(requireNotNull(database.watchProgress(first.id)).completed)
        assertEquals(30_000L, requireNotNull(database.watchProgress(third.id)).positionMs)
    }

    /**
     * Compares a reversed episode with one never watched, as read back by Details and Continue
     * watching. The row and next-up match; Continue watching does not, because the reversal is a
     * new progress event.
     */
    @Test
    fun markUnwatchedMatchesNeverWatchedInDetailsButRemainsTheShowsLatestActivity() {
        val reversedShow = catalog("reversed", name = "Reversed fixture").single()
        val neverShow = catalog("never", name = "Never watched fixture").single()
        val reversed = (1..3).map { episode(reversedShow, number = it) }
        val never = (1..3).map { episode(neverShow, number = it) }
        database.upsertSeriesEpisodes(reversedShow, mapOf(1 to reversed))
        database.upsertSeriesEpisodes(neverShow, mapOf(1 to never))
        database.markWatched(reversed[0].id, playedAt = 1_000L)
        database.markWatched(never[0].id, playedAt = 1_000L)
        database.markWatched(reversed[1].id, playedAt = 2_000L)
        requireNotNull(database.startOver(reversed[1].id, playedAt = 3_000L))

        val reversedDetails = requireNotNull(database.cachedSeriesDetails(reversedShow.id)).details
        val neverDetails = requireNotNull(database.cachedSeriesDetails(neverShow.id)).details
        fun Episode.rowFacts() = listOf(isWatched(), progressFraction(), progressLabel(), resumePositionMs)
        // (a) No watched badge, progress bar or progress label on the reversed row.
        assertEquals(neverDetails.seasons.getValue(1)[1].rowFacts(), reversedDetails.seasons.getValue(1)[1].rowFacts())
        assertFalse(reversedDetails.seasons.getValue(1)[1].isWatched())
        // (c) Details offers the same next-up episode and action.
        val next = requireNotNull(reversedDetails.preferredEpisode())
        val neverNext = requireNotNull(neverDetails.preferredEpisode())
        assertEquals(2, next.episodeNumber)
        assertEquals(neverNext.episodeNumber, next.episodeNumber)
        assertEquals(neverNext.primaryActionLabel(), next.primaryActionLabel())
        // (b) Differs: Continue watching lists the reversed episode as CONTINUE at 0%, where the
        // never-watched episode is offered as NEXT after E1.
        val feed = database.localPersonalizedFeed(includeLocked = true, limit = 10).sections.flatMap { it.items }
        val reversedItem = feed.single { item -> reversed.any { it.id == item.media.id } }
        val neverItem = feed.single { item -> never.any { it.id == item.media.id } }
        assertEquals(reversed[1].id, reversedItem.media.id)
        assertEquals(FeedContinuationType.CONTINUE, reversedItem.continuationType)
        assertEquals(0L, reversedItem.progress?.positionMs)
        assertEquals(never[1].id, neverItem.media.id)
        assertEquals(FeedContinuationType.NEXT, neverItem.continuationType)
    }

    @Test
    fun refreshedEpisodeTextStillAndExternalMetadataReplaceTheCachedEmptyRow() {
        val series = catalog("tmdb-refresh").single()
        val bare = episode(series)
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(bare)))
        database.episodeQueue(series).single().let { cached ->
            assertEquals("", cached.plot)
            assertEquals("", cached.externalTitle)
        }

        // The catalog later resolves TMDB text and stills for the same provider episode id.
        val resolved = bare.copy(
            plot = "A storm cuts the island off.",
            imageUrl = "https://image.tmdb.org/t/p/w300/still.jpg",
            metadata = mapOf(
                EpisodeExternalMetadataKeys.TITLE to "The Keeper's Daughter",
                EpisodeExternalMetadataKeys.AIR_DATE to "2021-03-21",
                EpisodeExternalMetadataKeys.SOURCE to "tmdb",
                EpisodeExternalMetadataKeys.PLOT_LANGUAGE to "en-US",
                EpisodeExternalMetadataKeys.STILL_W780 to "https://image.tmdb.org/t/p/w780/still.jpg",
            ),
        )
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(resolved)))
        // The repository re-reads this queue after caching a response; nothing may be dropped.
        database.episodeQueue(series).single().let { cached ->
            assertEquals(resolved.plot, cached.plot)
            assertEquals(resolved.imageUrl, cached.imageUrl)
            assertEquals("The Keeper's Daughter", cached.externalTitle)
            assertEquals("2021-03-21", cached.airDate)
            assertEquals("tmdb", cached.externalMetadataSource)
            assertEquals("en-US", cached.externalPlotLanguage)
            assertEquals("https://image.tmdb.org/t/p/w780/still.jpg", cached.externalStillUrl(EpisodeStillRendition.W780))
        }

        // A later response without them does not keep stale external facts.
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(bare)))
        database.episodeQueue(series).single().let { cached ->
            assertEquals("", cached.plot)
            assertEquals("", cached.externalTitle)
            assertEquals("", cached.externalMetadataSource)
        }
    }

    private fun catalog(
        vararg remoteIds: String,
        type: ContentType = ContentType.SERIES,
        name: String = "The Sopranos",
    ): List<MediaEntry> {
        val providerId = database.saveProvider(ProviderProfile(name = "History fixture", type = ProviderType.M3U))
        val entries = remoteIds.map { remoteId ->
            MediaEntry("$providerId:${type.name.lowercase()}:$remoteId", providerId, remoteId, type, name = name)
        }
        database.replaceCatalog(providerId, emptyList(), entries)
        return entries
    }

    private fun episode(series: MediaEntry, season: Int = 1, number: Int = 1) = Episode(
        id = "${series.providerId}:episode:${series.remoteId}-$season-$number",
        providerId = series.providerId,
        seriesRemoteId = series.remoteId,
        seasonNumber = season,
        episodeNumber = number,
        name = "Episode $number",
        streamUrl = "https://example.invalid/${series.remoteId}-$season-$number.mp4",
        durationMs = 100_000L,
    )

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "watch-history-test-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getDatabasePath(name: String): File = File(root, name)

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)

        override fun openOrCreateDatabase(
            name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openDatabase(
            getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler,
        )

        fun deleteAll() { root.deleteRecursively() }
    }
}
