package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerContentRatingRepositoryTest {
    private val account = "acct-" + "c".repeat(48)
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase
    private lateinit var repository: IptvRepository
    private lateinit var provider: ProviderProfile
    private lateinit var boundary: PersonalizationBoundary
    private lateinit var series: MediaEntry
    private lateinit var movie: MediaEntry
    private lateinit var episode: Episode

    @Before
    fun setUp() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        context = TempDatabaseContext(base)
        database = IptvDatabase(context)
        val settings = SettingsStore(base)
        val secrets = object : ProviderSecretStore {
            override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Rating is local")
            override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Rating is local")
            override fun get(providerId: Long): ProviderSecrets = error("Rating needs no provider request")
            override fun delete(providerId: Long) = Unit
        }
        repository = IptvRepository(context, database, secrets, settings,
            ProviderFactory(base, settings, HttpClient(base) { false }))
        repository.activateAccountPersonalization(account, 1L, false, recoverSchedules = false)
        boundary = repository.personalizationBoundary.value
        val providerId = database.saveProvider(ProviderProfile(name = "Player rating fixture",
            type = ProviderType.CATALOG_SERVER, serverUrl = "https://player-rating.invalid"))
        provider = requireNotNull(database.provider(providerId))
        series = MediaEntry("$providerId:series:show", providerId, "show", ContentType.SERIES,
            name = "Lost", year = 2004,
            metadata = mapOf("tmdb_id" to "4607", "openiptv:server_id" to "8:series:show"))
        movie = MediaEntry("$providerId:movie:film", providerId, "film", ContentType.MOVIE,
            name = "Arrival", year = 2016,
            metadata = mapOf("tmdb_id" to "329865", "openiptv:server_id" to "8:movie:film"))
        episode = Episode(id = "$providerId:episode:pilot", providerId = providerId, seriesRemoteId = "show",
            seasonNumber = 1, episodeNumber = 1, name = "Pilot",
            streamUrl = "https://player-rating.invalid/pilot.mp4", durationMs = 100_000L,
            metadata = mapOf("openiptv:server_id" to "8:episode:pilot"))
        database.replaceCatalog(providerId, emptyList(), listOf(series, movie))
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteAll()
    }

    @Test
    fun episodePauseRatesParentShowAndSharesDetailsPreferenceWithoutTouchingProgress() = runBlocking {
        val spec = spec(series, episode)
        val loaded = requireNotNull(repository.playerContentRating(spec, boundary))
        assertEquals(series.id, loaded.first.id)
        assertNull(loaded.second)
        repository.recordPlayerContentRating(spec, loaded.first, ContentRating.LOVED_IT, boundary)
        assertEquals(ContentRating.LOVED_IT, repository.contentRating(series, boundary))
        assertEquals(ContentRating.LOVED_IT, repository.playerContentRating(spec, boundary)?.second)
        val event = database.pendingPersonalizationInteractions(scope()).single().event
        assertEquals("8:series:show", event.playableMediaId)
        assertEquals(PersonalizationInteractionType.LOVED_IT, event.type)
        assertEquals(1L, count("recommendation_feedback"))
        assertEquals(1L, count("personalization_interaction_outbox"))
        assertEquals(0L, count("progress_outbox"))
        assertNull(database.watchProgress(episode.id))
    }

    @Test
    fun movieRatingAndClearAreDurableAndAcceptedClickNeedsNoCurrentRoute() = runBlocking {
        val spec = spec(movie)
        val target = requireNotNull(repository.playerContentRating(spec, boundary)).first
        repository.recordPlayerContentRating(spec, target, ContentRating.LIKED_IT, boundary)
        assertEquals(ContentRating.LIKED_IT, repository.contentRating(movie, boundary))
        delay(2L)
        repository.recordPlayerContentRating(spec, target, null, boundary)
        assertNull(repository.playerContentRating(spec, boundary)?.second)
        val events = database.pendingPersonalizationInteractions(scope()).map { it.event }
        assertEquals(setOf(PersonalizationInteractionType.LIKED_IT, PersonalizationInteractionType.CLEAR_RATING),
            events.map { it.type }.toSet())
        assertTrue(events.all { it.playableMediaId == "8:movie:film" })
        assertEquals(2L, count("recommendation_feedback"))
    }

    @Test
    fun cachedPlayerRatingDoesNotWaitForTheAccountSyncMonitor() {
        val monitor = IptvRepository::class.java.getDeclaredField("personalizationAccountLock")
            .apply { isAccessible = true }.get(repository)
        val executor = Executors.newFixedThreadPool(2)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = executor.submit {
            synchronized(monitor) {
                held.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val read = executor.submit<MediaEntry?> {
                runBlocking { repository.playerContentRating(spec(series, episode), boundary)?.first }
            }
            assertEquals(series.id, read.get(5, TimeUnit.SECONDS)?.id)
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
            holder.get(5, TimeUnit.SECONDS)
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun sameAccountNewEpochRejectsFrozenReadAndClickWithoutAnOutboxWrite() = runBlocking {
        val spec = spec(movie)
        val target = requireNotNull(repository.playerContentRating(spec, boundary)).first
        repository.activateAccountPersonalization(account, 2L, false, recoverSchedules = false)
        assertTrue(runCatching { repository.playerContentRating(spec, boundary) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { repository.recordPlayerContentRating(spec, target, ContentRating.LOVED_IT, boundary) }
            .exceptionOrNull() is CancellationException)
        assertNoRatingWrite()
    }

    @Test
    fun changedProviderRevisionRejectsTheFrozenClick() = runBlocking {
        val spec = spec(movie)
        val target = requireNotNull(repository.playerContentRating(spec, boundary)).first
        database.saveProvider(provider.copy(serverUrl = "https://replacement.invalid"))
        assertTrue(runCatching { repository.recordPlayerContentRating(spec, target, ContentRating.LOVED_IT, boundary) }
            .exceptionOrNull() is PlaybackProgressSourceChangedException)
        assertNoRatingWrite()
    }

    @Test
    fun reusedSeriesCatalogIdentityRejectsTheOldEpisodeRating() = runBlocking {
        val spec = spec(series, episode)
        val target = requireNotNull(repository.playerContentRating(spec, boundary)).first
        database.upsertMediaSnapshots(listOf(series.copy(name = "Dark", year = 2017,
            metadata = series.metadata + ("tmdb_id" to "70523"))))
        assertTrue(runCatching { repository.playerContentRating(spec, boundary) }.exceptionOrNull()
            is PlaybackProgressSourceChangedException)
        assertTrue(runCatching { repository.recordPlayerContentRating(spec, target, ContentRating.LOVED_IT, boundary) }
            .exceptionOrNull() is PlaybackProgressSourceChangedException)
        assertNoRatingWrite()
    }

    @Test
    fun changedServerTargetAndUnprovenPlaybackCannotWriteFeedback() = runBlocking {
        val spec = spec(movie)
        val target = requireNotNull(repository.playerContentRating(spec, boundary)).first
        database.upsertMediaSnapshots(listOf(movie.copy(metadata = movie.metadata +
            ("openiptv:server_id" to "8:movie:replacement"))))
        assertTrue(runCatching { repository.recordPlayerContentRating(spec, target, ContentRating.LOVED_IT, boundary) }
            .exceptionOrNull() is PlaybackProgressSourceChangedException)
        assertNull(repository.playerContentRating(spec.copy(progressSourceSnapshot =
            spec.progressSourceSnapshot?.copy(providerConfigurationRevision = null)), boundary))
        assertNull(repository.playerContentRating(spec.copy(isOneOff = true), boundary))
        assertNoRatingWrite()
    }

    @Test
    fun feedbackFailureRollsBackItsInteractionInTheSameTransaction() = runBlocking {
        val spec = spec(movie)
        val target = requireNotNull(repository.playerContentRating(spec, boundary)).first
        database.writableDatabase.execSQL("CREATE TEMP TRIGGER reject_player_rating BEFORE INSERT ON recommendation_feedback BEGIN SELECT RAISE(ABORT,'fixture rating write'); END")
        try {
            assertTrue(runCatching { repository.recordPlayerContentRating(spec, target, ContentRating.LOVED_IT, boundary) }.isFailure)
            assertNoRatingWrite()
            assertNull(repository.playerContentRating(spec, boundary)?.second)
        } finally {
            database.writableDatabase.execSQL("DROP TRIGGER reject_player_rating")
        }
    }

    private fun spec(root: MediaEntry, episode: Episode? = null) = PlaybackSpec(
        mediaId = episode?.id ?: root.id, title = episode?.name ?: root.name,
        uri = "https://player-rating.invalid/content.mp4", playbackAttempt = 17L,
        progressAccountNamespace = boundary.namespace, progressAccountEpoch = boundary.epoch,
        parentSeriesMediaId = root.id.takeIf { episode != null },
        progressSourceSnapshot = root.playbackProgressSourceSnapshot(episode, provider.configurationRevision),
    )

    private fun scope() = PersonalizationScope(provider.id, account)

    private fun count(table: String): Long = database.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null)
        .use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }

    private fun assertNoRatingWrite() {
        assertEquals(0L, count("recommendation_feedback"))
        assertEquals(0L, count("personalization_interaction_outbox"))
    }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "player-rating-test-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
        override fun deleteDatabase(name: String): Boolean = getDatabasePath(name).delete()
        fun deleteAll() = root.deleteRecursively()
    }
}
