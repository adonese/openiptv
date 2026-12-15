package dev.mohamed.openiptv.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.database.CursorWindow
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import dev.mohamed.openiptv.ui.HeldVersionsServer
import org.json.JSONArray
import org.json.JSONObject
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountReadResponsivenessTest {
    private val account = "acct-" + "a".repeat(48)
    private val otherAccount = "acct-" + "b".repeat(48)
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase
    private lateinit var repository: IptvRepository
    private lateinit var series: MediaEntry
    private lateinit var episode: Episode
    private lateinit var recommendation: MediaEntry
    private lateinit var recommendationSnapshot: CachedRecommendationSnapshot
    private lateinit var executor: ExecutorService
    @Volatile private var onSecretRead: (() -> Unit)? = null

    @Before
    fun setUp() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        context = TempDatabaseContext(base)
        database = IptvDatabase(context)
        context.installQueryObserver(database)
        executor = Executors.newFixedThreadPool(3)
        val settings = SettingsStore(base)
        val secrets = object : ProviderSecretStore {
            override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Not used")
            override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Not used")
            override fun get(providerId: Long): ProviderSecrets {
                onSecretRead?.invoke()
                return ProviderSecrets()
            }
            override fun delete(providerId: Long) = Unit
        }
        repository = IptvRepository(context, database, secrets, settings,
            ProviderFactory(base, settings, HttpClient(base) { false }))
        repository.activateAccountPersonalization(account, 1L, false, recoverSchedules = false)
        val providerId = database.saveProvider(ProviderProfile(
            name = "Cached playback fixture", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://account-read.invalid",
        ))
        series = MediaEntry(
            id = "$providerId:series:fixture", providerId = providerId, remoteId = "fixture",
            type = ContentType.SERIES, name = "Lost", year = 2004,
            metadata = mapOf("tmdb_id" to "4607", "openiptv:server_id" to "8:series:fixture",
                "openiptv:server_provider_id" to "8"),
        )
        episode = Episode(
            id = "$providerId:episode:fixture-1", providerId = providerId, seriesRemoteId = "fixture",
            seasonNumber = 1, episodeNumber = 1, name = "Pilot",
            streamUrl = "https://account-read.invalid/pilot.mp4", durationMs = 100_000L,
            metadata = mapOf("openiptv:server_id" to "8:episode:fixture-1", "openiptv:server_provider_id" to "8"),
        )
        recommendation = MediaEntry("$providerId:movie:recommendation", providerId, "recommendation",
            ContentType.MOVIE, name = "Cached recommendation")
        database.replaceCatalog(providerId, emptyList(), listOf(series, recommendation))
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))
        assertNotNull(database.updateHistory(episode.id, 45_000L, 100_000L, false,
            playedAt = 1_000L, accountNamespace = account))
        val item = CachedRecommendationItem(
            itemId = "cached-item", deliveryId = "cached-delivery", canonicalWorkId = "cached-work",
            playableMediaId = recommendation.id, rank = 7, reasonCode = RecommendationReasonCode.EXPLORE,
            allowedActions = setOf(RecommendationAction.PLAY, RecommendationAction.DETAILS),
            sourceSectionId = "ranked", sourceRowIndex = 2,
        )
        recommendationSnapshot = CachedRecommendationSnapshot(
            PersonalizationScope(providerId, account), "cached-snapshot", "cached-revision", "fixture-v1",
            generatedAt = 1_000L, expiresAt = 2_000L,
            sections = listOf(
                CachedRecommendationSection("empty", "More picks", emptyList(), nextCursor = "next-page"),
                CachedRecommendationSection("discover", "Saved recommendations", listOf(item)),
                CachedRecommendationSection("genre", "Drama", listOf(item),
                    semantic = FeedSectionSemantic("genre", "Drama", ContentType.MOVIE)),
            ),
        )
        database.replaceRecommendationSnapshot(recommendationSnapshot, storedAt = 1_500L)
    }

    @After
    fun tearDown() {
        onSecretRead = null
        context.onQuery = null
        context.onSnapshotWindowRefill = null
        executor.shutdownNow()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        database.close()
        context.deleteAll()
    }

    @Test
    fun startupAndSavedPlaybackCompleteWhileUnrelatedAccountSyncHoldsItsMonitor() {
        val field = IptvRepository::class.java.getDeclaredField("personalizationAccountLock").apply { isAccessible = true }
        val monitor = requireNotNull(field.get(repository))
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = executor.submit {
            synchronized(monitor) {
                held.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val read = executor.submit<PlaybackSpec> {
                runBlocking {
                    assertEquals(listOf(series.providerId), repository.providersSnapshot().map { it.id })
                    assertEquals(series.id, repository.cachedMedia(series.id)?.id)
                    assertEquals(episode.id, repository.cachedSeriesDetails(series.id)?.details?.seasons?.get(1)?.single()?.id)
                    assertEquals(1L, repository.stats()["series"])
                    assertEquals(episode.id, repository.media(episode.id)?.id)
                    repository.playback(episode.id)
                }
            }
            assertSavedPlayback(read.get(5, TimeUnit.SECONDS))
            assertEquals("The reads must finish before the sync monitor is released", 1L, release.count)
        } finally {
            release.countDown()
            holder.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun cachedFeedCompletesWhileUnrelatedAccountSyncHoldsItsMonitor() {
        val field = IptvRepository::class.java.getDeclaredField("personalizationAccountLock").apply { isAccessible = true }
        val monitor = requireNotNull(field.get(repository))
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
            val read = executor.submit<PersonalizedFeed> { runBlocking { repository.localPersonalizedFeed() } }
            assertCachedFeed(read.get(5, TimeUnit.SECONDS))
            assertEquals("Cached shelves must publish before account sync releases its monitor", 1L, release.count)
        } finally {
            release.countDown()
            holder.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun cachedFeedReadsTheCommittedSnapshotWhileAnUnrelatedSqliteWriterIsHeld() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = executor.submit {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                // The reader must see the complete committed header, sections and items, along
                // with its saved checkpoint, while this genuine write remains uncommitted.
                db.execSQL("UPDATE recommendation_snapshots SET snapshot_id='uncommitted-snapshot'")
                db.execSQL("UPDATE recommendation_sections SET title='Uncommitted title'")
                db.execSQL("DELETE FROM recommendation_items")
                db.execSQL("UPDATE media_user_state SET progress_position_ms=90000 WHERE media_id=?", arrayOf(episode.id))
                held.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            } finally {
                db.endTransaction() // Roll back the fixture changes.
            }
        }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            val read = executor.submit<PersonalizedFeed> {
                runBlocking {
                    repository.localPersonalizedFeed().also {
                        assertEquals(recommendationSnapshot,
                            database.lastCompleteRecommendationSnapshot(recommendationSnapshot.scope)?.snapshot)
                    }
                }
            }
            assertCachedFeed(read.get(5, TimeUnit.SECONDS))
            assertEquals("Cached shelves must publish before the SQLite writer is released", 1L, release.count)
        } finally {
            release.countDown()
            holder.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun cachedSnapshotRetriesAReplacementDuringCursorWindowRefill() {
        val original = largeSnapshot()
        val replacement = original.copy(snapshotId = "replacement-snapshot", feedRevision = "replacement-revision",
            sections = original.sections.map { it.copy(title = "Replacement shelf") })
        database.replaceRecommendationSnapshot(original, storedAt = 1_500L)
        context.snapshotCursorWindowBytes = 4_096L
        // First prove all rows fit the supported snapshot contract, across multiple windows.
        assertEquals(original, database.lastCompleteRecommendationSnapshot(original.scope)?.snapshot)
        val replaced = AtomicBoolean(false)
        context.onSnapshotWindowRefill = {
            if (replaced.compareAndSet(false, true)) {
                database.replaceRecommendationSnapshot(replacement, storedAt = 1_600L)
            }
        }
        val result = database.lastCompleteRecommendationSnapshot(original.scope)
        assertTrue("The read must actually refill its CursorWindow", replaced.get())
        assertEquals(replacement, result?.snapshot)
        assertEquals(1_600L, result?.storedAt)
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun repeatedSnapshotReplacementStillPublishesLocalContinuation() {
        val original = largeSnapshot()
        database.replaceRecommendationSnapshot(original, storedAt = 1_500L)
        context.snapshotCursorWindowBytes = 4_096L
        val replacements = AtomicInteger()
        context.onSnapshotWindowRefill = {
            val replacement = replacements.incrementAndGet()
            database.replaceRecommendationSnapshot(original.copy(snapshotId = "replacement-$replacement"),
                storedAt = 1_500L + replacement)
        }
        val feed = runBlocking { repository.localPersonalizedFeed() }
        assertEquals("A repeatedly replaced optional snapshot must have a bounded retry budget", 3, replacements.get())
        assertEquals(account, feed.profileId)
        val continuation = feed.sections.single().items.single()
        assertEquals(episode.id, continuation.episode?.id)
        assertEquals(series.id, continuation.parentSeries?.id)
        assertEquals(45_000L, continuation.progress?.positionMs)
        assertEquals(account, continuation.personalizationNamespace)
    }

    @Test
    fun unchangedCatalogSnapshotCompletesWhileAnotherWriterIsHeld() {
        val db = database.writableDatabase
        val stable = requireNotNull(database.mediaById(series.id))
        db.beginTransaction()
        try {
            db.execSQL("UPDATE providers SET name=name WHERE id=?", arrayOf<Any>(series.providerId))
            val refresh = executor.submit<Boolean> {
                database.upsertMediaSnapshots(listOf(stable),
                    database.provider(series.providerId)!!.configurationRevision, account)
            }
            org.junit.Assert.assertFalse(refresh.get(5, TimeUnit.SECONDS))
            assertTrue("The no-op refresh must finish before releasing the writer", db.inTransaction())
        } finally { db.endTransaction() }
    }

    @Test
    fun versionsCacheAdmissionLeavesTheAccountMonitorAndSavedPlaybackAvailable() {
        verifyVersionsAdmission(revokeSession = false)
    }

    @Test
    fun versionsCacheAdmissionRollsBackWhenTheSameOwnerSessionChanges() {
        verifyVersionsAdmission(revokeSession = true)
    }

    private fun verifyVersionsAdmission(revokeSession: Boolean) {
        HeldVersionsServer(holdResponses = false).use { server ->
            database.saveProvider(database.provider(series.providerId)!!.copy(serverUrl = server.baseUrl))
            database.replaceCatalog(series.providerId, emptyList(), listOf(series))
            database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))
            database.updateHistory(episode.id, 45_000L, 100_000L, false, 1_000L, account)
            server.versionsBody = JSONObject().put("items", JSONArray().put(JSONObject()
                .put("id", "8:series:other-version").put("provider_id", 8).put("remote_id", "other-version")
                .put("type", "SERIES").put("name", series.name).put("year", series.year)
                .put("external_ids", JSONObject().put("tmdb", "4607")))).toString()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val gated = AtomicBoolean(false)
            context.onQuery = { sql ->
                if (sql.contains("SELECT work.*, root.metadata_json") && sql.contains("work.media_id IN (") && database.readableDatabase.inTransaction() &&
                    gated.compareAndSet(false, true)) {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
            }
            val discovery = executor.submit<Result<List<MediaEntry>>> {
                runCatching { runBlocking { repository.seriesVersions(series.id) } }
            }
            var transition: java.util.concurrent.Future<*>? = null
            try {
                assertTrue("The actual versions cache transaction must enter", entered.await(10, TimeUnit.SECONDS))
                if (revokeSession) {
                    transition = executor.submit {
                        repository.activateAccountPersonalization(account, 2L, false, recoverSchedules = false)
                    }
                    val field = IptvRepository::class.java.getDeclaredField("accountReadGeneration").apply { isAccessible = true }
                    val generation = field.get(repository) as AtomicLong
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (generation.get() % 2L == 0L && System.nanoTime() < deadline) Thread.sleep(10L)
                    assertEquals("A session transition must acquire the monitor before cache admission finishes", 1L, generation.get() % 2L)
                } else {
                    val read = executor.submit<PlaybackSpec> {
                        val field = IptvRepository::class.java.getDeclaredField("personalizationAccountLock").apply { isAccessible = true }
                        synchronized(requireNotNull(field.get(repository))) { /* Assert monitor availability. */ }
                        runBlocking { repository.playback(episode.id) }
                    }
                    assertSavedPlayback(read.get(5, TimeUnit.SECONDS))
                }
                assertEquals(1L, release.count)
            } finally {
                context.onQuery = null
                release.countDown()
            }
            val result = discovery.get(10, TimeUnit.SECONDS)
            transition?.get(10, TimeUnit.SECONDS)
            if (revokeSession) {
                assertTrue(result.exceptionOrNull() is CancellationException)
                org.junit.Assert.assertNull(database.mediaById("${series.providerId}:series:other-version"))
            } else {
                assertEquals("${series.providerId}:series:other-version", result.getOrThrow().single().id)
            }
            assertSavedPlayback(runBlocking { repository.playback(episode.id) })
        }
    }

    private fun largeSnapshot(): CachedRecommendationSnapshot {
        val template = recommendationSnapshot.sections.single { it.sectionId == "discover" }.items.single()
        return recommendationSnapshot.copy(sections = listOf(CachedRecommendationSection(
            "discover", "Saved recommendations", (0 until 40).map { position ->
                template.copy(itemId = "item-$position", canonicalWorkId = "work-$position", rank = position,
                    reasonParameters = mapOf("genre" to "a".repeat(500)))
            },
        )))
    }

    @Test
    fun accountSwitchRejectsACachedFeedAlreadyReadingItsRecommendationSnapshot() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gated = AtomicBoolean(false)
        context.onQuery = { sql ->
            if (sql.contains("recommendation_snapshots") && gated.compareAndSet(false, true)) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val read = executor.submit<Result<PersonalizedFeed>> {
            runCatching { runBlocking { repository.localPersonalizedFeed() } }
        }
        try {
            assertTrue("The actual cached snapshot read must enter its gate", entered.await(5, TimeUnit.SECONDS))
            repository.activateAccountPersonalization(otherAccount, 2L, false, recoverSchedules = false)
        } finally {
            context.onQuery = null
            release.countDown()
        }
        assertTrue("The old account's feed must never publish after the switch",
            read.get(5, TimeUnit.SECONDS).exceptionOrNull() is CancellationException)
        val current = runBlocking { repository.localPersonalizedFeed() }
        assertEquals(otherAccount, current.profileId)
        assertTrue(current.sections.isEmpty())
    }

    private fun assertCachedFeed(feed: PersonalizedFeed) {
        assertEquals(account, feed.profileId)
        val continuation = feed.sections.single { it.id == "continue_watching" }.items.single()
        assertEquals(episode.id, continuation.episode?.id)
        assertEquals(series.id, continuation.parentSeries?.id)
        assertEquals(series.providerId, continuation.media.providerId)
        assertEquals(45_000L, continuation.progress?.positionMs)
        assertEquals(45_000L, continuation.episode?.resumePositionMs)
        assertEquals(account, continuation.personalizationNamespace)
        val cached = feed.sections.single { it.id == "discover" }.items.single()
        assertEquals(recommendation.id, cached.media.id)
        assertEquals("cached-snapshot", cached.snapshotId)
        assertEquals("cached-delivery", cached.deliveryId)
        assertEquals(7, cached.rank)
        assertEquals(account, cached.personalizationNamespace)
        val cursor = decodeRecommendationCursor(checkNotNull(feed.sections.single { it.id == "empty" }.nextCursor))
        assertEquals("next-page", cursor?.serverCursor)
        assertEquals(series.providerId, cursor?.providerId)
        assertEquals(FeedSectionSemantic("genre", "Drama", ContentType.MOVIE),
            feed.sections.single { it.id == "genre" }.semantic)
    }

    @Test
    fun providerRevisionReadPreservesMissingForeignAndStaleConfigurationErrors() {
        val revision = requireNotNull(database.provider(series.providerId)).configurationRevision
        database.requireProviderConfigurationRevision(series.providerId, revision)
        assertThrows(ProviderSyncSupersededException::class.java) {
            database.requireProviderConfigurationRevision(series.providerId, revision + 1L)
        }
        val missing = assertThrows(IllegalStateException::class.java) {
            database.requireProviderConfigurationRevision(-1L, revision)
        }
        assertEquals("Provider is unavailable for the active account", missing.message)

        repository.activateAccountPersonalization(otherAccount, 2L, false, recoverSchedules = false)
        val foreign = assertThrows(IllegalStateException::class.java) {
            // Missing/foreign ownership must take precedence even when the revision is also stale.
            database.requireProviderConfigurationRevision(series.providerId, revision + 1L)
        }
        assertEquals(missing.message, foreign.message)
    }

    @Test
    fun signOutRejectsPlaybackAlreadyResolvingItsCachedProvider() {
        assertTrue(playbackAcross { repository.deactivateAccountPersonalization(account) }.exceptionOrNull()
            is CancellationException)
    }

    @Test
    fun accountSwitchRejectsPlaybackAlreadyResolvingItsCachedProvider() {
        assertTrue(playbackAcross {
            repository.activateAccountPersonalization(otherAccount, 2L, false, recoverSchedules = false)
        }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun sameOwnerNewSessionRejectsPlaybackAlreadyResolvingItsCachedProvider() {
        assertTrue(playbackAcross {
            repository.activateAccountPersonalization(account, 2L, false, recoverSchedules = false)
        }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun unchangedAccountSessionKeepsInFlightCachedPlaybackUsable() {
        assertSavedPlayback(playbackAcross {
            repository.activateAccountPersonalization(account, 1L, false, recoverSchedules = false)
        }.getOrThrow())
    }

    @Test
    fun failedAccountSwitchRestoresReadAvailabilityWithoutPublishingAnotherOwner() {
        database.writableDatabase.execSQL("""
            CREATE TRIGGER reject_fixture_owner BEFORE INSERT ON personalization_user_state_active
            WHEN NEW.account_namespace='$otherAccount'
            BEGIN SELECT RAISE(ABORT,'fixture rejects account switch'); END
        """.trimIndent())
        assertThrows(SQLiteException::class.java) {
            repository.activateAccountPersonalization(otherAccount, 2L, false, recoverSchedules = false)
        }
        assertEquals(account, database.activePersonalizationUserStateNamespace())
        assertEquals(account, repository.personalizationBoundary.value.namespace)
        assertSavedPlayback(runBlocking { repository.playback(episode.id) })
    }

    @Test
    fun readDuringAnActualAccountTransitionCancelsBeforeTheTransitionCanCommit() {
        // Hold SQLite's writer so the real account transition stops after invalidating readers.
        // WAL readers still see the old committed owner; that alone cannot grant permission.
        val db = database.writableDatabase
        db.beginTransaction()
        val transition = executor.submit {
            repository.activateAccountPersonalization(account, 2L, false, recoverSchedules = false)
        }
        try {
            val field = IptvRepository::class.java.getDeclaredField("accountReadGeneration").apply { isAccessible = true }
            val generation = field.get(repository) as AtomicLong
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (generation.get() % 2L == 0L && System.nanoTime() < deadline) Thread.sleep(10L)
            assertEquals("The real account transition must be underway", 1L, generation.get() % 2L)
            val read = executor.submit<Result<PlaybackSpec>> {
                runCatching { runBlocking { repository.playback(episode.id) } }
            }
            assertTrue(read.get(5, TimeUnit.SECONDS).exceptionOrNull() is CancellationException)
        } finally {
            db.endTransaction()
            transition.get(5, TimeUnit.SECONDS)
        }
        assertSavedPlayback(runBlocking { repository.playback(episode.id) })
    }

    private fun playbackAcross(change: () -> Unit): Result<PlaybackSpec> {
        val resolving = CountDownLatch(1)
        val release = CountDownLatch(1)
        onSecretRead = {
            resolving.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val read = executor.submit<Result<PlaybackSpec>> {
            runCatching { runBlocking { repository.playback(episode.id) } }
        }
        try {
            assertTrue(resolving.await(5, TimeUnit.SECONDS))
            change()
        } finally {
            onSecretRead = null
            release.countDown()
        }
        return read.get(5, TimeUnit.SECONDS)
    }

    private fun assertSavedPlayback(spec: PlaybackSpec) {
        assertEquals(episode.id, spec.mediaId)
        assertEquals(episode.streamUrl, spec.uri)
        assertEquals(45_000L, spec.resumeCheckpointMs)
        assertEquals(account, repository.personalizationBoundary.value.namespace)
        assertEquals(account, database.activePersonalizationUserStateNamespace())
        assertEquals(episode.id, spec.progressSourceSnapshot?.mediaId)
    }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "account-read-test-${UUID.randomUUID()}").apply { mkdirs() }
        @Volatile var onQuery: ((String) -> Unit)? = null
        @Volatile var snapshotCursorWindowBytes: Long? = null
        @Volatile var onSnapshotWindowRefill: (() -> Unit)? = null
        @SuppressLint("NewApi") // The small-window fixtures explicitly require API 28.
        private val cursorFactory = SQLiteDatabase.CursorFactory { _, driver, editTable, query ->
            val sql = query.toString()
            onQuery?.invoke(sql)
            if (snapshotCursorWindowBytes != null && sql.contains("FROM recommendation_snapshots AS snapshot")) {
                object : SQLiteCursor(driver, editTable, query) {
                    init { window = CursorWindow("cached-snapshot-test", checkNotNull(snapshotCursorWindowBytes)) }
                    override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                        val current = window
                        if (oldPosition >= 0 && current != null &&
                            (newPosition < current.startPosition || newPosition >= current.startPosition + current.numRows)) {
                            onSnapshotWindowRefill?.invoke()
                        }
                        return super.onMove(oldPosition, newPosition)
                    }
                }
            } else SQLiteCursor(driver, editTable, query)
        }
        fun installQueryObserver(helper: IptvDatabase) {
            if (Build.VERSION.SDK_INT >= 28) {
                // Modern SQLiteOpenHelper bypasses Context.openOrCreateDatabase. Install the
                // same factory on its real open path before the first repository/database read.
                helper.setOpenParams(SQLiteDatabase.OpenParams.Builder()
                    .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY)
                    .setCursorFactory(cursorFactory)
                    .build())
            }
        }
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, cursorFactory, SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, cursorFactory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
        override fun deleteDatabase(name: String): Boolean = getDatabasePath(name).delete()
        fun deleteAll() = root.deleteRecursively()
    }
}
