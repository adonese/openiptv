package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PersonalizationPersistenceTest {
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
    fun titleRatingsAndOutboxSurviveReopenAndLatestChoiceClearsWithoutErasingHistory() {
        val provider = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(provider, DEFAULT_PERSONALIZATION_PROFILE_ID)
        val loved = event(scope, "rating-a", PersonalizationInteractionType.LOVED_IT).copy(
            canonicalWorkId = "", playableMediaId = "movie:one", deliveryId = null,
        )
        database.recordRecommendationFeedback(RecommendationFeedback(loved))
        database.close()
        database = IptvDatabase(context)
        assertEquals(ContentRating.LOVED_IT, database.contentRating(scope, "movie:one"))
        assertEquals(loved, database.pendingPersonalizationInteractions(scope).single().event)
        database.recordRecommendationFeedback(RecommendationFeedback(loved.copy(
            eventId = "rating-b", type = PersonalizationInteractionType.NOT_MY_THING, occurredAt = 2_000L)))
        assertEquals(ContentRating.NOT_MY_THING, database.contentRating(scope, "movie:one"))
        assertEquals(RecommendationFeedbackType.NOT_MY_THING, database.contentRatingOverrides(scope)["media:movie:one"])
        database.recordRecommendationFeedback(RecommendationFeedback(loved.copy(
            eventId = "rating-c", type = PersonalizationInteractionType.CLEAR_RATING, occurredAt = 3_000L)))
        assertNull(database.contentRating(scope, "movie:one"))
        assertNull(database.contentRating(scope, "movie:other"))
        assertEquals(3, database.pendingPersonalizationInteractions(scope).size)
        assertEquals(RecommendationFeedbackType.CLEAR_RATING, database.contentRatingOverrides(scope)["media:movie:one"])
    }

    @Test
    fun rejectedRatingTransactionCannotLeaveAnUploadWithoutItsLocalPreference() {
        val provider = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(provider, DEFAULT_PERSONALIZATION_PROFILE_ID)
        database.writableDatabase.execSQL("CREATE TRIGGER fail_rating BEFORE INSERT ON recommendation_feedback BEGIN SELECT RAISE(ABORT, 'disk failure'); END")
        assertThrows(SQLiteException::class.java) {
            database.recordRecommendationFeedback(feedback(scope, "rating", PersonalizationInteractionType.LIKED_IT))
        }
        assertTrue(database.pendingPersonalizationInteractions(scope).isEmpty())
        assertTrue(database.recommendationFeedbackHistory(scope).isEmpty())
    }

    @Test
    fun receiptCleanupRetainsPendingAndExplicitRatings() {
        val provider = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(provider, DEFAULT_PERSONALIZATION_PROFILE_ID)
        database.enqueuePersonalizationInteraction(event(scope, "old-details", PersonalizationInteractionType.DETAILS_OPEN))
        database.recordRecommendationFeedback(feedback(scope, "rating", PersonalizationInteractionType.LIKED_IT))
        database.pendingPersonalizationInteractions(scope).forEach { database.acknowledgePersonalizationInteraction(it, acknowledgedAt = 2_000L) }
        database.enqueuePersonalizationInteraction(event(scope, "pending-details", PersonalizationInteractionType.DETAILS_OPEN))
        assertEquals(1, database.pruneAcknowledgedPersonalizationInteractions(scope, now = 40L * 24 * 60 * 60 * 1_000))
        assertEquals(listOf("pending-details"), database.pendingPersonalizationInteractions(scope).map { it.event.eventId })
        assertEquals(ContentRating.LIKED_IT, database.contentRating(scope, "$provider:movie:one"))
    }

    @Test
    fun fullEpisodeSnapshotSurvivesDatabaseReopenAndPartialFeedUpdates() {
        val (show, episode) = cachedSeriesFixture()
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(episode)), completeSnapshot = false)
        assertNull(database.seriesSnapshotFetchedAt(show, 1))
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(episode)), fetchedAt = 42_000L)
        database.close()
        database = IptvDatabase(context)
        assertEquals(episode.id, database.episodeQueue(show).single().id)
        assertEquals(42_000L, database.seriesSnapshotFetchedAt(show, 1))
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(episode)), completeSnapshot = false)
        assertEquals(42_000L, database.seriesSnapshotFetchedAt(show, 1))
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(episode.copy(id = "new", episodeNumber = 2))), completeSnapshot = false)
        assertNull(database.seriesSnapshotFetchedAt(show, database.episodeQueue(show).size))
    }

    @Test
    fun episodeReceiptIsScopedToProviderRevisionAndAccount() {
        val (show, episode) = cachedSeriesFixture()
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(episode)), fetchedAt = 42_000L)
        database.switchPersonalizationUserState("acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", false)
        assertNull(database.seriesSnapshotFetchedAt(show, 1))
        database.switchPersonalizationUserState("legacy-v1", false)
        assertEquals(42_000L, database.seriesSnapshotFetchedAt(show, 1))
        database.saveProvider(requireNotNull(database.provider(show.providerId)).copy(name = "Changed source"))
        assertNull(database.seriesSnapshotFetchedAt(show, 1))
    }

    @Test
    fun versionTwentyUpgradeRetainsEpisodesWithoutInventingACompleteSnapshot() {
        val (show, episode) = cachedSeriesFixture()
        database.upsertSeriesEpisodes(show, mapOf(1 to listOf(episode)))
        database.writableDatabase.execSQL("DROP TABLE series_episode_snapshots")
        database.writableDatabase.version = 20
        database.close()
        database = IptvDatabase(context)
        assertEquals(episode.id, database.episodeQueue(show).single().id)
        assertNull(database.seriesSnapshotFetchedAt(show, 1))
        database.upsertSeriesEpisodes(show, emptyMap(), fetchedAt = 50_000L)
        assertTrue(database.episodeQueue(show).isEmpty())
        assertEquals(50_000L, database.seriesSnapshotFetchedAt(show, 0))
    }

    private fun cachedSeriesFixture(): Pair<MediaEntry, Episode> {
        val id = database.saveProvider(ProviderProfile(name = "Episode cache", type = ProviderType.XTREAM))
        val show = MediaEntry("$id:series:show", id, "show", ContentType.SERIES, name = "Show")
        database.replaceCatalog(id, emptyList(), listOf(show))
        return show to Episode("$id:episode:one", id, "show", 1, 1, "Pilot", "https://example.invalid/pilot.mp4")
    }

    @Test
    fun retainedCatalogAndHistoryRemainAccessibleOnlyToTheirOwner() {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        database.switchPersonalizationUserState(accountA, false)
        val provider = database.saveProvider(ProviderProfile(name = "Owned", type = ProviderType.CATALOG_SERVER))
        val media = MediaEntry(id = "$provider:movie:one", providerId = provider, remoteId = "one", type = ContentType.MOVIE, name = "One", streamUrl = "https://upstream.example/private")
        database.switchPersonalizationUserState(accountA, false)
        database.replaceCatalog(provider, emptyList(), listOf(media))
        assertTrue(database.toggleFavorite(media.id, personalizationNamespace = accountA))
        database.switchPersonalizationUserState(accountB, false)
        assertNull(database.mediaById(media.id))
        database.switchPersonalizationUserState(accountA, false)
        database.upsertMediaSnapshots(listOf(media), expectedPersonalizationNamespace = accountA)
        assertTrue(requireNotNull(database.mediaById(media.id)).favorite)
    }

    @Test
    fun recordingOwnershipSurvivesSwitchAndBackgroundCompletion() {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        database.switchPersonalizationUserState(accountA, false)
        val id = database.saveRecording(dev.mohamed.openiptv.domain.Recording(mediaId = "one", title = "Private", sourceUri = "", startAt = 1L, endAt = 2L))
        assertTrue(database.transitionRecording(id, setOf(dev.mohamed.openiptv.domain.RecordingStatus.SCHEDULED), dev.mohamed.openiptv.domain.RecordingStatus.RECORDING))
        database.switchPersonalizationUserState(accountB, false)
        assertNull(database.recording(id))
        assertTrue(database.recordings().isEmpty())
        assertFalse(database.transitionRecording(id, setOf(dev.mohamed.openiptv.domain.RecordingStatus.RECORDING), dev.mohamed.openiptv.domain.RecordingStatus.CANCELLED))
        assertTrue(database.transitionRecording(id, setOf(dev.mohamed.openiptv.domain.RecordingStatus.RECORDING), dev.mohamed.openiptv.domain.RecordingStatus.COMPLETED, accountNamespace = accountA))
        database.switchPersonalizationUserState(accountA, false)
        assertEquals(dev.mohamed.openiptv.domain.RecordingStatus.COMPLETED, database.recording(id)?.status)
        assertEquals(accountA, database.recordings().single().accountNamespace)
    }

    @Test
    fun versionEighteenRecordingMigrationRetainsExistingDeviceOwnership() {
        val id = database.saveRecording(dev.mohamed.openiptv.domain.Recording(mediaId = "legacy", title = "Existing", sourceUri = "", startAt = 1L, endAt = 2L))
        val db = database.writableDatabase
        val oldColumns = db.rawQuery("PRAGMA table_info(recordings)", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val column = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                    if (column != "account_namespace") add(column)
                }
            }.joinToString(",")
        }
        db.execSQL("CREATE TABLE recordings_v18 AS SELECT $oldColumns FROM recordings")
        db.execSQL("DROP TABLE recordings")
        db.execSQL("ALTER TABLE recordings_v18 RENAME TO recordings")
        db.version = 18
        database.close()
        database = IptvDatabase(context)
        assertEquals("Existing", database.recording(id)?.title)
        assertEquals("legacy-v1", database.recording(id)?.accountNamespace)
        database.switchPersonalizationUserState("acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", false)
        assertNull(database.recording(id))
    }

    @Test
    fun accountHomeValidatorRoundTripsAndReplacesOnlyItsExactQuery() {
        database.switchPersonalizationUserState("acct-0123456789abcdef0123456789abcdef0123456789abcdef", false)
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Account cache",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )
        val scope = PersonalizationScope(
            providerId,
            "acct-0123456789abcdef0123456789abcdef0123456789abcdef",
        )
        val unlockedQuery = "home-v1?include_locked=false&limit=12"
        val lockedQuery = "home-v1?include_locked=true&limit=12"

        database.replaceAccountHomeCache(
            scope,
            unlockedQuery,
            AccountHomeCacheEntry("\"home-1\"", "{\"sections\":[]}", 1_000L),
        )
        database.replaceAccountHomeCache(
            scope,
            lockedQuery,
            AccountHomeCacheEntry("\"home-locked\"", "{\"sections\":[1]}", 1_001L),
        )
        database.replaceAccountHomeCache(
            scope,
            unlockedQuery,
            AccountHomeCacheEntry("\"home-2\"", "{\"sections\":[2]}", 2_000L),
        )

        assertEquals(
            AccountHomeCacheEntry("\"home-2\"", "{\"sections\":[2]}", 2_000L),
            database.accountHomeCache(scope, unlockedQuery),
        )
        assertEquals(
            AccountHomeCacheEntry("\"home-locked\"", "{\"sections\":[1]}", 1_001L),
            database.accountHomeCache(scope, lockedQuery),
        )
    }

    @Test
    fun versionFourteenUpgradeAddsAccountHomeCacheWithoutDroppingProviders() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            createLegacyCatalogAndUserState(legacy, version = 14)
            legacy.execSQL("INSERT INTO providers(id,name,type,created_at) VALUES(7,'Existing','CATALOG_SERVER',1)")
            legacy.version = 14
        }

        database = IptvDatabase(context)

        assertEquals(IptvDatabase.DATABASE_VERSION, database.writableDatabase.version)
        assertTrue(tableExists("account_home_cache"))
        assertEquals(1L, tableCount("providers"))
    }

    @Test
    fun migrationFromExactVersionNinePreservesProgressAndCreatesPersonalizationSchema() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            createLegacyCatalogAndUserState(legacy, version = 9)
            legacy.execSQL(
                "CREATE TABLE progress_outbox(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT,provider_id INTEGER NOT NULL,media_id TEXT NOT NULL," +
                    "server_media_id TEXT NOT NULL,operation TEXT NOT NULL,position_ms INTEGER NOT NULL," +
                    "duration_ms INTEGER NOT NULL,completed INTEGER NOT NULL,played_at INTEGER NOT NULL," +
                    "event_id TEXT NOT NULL,attempt_count INTEGER NOT NULL,last_attempt_at INTEGER,created_at INTEGER NOT NULL)",
            )
            legacy.execSQL(
                "CREATE TABLE progress_sync_schedule(provider_id INTEGER PRIMARY KEY,scheduled_at INTEGER NOT NULL)",
            )
            legacy.execSQL(
                "CREATE TABLE progress_sync_failures(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT,provider_id INTEGER NOT NULL,media_id TEXT NOT NULL," +
                    "server_media_id TEXT NOT NULL,operation TEXT NOT NULL,event_id TEXT NOT NULL UNIQUE," +
                    "http_status INTEGER NOT NULL,failed_at INTEGER NOT NULL)",
            )
            legacy.execSQL("INSERT INTO providers(id,name,type,created_at) VALUES(1,'Existing','CATALOG_SERVER',1)")
            legacy.execSQL(
                "INSERT INTO media(id,provider_id,remote_id,type,name,duration_ms,resume_position_ms,last_played_at) " +
                    "VALUES('1:movie:one',1,'one','MOVIE','One',100000,23000,7000)",
            )
            legacy.execSQL(
                "INSERT INTO media_user_state(media_id,provider_id,resume_position_ms,progress_position_ms," +
                    "duration_ms,completed,progress_updated_at,progress_event_id,feed_removed) VALUES(?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>("1:movie:one", 1L, 23_000L, 23_000L, 100_000L, 0, 7_000L, "progress-event", 0),
            )
            legacy.execSQL(
                "INSERT INTO progress_outbox(" +
                    "provider_id,media_id,server_media_id,operation,position_ms,duration_ms,completed," +
                    "played_at,event_id,attempt_count,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>(1L, "1:movie:one", "1:movie:one", "PUT", 23_000L, 100_000L, 0, 7_000L, "progress-event", 2, 7_000L),
            )
            legacy.execSQL("INSERT INTO progress_sync_schedule VALUES(1,8000)")
            legacy.version = 9
        }

        database = IptvDatabase(context)

        assertEquals(IptvDatabase.DATABASE_VERSION, database.writableDatabase.version)
        database.readableDatabase.rawQuery(
            "SELECT resume_position_ms,progress_position_ms,duration_ms,progress_event_id " +
                "FROM media_user_state WHERE media_id='1:movie:one'",
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(23_000L, cursor.getLong(0))
            assertEquals(23_000L, cursor.getLong(1))
            assertEquals(100_000L, cursor.getLong(2))
            assertEquals("progress-event", cursor.getString(3))
        }
        database.readableDatabase.rawQuery(
            "SELECT operation,event_id,attempt_count FROM progress_outbox",
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("PUT", cursor.getString(0))
            assertEquals("progress-event", cursor.getString(1))
            assertEquals(2, cursor.getInt(2))
        }
        assertEquals(1L, tableCount("progress_sync_schedule"))
        assertEquals(23_000L, database.mediaById("1:movie:one")?.resumePositionMs)
        assertEquals(1L, tableCount("media_work_identity"))
        assertEquals(1L, tableCount("progress_work_sources"))
        PERSONALIZATION_TABLES.forEach { table -> assertTrue("Missing $table", tableExists(table)) }
    }

    @Test
    fun versionTwelveUpgradePreservesProgressRowsAndScopesUniqueEventIdsByAccount() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            createLegacyCatalogAndUserState(legacy, version = 12)
            legacy.execSQL(
                """
                    CREATE TABLE progress_outbox(
                        id INTEGER PRIMARY KEY AUTOINCREMENT,provider_id INTEGER NOT NULL,
                        media_id TEXT NOT NULL,server_media_id TEXT NOT NULL,operation TEXT NOT NULL,
                        position_ms INTEGER NOT NULL,duration_ms INTEGER NOT NULL,completed INTEGER NOT NULL,
                        played_at INTEGER NOT NULL,event_id TEXT NOT NULL,attempt_count INTEGER NOT NULL,
                        last_attempt_at INTEGER,created_at INTEGER NOT NULL,
                        UNIQUE(provider_id,event_id),
                        FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE)
                """.trimIndent(),
            )
            legacy.execSQL(
                """
                    CREATE TABLE progress_sync_failures(
                        id INTEGER PRIMARY KEY AUTOINCREMENT,provider_id INTEGER NOT NULL,
                        media_id TEXT NOT NULL,server_media_id TEXT NOT NULL,operation TEXT NOT NULL,
                        event_id TEXT NOT NULL,http_status INTEGER NOT NULL,failed_at INTEGER NOT NULL,
                        UNIQUE(provider_id,event_id),
                        FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE)
                """.trimIndent(),
            )
            legacy.execSQL(
                "CREATE TABLE progress_sync_schedule(" +
                    "provider_id INTEGER PRIMARY KEY,scheduled_at INTEGER NOT NULL," +
                    "FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE)",
            )
            legacy.execSQL("INSERT INTO providers(id,name,type,created_at) VALUES(7,'Existing','CATALOG_SERVER',1)")
            legacy.execSQL(
                "INSERT INTO progress_outbox VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>(41L, 7L, "7:movie:one", "7:movie:one", "PUT", 11L, 99L, 0, 123L, "same-event", 4, 122L, 120L),
            )
            legacy.execSQL(
                "INSERT INTO progress_sync_failures VALUES(?,?,?,?,?,?,?,?)",
                arrayOf<Any>(51L, 7L, "7:movie:bad", "7:movie:bad", "PUT", "same-failure", 422, 130L),
            )
            legacy.execSQL("INSERT INTO progress_sync_schedule VALUES(7,140)")
            legacy.version = 12
        }

        database = IptvDatabase(context)

        assertEquals(IptvDatabase.DATABASE_VERSION, database.writableDatabase.version)
        database.readableDatabase.rawQuery(
            "SELECT id,account_namespace,event_id,attempt_count,last_attempt_at FROM progress_outbox",
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(41L, cursor.getLong(0))
            assertEquals("legacy-v1", cursor.getString(1))
            assertEquals("same-event", cursor.getString(2))
            assertEquals(4, cursor.getInt(3))
            assertEquals(122L, cursor.getLong(4))
        }
        database.writableDatabase.execSQL(
            """
                INSERT INTO progress_outbox(
                    provider_id,account_namespace,media_id,server_media_id,operation,position_ms,
                    duration_ms,completed,played_at,event_id,attempt_count,created_at
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
            arrayOf<Any>(7L, "acct-0123456789abcdef0123456789abcdef0123456789abcdef", "7:movie:two", "7:movie:two", "PUT", 22L, 99L, 0, 150L, "same-event", 0, 150L),
        )
        database.writableDatabase.execSQL(
            """
                INSERT INTO progress_sync_failures(
                    provider_id,account_namespace,media_id,server_media_id,operation,event_id,http_status,failed_at
                ) VALUES(?,?,?,?,?,?,?,?)
            """.trimIndent(),
            arrayOf<Any>(7L, "acct-0123456789abcdef0123456789abcdef0123456789abcdef", "7:movie:bad2", "7:movie:bad2", "PUT", "same-failure", 422, 160L),
        )
        assertEquals(2L, tableCount("progress_outbox"))
        assertEquals(2L, tableCount("progress_sync_failures"))
        assertEquals(1L, tableCount("progress_sync_schedule"))
    }

    @Test
    fun versionTwelveUpgradeScopesInteractionIdsAndRetainsDefaultCacheOffline() {
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )
        val defaultScope = PersonalizationScope(providerId, DEFAULT_PERSONALIZATION_PROFILE_ID)
        val accountNamespace = "acct-cccccccccccccccccccccccccccccccccccccccccccccccc"
        database.replaceRecommendationSnapshot(snapshot(defaultScope, "v12-default-snapshot"), storedAt = 1_500L)
        assertEquals(
            InteractionEnqueueResult.INSERTED,
            database.recordRecommendationFeedback(
                feedback(defaultScope, "same-account-event", PersonalizationInteractionType.NOT_INTERESTED),
            ),
        )
        database.recordPersonalizationInteractionAttempt(
            database.pendingPersonalizationInteractions(defaultScope).single(),
            attemptedAt = 1_600L,
        )
        database.writableDatabase.execSQL(
            "CREATE UNIQUE INDEX v12_global_outbox_event_id ON personalization_interaction_outbox(event_id)",
        )
        database.writableDatabase.execSQL(
            "CREATE UNIQUE INDEX v12_global_feedback_event_id ON recommendation_feedback(event_id)",
        )
        database.writableDatabase.execSQL(
            "UPDATE providers SET configuration_revision=0 WHERE id=?",
            arrayOf(providerId),
        )
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("open_iptv.db").path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { it.version = 12 }

        database = IptvDatabase(context)

        val preserved = database.pendingPersonalizationInteractions(defaultScope).single()
        assertEquals("same-account-event", preserved.event.eventId)
        assertEquals(1, preserved.attemptCount)
        assertEquals(
            "v12-default-snapshot",
            database.lastCompleteRecommendationSnapshot(
                PersonalizationScope(providerId, "legacy-v1"),
            )?.snapshot?.snapshotId,
        )
        val legacyScope = PersonalizationScope(providerId, "legacy-v1")
        assertEquals(1, database.recommendationFeedbackHistory(legacyScope).size)
        assertNotNull(database.recommendationSuppression(legacyScope, CANONICAL_WORK_ID))
        val upgradedProvider = requireNotNull(database.provider(providerId))
        assertEquals(providerId, upgradedProvider.id)
        assertEquals(1L, upgradedProvider.configurationRevision)
        assertThrows(IllegalStateException::class.java) {
            database.mergeLocalPersonalizationIntoAccount(providerId, accountNamespace)
        }
        database.switchPersonalizationUserState(accountNamespace, false)
        val accountProvider = database.saveProvider(ProviderProfile(name = "Owned server", type = ProviderType.CATALOG_SERVER))
        val accountScope = PersonalizationScope(accountProvider, accountNamespace)
        assertEquals(
            InteractionEnqueueResult.INSERTED,
            database.recordRecommendationFeedback(
                feedback(accountScope, "same-account-event", PersonalizationInteractionType.NOT_INTERESTED),
            ),
        )
        assertEquals(1, database.pendingPersonalizationInteractions(defaultScope).size)
        assertEquals(1, database.pendingPersonalizationInteractions(accountScope).size)
        assertThrows(IllegalStateException::class.java) { database.recommendationFeedbackHistory(defaultScope) }
        assertEquals(1, database.recommendationFeedbackHistory(accountScope).size)
    }

    @Test
    fun completeSnapshotSurvivesReopenAndUsesExplicitTtlAndProfileBoundary() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, "household-default")
        val snapshot = snapshot(scope, "snapshot-a")

        database.replaceRecommendationSnapshot(snapshot, storedAt = 1_050L)
        database.close()
        database = IptvDatabase(context)

        val fresh = requireNotNull(database.lastCompleteRecommendationSnapshot(scope, now = 1_999L))
        assertEquals(snapshot, fresh.snapshot)
        assertEquals(1_050L, fresh.storedAt)
        assertFalse(fresh.stale)
        assertEquals(scope, database.activePersonalizationScope(providerId))
        assertEquals(fresh, database.activeLastCompleteRecommendationSnapshot(providerId, now = 1_999L))
        assertTrue(requireNotNull(database.lastCompleteRecommendationSnapshot(scope, now = 2_000L)).stale)
        assertNull(database.lastCompleteRecommendationSnapshot(PersonalizationScope(providerId, "other-profile"), now = 1_500L))

        val backgroundProfile = PersonalizationScope(providerId, "background-profile")
        database.replaceRecommendationSnapshot(snapshot(backgroundProfile, "snapshot-background"), storedAt = 1_200L)
        assertEquals(scope, database.activePersonalizationScope(providerId))
        assertEquals("snapshot-a", database.activeLastCompleteRecommendationSnapshot(providerId, now = 1_500L)?.snapshot?.snapshotId)
    }

    @Test
    fun managedAccountMigrationRecoversHistoryAndFavoritesAfterCatalogInvalidation() {
        val account = "acct-" + "a".repeat(48)
        database.switchPersonalizationUserState(account, false)
        database.saveProvider(ProviderProfile(name = "Another catalog", type = ProviderType.CATALOG_SERVER))
        val providerId = database.saveProvider(ProviderProfile(name = "Managed", type = ProviderType.CATALOG_SERVER))
        val episode = MediaEntry(
            id = "$providerId:episode:episode-one", providerId = providerId,
            remoteId = "episode-one", type = ContentType.EPISODE, name = "Saved episode",
            metadata = mapOf("openiptv:server_id" to "700:episode:episode-one"),
        )
        val series = MediaEntry(
            id = "$providerId:series:series-one", providerId = providerId,
            remoteId = "series-one", type = ContentType.SERIES, name = "Saved series",
            metadata = mapOf("openiptv:server_id" to "700:series:series-one"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(episode, series))
        val checkpoint = requireNotNull(database.updateHistory(
            episode.id, 25_000L, 100_000L, false, playedAt = 5_000L, accountNamespace = account,
        )).progress
        assertTrue(database.toggleFavorite(series.id, personalizationNamespace = account))
        database.saveProviderWithSecretMutation(
            requireNotNull(database.provider(providerId)), "test-ciphertext", invalidateCatalog = true,
        )
        database.close()
        database = IptvDatabase(context)
        assertNull(database.mediaById(episode.id))
        assertEquals(checkpoint, database.watchProgress(episode.id))
        // A local row id alone is not a trustworthy server-provider binding.
        assertEquals(0, database.queueCurrentProgressForAccount(providerId, account))
        assertEquals(0, database.queueCurrentFavoritesForAccount(providerId, account, "install", "session"))
        assertEquals(1, database.queueCurrentProgressForAccount(providerId, account, managedServerProviderId = 700L))
        val pending = database.pendingProgressMutations(providerId, account).single()
        assertEquals("700:episode:episode-one", pending.serverMediaId)
        assertEquals(checkpoint, pending.progress)
        assertEquals(1, database.queueCurrentFavoritesForAccount(
            providerId, account, "install", "session", observedAt = 6_000L, managedServerProviderId = 700L,
        ))
        assertEquals("700:series:series-one", database.pendingAccountFavoriteMutations(
            PersonalizationScope(providerId, account),
        ).single().mutation.serverMediaId)
        assertEquals(0, database.queueCurrentProgressForAccount(providerId, account, managedServerProviderId = 700L))
        database.switchPersonalizationUserState("acct-" + "b".repeat(48), false)
        assertThrows(IllegalStateException::class.java) {
            database.queueCurrentProgressForAccount(providerId, account, managedServerProviderId = 700L)
        }
    }

    @Test
    fun firstAccountMigrationIsIdempotentAndPreservesLocalScopedState() {
        database.switchPersonalizationUserState("acct-0123456789abcdef0123456789abcdef0123456789abcdef", false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER),
        )
        val localScope = PersonalizationScope(providerId, "legacy-v1")
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val accountScope = PersonalizationScope(providerId, accountNamespace)
        database.replaceRecommendationSnapshot(snapshot(accountScope, "local-snapshot"))
        database.enqueuePersonalizationInteraction(
            event(accountScope, "local-event", PersonalizationInteractionType.PLAYBACK_START),
        )
        val media = MediaEntry(
            id = "$providerId:movie:one",
            providerId = providerId,
            remoteId = "one",
            type = ContentType.MOVIE,
            name = "One",
            metadata = mapOf("openiptv:server_id" to "$providerId:movie:one"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        val localProgress = requireNotNull(
            database.updateHistory(media.id, 25_000L, 100_000L, false, playedAt = 5_000L, accountNamespace = accountNamespace),
        )
        assertTrue(database.toggleFavorite(media.id, personalizationNamespace = accountNamespace))

        seedHistoricalLegacyLedger(providerId, accountNamespace)
        val first = database.mergeLocalPersonalizationIntoAccount(providerId, accountNamespace)
        val firstProgress = database.queueCurrentProgressForAccount(providerId, accountNamespace)
        val firstFavorites = database.queueCurrentFavoritesForAccount(
            providerId,
            accountNamespace,
            installationId = "installation-one",
            sessionId = "session-one",
            observedAt = 6_000L,
        )
        val second = database.mergeLocalPersonalizationIntoAccount(providerId, accountNamespace)
        val secondProgress = database.queueCurrentProgressForAccount(providerId, accountNamespace)
        val secondFavorites = database.queueCurrentFavoritesForAccount(
            providerId,
            accountNamespace,
            installationId = "installation-one",
            sessionId = "session-one",
            observedAt = 6_000L,
        )

        assertTrue(first.snapshotCopied)
        assertEquals(1, first.interactionsQueued)
        assertEquals(1, firstProgress)
        assertEquals(1, firstFavorites)
        assertFalse(second.snapshotCopied)
        assertEquals(0, second.interactionsQueued)
        assertEquals(0, secondProgress)
        assertEquals(0, secondFavorites)
        assertThrows(IllegalStateException::class.java) { database.lastCompleteRecommendationSnapshot(localScope) }
        assertEquals(accountScope, database.lastCompleteRecommendationSnapshot(accountScope)?.snapshot?.scope)
        assertEquals(1L, historicalRowCount("personalization_interaction_outbox", "profile_id", providerId))
        assertEquals(1, database.pendingPersonalizationInteractions(accountScope).size)
        assertEquals(1L, historicalRowCount("progress_outbox", "account_namespace", providerId))
        val adoptedProgress = database.pendingProgressMutations(providerId, accountNamespace).single()
        assertEquals(localProgress.progress.eventId, adoptedProgress.progress.eventId)
        assertEquals(1, database.pendingAccountFavoriteMutations(accountScope).size)
        database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = true)
        assertEquals(
            0,
            database.mergeRemoteAccountFavorites(providerId, accountNamespace, emptySet(), complete = true,
                expectedConfigurationRevision = requireNotNull(database.provider(providerId)).configurationRevision),
        )
        assertTrue(requireNotNull(database.mediaById(media.id)).favorite)
        assertTrue(
            database.acknowledgeAccountFavoriteMutation(
                database.pendingAccountFavoriteMutations(accountScope).single(),
            ),
        )
        assertEquals(
            1,
            database.mergeRemoteAccountFavorites(providerId, accountNamespace, emptySet(), complete = true,
                expectedConfigurationRevision = requireNotNull(database.provider(providerId)).configurationRevision),
        )
        assertFalse(requireNotNull(database.mediaById(media.id)).favorite)
        assertTrue(database.claimProgressSyncSchedule(providerId, accountNamespace))
        assertEquals(
            listOf(ProgressSyncKey(providerId, accountNamespace)),
            database.recoverProgressSyncSchedules().filter { it.accountNamespace == accountNamespace },
        )
        assertNotEquals(
            "local-event",
            database.pendingPersonalizationInteractions(accountScope).single().event.eventId,
        )
    }

    @Test
    fun favoritesFromSupersededProviderCannotChangeRehydratedCatalog() {
        val account = "acct-" + "a".repeat(48)
        database.switchPersonalizationUserState(account, false)
        val providerId = database.saveProvider(ProviderProfile(
            name = "Original source", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://old.example.invalid",
        ))
        val original = requireNotNull(database.provider(providerId))
        val oldFavorite = MediaEntry(
            id = "$providerId:movie:one", providerId = providerId, remoteId = "one",
            type = ContentType.MOVIE, name = "Original movie",
            metadata = mapOf("openiptv:server_id" to "700:movie:one"),
        )
        // The old response has admitted its metadata, but has not merged its favorite flags.
        database.upsertMediaSnapshots(listOf(oldFavorite), original.configurationRevision, account)
        val replacement = database.saveProviderWithSecretMutation(
            original.copy(serverUrl = "https://new.example.invalid"), "test-ciphertext",
            invalidateCatalog = true, ownerNamespace = account,
        )
        val reusedId = oldFavorite.copy(name = "Replacement movie")
        val newFavorite = oldFavorite.copy(
            id = "$providerId:movie:two", remoteId = "two", name = "New favorite", favorite = true,
            metadata = mapOf("openiptv:server_id" to "700:movie:two"),
        )
        database.upsertMediaSnapshots(listOf(reusedId, newFavorite), replacement.configurationRevision, account)

        assertThrows(ProviderSyncSupersededException::class.java) {
            database.mergeRemoteAccountFavorites(
                providerId, account, setOf("700:movie:one"), complete = true,
                expectedConfigurationRevision = original.configurationRevision,
            )
        }
        // Check both unwanted additions and removals, including the durable user-state overlay.
        database.close()
        database = IptvDatabase(context)
        val retained = database.withStoredUserState(listOf(
            requireNotNull(database.mediaById(reusedId.id)), requireNotNull(database.mediaById(newFavorite.id)),
        ))
        assertFalse(retained[0].favorite)
        assertTrue(retained[1].favorite)
        assertEquals(2, database.mergeRemoteAccountFavorites(
            providerId, account, setOf("700:movie:one"), complete = true,
            expectedConfigurationRevision = replacement.configurationRevision,
        ))
        assertTrue(requireNotNull(database.mediaById(reusedId.id)).favorite)
        assertFalse(requireNotNull(database.mediaById(newFavorite.id)).favorite)
    }

    @Test
    fun inferredContinuationAbsenceNeverBecomesAnAccountDeleteDuringAdoption() {
        database.switchPersonalizationUserState("acct-0123456789abcdef0123456789abcdef0123456789abcdef", false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER),
        )
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val media = MediaEntry(
            id = "$providerId:movie:inferred-absence",
            providerId = providerId,
            remoteId = "inferred-absence",
            type = ContentType.MOVIE,
            name = "Inferred absence",
            metadata = mapOf("openiptv:server_id" to "$providerId:movie:inferred-absence"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        database.updateHistory(media.id, 25_000L, 100_000L, false, playedAt = 5_000L, accountNamespace = accountNamespace)
        assertTrue(
            database.acknowledgeProgressMutation(database.pendingProgressMutations(providerId, accountNamespace).single()),
        )

        database.reconcileRemoteContinuationSnapshot(
            providerId = providerId,
            presentRootIds = emptySet(),
            generatedAt = 6_000L,
            snapshotComplete = true,
            accountNamespace = accountNamespace,
        )
        assertTrue(database.localPersonalizedFeed(true, 30).sections.isEmpty())

        seedHistoricalLegacyLedger(providerId, accountNamespace)
        database.mergeLocalPersonalizationIntoAccount(providerId, accountNamespace)
        assertEquals(0, database.queueCurrentProgressForAccount(providerId, accountNamespace))
        assertTrue(database.pendingProgressMutations(providerId, accountNamespace).isEmpty())
    }

    @Test
    fun subtitlePreferenceOutboxSupportsEpisodesAndSeriesAndProtectsRacingReplacement() {
        database.switchPersonalizationUserState("acct-0123456789abcdef0123456789abcdef0123456789abcdef", false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER),
        )
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val media = MediaEntry(
            id = "$providerId:episode:episode-7",
            providerId = providerId,
            remoteId = "episode-7",
            type = ContentType.EPISODE,
            name = "Episode 7",
            metadata = mapOf("openiptv:server_id" to "1:episode:episode-7"),
        )
        val series = MediaEntry(
            id = "$providerId:series:the-wire",
            providerId = providerId,
            remoteId = "the-wire",
            type = ContentType.SERIES,
            name = "The Wire",
            metadata = mapOf("openiptv:server_id" to "1:series:the-wire"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media, series))
        val first = SubtitlePreference(
            namespace = accountNamespace,
            mediaId = media.id,
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = SubtitleTrackDescriptor(trackId = "old-en", language = "en"),
            changedAt = 1_000L,
            eventId = "subtitle-old",
        )
        val second = first.copy(
            track = SubtitleTrackDescriptor(trackId = "new-ar", language = "ar"),
            changedAt = 2_000L,
            eventId = "subtitle-new",
        )

        val scope = requireNotNull(database.queueSubtitlePreference(first, createdAt = 1_000L))
        val stalePending = database.pendingSubtitlePreferences(scope).single()
        database.queueSubtitlePreference(second, createdAt = 2_000L)

        assertFalse(database.acknowledgeSubtitlePreference(stalePending))
        val pending = database.pendingSubtitlePreferences(scope).single()
        assertEquals("subtitle-new", pending.preference.eventId)
        assertEquals("new-ar", pending.preference.track?.trackId)
        assertEquals("1:episode:episode-7", pending.serverMediaId)
        assertTrue(database.acknowledgeSubtitlePreference(pending))
        assertTrue(database.pendingSubtitlePreferences(scope).isEmpty())

        val seriesPreference = first.copy(
            mediaId = series.id,
            track = SubtitleTrackDescriptor(language = "en"),
            changedAt = 3_000L,
            eventId = "subtitle-series-en",
        )
        assertEquals(scope, database.queueSubtitlePreference(seriesPreference, createdAt = 3_000L))
        val pendingSeries = database.pendingSubtitlePreferences(scope).single()
        assertEquals(series.id, pendingSeries.localMediaId)
        assertEquals("1:series:the-wire", pendingSeries.serverMediaId)
        assertEquals(
            mapOf("1:series:the-wire" to series.id),
            database.localSubtitlePreferenceMediaIds(providerId, setOf("1:series:the-wire")),
        )
        assertTrue(database.acknowledgeSubtitlePreference(pendingSeries))
    }

    @Test
    fun unavailableSubtitleEndpointKeepsOutboxButSuppressesRecoveryUntilCooldownOrReconfiguration() {
        database.switchPersonalizationUserState("acct-0123456789abcdef0123456789abcdef0123456789abcdef", false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER),
        )
        val provider = requireNotNull(database.provider(providerId))
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val media = MediaEntry(
            id = "$providerId:movie:subtitle-cooldown",
            providerId = providerId,
            remoteId = "subtitle-cooldown",
            type = ContentType.MOVIE,
            name = "Subtitle cooldown",
            metadata = mapOf("openiptv:server_id" to "1:movie:subtitle-cooldown"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        val scope = requireNotNull(
            database.queueSubtitlePreference(
                SubtitlePreference(
                    namespace = accountNamespace,
                    mediaId = media.id,
                    kind = SubtitlePreferenceKind.OFF,
                    changedAt = 1_000L,
                    eventId = "subtitle-off",
                ),
            ),
        )

        database.deferSubtitlePreferenceSync(
            scope = scope,
            configurationRevision = provider.configurationRevision,
            unavailableUntil = 20_000L,
        )

        assertTrue(database.subtitlePreferenceSyncDeferred(scope, provider.configurationRevision, now = 10_000L))
        assertTrue(database.recoverPersonalizationSyncSchedules(now = 10_000L).isEmpty())
        assertTrue(database.claimPersonalizationSyncSchedule(scope, scheduledAt = 10_001L))
        assertFalse(database.completePersonalizationSyncSchedule(scope, scheduledAt = 10_002L))
        assertEquals(1, database.pendingSubtitlePreferences(scope).size)
        assertEquals(listOf(PersonalizationSyncKey(scope)), database.recoverPersonalizationSyncSchedules(now = 20_000L))

        val updated = requireNotNull(database.provider(providerId)).copy(name = "Server updated")
        database.saveProvider(updated)
        val updatedRevision = requireNotNull(database.provider(providerId)).configurationRevision
        assertFalse(database.subtitlePreferenceSyncDeferred(scope, updatedRevision, now = 10_000L))
    }

    @Test
    fun materializedFavoritesProgressAndCacheSelectionAreIsolatedAcrossTwoAccountsAndSignOut() {
        val guest = "legacy-v1"
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        fun create(owner: String, position: Long, favorite: Boolean, revision: String): MediaEntry {
            database.switchPersonalizationUserState(owner, false)
            val provider = database.saveProvider(ProviderProfile(name = revision, type = ProviderType.CATALOG_SERVER))
            val media = MediaEntry(id = "$provider:movie:one", providerId = provider, remoteId = "one",
                type = ContentType.MOVIE, name = revision, metadata = mapOf("openiptv:server_id" to "1:movie:one"))
            database.replaceCatalog(provider, emptyList(), listOf(media))
            if (favorite) assertTrue(database.toggleFavorite(media.id, personalizationNamespace = owner))
            database.updateHistory(media.id, position, 100_000L, false, playedAt = position, accountNamespace = owner)
            database.replaceRecommendationSnapshot(snapshot(PersonalizationScope(provider, owner), revision))
            return media
        }
        val guestMedia = create(guest, 10_000L, true, "guest-snapshot")
        val a = create(accountA, 40_000L, false, "a-snapshot")
        val b = create(accountB, 70_000L, true, "b-snapshot")
        for ((owner, selected) in listOf(accountA to a, accountB to b, guest to guestMedia)) {
            database.switchPersonalizationUserState(owner, false)
            val visible = requireNotNull(database.mediaById(selected.id))
            assertEquals(selected.name, database.activeLastCompleteRecommendationSnapshot(selected.providerId)?.snapshot?.snapshotId)
            assertEquals(if (owner == accountA) 40_000L else if (owner == accountB) 70_000L else 10_000L, visible.resumePositionMs)
            assertEquals(owner != accountA, visible.favorite)
            for (foreign in listOf(guestMedia, a, b).filter { it.id != selected.id }) {
                assertNull(database.mediaById(foreign.id))
                assertThrows(IllegalStateException::class.java) {
                    database.lastCompleteRecommendationSnapshot(PersonalizationScope(foreign.providerId, owner))
                }
            }
        }
    }

    @Test
    fun confirmedLegacyMigrationKeepsLocalStateAndMergesFavoriteWatchedAndNewestValidProgress() {
        database.switchPersonalizationUserState("acct-dddddddddddddddddddddddddddddddddddddddddddddddd", false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER),
        )
        val watched = MediaEntry(
            id = "$providerId:movie:watched",
            providerId = providerId,
            remoteId = "watched",
            type = ContentType.MOVIE,
            name = "Watched",
            metadata = mapOf("openiptv:server_id" to "watched"),
        )
        val progress = watched.copy(
            id = "$providerId:movie:progress",
            remoteId = "progress",
            name = "Progress",
            metadata = mapOf("openiptv:server_id" to "progress"),
        )
        val account = "acct-dddddddddddddddddddddddddddddddddddddddddddddddd"
        database.replaceCatalog(providerId, emptyList(), listOf(watched, progress))
        assertTrue(database.toggleFavorite(watched.id, personalizationNamespace = account))
        database.updateHistory(watched.id, 100_000L, 100_000L, true, playedAt = 1_500L, accountNamespace = account)
        database.updateHistory(progress.id, 80_000L, 100_000L, false, playedAt = 4_000L, accountNamespace = account)
        seedHistoricalLegacyLedger(providerId, account)
        // Simulate a corrupt/future v12 row. It must not beat an older valid account record.
        database.writableDatabase.execSQL(
            "UPDATE personalization_user_state SET resume_position_ms=-1," +
                "progress_position_ms=-1,progress_updated_at=999999999,last_played_at=999999999 " +
                "WHERE account_namespace='legacy-v1' AND media_id=?",
            arrayOf(progress.id),
        )
        val preview = database.localPersonalizationMigrationCounts(providerId)
        assertEquals(1, preview.favorites)
        assertEquals(0, preview.progress)
        assertEquals(1, preview.watched)

        database.switchPersonalizationUserState("legacy-v1", false)
        database.switchPersonalizationUserState(account, seedFromLegacyIfNew = false, switchedAt = 2_000L)
        assertFalse(requireNotNull(database.mediaById(watched.id)).favorite)
        assertNull(database.watchProgress(watched.id))
        database.updateHistory(
            progress.id,
            30_000L,
            100_000L,
            false,
            playedAt = 3_000L,
            accountNamespace = account,
        )

        database.mergeLegacyPersonalizationUserStateIntoAccount(providerId, account, mergedAt = 5_000L)

        assertTrue(requireNotNull(database.mediaById(watched.id)).favorite)
        assertTrue(requireNotNull(database.watchProgress(watched.id)).completed)
        val mergedProgress = requireNotNull(database.watchProgress(progress.id))
        assertEquals(30_000L, mergedProgress.positionMs)
        assertEquals(3_000L, mergedProgress.playedAt)

        database.switchPersonalizationUserState("legacy-v1", seedFromLegacyIfNew = false, switchedAt = 6_000L)
        assertNull(database.mediaById(watched.id))
        // The retained legacy row is intentionally not rewritten by the account merge.
        database.readableDatabase.rawQuery(
            "SELECT progress_updated_at FROM personalization_user_state " +
                "WHERE account_namespace='legacy-v1' AND media_id=?",
            arrayOf(progress.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(999999999L, cursor.getLong(0))
        }
    }

    @Test
    fun progressFailureRetentionIsCappedPerAccountNamespace() {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        database.switchPersonalizationUserState(accountA, false)
        val providerA = database.saveProvider(ProviderProfile(name = "A", type = ProviderType.CATALOG_SERVER))
        database.switchPersonalizationUserState(accountB, false)
        val providerB = database.saveProvider(ProviderProfile(name = "B", type = ProviderType.CATALOG_SERVER))
        fun mutation(namespace: String, index: Int): PendingProgressMutation {
            val providerId = if (namespace == accountA) providerA else providerB
            return PendingProgressMutation(
            id = index.toLong() + 1L,
            providerId = providerId,
            mediaId = "$providerId:movie:$namespace-$index",
            serverMediaId = "$namespace-$index",
            operation = ProgressOutboxOperation.PUT,
            progress = WatchProgress(
                mediaId = "$providerId:movie:$namespace-$index",
                positionMs = 1_000L,
                durationMs = 10_000L,
                completed = false,
                playedAt = index.toLong() + 1L,
                eventId = "$namespace-event-$index",
            ),
            attemptCount = 0,
            accountNamespace = namespace,
        )
        }
        assertTrue(database.quarantineProgressMutation(mutation(accountB, 0), 422, failedAt = 1L))
        repeat(101) { index ->
            assertTrue(
                database.quarantineProgressMutation(
                    mutation(accountA, index),
                    422,
                    failedAt = index.toLong() + 2L,
                ),
            )
        }

        database.readableDatabase.rawQuery(
            "SELECT account_namespace,COUNT(*) FROM progress_sync_failures " +
                "GROUP BY account_namespace ORDER BY account_namespace",
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(accountA, cursor.getString(0))
            assertEquals(100, cursor.getInt(1))
            assertTrue(cursor.moveToNext())
            assertEquals(accountB, cursor.getString(0))
            assertEquals(1, cursor.getInt(1))
            assertFalse(cursor.moveToNext())
        }
    }

    @Test
    fun recommendationAttributionLookupUsesOnlyTheCompleteCachedSnapshot() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, DEFAULT_PERSONALIZATION_PROFILE_ID)
        val playableId = "$providerId:movie:one"
        database.replaceRecommendationSnapshot(
            CachedRecommendationSnapshot(
                scope = scope,
                snapshotId = "snapshot-one",
                feedRevision = "feed-one",
                algorithmVersion = "content-v1",
                generatedAt = 1_000L,
                expiresAt = 10_000L,
                sections = listOf(
                    CachedRecommendationSection(
                        sectionId = "your-genres",
                        title = "Your genres",
                        items = listOf(
                            CachedRecommendationItem(
                                itemId = "item-one",
                                deliveryId = "delivery-one",
                                canonicalWorkId = "work-one",
                                offerId = "offer-one",
                                playableMediaId = playableId,
                                rank = 4,
                                reasonCode = RecommendationReasonCode.BECAUSE_GENRE,
                            ),
                        ),
                    ),
                ),
            ),
            storedAt = 1_100L,
        )

        assertEquals(
            RecommendationAttribution(
                scope = scope,
                itemId = "item-one",
                deliveryId = "delivery-one",
                canonicalWorkId = "work-one",
                offerId = "offer-one",
                playableMediaId = playableId,
                snapshotId = "snapshot-one",
                feedRevision = "feed-one",
                algorithmVersion = "content-v1",
                sectionId = "your-genres",
                rowIndex = 0,
                rank = 4,
            ),
            database.recommendationAttributionForMedia(scope, playableId),
        )
        assertNull(database.recommendationAttributionForMedia(scope, "$providerId:movie:other"))
    }

    @Test
    fun recomposedAndRetriedPlaybackSignalKeepsOneDurableOutboxEvent() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, DEFAULT_PERSONALIZATION_PROFILE_ID)
        val origin = RecommendationPlaybackOrigin(
            providerId = providerId,
            profileId = scope.profileId,
            itemId = "item-one",
            localMediaId = "$providerId:movie:one",
            canonicalWorkId = "work-one",
            playableMediaId = "movie:one",
            offerId = "offer-one",
            deliveryId = "delivery-one",
            snapshotId = "snapshot-one",
            feedRevision = "feed-one",
            algorithmVersion = "content-v1",
            sectionId = "your-genres",
            rowIndex = 1,
            rank = 2,
        )
        val event = recommendationPlaybackEvent(
            installationId = "installation-one",
            sessionId = "session-one",
            origin = origin,
            attemptKey = "attempt-one",
            attemptStartedAt = 1_000_000L,
            signal = RecommendationPlaybackSignal.QualifiedPlay(30_000L),
        )

        assertEquals(InteractionEnqueueResult.INSERTED, database.enqueuePersonalizationInteraction(event, 1_030_000L))
        assertEquals(InteractionEnqueueResult.ALREADY_PRESENT, database.enqueuePersonalizationInteraction(event, 1_040_000L))
        assertEquals(listOf(event), database.pendingPersonalizationInteractions(scope).map { it.event })
    }

    @Test
    fun mediaOnlySearchSelectionSurvivesTheDurableOutboxBoundary() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, DEFAULT_PERSONALIZATION_PROFILE_ID)
        val selection = event(
            scope = scope,
            eventId = "search-media-only",
            type = PersonalizationInteractionType.SEARCH_SELECTION,
        ).copy(
            canonicalWorkId = "",
            playableMediaId = "movie:ordinary-search-result",
            deliveryId = null,
            snapshotId = null,
            feedRevision = null,
            algorithmVersion = null,
            sectionId = null,
            rank = null,
            context = emptyMap(),
        )

        assertEquals(
            InteractionEnqueueResult.INSERTED,
            database.enqueuePersonalizationInteraction(selection, 1_100L),
        )
        assertEquals(selection, database.pendingPersonalizationInteractions(scope).single().event)
    }

    @Test
    fun semanticShelvesMayProjectOneWorkAndRetainCursorAndAttributionAfterReopen() {
        database.switchPersonalizationUserState("acct-0123456789abcdef0123456789abcdef0123456789abcdef", false)
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, "acct-0123456789abcdef0123456789abcdef0123456789abcdef")
        val cached = snapshot(scope, "snapshot-semantic").copy(
            sections = (0 until 45).map { row ->
                CachedRecommendationSection(
                    sectionId = "semantic-$row",
                    title = "Shelf $row",
                    items = listOf(item("same", 0).copy(sourceSectionId = "recommended_for_you", sourceRowIndex = 3)),
                    nextCursor = "cursor-$row",
                    semantic = FeedSectionSemantic("GENRE", "Drama-$row", ContentType.MOVIE),
                )
            },
        )
        database.replaceRecommendationSnapshot(cached, storedAt = 1_100L)
        database.close()
        database = IptvDatabase(context)
        assertEquals(cached, database.lastCompleteRecommendationSnapshot(scope, now = 1_500L)?.snapshot)
        assertThrows(IllegalStateException::class.java) {
            database.lastCompleteRecommendationSnapshot(PersonalizationScope(providerId, "default"))
        }
        database.readableDatabase.rawQuery("PRAGMA index_info(recommendation_items_work)", null).use { cursor ->
            val columns = buildList { while (cursor.moveToNext()) add(cursor.getString(2)) }
            assertEquals(listOf("provider_id", "profile_id", "section_id", "canonical_work_id"), columns)
        }
    }

    @Test
    fun refreshStampIsDurableScopedAndCascadesWithProvider() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val a = PersonalizationScope(providerId, "profile-a")
        val b = PersonalizationScope(providerId, "profile-b")
        val stamp = RecommendationRefreshState("query", "snapshot", 1_000L, 1_000L, 0L)
        database.replaceRecommendationRefreshState(a, stamp)
        database.replaceRecommendationRefreshState(b, stamp.copy(snapshotId = "other"))
        database.close()
        database = IptvDatabase(context)
        assertEquals(stamp, database.recommendationRefreshState(a))
        assertEquals("other", database.recommendationRefreshState(b)?.snapshotId)
        database.deleteProvider(providerId)
        assertNull(database.recommendationRefreshState(a))
        assertEquals(0L, tableCount("recommendation_refresh_state"))
    }

    @Test
    fun failedSnapshotReplacementKeepsLastCompleteSnapshot() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, "default")
        val original = snapshot(scope, "snapshot-good")
        database.replaceRecommendationSnapshot(original, storedAt = 1_100L)
        database.writableDatabase.execSQL(
            "CREATE TEMP TRIGGER reject_incomplete_snapshot BEFORE INSERT ON recommendation_items " +
            "WHEN NEW.item_id='item-explode' BEGIN SELECT RAISE(ABORT,'injected snapshot failure'); END",
        )
        val broken = snapshot(scope, "snapshot-broken").copy(
            sections = listOf(
                CachedRecommendationSection(
                    sectionId = "new-for-you",
                    title = "New for you",
                    items = listOf(item("explode", rank = 0)),
                ),
            ),
        )

        try {
            assertThrows(SQLiteException::class.java) {
                database.replaceRecommendationSnapshot(broken, storedAt = 1_200L)
            }
        } finally {
            database.writableDatabase.execSQL("DROP TRIGGER IF EXISTS reject_incomplete_snapshot")
        }

        assertEquals(original, database.lastCompleteRecommendationSnapshot(scope, now = 1_500L)?.snapshot)
        database.close()
        database = IptvDatabase(context)
        assertEquals(original, database.lastCompleteRecommendationSnapshot(scope, now = 1_500L)?.snapshot)

        val duplicateCanonical = snapshot(scope, "snapshot-duplicate-canonical").let { candidate ->
            val firstItem = candidate.sections.first().items.first()
            candidate.copy(
                sections = candidate.sections.mapIndexed { index, section ->
                    if (index != 0) section else section.copy(
                        items = section.items.mapIndexed { itemIndex, item ->
                            if (itemIndex == 1) item.copy(canonicalWorkId = firstItem.canonicalWorkId) else item
                        },
                    )
                },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            database.replaceRecommendationSnapshot(duplicateCanonical, storedAt = 1_600L)
        }
        val duplicateItem = snapshot(scope, "snapshot-duplicate-item").let { candidate ->
            val firstItem = candidate.sections.first().items.first()
            candidate.copy(
                sections = candidate.sections.mapIndexed { index, section ->
                    if (index != 0) section else section.copy(
                        items = section.items.mapIndexed { itemIndex, item ->
                            if (itemIndex == 1) item.copy(itemId = firstItem.itemId) else item
                        },
                    )
                },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            database.replaceRecommendationSnapshot(duplicateItem, storedAt = 1_600L)
        }
        val sharedDelivery = snapshot(scope, "snapshot-shared-delivery").let { candidate ->
            val firstItem = candidate.sections.first().items.first()
            candidate.copy(
                sections = candidate.sections.mapIndexed { index, section ->
                    if (index == 0) section else section.copy(
                        items = section.items.mapIndexed { itemIndex, item ->
                            if (itemIndex == 0) item.copy(deliveryId = firstItem.deliveryId) else item
                        },
                    )
                },
            )
        }
        database.replaceRecommendationSnapshot(sharedDelivery, storedAt = 1_600L)
        assertEquals(sharedDelivery, database.lastCompleteRecommendationSnapshot(scope, now = 1_700L)?.snapshot)
        database.close()
        database = IptvDatabase(context)
        assertEquals(sharedDelivery, database.lastCompleteRecommendationSnapshot(scope, now = 1_700L)?.snapshot)
    }

    @Test
    fun providerDeletionCascadesEveryPersonalizationRecord() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, "profile-a")
        database.replaceRecommendationSnapshot(snapshot(scope, "snapshot-a"), storedAt = 1_100L)
        val feedback = feedback(scope, eventId = "hide-1", type = PersonalizationInteractionType.NOT_INTERESTED)
        database.recordRecommendationFeedback(feedback, createdAt = 1_200L)
        assertTrue(database.claimPersonalizationSyncSchedule(scope, scheduledAt = 1_300L))

        database.deleteProvider(providerId)

        PERSONALIZATION_TABLES.forEach { table -> assertEquals("Rows remain in $table", 0L, tableCount(table)) }
        database.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
            assertFalse(cursor.moveToFirst())
        }
    }

    @Test
    fun interactionEventIdIsDurablyIdempotentAndRejectsHashConflictAndUnsafePayloads() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, "profile-a")
        val event = event(scope, eventId = "event-1", type = PersonalizationInteractionType.DETAILS_OPEN)

        assertEquals(InteractionEnqueueResult.INSERTED, database.enqueuePersonalizationInteraction(event, 1_100L))
        assertEquals(InteractionEnqueueResult.ALREADY_PRESENT, database.enqueuePersonalizationInteraction(event, 1_200L))
        assertEquals(listOf(event), database.pendingPersonalizationInteractions(scope).map { it.event })
        assertThrows(PersonalizationEventConflictException::class.java) {
            database.enqueuePersonalizationInteraction(
                event.copy(type = PersonalizationInteractionType.PLAYBACK_START),
                1_300L,
            )
        }
        assertEquals(event, database.pendingPersonalizationInteractions(scope).single().event)

        assertEquals(listOf(PersonalizationSyncKey(scope)), database.recoverPersonalizationSyncSchedules())
        assertTrue(database.claimPersonalizationSyncSchedule(scope, scheduledAt = 1_400L))
        assertFalse(database.claimPersonalizationSyncSchedule(scope, scheduledAt = 1_401L))
        val pending = database.pendingPersonalizationInteractions(scope).single()
        database.recordPersonalizationInteractionAttempt(pending, attemptedAt = 1_500L)
        assertEquals(1, database.pendingPersonalizationInteractions(scope).single().attemptCount)
        assertTrue(database.acknowledgePersonalizationInteraction(pending, acknowledgedAt = 1_600L))
        assertFalse(database.acknowledgePersonalizationInteraction(pending, acknowledgedAt = 1_601L))
        assertFalse(database.completePersonalizationSyncSchedule(scope, scheduledAt = 1_700L))
        assertTrue(database.pendingPersonalizationInteractions(scope).isEmpty())

        database.close()
        database = IptvDatabase(context)
        assertEquals(InteractionEnqueueResult.ALREADY_PRESENT, database.enqueuePersonalizationInteraction(event, 1_800L))
        assertTrue(database.pendingPersonalizationInteractions(scope).isEmpty())

        // Idempotency is scoped to the profile; independent accounts may reuse an event ID.
        val otherProfileEvent = event.copy(scope = scope.copy(profileId = "profile-b"))
        assertEquals(
            InteractionEnqueueResult.INSERTED,
            database.enqueuePersonalizationInteraction(otherProfileEvent, 1_900L),
        )
        assertEquals(otherProfileEvent, database.pendingPersonalizationInteractions(otherProfileEvent.scope).single().event)
        assertTrue(database.pendingPersonalizationInteractions(scope).isEmpty())

        assertThrows(IllegalArgumentException::class.java) {
            database.enqueuePersonalizationInteraction(
                event(scope, "unsafe-key", PersonalizationInteractionType.PLAYBACK_FAILURE)
                    .copy(context = mapOf("stream_url" to "redacted")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            database.enqueuePersonalizationInteraction(
                event(scope, "unsafe-value", PersonalizationInteractionType.PLAYBACK_FAILURE)
                    .copy(context = mapOf("phase" to "https://stream.invalid/private")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            database.enqueuePersonalizationInteraction(
                event(scope, "unsafe-assignment", PersonalizationInteractionType.PLAYBACK_FAILURE)
                    .copy(context = mapOf("detail" to "token=private")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            database.recordRecommendationFeedback(
                feedback(scope, "orphan-undo", PersonalizationInteractionType.UNDO_FEEDBACK)
                    .copy(undoesEventId = "missing-hide"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            database.replaceRecommendationSnapshot(
                snapshot(scope, "unsafe-snapshot").copy(
                    sections = listOf(
                        CachedRecommendationSection(
                            "unsafe",
                            "Unsafe",
                            listOf(item("unsafe", 0).copy(playableMediaId = "https://stream.invalid/private")),
                        ),
                    ),
                ),
            )
        }
    }

    @Test
    fun notInterestedThenUndoSurvivesRestartWithoutTouchingProgress() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId, "profile-a")
        val media = MediaEntry(
            id = "$providerId:movie:one",
            providerId = providerId,
            remoteId = "one",
            type = ContentType.MOVIE,
            name = "Movie One",
            durationMs = 100_000L,
            metadata = mapOf("openiptv:server_id" to "server:movie:one"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        database.updateHistory(media.id, 31_000L, 100_000L, false, playedAt = 900L)
        val progressBefore = database.watchProgress(media.id)
        val resumeBefore = database.mediaById(media.id)?.resumePositionMs
        val progressOutboxBefore = database.pendingProgressMutations(providerId)
        val hide = feedback(scope, "hide-1", PersonalizationInteractionType.NOT_INTERESTED)

        assertEquals(InteractionEnqueueResult.INSERTED, database.recordRecommendationFeedback(hide, createdAt = 1_100L))
        database.close()
        database = IptvDatabase(context)
        assertNotNull(database.recommendationSuppression(scope, CANONICAL_WORK_ID))
        assertEquals(progressBefore, database.watchProgress(media.id))
        assertEquals(resumeBefore, database.mediaById(media.id)?.resumePositionMs)
        assertEquals(progressOutboxBefore, database.pendingProgressMutations(providerId))

        val undo = feedback(scope, "undo-1", PersonalizationInteractionType.UNDO_FEEDBACK, occurredAt = 1_200L)
            .copy(undoesEventId = "hide-1")
        assertEquals(InteractionEnqueueResult.INSERTED, database.recordRecommendationFeedback(undo, createdAt = 1_200L))
        database.close()
        database = IptvDatabase(context)

        assertNull(database.recommendationSuppression(scope, CANONICAL_WORK_ID))
        assertEquals(
            listOf(RecommendationFeedbackType.NOT_INTERESTED, RecommendationFeedbackType.UNDO_FEEDBACK),
            database.recommendationFeedbackHistory(scope, CANONICAL_WORK_ID).map { it.type },
        )
        assertEquals(listOf("hide-1", "undo-1"), database.pendingPersonalizationInteractions(scope).map { it.event.eventId })
        assertEquals(progressBefore, database.watchProgress(media.id))
        assertEquals(resumeBefore, database.mediaById(media.id)?.resumePositionMs)
        assertEquals(progressOutboxBefore, database.pendingProgressMutations(providerId))
    }

    @Test
    fun favoriteTransitionAtomicallyEnqueuesOneAttributedEventAndUnfavoriteEnqueuesNone() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val scope = PersonalizationScope(providerId)
        val media = MediaEntry(
            id = "$providerId:movie:favorite",
            providerId = providerId,
            remoteId = "favorite",
            type = ContentType.MOVIE,
            name = "Favorite Movie",
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        val favorite = event(
            scope = scope,
            eventId = "favorite-event",
            type = PersonalizationInteractionType.FAVORITE,
            occurredAt = 1_000L,
        )
        var eventBuilds = 0

        assertTrue(
            database.toggleFavorite(media.id, interactionCreatedAt = 1_000L) {
                eventBuilds++
                favorite
            },
        )
        assertEquals(1, eventBuilds)
        assertEquals(listOf(PersonalizationInteractionType.FAVORITE), database.pendingPersonalizationInteractions(scope).map { it.event.type })

        assertFalse(
            database.toggleFavorite(media.id, interactionCreatedAt = 1_100L) {
                eventBuilds++
                error("Unfavorite must not build or enqueue a positive event")
            },
        )
        assertEquals(1, eventBuilds)
        assertEquals(1, database.pendingPersonalizationInteractions(scope).size)

        assertTrue(
            database.toggleFavorite(media.id, interactionCreatedAt = 1_200L) {
                eventBuilds++
                favorite
            },
        )
        assertEquals(2, eventBuilds)
        assertEquals(1, database.pendingPersonalizationInteractions(scope).size)
    }

    @Test
    fun capturedQueuesFinishForTheirOwnerAndForgedScopesCannotReadOrAcknowledgeThem() {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        database.switchPersonalizationUserState(accountA, false)
        val providerA = database.saveProvider(ProviderProfile(name = "A", type = ProviderType.CATALOG_SERVER))
        val scopeA = PersonalizationScope(providerA, accountA)
        assertEquals(scopeA, database.activePersonalizationScope(providerA))
        val media = MediaEntry(id = "$providerA:movie:one", providerId = providerA, remoteId = "one",
            type = ContentType.MOVIE, name = "A private movie", metadata = mapOf("openiptv:server_id" to "1:movie:one"))
        database.replaceCatalog(providerA, emptyList(), listOf(media))
        database.replaceRecommendationSnapshot(snapshot(scopeA, "a-private-snapshot"))
        database.enqueuePersonalizationInteraction(event(scopeA, "same-event", PersonalizationInteractionType.PLAYBACK_START))
        val original = database.pendingPersonalizationInteractions(scopeA).single()
        val subtitle = SubtitlePreference(namespace = accountA, mediaId = media.id, kind = SubtitlePreferenceKind.OFF,
            changedAt = 1_000L, eventId = "a-subtitles")
        database.queueSubtitlePreference(subtitle)
        val originalSubtitle = database.pendingSubtitlePreferences(scopeA).single()

        database.switchPersonalizationUserState(accountB, false)
        val providerB = database.saveProvider(ProviderProfile(name = "B", type = ProviderType.CATALOG_SERVER))
        val scopeB = PersonalizationScope(providerB, accountB)
        val guessed = PersonalizationScope(providerA, accountB)
        assertThrows(IllegalStateException::class.java) { database.pendingPersonalizationInteractions(guessed) }
        assertThrows(IllegalStateException::class.java) { database.pendingAccountFavoriteMutations(guessed) }
        assertThrows(IllegalStateException::class.java) { database.pendingSubtitlePreferences(guessed) }
        assertThrows(IllegalStateException::class.java) { database.claimPersonalizationSyncSchedule(guessed) }
        assertThrows(IllegalStateException::class.java) { database.lastCompleteRecommendationSnapshot(scopeA) }
        assertThrows(IllegalStateException::class.java) { database.replaceRecommendationSnapshot(snapshot(guessed, "injected")) }
        assertNull(database.queueSubtitlePreference(subtitle.copy(namespace = accountB)))

        // A forged queue object has a valid B scope but A's database row id/hash/event id.
        val forged = original.copy(event = original.event.copy(scope = scopeB))
        database.recordPersonalizationInteractionAttempt(forged)
        assertFalse(database.acknowledgePersonalizationInteraction(forged))
        assertEquals(0, database.pendingPersonalizationInteractions(scopeA).single().attemptCount)
        database.recordPersonalizationInteractionAttempt(original)
        assertEquals(1, database.pendingPersonalizationInteractions(scopeA).single().attemptCount)
        assertTrue(database.acknowledgePersonalizationInteraction(original))
        assertTrue(database.recordSubtitlePreferenceAttempt(originalSubtitle))
        assertTrue(database.acknowledgeSubtitlePreference(originalSubtitle))
        assertTrue(database.pendingPersonalizationInteractions(scopeA).isEmpty())
        assertTrue(database.pendingSubtitlePreferences(scopeA).isEmpty())
        assertEquals(accountB, database.activePersonalizationUserStateNamespace())
        database.switchPersonalizationUserState(accountA, false)
        assertEquals("a-private-snapshot", database.lastCompleteRecommendationSnapshot(scopeA)?.snapshot?.snapshotId)
    }

    @Test
    fun accountOwnedManualSourceKeepsHiddenPreferencesInItsAccountNamespace() {
        val account = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        database.switchPersonalizationUserState(account, false)
        val provider = database.saveProvider(ProviderProfile(name = "Manual", type = ProviderType.M3U))
        val channel = MediaEntry(id = "$provider:live:one", providerId = provider, remoteId = "one",
            type = ContentType.LIVE, name = "Private channel")
        database.replaceCatalog(provider, emptyList(), listOf(channel))
        val preference = HiddenChannelPreference(PersonalizationScope(provider, account), channel.id, "", true, 1_000L, "hide")
        assertTrue(database.writeHiddenChannelPreference(preference, queueAccountSync = false))
        assertTrue(requireNotNull(database.hiddenChannelPreference(provider, channel.id, account)).hidden)
        assertThrows(IllegalStateException::class.java) { database.hiddenChannelPreference(provider, channel.id, "legacy-v1") }
        database.switchPersonalizationUserState("legacy-v1", false)
        assertNull(database.mediaById(channel.id))
        database.switchPersonalizationUserState(account, false)
        assertTrue(requireNotNull(database.mediaById(channel.id)).userHidden)
    }

    @Test
    fun installationIdentityIsStableOutsideAppSettingsAndSessionsRotate() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferenceName = "personalization-identity-test-${UUID.randomUUID()}"
        try {
            val first = PersonalizationIdentityStore(base, preferenceName)
            val installationId = first.installationId
            val firstSession = first.newSessionId()
            val second = PersonalizationIdentityStore(base, preferenceName)

            assertEquals(installationId, second.installationId)
            assertNotEquals(firstSession, second.newSessionId())
            assertEquals(UUID.fromString(installationId).toString(), installationId)
        } finally {
            base.getSharedPreferences(preferenceName, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun snapshot(scope: PersonalizationScope, snapshotId: String) = CachedRecommendationSnapshot(
        scope = scope,
        snapshotId = snapshotId,
        feedRevision = "feed-17",
        algorithmVersion = "content-v1",
        generatedAt = 1_000L,
        expiresAt = 2_000L,
        sections = listOf(
            CachedRecommendationSection(
                sectionId = "because-you-watched",
                title = "Because you watched",
                items = listOf(
                    item("first", rank = 0),
                    item("second", rank = 1).copy(
                        reasonCode = RecommendationReasonCode.BECAUSE_GENRE,
                        reasonParameters = mapOf("genre" to "Drama", "seed_title" to "Movie Zero"),
                    ),
                ),
            ),
            CachedRecommendationSection(
                sectionId = "explore",
                title = "Explore",
                items = listOf(item("third", rank = 0).copy(reasonCode = RecommendationReasonCode.EXPLORE)),
            ),
        ),
    )

    private fun item(id: String, rank: Int) = CachedRecommendationItem(
        itemId = "item-$id",
        deliveryId = "delivery-$id",
        canonicalWorkId = "work-$id",
        playableMediaId = "1:movie:$id",
        rank = rank,
        reasonCode = RecommendationReasonCode.BECAUSE_YOU_WATCHED,
        reasonParameters = mapOf("seed_work_id" to "work-seed"),
        allowedActions = linkedSetOf(
            RecommendationAction.PLAY,
            RecommendationAction.DETAILS,
            RecommendationAction.NOT_INTERESTED,
        ),
    )

    private fun event(
        scope: PersonalizationScope,
        eventId: String,
        type: PersonalizationInteractionType,
        occurredAt: Long = 1_000L,
    ) = PersonalizationInteractionEvent(
        scope = scope,
        eventId = eventId,
        installationId = "installation-1",
        sessionId = "session-1",
        canonicalWorkId = CANONICAL_WORK_ID,
        playableMediaId = "${scope.providerId}:movie:one",
        deliveryId = "delivery-one",
        snapshotId = "snapshot-a",
        feedRevision = "feed-17",
        algorithmVersion = "content-v1",
        sectionId = "because-you-watched",
        rank = 2,
        type = type,
        occurredAt = occurredAt,
        context = mapOf("playback_phase" to "ready"),
    )

    private fun feedback(
        scope: PersonalizationScope,
        eventId: String,
        type: PersonalizationInteractionType,
        occurredAt: Long = 1_000L,
    ) = RecommendationFeedback(event(scope, eventId, type, occurredAt))

    /** Builds an old, explicitly adopted source ledger without changing provider ownership. */
    private fun seedHistoricalLegacyLedger(providerId: Long, owner: String) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("PRAGMA defer_foreign_keys=ON")
            for (table in PERSONALIZATION_TABLES) {
                val columns = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                    buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
                }
                if ("profile_id" in columns) db.execSQL(
                    "UPDATE $table SET profile_id='legacy-v1' WHERE provider_id=? AND profile_id=?",
                    arrayOf<Any>(providerId, owner),
                )
            }
            for (table in listOf("personalization_user_state", "progress_outbox")) db.execSQL(
                "UPDATE $table SET account_namespace='legacy-v1' WHERE provider_id=? AND account_namespace=?",
                arrayOf<Any>(providerId, owner),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Catalog/user-state tables shared by released v9, v12 and v14 schemas. */
    private fun createLegacyCatalogAndUserState(legacy: SQLiteDatabase, version: Int) {
        // Keep the original schemas: v22 backfills their catalog identity and watch evidence.
        legacy.execSQL(
            """
            CREATE TABLE providers(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                configuration_revision INTEGER NOT NULL DEFAULT 0,
                name TEXT NOT NULL,
                type TEXT NOT NULL,
                server_url TEXT NOT NULL DEFAULT '',
                playlist_url TEXT NOT NULL DEFAULT '',
                epg_url TEXT NOT NULL DEFAULT '',
                user_agent TEXT NOT NULL DEFAULT '',
                mac_address TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1,
                sync_interval_hours INTEGER NOT NULL DEFAULT 6,
                last_sync_at INTEGER,
                last_sync_error TEXT,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        legacy.execSQL(
            """
            CREATE TABLE media(
                id TEXT PRIMARY KEY,
                provider_id INTEGER NOT NULL,
                remote_id TEXT NOT NULL,
                type TEXT NOT NULL,
                category_remote_id TEXT NOT NULL DEFAULT '',
                name TEXT NOT NULL,
                stream_url TEXT NOT NULL DEFAULT '',
                logo_url TEXT NOT NULL DEFAULT '',
                backdrop_url TEXT NOT NULL DEFAULT '',
                plot TEXT NOT NULL DEFAULT '',
                cast_names TEXT NOT NULL DEFAULT '',
                director TEXT NOT NULL DEFAULT '',
                genre TEXT NOT NULL DEFAULT '',
                release_date TEXT NOT NULL DEFAULT '',
                year INTEGER,
                rating REAL,
                duration_ms INTEGER,
                added_at INTEGER,
                container_extension TEXT NOT NULL DEFAULT '',
                epg_channel_id TEXT NOT NULL DEFAULT '',
                channel_number INTEGER,
                has_catchup INTEGER NOT NULL DEFAULT 0,
                catchup_source TEXT NOT NULL DEFAULT '',
                catchup_days INTEGER NOT NULL DEFAULT 0,
                headers_json TEXT NOT NULL DEFAULT '{}',
                metadata_json TEXT NOT NULL DEFAULT '{}',
                series_id TEXT NOT NULL DEFAULT '',
                series_remote_id TEXT NOT NULL DEFAULT '',
                season_number INTEGER,
                episode_number INTEGER,
                episode_available INTEGER NOT NULL DEFAULT 1,
                favorite INTEGER NOT NULL DEFAULT 0,
                hidden INTEGER NOT NULL DEFAULT 0,
                locked INTEGER NOT NULL DEFAULT 0,
                resume_position_ms INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                search_text TEXT NOT NULL DEFAULT '',
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        legacy.execSQL(
            """
            CREATE TABLE IF NOT EXISTS media_user_state(
                media_id TEXT PRIMARY KEY,
                provider_id INTEGER NOT NULL,
                favorite INTEGER NOT NULL DEFAULT 0,
                resume_position_ms INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                progress_position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                completed INTEGER NOT NULL DEFAULT 0,
                progress_updated_at INTEGER NOT NULL DEFAULT 0,
                progress_event_id TEXT NOT NULL DEFAULT '',
                feed_removed INTEGER NOT NULL DEFAULT 0,
                feed_reconciled_at INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        if (version >= 13) {
            legacy.execSQL(
                """
                CREATE TABLE IF NOT EXISTS personalization_user_state_namespaces(
                    account_namespace TEXT PRIMARY KEY,
                    initialized_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                """
                CREATE TABLE IF NOT EXISTS personalization_user_state_active(
                    slot INTEGER PRIMARY KEY CHECK(slot=1),
                    account_namespace TEXT NOT NULL
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                """
                CREATE TABLE IF NOT EXISTS personalization_user_state(
                    account_namespace TEXT NOT NULL,
                    media_id TEXT NOT NULL,
                    provider_id INTEGER NOT NULL,
                    favorite INTEGER NOT NULL DEFAULT 0,
                    resume_position_ms INTEGER NOT NULL DEFAULT 0,
                    last_played_at INTEGER,
                    progress_position_ms INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    completed INTEGER NOT NULL DEFAULT 0,
                    progress_updated_at INTEGER NOT NULL DEFAULT 0,
                    progress_event_id TEXT NOT NULL DEFAULT '',
                    feed_removed INTEGER NOT NULL DEFAULT 0,
                    feed_reconciled_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(account_namespace,media_id),
                    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            legacy.execSQL("INSERT INTO personalization_user_state_namespaces VALUES('legacy-v1',1)")
            legacy.execSQL("INSERT INTO personalization_user_state_active VALUES(1,'legacy-v1')")
        }
    }

    private fun historicalRowCount(table: String, namespaceColumn: String, providerId: Long): Long =
        database.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $table WHERE provider_id=? AND $namespaceColumn='legacy-v1'",
            arrayOf(providerId.toString()),
        ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }

    private fun tableExists(table: String): Boolean = database.readableDatabase.rawQuery(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
        arrayOf(table),
    ).use { it.moveToFirst() }

    private fun tableCount(table: String): Long = database.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM $table",
        null,
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "open-iptv-personalization-test-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getDatabasePath(name: String): File =
            File(root, name).also { it.parentFile?.mkdirs() }

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
        ): SQLiteDatabase = SQLiteDatabase.openDatabase(
            getDatabasePath(name).path,
            factory,
            SQLiteDatabase.CREATE_IF_NECESSARY,
        )

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openDatabase(
            getDatabasePath(name).path,
            factory,
            SQLiteDatabase.CREATE_IF_NECESSARY,
            errorHandler,
        )

        fun deleteAll() {
            root.deleteRecursively()
            root.mkdirs()
        }
    }

    private companion object {
        const val CANONICAL_WORK_ID = "work-one"
        val PERSONALIZATION_TABLES = listOf(
            "personalization_profiles",
            "personalization_profile_selection",
            "recommendation_snapshots",
            "recommendation_sections",
            "recommendation_items",
            "recommendation_feedback",
            "recommendation_suppressions",
            "personalization_interaction_outbox",
            "personalization_sync_schedule",
            "subtitle_preference_outbox",
            "subtitle_preference_sync_state",
        )
    }
}
