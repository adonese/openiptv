package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaTechnicalScope
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingPlaybackIntent
import dev.mohamed.openiptv.domain.RecordingStatus
import dev.mohamed.openiptv.domain.SEARCH_CATEGORY_NAMES_METADATA
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class IptvDatabaseSearchTest {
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
    fun accountProviderCatalogsAreIsolatedFromOtherAccountsAndGuest() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        val scopes = listOf("legacy-v1", accountA, accountB)
        val sources = scopes.mapIndexed { index, scope ->
            database.switchPersonalizationUserState(scope, seedFromLegacyIfNew = false)
            val providerId = database.saveProvider(ProviderProfile(name = "Provider $index", type = ProviderType.M3U))
            val entry = media(providerId, "channel", ContentType.LIVE, "Private channel $index")
            database.replaceCatalog(providerId,
                listOf(Category(providerId = providerId, remoteId = "news", name = "News $index", type = ContentType.LIVE)),
                listOf(entry))
            database.replacePrograms(providerId, listOf(program(providerId, "channel", "Guide $index", 10L, 100L)))
            database.toggleFavorite(entry.id, personalizationNamespace = scope)
            database.provider(providerId)!! to entry
        }
        scopes.forEachIndexed { selected, scope ->
            database.switchPersonalizationUserState(scope, seedFromLegacyIfNew = false)
            val (owned, entry) = sources[selected]
            assertEquals(listOf(owned.id), database.providers().map { it.id })
            assertEquals(scope, database.provider(owned.id)?.ownerNamespace)
            assertEquals(listOf(entry.id), database.queryMedia(ContentType.LIVE, LibraryFilter(), 100).map { it.id })
            assertEquals(listOf(entry.id), database.searchAll("Private", null).map { it.id })
            assertEquals(1L, database.stats()["live"])
            assertEquals(1L, database.stats()["programs"])
            assertEquals(1, database.categories(null, ContentType.LIVE).size)
            sources.filterIndexed { index, _ -> index != selected }.forEach { (other, foreign) ->
                assertNull(database.provider(other.id))
                assertNull(database.mediaById(foreign.id))
                assertTrue(database.mediaForProviderType(other.id, ContentType.LIVE).isEmpty())
                assertTrue(database.categories(other.id, ContentType.LIVE).isEmpty())
                assertTrue(database.programsForChannel(other.id, "channel", 0L, 200L).isEmpty())
                assertTrue(database.currentAndNextPrograms(other.id, listOf("channel"), 20L).isEmpty())
                assertThrows(IllegalStateException::class.java) { database.toggleFavorite(foreign.id, personalizationNamespace = scope) }
                assertThrows(IllegalStateException::class.java) { database.replaceCatalog(other.id, emptyList(), emptyList()) }
                assertThrows(IllegalStateException::class.java) { database.upsertMediaSnapshots(listOf(foreign)) }
                assertThrows(ProviderConfigurationChangedException::class.java) { database.saveProvider(other.copy(name = "Hijacked")) }
                database.deleteProvider(other.id)
            }
            assertTrue(database.mediaById(entry.id)!!.favorite)
        }
        scopes.forEachIndexed { index, scope ->
            database.switchPersonalizationUserState(scope, seedFromLegacyIfNew = false)
            assertEquals(sources[index].first.name, database.providers().single().name)
        }
    }

    @Test
    fun staleCatalogPublicationAndCollidingMediaIdsCannotCrossOwnership() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        database.switchPersonalizationUserState(accountA, false)
        val first = database.saveProvider(ProviderProfile(name = "A", type = ProviderType.M3U))
        val firstMedia = media(first, "one", ContentType.MOVIE, "A movie")
        database.replaceCatalog(first, emptyList(), listOf(firstMedia))
        val second = database.saveProvider(ProviderProfile(name = "A second", type = ProviderType.M3U))
        assertThrows(IllegalStateException::class.java) {
            database.upsertMediaSnapshots(listOf(firstMedia.copy(providerId = second)))
        }
        val firstProgram = program(first, "channel", "A guide", 0, 100)
        database.replacePrograms(first, listOf(firstProgram))
        assertThrows(IllegalStateException::class.java) {
            database.replacePrograms(second, listOf(firstProgram.copy(providerId = second)))
        }
        assertEquals("A guide", database.programsForChannel(first, "channel", 0, 200).single().title)
        assertThrows(IllegalStateException::class.java) {
            database.replaceCatalog(first, emptyList(), listOf(firstMedia.copy(name = "Stale")),
                beforePublish = { database.switchPersonalizationUserState(accountB, false) })
        }
        database.switchPersonalizationUserState(accountA, false)
        assertEquals("A movie", database.mediaById(firstMedia.id)?.name)
    }

    @Test
    fun onlyExactLegacyRegistryRevisionCanAcquireAccountOwnership() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        val provider = database.saveProvider(ProviderProfile(name = "Owned source", type = ProviderType.M3U))
        val revision = database.provider(provider)!!.configurationRevision
        assertFalse(database.claimLegacyProviderOwnership(provider, revision + 1, accountA))
        assertTrue(database.claimLegacyProviderOwnership(provider, revision, accountA))
        assertFalse(database.claimLegacyProviderOwnership(provider, revision, accountB))
        assertNull(database.provider(provider))
        database.switchPersonalizationUserState(accountA, false)
        assertEquals(accountA, database.provider(provider)?.ownerNamespace)
        database.close()
        database = IptvDatabase(context)
        assertEquals(accountA, database.provider(provider)?.ownerNamespace)
    }

    @Test
    fun version19ProviderUpgradePreservesRowsAsGuestUntilExactClaim() {
        val provider = database.saveProvider(ProviderProfile(name = "Existing source", type = ProviderType.M3U))
        val original = database.provider(provider)!!
        val create = database.readableDatabase.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='providers'", null)
            .use { it.moveToFirst(); it.getString(0) }
            .replace("owner_namespace TEXT NOT NULL DEFAULT 'legacy-v1',", "")
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.execSQL(create)
            legacy.execSQL("INSERT INTO providers(id,configuration_revision,name,type,created_at) VALUES(?,?,?,?,?)",
                arrayOf<Any>(provider, original.configurationRevision, original.name, original.type.name, original.createdAt))
            legacy.execSQL("CREATE TABLE personalization_user_state_active(slot INTEGER PRIMARY KEY,account_namespace TEXT NOT NULL)")
            legacy.execSQL("INSERT INTO personalization_user_state_active VALUES(1,'legacy-v1')")
            legacy.createLegacyMediaTable(19)
            legacy.createLegacyMediaUserStateTable(19)
            legacy.version = 19
        }
        database = IptvDatabase(context)
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        val migrated = database.provider(provider)!!
        assertEquals(original.id, migrated.id)
        assertEquals(original.configurationRevision, migrated.configurationRevision)
        assertEquals(original.name, migrated.name)
        assertEquals("legacy-v1", migrated.ownerNamespace)
    }

    @Test
    fun searchMatchesCompactPunctuationInTitles() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "shield", ContentType.SERIES, "Marvel's Agents of S.H.I.E.L.D."),
                media(providerId, "bbc-news", ContentType.LIVE, "B.B.C. News HD", channelNumber = 101),
            ),
        )

        assertEquals(
            listOf("Marvel's Agents of S.H.I.E.L.D."),
            database.searchAll("shield", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("B.B.C. News HD"),
            database.searchAll("bbc news", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("B.B.C. News HD"),
            database.searchAll("show me live stream bbc news hd now", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("B.B.C. News HD"),
            database.searchAll("101", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun shortTitleSearchKeepsDecoratedExactSeriesInsideTheBoundedCandidateWindow() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.M3U))
        val metadataMatches = (1..30).map { index ->
            media(providerId, "metadata-$index", ContentType.SERIES, "A Catalog Show $index", plot = "A lost memory returns")
        }
        val intended = media(providerId, "lost", ContentType.SERIES, "AR-SUBS - Lost (2004) (US)")
        database.replaceCatalog(providerId, emptyList(), metadataMatches + intended)

        assertEquals(
            listOf(intended.id),
            database.searchAll("Lost", providerId, limit = 1).map(MediaEntry::id),
        )
    }

    @Test
    fun recordingTransitionsDoNotOverwriteTerminalOrCancelledStates() {
        val scheduledId = database.saveRecording(recording("scheduled"))
        val completedId = database.saveRecording(recording("completed"))
        database.updateRecording(completedId, RecordingStatus.COMPLETED, "content://recording", 1_024L)

        assertTrue(
            database.transitionRecording(
                scheduledId,
                expected = setOf(RecordingStatus.SCHEDULED),
                status = RecordingStatus.CANCELLED,
            ),
        )
        assertFalse(
            database.transitionRecording(
                scheduledId,
                expected = setOf(RecordingStatus.RECORDING),
                status = RecordingStatus.COMPLETED,
                destination = "content://late",
                bytes = 2_048L,
            ),
        )
        assertFalse(
            database.transitionRecording(
                completedId,
                expected = setOf(RecordingStatus.SCHEDULED, RecordingStatus.RECORDING),
                status = RecordingStatus.CANCELLED,
            ),
        )
        assertEquals(RecordingStatus.CANCELLED, database.recording(scheduledId)?.status)
        assertEquals(RecordingStatus.COMPLETED, database.recording(completedId)?.status)
        assertEquals("content://recording", database.recording(completedId)?.destinationUri)
    }

    @Test
    fun cancelledRecordingRetainsOutputCheckpointUntilExactCleanupCompletes() {
        val id = database.saveRecording(recording("durable-cleanup"))
        val destination = "content://media/external/video/media/cleanup-77"
        assertTrue(
            database.transitionRecording(
                id,
                expected = setOf(RecordingStatus.SCHEDULED),
                status = RecordingStatus.RECORDING,
            ),
        )
        assertTrue(database.attachRecordingOutput(id, destination))
        assertTrue(
            database.transitionRecording(
                id,
                expected = setOf(RecordingStatus.RECORDING),
                status = RecordingStatus.CANCELLED,
                preservePendingDestination = true,
            ),
        )
        assertEquals(destination, database.recording(id)?.pendingDestinationUri)

        database.clearRecordingOutputCheckpoint(id, "content://different-attempt")
        assertEquals(destination, database.recording(id)?.pendingDestinationUri)
        assertTrue(database.clearRecordingOutputCheckpoint(id, destination))
        assertTrue(database.recording(id)?.pendingDestinationUri.isNullOrBlank())
    }

    @Test
    fun recordingIntentAndFinalizationCheckpointSurviveDatabaseReopen() {
        val snapshot = Program(
            id = "programme-snapshot",
            providerId = 11L,
            channelId = "channel-11",
            title = "Evening news",
            description = "Persisted programme fields",
            startAt = 20_000L,
            endAt = 40_000L,
            iconUrl = "https://example.invalid/news.png",
            category = "News",
            episodeNumber = "",
            rating = "",
        )
        val id = database.saveRecording(
            Recording(
                mediaId = "11:live:channel-11",
                title = "Channel — Evening news",
                sourceUri = "",
                playbackIntent = RecordingPlaybackIntent.PROGRAM_CATCHUP,
                program = snapshot,
                startAt = snapshot.startAt,
                endAt = snapshot.endAt,
            ),
        )
        assertTrue(
            database.transitionRecording(
                id,
                expected = setOf(RecordingStatus.SCHEDULED),
                status = RecordingStatus.RECORDING,
            ),
        )
        assertTrue(database.attachRecordingOutput(id, "content://media/external/video/media/77"))
        assertTrue(
            database.transitionRecording(
                id,
                expected = setOf(RecordingStatus.RECORDING),
                status = RecordingStatus.FINALIZING,
                pendingDestination = "content://media/external/video/media/77",
                finalizationStatus = RecordingStatus.PARTIAL,
                bytes = 4_096L,
                error = "Playable output contains only part of the scheduled recording window",
            ),
        )

        database.close()
        database = IptvDatabase(context)

        val recovered = requireNotNull(database.recording(id))
        assertEquals(RecordingPlaybackIntent.PROGRAM_CATCHUP, recovered.playbackIntent)
        assertEquals(snapshot, recovered.program)
        assertTrue(recovered.sourceUri.isBlank())
        assertTrue(recovered.headers.isEmpty())
        assertEquals(RecordingStatus.FINALIZING, recovered.status)
        assertEquals(RecordingStatus.PARTIAL, recovered.finalizationStatus)
        assertEquals("content://media/external/video/media/77", recovered.pendingDestinationUri)
        assertEquals(4_096L, recovered.bytesWritten)

        assertTrue(
            database.transitionRecording(
                id,
                expected = setOf(RecordingStatus.FINALIZING),
                status = RecordingStatus.PARTIAL,
                destination = recovered.pendingDestinationUri,
                finalizationStatus = RecordingStatus.PARTIAL,
                bytes = recovered.bytesWritten,
                error = recovered.error,
            ),
        )
        val finalized = requireNotNull(database.recording(id))
        assertEquals(RecordingStatus.PARTIAL, finalized.status)
        assertEquals("content://media/external/video/media/77", finalized.destinationUri)
        assertTrue(finalized.pendingDestinationUri.isBlank())
        assertFalse(
            database.transitionRecording(
                id,
                expected = setOf(RecordingStatus.FINALIZING),
                status = RecordingStatus.COMPLETED,
                destination = "content://late-publisher",
            ),
        )
    }

    @Test
    fun catchupAttemptIntentAndFreshWindowSurviveDatabaseReopen() {
        val snapshot = Program(
            id = "future-programme-snapshot",
            providerId = 11L,
            channelId = "channel-11",
            title = "Evening news",
            startAt = 20_000L,
            endAt = 40_000L,
        )
        val id = database.saveRecording(
            Recording(
                mediaId = "11:live:channel-11",
                title = "Channel — Evening news",
                sourceUri = "",
                playbackIntent = RecordingPlaybackIntent.LIVE,
                program = snapshot,
                startAt = snapshot.startAt,
                endAt = snapshot.endAt,
            ),
        )

        assertTrue(
            database.transitionRecording(
                id = id,
                expected = setOf(RecordingStatus.SCHEDULED),
                status = RecordingStatus.RECORDING,
                attemptPlaybackIntent = RecordingPlaybackIntent.PROGRAM_CATCHUP,
                attemptStartAt = 50_000L,
                attemptEndAt = 110_000L,
            ),
        )
        database.close()
        database = IptvDatabase(context)

        val recovered = requireNotNull(database.recording(id))
        assertEquals(RecordingStatus.RECORDING, recovered.status)
        assertEquals(RecordingPlaybackIntent.PROGRAM_CATCHUP, recovered.playbackIntent)
        assertEquals(snapshot, recovered.program)
        assertEquals(50_000L, recovered.startAt)
        assertEquals(110_000L, recovered.endAt)
    }

    @Test
    fun categoryContractFieldsRoundTripWithoutReplacingTheRawName() {
        val providerId = database.saveProvider(ProviderProfile(name = "Catalog", type = ProviderType.CATALOG_SERVER))
        val category = Category(
            providerId = providerId,
            remoteId = "news",
            name = "AR| NEWS",
            type = ContentType.LIVE,
            prefix = "AR",
            description = "NEWS",
        )

        database.replaceCatalog(providerId, categories = listOf(category), media = emptyList())

        val restored = database.categories(providerId, ContentType.LIVE).single()
        assertEquals("AR| NEWS", restored.name)
        assertEquals("AR", restored.prefix)
        assertEquals("NEWS", restored.description)
    }

    @Test
    fun migrationFromFifteenAddsCategoryContractColumnsWithoutInferringTaxonomy() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.execSQL(
                """
                CREATE TABLE categories(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider_id INTEGER NOT NULL,
                    remote_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    type TEXT NOT NULL,
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    hidden INTEGER NOT NULL DEFAULT 0,
                    locked INTEGER NOT NULL DEFAULT 0,
                    UNIQUE(provider_id, type, remote_id)
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                "INSERT INTO categories(provider_id,remote_id,name,type) VALUES(?,?,?,?)",
                arrayOf<Any>(1L, "news", " AR | NEWS | INTERNATIONAL ", ContentType.LIVE.name),
            )
            legacy.createLegacyProvidersTable(15)
            legacy.execSQL("INSERT INTO providers(id,name,type,created_at) VALUES(1,'Legacy','M3U',1)")
            legacy.execSQL("CREATE TABLE personalization_user_state_active(slot INTEGER PRIMARY KEY,account_namespace TEXT NOT NULL)")
            legacy.execSQL("INSERT INTO personalization_user_state_active VALUES(1,'legacy-v1')")
            legacy.createLegacyMediaTable(15)
            legacy.createLegacyMediaUserStateTable(15)
            legacy.version = 15
        }

        database = IptvDatabase(context)

        val migrated = database.categories(1L, ContentType.LIVE).single()
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(" AR | NEWS | INTERNATIONAL ", migrated.name)
        assertEquals("", migrated.prefix)
        assertEquals("", migrated.description)
    }

    @Test
    fun migrationFromFivePreservesLegacyFrozenSourceCompatibility() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.createLegacyProvidersTable(5)
            legacy.execSQL("""
                CREATE TABLE recordings(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    media_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    source_uri TEXT NOT NULL,
                    headers_json TEXT NOT NULL DEFAULT '{}',
                    destination_uri TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL,
                    start_at INTEGER NOT NULL,
                    end_at INTEGER NOT NULL,
                    bytes_written INTEGER NOT NULL DEFAULT 0,
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )
            """.trimIndent())
            legacy.execSQL(
                "INSERT INTO recordings(media_id, title, source_uri, headers_json, status, start_at, end_at, created_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(
                    "legacy:live:1",
                    "Legacy",
                    "https://legacy.invalid/frozen.ts",
                    "{\"Authorization\":\"legacy-header\"}",
                    RecordingStatus.SCHEDULED.name,
                    1_000L,
                    2_000L,
                    500L,
                ),
            )
            legacy.createLegacyMediaTable(5)
            legacy.createLegacyMediaUserStateTable(5)
            legacy.version = 5
        }

        database = IptvDatabase(context)

        val migrated = requireNotNull(database.recording(1L))
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(RecordingPlaybackIntent.LEGACY_SOURCE, migrated.playbackIntent)
        assertEquals("https://legacy.invalid/frozen.ts", migrated.sourceUri)
        assertEquals("legacy-header", migrated.headers["Authorization"])
        assertEquals(RecordingStatus.COMPLETED, migrated.finalizationStatus)
        assertTrue(migrated.program == null)
    }

    @Test
    fun migrationFromSevenAddsConfigurationRevisionAndCredentialJournal() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.execSQL("""
                CREATE TABLE providers(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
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
            """.trimIndent())
            legacy.execSQL(
                "INSERT INTO providers(name, type, created_at) VALUES(?, ?, ?)",
                arrayOf<Any>("Legacy provider", ProviderType.M3U.name, 123L),
            )
            legacy.createLegacyMediaTable(7)
            legacy.createLegacyMediaUserStateTable(7)
            legacy.version = 7
        }

        database = IptvDatabase(context)

        val migrated = requireNotNull(database.provider(1L))
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        // The v13 account-adoption migration promotes legacy revision zero once.
        assertEquals(1L, migrated.configurationRevision)
        database.readableDatabase.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='provider_secret_mutations'",
            null,
        ).use { cursor -> assertTrue(cursor.moveToFirst()) }
    }

    @Test
    fun migrationFromExactVersionEightBackfillsProgressAndEpisodeIdentity() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.createLegacyProvidersTable(8)
            legacy.createLegacyMediaTable(8)
            legacy.execSQL("""
                CREATE TABLE media_user_state(
                    media_id TEXT PRIMARY KEY,
                    provider_id INTEGER NOT NULL,
                    favorite INTEGER NOT NULL DEFAULT 0,
                    resume_position_ms INTEGER NOT NULL DEFAULT 0,
                    last_played_at INTEGER,
                    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                )
            """.trimIndent())
            legacy.execSQL("INSERT INTO providers(id,name,type,created_at) VALUES(1,'Legacy','CATALOG_SERVER',1)")
            legacy.execSQL("INSERT INTO media(id,provider_id,remote_id,type,name) VALUES('1:series:s-1',1,'s-1','SERIES','Legacy series')")
            legacy.execSQL(
                "INSERT INTO media(id,provider_id,remote_id,type,name,metadata_json,duration_ms) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(
                    "1:episode:ep-1",
                    1L,
                    "ep-1",
                    "EPISODE",
                    "Episode three",
                    "{\"openiptv:server_id\":\"1:episode:ep-1\",\"series_id\":\"1:series:s-1\",\"series_remote_id\":\"s-1\",\"season_number\":\"2\",\"episode_number\":\"3\"}",
                    90_000L,
                ),
            )
            legacy.execSQL(
                "INSERT INTO media_user_state(media_id,provider_id,resume_position_ms,last_played_at) VALUES(?,?,?,?)",
                arrayOf<Any>("1:episode:ep-1", 1L, 12_000L, 7_000L),
            )
            legacy.version = 8
        }

        database = IptvDatabase(context)

        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        database.readableDatabase.rawQuery(
            "SELECT progress_position_ms,duration_ms,progress_updated_at FROM media_user_state WHERE media_id=?",
            arrayOf("1:episode:ep-1"),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(12_000L, cursor.getLong(0))
            assertEquals(90_000L, cursor.getLong(1))
            assertEquals(7_000L, cursor.getLong(2))
        }
        database.readableDatabase.rawQuery(
            "SELECT series_id,series_remote_id,season_number,episode_number FROM media WHERE id=?",
            arrayOf("1:episode:ep-1"),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("1:series:s-1", cursor.getString(0))
            assertEquals("s-1", cursor.getString(1))
            assertEquals(2, cursor.getInt(2))
            assertEquals(3, cursor.getInt(3))
        }
        database.readableDatabase.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='progress_outbox'",
            null,
        ).use { cursor -> assertTrue(cursor.moveToFirst()) }
        database.readableDatabase.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='index' AND name='progress_outbox_provider_order'",
            null,
        ).use { cursor -> assertTrue(cursor.moveToFirst()) }
        database.readableDatabase.rawQuery(
            "SELECT server_media_id,position_ms,duration_ms,played_at,event_id FROM progress_outbox",
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("1:episode:ep-1", cursor.getString(0))
            assertEquals(12_000L, cursor.getLong(1))
            assertEquals(90_000L, cursor.getLong(2))
            assertEquals(7_000L, cursor.getLong(3))
            assertTrue(cursor.getString(4).isNotBlank())
            assertFalse(cursor.moveToNext())
        }
    }

    @Test
    fun credentialJournalClearUsesOperationAndCiphertextCompareAndSwap() {
        val saved = database.saveProviderWithSecretMutation(
            ProviderProfile(name = "Journal", type = ProviderType.M3U),
            targetCiphertext = "ciphertext-a",
        )
        val staged = requireNotNull(database.providerSecretMutation(saved.id))
        database.close()
        database = IptvDatabase(context)

        assertFalse(database.clearProviderSecretMutation(staged.copy(targetCiphertext = "ciphertext-b")))
        assertFalse(
            database.clearProviderSecretMutation(
                staged.copy(operation = ProviderSecretMutationOperation.DELETE, targetCiphertext = null),
            ),
        )
        assertEquals(staged, database.providerSecretMutation(saved.id))
        assertTrue(database.clearProviderSecretMutation(staged))
        assertNull(database.providerSecretMutation(saved.id))
    }

    @Test
    fun configurationCasPreservesOperationalSyncFields() {
        val inserted = database.saveProviderWithSecretMutation(
            ProviderProfile(name = "Original", type = ProviderType.M3U),
            targetCiphertext = "ciphertext-a",
        )
        database.clearProviderSecretMutation(requireNotNull(database.providerSecretMutation(inserted.id)))
        assertTrue(database.updateProviderSync(inserted.id, inserted.configurationRevision, 321L, "temporary"))
        val editorProfile = requireNotNull(database.provider(inserted.id))

        val updated = database.saveProviderWithSecretMutation(
            editorProfile.copy(name = "Edited", lastSyncAt = null, lastSyncError = null),
            targetCiphertext = "ciphertext-b",
        )

        assertEquals(editorProfile.configurationRevision + 1, updated.configurationRevision)
        assertEquals(321L, updated.lastSyncAt)
        assertEquals("temporary", updated.lastSyncError)
        assertFalse(database.updateProviderSync(updated.id, editorProfile.configurationRevision, 999L, null))
        assertEquals(321L, database.provider(updated.id)?.lastSyncAt)
    }

    @Test
    fun deletingOnlyProviderLeavesExactCredentialTombstoneForRetry() {
        val saved = database.saveProviderWithSecretMutation(
            ProviderProfile(name = "Only provider", type = ProviderType.M3U),
            targetCiphertext = "ciphertext",
        )
        database.clearProviderSecretMutation(requireNotNull(database.providerSecretMutation(saved.id)))

        assertTrue(database.deleteProviderWithSecretMutation(saved.id))

        assertTrue(database.providers().isEmpty())
        val tombstone = requireNotNull(database.providerSecretMutation(saved.id))
        assertEquals(ProviderSecretMutationOperation.DELETE, tombstone.operation)
        assertNull(tombstone.targetCiphertext)
    }

    @Test
    fun searchTreatsConnectorWordsAsNoiseAndFindsAmpersandTitles() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "fast-furious", ContentType.MOVIE, "Fast & Furious"),
                media(providerId, "fast-food", ContentType.MOVIE, "Fast Food"),
            ),
        )

        assertEquals(
            listOf("Fast & Furious"),
            database.searchAll("fast and furious", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun searchMatchesFullHdWordingAgainstFhdBadges() {
        val providerId = database.saveProvider(ProviderProfile(name = "Live", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "fhd-news", ContentType.LIVE, "[FHD] BBC News"),
                media(providerId, "plain-news", ContentType.LIVE, "BBC News"),
            ),
        )

        assertEquals(
            listOf("[FHD] BBC News"),
            database.searchAll("full hd bbc news", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("[FHD] BBC News"),
            database.searchAll("1080 bbc news", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("[FHD] BBC News"),
            database.searchAll("1080p bbc news", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun searchMatchesAccentInsensitiveTitlesAndMetadata() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "amelie", ContentType.MOVIE, "Amélie").copy(cast = "Audrey Tautou"),
                media(providerId, "plain", ContentType.MOVIE, "Plain Movie").copy(director = "Béla Tarr"),
            ),
        )

        assertEquals(
            listOf("Amélie"),
            database.searchAll("amelie", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Plain Movie"),
            database.searchAll("bela", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun importedMediaStoresNormalizedSearchText() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(providerId, "shield", ContentType.SERIES, "Marvel's Agents of S.H.I.E.L.D.").copy(
            cast = "Clark Gregg",
            releaseDate = "2013",
        )
        database.replaceCatalog(providerId, categories = emptyList(), media = listOf(entry))

        database.readableDatabase.rawQuery("SELECT search_text FROM media WHERE id=?", arrayOf(entry.id)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            val searchText = cursor.getString(0)
            assertTrue(searchText.contains("marvel's agents of s.h.i.e.l.d."))
            assertTrue(searchText.contains("marvelagentsofshield"))
            assertTrue(searchText.contains("clark gregg"))
            assertTrue(searchText.contains("2013"))
        }
    }

    @Test
    fun migrationBackfillsNormalizedSearchTextForExistingMedia() {
        database.close()
        context.deleteAll()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.createLegacyProvidersTable(1)
            legacy.execSQL("INSERT INTO providers(id,name,type,created_at) VALUES(0,'Legacy','M3U',1)")
            legacy.createLegacyMediaTable(1)
            legacy.execSQL("""
                CREATE TABLE programs(
                    provider_id INTEGER NOT NULL,
                    channel_id TEXT NOT NULL,
                    start_at INTEGER NOT NULL,
                    end_at INTEGER NOT NULL
                )
            """.trimIndent())
            legacy.execSQL("""
                CREATE TABLE recordings(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    media_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    source_uri TEXT NOT NULL,
                    headers_json TEXT NOT NULL DEFAULT '{}',
                    destination_uri TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL,
                    start_at INTEGER NOT NULL,
                    end_at INTEGER NOT NULL,
                    bytes_written INTEGER NOT NULL DEFAULT 0,
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )
            """.trimIndent())
            legacy.execSQL(
                "INSERT INTO media(id, provider_id, type, name, genre, plot, cast_names, director, remote_id, release_date, channel_number) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any>("legacy:1", 0L, "MOVIE", "Legacy S.H.I.E.L.D.", "Drámá", "", "Clark Gregg", "", "shield", "2013", "7"),
            )
            legacy.version = 1
        }

        database = IptvDatabase(context)

        database.readableDatabase.rawQuery("SELECT search_text FROM media WHERE id=?", arrayOf("legacy:1")).use { cursor ->
            assertTrue(cursor.moveToFirst())
            val searchText = cursor.getString(0)
            assertTrue(searchText.contains("legacy s.h.i.e.l.d."))
            assertTrue(searchText.contains("legacyshield"))
            assertTrue(searchText.contains("drama"))
            assertTrue(searchText.contains("clarkgregg"))
            assertTrue(searchText.contains("7"))
        }
    }

    @Test
    fun migrationToFiveSeedsDurableUserStateFromMediaRows() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(
            providerId = providerId,
            remoteId = "migration-state",
            type = ContentType.MOVIE,
            name = "Migration State",
            favorite = true,
            resumePositionMs = 42_000L,
            lastPlayedAt = 7_000L,
        )
        val defaultEntry = media(
            providerId,
            "migration-default",
            ContentType.MOVIE,
            "Migration Default",
        )
        database.replaceCatalog(
            providerId,
            categories = emptyList(),
            media = listOf(entry, defaultEntry),
        )
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("open_iptv.db").path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { legacy ->
            legacy.execSQL("DROP TABLE media_user_state")
            legacy.execSQL("DROP TABLE recordings")
            legacy.execSQL("""
                CREATE TABLE recordings(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    media_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    source_uri TEXT NOT NULL,
                    headers_json TEXT NOT NULL DEFAULT '{}',
                    destination_uri TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL,
                    start_at INTEGER NOT NULL,
                    end_at INTEGER NOT NULL,
                    bytes_written INTEGER NOT NULL DEFAULT 0,
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )
            """.trimIndent())
            legacy.execSQL("CREATE INDEX recordings_status_start ON recordings(status, start_at)")
            legacy.version = 4
        }

        database = IptvDatabase(context)

        database.readableDatabase.rawQuery(
            "SELECT provider_id, favorite, resume_position_ms, last_played_at FROM media_user_state WHERE media_id=?",
            arrayOf(entry.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(providerId, cursor.getLong(0))
            assertEquals(1, cursor.getInt(1))
            assertEquals(42_000L, cursor.getLong(2))
            assertEquals(7_000L, cursor.getLong(3))
        }
        database.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM media_user_state WHERE media_id=?",
            arrayOf(defaultEntry.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0L, cursor.getLong(0))
        }
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
    }

    @Test
    fun searchSkipsHiddenItemsAndHonorsProviderFilter() {
        val providerA = database.saveProvider(ProviderProfile(name = "A", type = ProviderType.M3U))
        val providerB = database.saveProvider(ProviderProfile(name = "B", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerA,
            categories = emptyList(),
            media = listOf(
                media(providerA, "visible", ContentType.MOVIE, "BBC Documentary"),
                media(providerA, "hidden", ContentType.MOVIE, "BBC Hidden Feed", hidden = true),
            ),
        )
        database.replaceCatalog(
            providerId = providerB,
            categories = emptyList(),
            media = listOf(media(providerB, "other", ContentType.MOVIE, "BBC World")),
        )

        assertEquals(
            listOf("BBC Documentary"),
            database.searchAll("bbc", providerA).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC Documentary", "BBC World"),
            database.searchAll("bbc", null).map(MediaEntry::name),
        )
    }

    @Test
    fun searchUnderstandsChannelShorthandWithChannelNumber() {
        val providerId = database.saveProvider(ProviderProfile(name = "Live", type = ProviderType.XTREAM))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "bbc", ContentType.LIVE, "BBC News", channelNumber = 101),
                media(providerId, "movie-101", ContentType.MOVIE, "Movie 101"),
            ),
        )

        assertEquals(
            listOf("BBC News"),
            database.searchAll("ch 101", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC News"),
            database.searchAll("ch101", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC News"),
            database.searchAll("chan101", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC News"),
            database.searchAll("channel101", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun searchMatchesImportedCategoryNames() {
        val providerId = database.saveProvider(ProviderProfile(name = "Live", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = listOf(
                Category(providerId = providerId, remoteId = "sports", name = "Sports", type = ContentType.LIVE),
                Category(providerId = providerId, remoteId = "movies", name = "Movies", type = ContentType.MOVIE),
                Category(providerId = providerId, remoteId = "kids", name = "Kids", type = ContentType.MOVIE),
            ),
            media = listOf(
                media(providerId, "espn", ContentType.LIVE, "ESPN").copy(categoryRemoteId = "sports"),
                media(providerId, "cartoon", ContentType.MOVIE, "Cartoon").copy(
                    categoryRemoteId = "movies",
                    metadata = mapOf(SEARCH_CATEGORY_NAMES_METADATA to "Kids"),
                ),
                media(providerId, "documentary", ContentType.MOVIE, "Documentary"),
            ),
        )

        assertEquals(
            listOf("ESPN"),
            database.searchAll("sports", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Cartoon"),
            database.searchAll("kids", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun searchCategoryNamesUseMediaTypeWhenRemoteIdsCollide() {
        val providerId = database.saveProvider(ProviderProfile(name = "Mixed", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = listOf(
                Category(providerId = providerId, remoteId = "1", name = "LiveZone", type = ContentType.LIVE),
                Category(providerId = providerId, remoteId = "1", name = "CinemaShelves", type = ContentType.MOVIE),
                Category(providerId = providerId, remoteId = "1", name = "SerialVault", type = ContentType.SERIES),
            ),
            media = listOf(
                media(providerId, "espn", ContentType.LIVE, "ESPN").copy(categoryRemoteId = "1"),
                media(providerId, "avatar", ContentType.MOVIE, "Avatar").copy(categoryRemoteId = "1"),
                media(providerId, "breaking-bad", ContentType.SERIES, "Breaking Bad").copy(categoryRemoteId = "1"),
            ),
        )

        assertEquals(
            listOf("ESPN"),
            database.searchAll("livezone", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Avatar"),
            database.searchAll("cinemashelves", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Breaking Bad"),
            database.searchAll("serialvault", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun allProvidersSearchSkipsDisabledProviders() {
        val enabledProvider = database.saveProvider(ProviderProfile(name = "Enabled", type = ProviderType.M3U, enabled = true))
        val disabledProvider = database.saveProvider(ProviderProfile(name = "Disabled", type = ProviderType.M3U, enabled = false))
        database.replaceCatalog(
            providerId = enabledProvider,
            categories = emptyList(),
            media = listOf(media(enabledProvider, "enabled", ContentType.MOVIE, "BBC Enabled")),
        )
        database.replaceCatalog(
            providerId = disabledProvider,
            categories = emptyList(),
            media = listOf(media(disabledProvider, "disabled", ContentType.MOVIE, "BBC Disabled")),
        )

        assertEquals(
            listOf("BBC Enabled"),
            database.searchAll("bbc", null).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC Disabled"),
            database.searchAll("bbc", disabledProvider).map(MediaEntry::name),
        )
    }

    @Test
    fun allProvidersMediaCategoriesAndResumeSkipDisabledProviders() {
        val enabledProvider = database.saveProvider(ProviderProfile(name = "Enabled", type = ProviderType.M3U, enabled = true))
        val disabledProvider = database.saveProvider(ProviderProfile(name = "Disabled", type = ProviderType.M3U, enabled = false))
        database.replaceCatalog(
            providerId = enabledProvider,
            categories = listOf(Category(providerId = enabledProvider, remoteId = "enabled-cat", name = "Enabled Category", type = ContentType.MOVIE)),
            media = listOf(media(enabledProvider, "enabled", ContentType.MOVIE, "Enabled Movie", resumePositionMs = 10_000L)),
        )
        database.replaceCatalog(
            providerId = disabledProvider,
            categories = listOf(Category(providerId = disabledProvider, remoteId = "disabled-cat", name = "Disabled Category", type = ContentType.MOVIE)),
            media = listOf(media(disabledProvider, "disabled", ContentType.MOVIE, "Disabled Movie", resumePositionMs = 10_000L)),
        )

        assertEquals(
            listOf("Enabled Category"),
            database.categories(null, ContentType.MOVIE).map(Category::name),
        )
        assertEquals(
            listOf("Enabled Movie"),
            database.queryMedia(ContentType.MOVIE, LibraryFilter(), limit = 20).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Enabled Movie"),
            database.resumeMedia(ContentType.MOVIE, providerId = null, limit = 20).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Disabled Category"),
            database.categories(disabledProvider, ContentType.MOVIE).map(Category::name),
        )
        assertEquals(
            listOf("Disabled Movie"),
            database.queryMedia(ContentType.MOVIE, LibraryFilter(providerId = disabledProvider), limit = 20).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Disabled Movie"),
            database.resumeMedia(ContentType.MOVIE, providerId = disabledProvider, limit = 20).map(MediaEntry::name),
        )
    }

    @Test
    fun allProviderCategoryFilterUsesSelectedCategoryProviderWhenRemoteIdsCollide() {
        val providerA = database.saveProvider(ProviderProfile(name = "Provider A", type = ProviderType.M3U))
        val providerB = database.saveProvider(ProviderProfile(name = "Provider B", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerA,
            categories = listOf(Category(providerId = providerA, remoteId = "1", name = "A Movies", type = ContentType.MOVIE)),
            media = listOf(media(providerA, "a-movie", ContentType.MOVIE, "Provider A Movie").copy(categoryRemoteId = "1")),
        )
        database.replaceCatalog(
            providerId = providerB,
            categories = listOf(Category(providerId = providerB, remoteId = "1", name = "B Movies", type = ContentType.MOVIE)),
            media = listOf(media(providerB, "b-movie", ContentType.MOVIE, "Provider B Movie").copy(categoryRemoteId = "1")),
        )

        assertEquals(
            listOf("Provider A Movie"),
            database.queryMedia(
                ContentType.MOVIE,
                LibraryFilter(categoryRemoteId = "1", categoryProviderId = providerA),
                limit = 20,
            ).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Provider A Movie", "Provider B Movie"),
            database.queryMedia(ContentType.MOVIE, LibraryFilter(categoryRemoteId = "1"), limit = 20).map(MediaEntry::name),
        )
    }

    @Test
    fun searchIgnoresGlobalContentTypeWordsInNaturalQueries() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "movie-avatar", ContentType.MOVIE, "Avatar"),
                media(providerId, "channel-avatar", ContentType.LIVE, "Avatar TV"),
            ),
        )

        assertEquals(
            listOf("Avatar"),
            database.searchAll("find movie avatar", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun tvShowSearchUsesSeriesIntentInsteadOfLiveTvIntent() {
        val providerId = database.saveProvider(ProviderProfile(name = "Mixed", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "series-avatar", ContentType.SERIES, "Avatar"),
                media(providerId, "live-avatar", ContentType.LIVE, "Avatar TV"),
                media(providerId, "movie-avatar", ContentType.MOVIE, "Avatar Movie"),
            ),
        )

        assertEquals(
            listOf("Avatar"),
            database.searchAll("tv show avatar", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Avatar"),
            database.searchAll("television show avatar", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun tvMovieSearchUsesMovieIntentInsteadOfLiveTvIntent() {
        val providerId = database.saveProvider(ProviderProfile(name = "Mixed", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "movie-avatar", ContentType.MOVIE, "Avatar"),
                media(providerId, "live-avatar", ContentType.LIVE, "Avatar TV"),
                media(providerId, "series-avatar", ContentType.SERIES, "Avatar Series"),
            ),
        )

        assertEquals(
            listOf("Avatar"),
            database.searchAll("tv movie avatar", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Avatar"),
            database.searchAll("television movies avatar", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun contentTypeOnlySearchReturnsMatchingCatalogType() {
        val providerId = database.saveProvider(ProviderProfile(name = "Mixed", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "movie", ContentType.MOVIE, "Alpha Movie"),
                media(providerId, "series", ContentType.SERIES, "Bravo Series"),
                media(providerId, "live", ContentType.LIVE, "Charlie Channel"),
            ),
        )

        assertEquals(
            listOf("Alpha Movie"),
            database.searchAll("find movies", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Alpha Movie"),
            database.searchAll("tv movies", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Charlie Channel"),
            database.searchAll("tv channels", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Bravo Series"),
            database.searchAll("shows", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Bravo Series"),
            database.searchAll("show", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Bravo Series"),
            database.searchAll("the show", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Alpha Movie", "Bravo Series"),
            database.searchAll("movies and shows", providerId).map(MediaEntry::name),
        )
        assertEquals(
            emptyList<String>(),
            database.searchAll("show me please", providerId).map(MediaEntry::name),
        )
        assertEquals(
            emptyList<String>(),
            database.searchAll("show me", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun episodeIntentSearchIncludesMaterializedEpisodes() {
        val providerId = database.saveProvider(ProviderProfile(name = "Mixed", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "series", ContentType.SERIES, "Galaxy Stories"),
                media(providerId, "pilot", ContentType.EPISODE, "Pilot"),
            ),
        )

        assertEquals(
            listOf("Pilot"),
            database.searchAll("episode pilot", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun materializedEpisodeSearchIncludesSeriesAndSeasonEpisodeNumbers() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.XTREAM))
        val series = media(providerId, "galaxy", ContentType.SERIES, "Galaxy Stories")
        val episode = Episode(
            id = "$providerId:episode:galaxy:1:2",
            providerId = providerId,
            seriesRemoteId = series.remoteId,
            seasonNumber = 1,
            episodeNumber = 2,
            name = "Arrival",
            streamUrl = "https://example.invalid/series/arrival.mp4",
        )
        database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(series))

        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))

        assertEquals(
            listOf("Arrival"),
            database.searchAll("s01e02", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Arrival"),
            database.searchAll("season 1 episode 2", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Arrival"),
            database.searchAll("galaxy stories episode 2", providerId).map(MediaEntry::name),
        )
    }

    @Test
    fun materializedEpisodeDoesNotInheritSeriesAggregateTechnicalFacts() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.XTREAM))
        val series = media(providerId, "galaxy", ContentType.SERIES, "Galaxy Stories").copy(
            metadata = declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                fileSizeBytes = 2_000_000_000L,
                source = "XTREAM_SERIES_INFO",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            ),
        )
        val episode = Episode(
            id = "$providerId:episode:galaxy:1:2",
            providerId = providerId,
            seriesRemoteId = series.remoteId,
            seasonNumber = 1,
            episodeNumber = 2,
            name = "Unknown technical quality",
            streamUrl = "https://example.invalid/series/unknown.mp4",
        )
        database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(series))

        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))

        assertNull(requireNotNull(database.mediaById(episode.id)).mediaTechnicalInfo())
        assertNull(database.episodeQueue(series).single().mediaTechnicalInfo())
    }

    @Test
    fun lockedRowsCanBeExcludedBeforeLibrarySearchAndResumeLimits() {
        val providerId = database.saveProvider(ProviderProfile(name = "Locked", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "locked-library", ContentType.MOVIE, "Alpha Locked", locked = true),
                media(providerId, "visible-library", ContentType.MOVIE, "Beta Visible"),
                media(providerId, "locked-search", ContentType.SERIES, "BBC Alpha", locked = true),
                media(providerId, "visible-search", ContentType.SERIES, "BBC Beta"),
                media(providerId, "locked-resume", ContentType.EPISODE, "Locked Resume", locked = true, resumePositionMs = 30_000L, lastPlayedAt = 20_000L),
                media(providerId, "visible-resume", ContentType.EPISODE, "Visible Resume", resumePositionMs = 30_000L, lastPlayedAt = 10_000L),
            ),
        )

        assertEquals(
            listOf("Beta Visible"),
            database.queryMedia(ContentType.MOVIE, LibraryFilter(providerId = providerId), limit = 1, includeLocked = false).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC Beta"),
            database.searchAll("bbc", providerId, limit = 1, includeLocked = false).map(MediaEntry::name),
        )
        assertEquals(
            listOf("Visible Resume"),
            database.resumeMedia(ContentType.EPISODE, providerId, limit = 1, includeLocked = false).map(MediaEntry::name),
        )
    }

    @Test
    fun searchRanksTitleMatchesBeforeFavoriteMetadataMatches() {
        val providerId = database.saveProvider(ProviderProfile(name = "Live", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(providerId, "world-feed", ContentType.LIVE, "World Feed", plot = "BBC news coverage", favorite = true),
                media(providerId, "bbc-news", ContentType.LIVE, "BBC News HD"),
            ),
        )

        assertEquals(
            listOf("BBC News HD", "World Feed"),
            database.searchAll("bbc news", providerId).map(MediaEntry::name),
        )
        assertEquals(
            listOf("BBC News HD"),
            database.searchAll("bbc news", providerId, limit = 1).map(MediaEntry::name),
        )
    }

    @Test
    fun searchRanksExactTitleMatchBeforeCandidateLimitCutsOffFavoriteMetadataMatches() {
        val providerId = database.saveProvider(ProviderProfile(name = "Large Search", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = (1..1_250).map { index ->
                media(
                    providerId,
                    "favorite-metadata-$index",
                    ContentType.MOVIE,
                    "Favorite Metadata $index",
                    plot = "BBC news coverage",
                    favorite = true,
                )
            } + media(providerId, "bbc-news-hd", ContentType.MOVIE, "BBC News HD"),
        )

        assertEquals(
            listOf("BBC News HD"),
            database.searchAll("bbc news", providerId, limit = 1).map(MediaEntry::name),
        )
    }

    @Test
    fun resumeMediaFiltersNearCompleteRowsBeforeApplyingCandidateLimit() {
        val providerId = database.saveProvider(ProviderProfile(name = "Resume", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = (1..350).map { index ->
                media(
                    providerId,
                    "near-complete-$index",
                    ContentType.MOVIE,
                    "Near Complete $index",
                    resumePositionMs = 92_000L,
                    durationMs = 100_000L,
                    lastPlayedAt = 1_000_000L + index,
                )
            } + media(
                providerId,
                "unfinished",
                ContentType.MOVIE,
                "Older Unfinished",
                resumePositionMs = 50_000L,
                durationMs = 100_000L,
                lastPlayedAt = 10L,
            ),
        )

        assertEquals(
            listOf("Older Unfinished"),
            database.resumeMedia(ContentType.MOVIE, providerId, limit = 300).map(MediaEntry::name),
        )
    }

    @Test
    fun failedStreamingCatalogReplacementKeepsExistingCatalog() {
        val providerId = database.saveProvider(ProviderProfile(name = "Live", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(media(providerId, "old", ContentType.LIVE, "Old Channel")),
        )

        val failed = runCatching {
            database.replaceCatalogStreaming(providerId, categories = emptyList()) { insert ->
                insert(media(providerId, "new", ContentType.LIVE, "New Channel"))
                error("catalog stream interrupted")
            }
        }

        assertTrue(failed.isFailure)
        assertEquals(
            listOf("Old Channel"),
            database.queryMedia(ContentType.LIVE, LibraryFilter(providerId = providerId), limit = 20).map(MediaEntry::name),
        )
    }

    @Test
    fun explicitStreamingCatalogBatchesCategoryUpdatesAndCategoryAwareMediaSearch() {
        val providerId = database.saveProvider(ProviderProfile(name = "Large playlist", type = ProviderType.M3U))
        val category = Category(
            providerId = providerId,
            remoteId = "news",
            name = "News and Current Affairs",
            type = ContentType.LIVE,
        )

        database.replaceCatalogStreaming(providerId = providerId) { insertCategory, insertMedia ->
            insertCategory(category)
            repeat(501) { index ->
                insertMedia(
                    media(providerId, "channel-$index", ContentType.LIVE, "Channel $index")
                        .copy(categoryRemoteId = category.remoteId),
                )
            }
            insertCategory(category.copy(locked = true))
        }

        assertEquals(501, database.queryMedia(ContentType.LIVE, LibraryFilter(providerId = providerId), limit = 600).size)
        assertEquals(501, database.searchAll("current affairs", providerId, limit = 600).size)
        assertTrue(database.categories(providerId, ContentType.LIVE).single().locked)
    }

    @Test
    fun failedStreamingProgramReplacementKeepsExistingGuide() {
        val providerId = database.saveProvider(ProviderProfile(name = "Guide", type = ProviderType.M3U))
        database.replacePrograms(
            providerId = providerId,
            programs = listOf(program(providerId, "old", "Old Programme", startAt = 1_000L, endAt = 2_000L)),
        )

        val failed = runCatching {
            database.replaceProgramsStreaming(providerId) { insert ->
                insert(program(providerId, "new", "New Programme", startAt = 1_000L, endAt = 2_000L))
                error("guide stream interrupted")
            }
        }

        assertTrue(failed.isFailure)
        assertEquals(
            listOf("Old Programme"),
            database.programsForChannel(providerId, "old", fromAt = 0L, toAt = 3_000L).map(Program::title),
        )
        assertEquals(
            emptyList<String>(),
            database.programsForChannel(providerId, "new", fromAt = 0L, toAt = 3_000L).map(Program::title),
        )
    }

    @Test
    fun staleProviderRevisionCannotPublishCatalogOrGuide() {
        val providerId = database.saveProvider(ProviderProfile(name = "Original", type = ProviderType.M3U))
        val captured = requireNotNull(database.provider(providerId))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(media(providerId, "old", ContentType.LIVE, "Old Channel")),
        )
        database.replacePrograms(
            providerId = providerId,
            programs = listOf(program(providerId, "old", "Old Programme", startAt = 1_000L, endAt = 2_000L)),
        )
        database.saveProvider(captured.copy(name = "Edited while syncing"))

        assertThrows(ProviderSyncSupersededException::class.java) {
            database.replaceCatalogStreaming(
                providerId = providerId,
                categories = emptyList(),
                expectedConfigurationRevision = captured.configurationRevision,
            ) { insert ->
                insert(media(providerId, "new", ContentType.LIVE, "New Channel"))
            }
        }
        assertThrows(ProviderSyncSupersededException::class.java) {
            database.replaceProgramsStreaming(
                providerId = providerId,
                expectedConfigurationRevision = captured.configurationRevision,
            ) { insert ->
                insert(program(providerId, "new", "New Programme", startAt = 1_000L, endAt = 2_000L))
            }
        }
        assertThrows(ProviderSyncSupersededException::class.java) {
            database.upsertMediaSnapshots(
                listOf(media(providerId, "new", ContentType.LIVE, "New Snapshot")),
                expectedConfigurationRevision = captured.configurationRevision,
            )
        }
        val staleSeries = media(providerId, "stale-series", ContentType.SERIES, "Stale Series")
        val staleEpisode = Episode(
            id = "$providerId:episode:stale",
            providerId = providerId,
            seriesRemoteId = staleSeries.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Stale Episode",
            streamUrl = "https://example.invalid/stale.mp4",
        )
        assertThrows(ProviderSyncSupersededException::class.java) {
            database.upsertSeriesEpisodes(
                staleSeries,
                mapOf(1 to listOf(staleEpisode)),
                expectedConfigurationRevision = captured.configurationRevision,
            )
        }

        assertEquals(
            listOf("Old Channel"),
            database.queryMedia(ContentType.LIVE, LibraryFilter(providerId = providerId), limit = 20)
                .map(MediaEntry::name),
        )
        assertEquals(
            listOf("Old Programme"),
            database.programsForChannel(providerId, "old", fromAt = 0L, toAt = 3_000L).map(Program::title),
        )
        assertTrue(database.programsForChannel(providerId, "new", fromAt = 0L, toAt = 3_000L).isEmpty())
        assertEquals(null, database.mediaById(staleEpisode.id))
    }

    @Test
    fun cancellationBeforeCommitRollsBackCatalogAndGuidePublication() {
        val providerId = database.saveProvider(ProviderProfile(name = "Cancellation", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(media(providerId, "old", ContentType.LIVE, "Old Channel")),
        )
        database.replacePrograms(
            providerId = providerId,
            programs = listOf(program(providerId, "old", "Old Programme", startAt = 1_000L, endAt = 2_000L)),
        )

        var catalogCheckpoints = 0
        assertThrows(CancellationException::class.java) {
            database.replaceCatalog(
                providerId = providerId,
                categories = emptyList(),
                media = listOf(media(providerId, "new", ContentType.LIVE, "New Channel")),
                beforePublish = {
                    catalogCheckpoints++
                    if (catalogCheckpoints == 2) throw CancellationException("cancel before commit")
                },
            )
        }
        var guideCheckpoints = 0
        assertThrows(CancellationException::class.java) {
            database.replacePrograms(
                providerId = providerId,
                programs = listOf(program(providerId, "new", "New Programme", startAt = 1_000L, endAt = 2_000L)),
                beforePublish = {
                    guideCheckpoints++
                    if (guideCheckpoints == 2) throw CancellationException("cancel before commit")
                },
            )
        }

        assertEquals(
            listOf("Old Channel"),
            database.queryMedia(ContentType.LIVE, LibraryFilter(providerId = providerId), limit = 20)
                .map(MediaEntry::name),
        )
        assertEquals(
            listOf("Old Programme"),
            database.programsForChannel(providerId, "old", fromAt = 0L, toAt = 3_000L).map(Program::title),
        )
        assertTrue(database.programsForChannel(providerId, "new", fromAt = 0L, toAt = 3_000L).isEmpty())
    }

    @Test
    fun currentAndNextProgramsReturnsOnlyTwoRowsPerChannel() {
        val providerId = database.saveProvider(ProviderProfile(name = "Guide", type = ProviderType.M3U))
        database.replacePrograms(
            providerId = providerId,
            programs = listOf(
                program(providerId, "alpha", "Already Ended", startAt = 0L, endAt = 900L),
                program(providerId, "alpha", "Now", startAt = 900L, endAt = 1_500L),
                program(providerId, "alpha", "Next", startAt = 1_500L, endAt = 2_000L),
                program(providerId, "alpha", "Later", startAt = 2_000L, endAt = 3_000L),
                program(providerId, "beta", "Beta Now", startAt = 800L, endAt = 1_600L),
                program(providerId, "beta", "Beta Next", startAt = 1_600L, endAt = 2_200L),
                program(providerId, "beta", "Beta Later", startAt = 2_200L, endAt = 3_000L),
            ),
        )

        val result = database.currentAndNextPrograms(providerId, listOf("alpha", "beta"), now = 1_000L)

        assertEquals(listOf("Now", "Next"), result["alpha"].orEmpty().map(Program::title))
        assertEquals(listOf("Beta Now", "Beta Next"), result["beta"].orEmpty().map(Program::title))
    }

    @Test
    fun currentAndNextProgramsChunksLargeChannelSets() {
        val providerId = database.saveProvider(ProviderProfile(name = "Big Guide", type = ProviderType.M3U))
        val channelIds = (1..125).map { index -> "channel-$index" }
        database.replacePrograms(
            providerId = providerId,
            programs = channelIds.map { channelId ->
                program(providerId, channelId, "Now $channelId", startAt = 1_000L, endAt = 2_000L)
            },
        )

        val result = database.currentAndNextPrograms(providerId, channelIds, now = 1_500L)

        assertEquals(125, result.size)
        assertEquals(listOf("Now channel-1"), result["channel-1"].orEmpty().map(Program::title))
        assertEquals(listOf("Now channel-125"), result["channel-125"].orEmpty().map(Program::title))
    }

    @Test
    fun resumeMediaFiltersBeforeLimitingProviderResumeRows() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = (1..80).map { index ->
                media(providerId, "movie-$index", ContentType.MOVIE, "Movie $index")
            } + media(
                providerId,
                "provider-resume",
                ContentType.MOVIE,
                "Provider Resume",
                resumePositionMs = 90_000L,
            ),
        )

        assertEquals(
            listOf("Provider Resume"),
            database.resumeMedia(ContentType.MOVIE, providerId, limit = 30).map(MediaEntry::name),
        )
    }

    @Test
    fun favoriteAndHistorySurviveTemporaryCatalogAbsence() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(providerId, "returning", ContentType.MOVIE, "Returning Movie", metadata = mapOf("tmdb_id" to "12345"))
        database.replaceCatalog(providerId, categories = emptyList(), media = listOf(entry))
        assertTrue(database.toggleFavorite(entry.id))
        database.updateHistory(
            entry.id,
            positionMs = 35_000L,
            durationMs = 120_000L,
            ended = false,
            playedAt = 8_000L,
        )

        database.replaceCatalog(providerId, categories = emptyList(), media = emptyList())
        assertEquals(null, database.mediaById(entry.id))
        database.updateHistory(
            entry.id,
            positionMs = 45_000L,
            durationMs = 120_000L,
            ended = false,
            playedAt = 9_000L,
        )
        database.replaceCatalog(
            providerId,
            categories = emptyList(),
            media = listOf(entry.copy(name = "Returning Movie Refreshed")),
        )

        val restored = requireNotNull(database.mediaById(entry.id))
        assertEquals("Returning Movie Refreshed", restored.name)
        assertTrue(restored.favorite)
        assertEquals(45_000L, restored.resumePositionMs)
        assertEquals(9_000L, restored.lastPlayedAt)
    }

    @Test
    fun olderProgressWritesCannotOverwriteANewerPlaybackSnapshot() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(providerId, "ordered-progress", ContentType.MOVIE, "Ordered Progress")
        database.replaceCatalog(providerId, categories = emptyList(), media = listOf(entry))

        database.updateHistory(
            entry.id,
            positionMs = 80_000L,
            durationMs = 180_000L,
            ended = false,
            playedAt = 20_000L,
        )
        database.updateHistory(
            entry.id,
            positionMs = 30_000L,
            durationMs = 180_000L,
            ended = false,
            playedAt = 10_000L,
        )

        val restored = requireNotNull(database.mediaById(entry.id))
        assertEquals(80_000L, restored.resumePositionMs)
        assertEquals(180_000L, restored.durationMs)
        assertEquals(20_000L, restored.lastPlayedAt)
    }

    @Test
    fun stalePlayerCallbackLosesButExplicitRemoveAdvancesAClockAheadState() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(providerId, "action-progress", ContentType.MOVIE, "Action Progress")
        database.replaceCatalog(providerId, categories = emptyList(), media = listOf(entry))
        val ahead = System.currentTimeMillis() + 2 * 60_000L
        database.updateHistory(entry.id, 80_000L, 180_000L, false, playedAt = ahead)

        database.updateHistory(entry.id, 30_000L, 180_000L, false, playedAt = ahead - 1_000L)
        assertEquals(80_000L, database.watchProgress(entry.id)?.positionMs)

        val (_, removed) = requireNotNull(database.removeFromFeed(entry.id, playedAt = ahead - 2_000L))
        assertTrue(removed.progress.removed)
        assertTrue(removed.progress.playedAt > ahead)
        assertTrue(database.localPersonalizedFeed(true, 30).sections.isEmpty())
    }

    @Test
    fun catalogRefreshUsesIncomingAdultClassificationInsteadOfStaleFlags() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(
            providerId,
            "reclassified",
            ContentType.MOVIE,
            "Reclassified Movie",
            hidden = true,
            locked = true,
        )
        database.replaceCatalog(providerId, categories = emptyList(), media = listOf(entry))

        database.replaceCatalog(
            providerId,
            categories = emptyList(),
            media = listOf(entry.copy(hidden = false, locked = false)),
        )
        requireNotNull(database.mediaById(entry.id)).also { unrestricted ->
            assertFalse(unrestricted.hidden)
            assertFalse(unrestricted.locked)
        }

        database.replaceCatalog(
            providerId,
            categories = emptyList(),
            media = listOf(entry.copy(hidden = true, locked = true)),
        )
        requireNotNull(database.mediaById(entry.id)).also { restricted ->
            assertTrue(restricted.hidden)
            assertTrue(restricted.locked)
        }
    }

    @Test
    fun missingMediaFavoriteToggleFailsWithoutClaimingSuccess() {
        val recordingId = database.saveRecording(recording("unsupported-favorite"))

        val result = runCatching { database.toggleFavorite(recordingId.toString()) }

        assertTrue(result.isFailure)
        assertEquals("Media item is not available for favorites", result.exceptionOrNull()?.message)
        database.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM media_user_state WHERE media_id=?",
            arrayOf(recordingId.toString()),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0L, cursor.getLong(0))
        }
    }

    @Test
    fun concurrentFavoriteTogglesAreAtomic() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(providerId, "rapid-toggle", ContentType.MOVIE, "Rapid Toggle")
        database.replaceCatalog(providerId, categories = emptyList(), media = listOf(entry))
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(8)
        try {
            val toggles = (1..42).map {
                executor.submit<Boolean> {
                    assertTrue(start.await(5, TimeUnit.SECONDS))
                    database.toggleFavorite(entry.id)
                }
            }
            start.countDown()
            toggles.forEach { future -> future.get(10, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertFalse(requireNotNull(database.mediaById(entry.id)).favorite)
        database.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM media_user_state WHERE media_id=?",
            arrayOf(entry.id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0L, cursor.getLong(0))
        }
    }

    @Test
    fun replaceCatalogPreservesExistingWatchStateByDefault() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 10_000L,
                    lastPlayedAt = 1_000L,
                ),
            ),
        )

        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie refreshed",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 90_000L,
                    lastPlayedAt = 9_000L,
                ),
            ),
        )

        val refreshed = requireNotNull(database.mediaById("$providerId:movie:movie"))
        assertEquals("Movie refreshed", refreshed.name)
        assertEquals(10_000L, refreshed.resumePositionMs)
        assertEquals(1_000L, refreshed.lastPlayedAt)
    }

    @Test
    fun replaceCatalogCanPreferNewerIncomingWatchState() {
        val providerId = database.saveProvider(ProviderProfile(name = "Jellyfin", type = ProviderType.JELLYFIN))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 10_000L,
                    lastPlayedAt = 1_000L,
                ),
            ),
        )

        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie refreshed",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 90_000L,
                    lastPlayedAt = 9_000L,
                ),
            ),
            preferIncomingWatchState = true,
        )

        val refreshed = requireNotNull(database.mediaById("$providerId:movie:movie"))
        assertEquals("Movie refreshed", refreshed.name)
        assertEquals(90_000L, refreshed.resumePositionMs)
        assertEquals(9_000L, refreshed.lastPlayedAt)
    }

    @Test
    fun incomingWatchStateMergeKeepsLocalProgressWhenIncomingStateIsEmpty() {
        val providerId = database.saveProvider(ProviderProfile(name = "Jellyfin", type = ProviderType.JELLYFIN))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 10_000L,
                    lastPlayedAt = 1_000L,
                ),
            ),
        )

        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(media(providerId, "movie", ContentType.MOVIE, "Movie refreshed", metadata = mapOf("tmdb_id" to "12345"))),
            preferIncomingWatchState = true,
        )

        val refreshed = requireNotNull(database.mediaById("$providerId:movie:movie"))
        assertEquals("Movie refreshed", refreshed.name)
        assertEquals(10_000L, refreshed.resumePositionMs)
        assertEquals(1_000L, refreshed.lastPlayedAt)
    }

    @Test
    fun incomingWatchStateMergeCanClearStaleLocalResume() {
        val providerId = database.saveProvider(ProviderProfile(name = "Jellyfin", type = ProviderType.JELLYFIN))
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 90_000L,
                    lastPlayedAt = 1_000L,
                ),
            ),
        )

        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(
                media(
                    providerId = providerId,
                    remoteId = "movie",
                    type = ContentType.MOVIE,
                    name = "Movie refreshed",
                    metadata = mapOf("tmdb_id" to "12345"),
                    resumePositionMs = 0L,
                    lastPlayedAt = 9_000L,
                ),
            ),
            preferIncomingWatchState = true,
        )

        val refreshed = requireNotNull(database.mediaById("$providerId:movie:movie"))
        assertEquals("Movie refreshed", refreshed.name)
        assertEquals(0L, refreshed.resumePositionMs)
        assertEquals(9_000L, refreshed.lastPlayedAt)
        assertTrue(database.resumeMedia(ContentType.MOVIE, providerId, limit = 20).isEmpty())
    }

    @Test
    fun aMovieIdReusedForAConflictingWorkCannotInheritItsPreviousResumeOrLateCallback() {
        val provider = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val original = media(provider, "reused", ContentType.MOVIE, "Movie",
            metadata = mapOf("tmdb_id" to "12345"))
        database.replaceCatalog(provider, emptyList(), listOf(original))
        assertTrue(database.toggleFavorite(original.id))
        database.updateHistory(original.id, 45_000L, 100_000L, false, 1_000L)
        val frozen = original.playbackProgressSourceSnapshot()
        val replacement = original.copy(name = "Another Movie", metadata = mapOf("tmdb_id" to "67890"))
        database.replaceCatalog(provider, emptyList(), listOf(replacement))

        val current = requireNotNull(database.mediaById(original.id))
        assertEquals("Another Movie", current.name)
        assertTrue(current.favorite)
        assertEquals(0L, current.resumePositionMs)
        assertNull(current.lastPlayedAt)
        assertNull(database.watchProgress(original.id))
        assertTrue(database.localPersonalizedFeed(true, 30).sections.isEmpty())
        assertNull(database.updateHistory(original.id, 55_000L, 100_000L, false, 2_000L, expectedSnapshot = frozen))
        assertNull(database.watchProgress(original.id))
    }

    @Test
    fun liveHistoryRecordsRecentlyWatchedWithoutSeekResume() {
        val providerId = database.saveProvider(ProviderProfile(name = "Live", type = ProviderType.XTREAM))
        val live = media(providerId, "news", ContentType.LIVE, "News HD", channelNumber = 101)
        val laterLive = media(providerId, "sports", ContentType.LIVE, "Sports HD", channelNumber = 102)
        database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(live, laterLive))

        database.updateHistory(live.id, positionMs = 0L, durationMs = 0L, ended = true, playedAt = 2_000L)
        database.updateHistory(laterLive.id, positionMs = 0L, durationMs = 0L, ended = true, playedAt = 1_000L)

        val refreshed = requireNotNull(database.mediaById(live.id))
        assertEquals(0L, refreshed.resumePositionMs)
        assertEquals(2_000L, refreshed.lastPlayedAt)
        assertEquals(
            listOf("News HD", "Sports HD"),
            database
                .queryMedia(
                    ContentType.LIVE,
                    LibraryFilter(providerId = providerId, sortMode = SortMode.RECENTLY_WATCHED),
                    limit = 30,
                )
                .filter { it.lastPlayedAt != null }
                .map(MediaEntry::name),
        )
    }

    @Test
    fun runtimeConfirmedFiniteLiveCatalogItemBecomesAResumeCandidate() {
        val providerId = database.saveProvider(ProviderProfile(name = "Mixed streams", type = ProviderType.M3U))
        val finiteStream = media(providerId, "finite", ContentType.LIVE, "Finite stream")
        database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(finiteStream))

        database.updateHistory(
            finiteStream.id,
            positionMs = 45_000L,
            durationMs = 180_000L,
            ended = false,
            playedAt = 5_000L,
        )

        val candidate = database.resumeMedia(ContentType.LIVE, providerId, limit = 20).single()
        assertEquals(finiteStream.id, candidate.id)
        assertEquals(45_000L, candidate.resumePositionMs)
        assertEquals(180_000L, candidate.durationMs)

        database.updateHistory(
            finiteStream.id,
            positionMs = 180_000L,
            durationMs = 180_000L,
            ended = true,
            playedAt = 6_000L,
        )
        assertTrue(database.resumeMedia(ContentType.LIVE, providerId, limit = 20).isEmpty())
    }

    @Test
    fun nearEndCheckpointKeepsDurablePositionUntilPlaybackActuallyEnds() {
        val providerId = database.saveProvider(ProviderProfile(name = "Movies", type = ProviderType.M3U))
        val entry = media(providerId, "near-end", ContentType.MOVIE, "Near end")
        database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(entry))

        database.updateHistory(
            entry.id,
            positionMs = 95_000L,
            durationMs = 100_000L,
            ended = false,
            playedAt = 5_000L,
        )

        val checkpoint = requireNotNull(database.watchProgress(entry.id))
        assertFalse(checkpoint.completed)
        assertEquals(95_000L, checkpoint.positionMs)
        assertEquals(95_000L, requireNotNull(database.mediaById(entry.id)).resumePositionMs)

        database.updateHistory(
            entry.id,
            positionMs = 100_000L,
            durationMs = 100_000L,
            ended = true,
            playedAt = 6_000L,
        )

        assertTrue(requireNotNull(database.watchProgress(entry.id)).completed)
        assertEquals(0L, requireNotNull(database.mediaById(entry.id)).resumePositionMs)
    }

    @Test
    fun seriesEpisodesPreserveFavoriteAndHistoryWhenRematerializedAfterCatalogRefresh() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.XTREAM))
        val series = media(providerId, "series-1", ContentType.SERIES, "Demo Series", favorite = true,
            metadata = mapOf("tmdb_id" to "4607"))
        val episode = Episode(
            id = "$providerId:episode:episode-1",
            providerId = providerId,
            seriesRemoteId = series.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Pilot",
            streamUrl = "https://example.invalid/series/episode-1.mp4",
            containerExtension = "mp4",
            durationMs = 600_000L,
        )
        database.replaceCatalog(providerId = providerId, categories = emptyList(), media = listOf(series))

        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(episode)))

        val materialized = requireNotNull(database.mediaById(episode.id))
        assertEquals(ContentType.EPISODE, materialized.type)
        assertEquals("episode-1", materialized.remoteId)
        assertEquals(series.id, materialized.metadata["series_id"])
        assertEquals(600_000L, materialized.durationMs)

        assertTrue(database.toggleFavorite(episode.id))
        database.updateHistory(
            episode.id,
            positionMs = 90_000L,
            durationMs = 600_000L,
            ended = false,
            playedAt = 12_000L,
        )
        val refreshedSeries = series.copy(name = "Demo Series Refreshed")
        database.replaceCatalog(
            providerId = providerId,
            categories = emptyList(),
            media = listOf(refreshedSeries),
        )
        val cachedAfterRootRefresh = requireNotNull(database.mediaById(episode.id))
        assertEquals(90_000L, cachedAfterRootRefresh.resumePositionMs)
        assertEquals(series.id, cachedAfterRootRefresh.metadata["series_id"])
        database.upsertSeriesEpisodes(
            refreshedSeries,
            mapOf(1 to listOf(episode.copy(name = "Pilot refreshed"))),
        )

        val refreshed = requireNotNull(database.mediaById(episode.id))
        assertEquals("Pilot refreshed", refreshed.name)
        assertTrue(refreshed.favorite)
        assertEquals(90_000L, refreshed.resumePositionMs)
        assertEquals(12_000L, refreshed.lastPlayedAt)
        val selectableEpisode = database.episodeQueue(refreshedSeries).single()
        assertEquals(90_000L, selectableEpisode.resumePositionMs)
        assertEquals(12_000L, selectableEpisode.lastPlayedAt)
        assertEquals(90_000L, selectableEpisode.watchProgress?.positionMs)
        assertFalse(selectableEpisode.watchProgress?.completed == true)

        database.updateHistory(
            episode.id,
            positionMs = 600_000L,
            durationMs = 600_000L,
            ended = true,
            playedAt = 13_000L,
        )
        database.upsertSeriesEpisodes(
            refreshedSeries,
            mapOf(1 to listOf(episode.copy(name = "Pilot watched"))),
        )

        val watchedEpisode = database.episodeQueue(refreshedSeries).single()
        assertEquals("Pilot watched", watchedEpisode.name)
        assertEquals(0L, watchedEpisode.resumePositionMs)
        assertEquals(13_000L, watchedEpisode.lastPlayedAt)
        assertEquals(600_000L, watchedEpisode.watchProgress?.positionMs)
        assertTrue(watchedEpisode.watchProgress?.completed == true)
    }

    @Test
    fun catalogServerProgressIsLocalFirstDurableOrderedAndIdempotentlyAcknowledged() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))

        val first = requireNotNull(database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 5_000L))
        val second = requireNotNull(database.updateHistory(entry.id, 20_000L, 100_000L, false, playedAt = 6_000L))
        val pending = database.pendingProgressMutations(providerId)

        assertTrue(first.queuedForServer)
        assertTrue(second.progress.playedAt > first.progress.playedAt)
        assertEquals(listOf(20_000L), pending.map { it.progress.positionMs })
        assertEquals(listOf("1:movie:movie"), pending.map { it.serverMediaId })
        assertTrue(database.claimProgressSyncSchedule(providerId))
        repeat(100) { assertFalse(database.claimProgressSyncSchedule(providerId)) }
        assertTrue(database.completeProgressSyncSchedule(providerId))
        assertFalse(database.claimProgressSyncSchedule(providerId))
        database.close()
        database = IptvDatabase(context)
        val persisted = database.pendingProgressMutations(providerId).single()
        assertEquals(second.progress.eventId, persisted.progress.eventId)
        assertTrue(database.acknowledgeProgressMutation(persisted))
        assertFalse(database.acknowledgeProgressMutation(persisted))
        assertFalse(database.completeProgressSyncSchedule(providerId))
    }

    @Test
    fun frequentOfflineCheckpointsCompactToOneAbsoluteMutationPerMedia() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val first = media(providerId, "first", ContentType.MOVIE, "First").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:first"),
        )
        val second = media(providerId, "second", ContentType.MOVIE, "Second").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:second"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(first, second))

        repeat(500) { index ->
            database.updateHistory(first.id, index * 1_000L, 600_000L, false, playedAt = 10_000L + index)
        }
        database.updateHistory(second.id, 2_000L, 600_000L, false, playedAt = 20_000L)

        val pending = database.pendingProgressMutations(providerId)
        assertEquals(2, pending.size)
        assertEquals(499_000L, pending.single { it.mediaId == first.id }.progress.positionMs)
        assertEquals(2_000L, pending.single { it.mediaId == second.id }.progress.positionMs)
    }

    @Test
    fun processDeathRecoveryClearsStaleEmptyClaimSoLaterWriteCanSchedule() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))
        database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 10_000L)
        assertTrue(database.claimProgressSyncSchedule(providerId))
        assertTrue(database.acknowledgeProgressMutation(database.pendingProgressMutations(providerId).single()))

        database.close()
        database = IptvDatabase(context)
        assertTrue(database.recoverProgressSyncSchedules().isEmpty())
        database.updateHistory(entry.id, 20_000L, 100_000L, false, playedAt = 20_000L)

        assertTrue(database.claimProgressSyncSchedule(providerId))
    }

    @Test
    fun providerDeletionCascadesProgressOutboxAndSchedulerClaim() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))
        database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 10_000L)
        assertTrue(database.claimProgressSyncSchedule(providerId))

        database.deleteProvider(providerId)

        assertTrue(database.providersWithPendingProgress().isEmpty())
        database.readableDatabase.rawQuery("SELECT COUNT(*) FROM progress_sync_schedule", null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0L, cursor.getLong(0))
        }
    }

    @Test
    fun canonicalAckHealsFarFutureClockAndAllowsNormalRemoteStateToWin() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))
        val year2099 = 4_070_908_800_000L
        val future = requireNotNull(database.updateHistory(entry.id, 10_000L, 100_000L, false, year2099))

        assertTrue(
            database.importRemoteProgress(
                future.progress.copy(positionMs = 10_000L, playedAt = 1_000_000L),
                forceMatchingEvent = true,
            ),
        )
        assertTrue(
            database.importRemoteProgress(
                WatchProgress(entry.id, 50_000L, 100_000L, false, 1_001_000L, "other-device"),
            ),
        )
        assertEquals(50_000L, database.mediaById(entry.id)?.resumePositionMs)
    }

    @Test
    fun accountProgressHydratesBeforeMediaAndIsAppliedWhenTheCatalogItemMaterializes() {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val localMediaId = "$providerId:episode:900"

        assertTrue(
            database.importRemoteProgress(
                progress = WatchProgress(
                    mediaId = localMediaId,
                    positionMs = 45_000L,
                    durationMs = 2_800_000L,
                    completed = false,
                    playedAt = 1_786_528_800_123L,
                    eventId = "remote-before-catalog",
                ),
                accountNamespace = accountNamespace,
                providerIdIfMediaIsMissing = providerId,
            ),
        )
        assertEquals(45_000L, database.watchProgress(localMediaId)?.positionMs)
        assertNull(database.mediaById(localMediaId))

        val episode = media(providerId, "900", ContentType.EPISODE, "Recovered episode").copy(
            metadata = mapOf("openiptv:server_id" to "1:episode:900"),
        )
        database.upsertMediaSnapshots(
            entries = listOf(episode),
            expectedPersonalizationNamespace = accountNamespace,
        )

        assertEquals(45_000L, database.mediaById(localMediaId)?.resumePositionMs)
        assertEquals("remote-before-catalog", database.watchProgress(localMediaId)?.eventId)
    }

    @Test
    fun nonServerProvidersRemainLocalOnly() {
        val providerId = database.saveProvider(ProviderProfile(name = "Playlist", type = ProviderType.M3U))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie")
        database.replaceCatalog(providerId, emptyList(), listOf(entry))

        val result = requireNotNull(database.updateHistory(entry.id, 10_000L, 100_000L, false))

        assertFalse(result.queuedForServer)
        assertTrue(database.providersWithPendingProgress().isEmpty())
        assertEquals(10_000L, database.mediaById(entry.id)?.resumePositionMs)
    }

    @Test
    fun remoteProgressCannotOverwriteNewerLocalStateOrResurrectANewerTombstone() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))
        val local = requireNotNull(database.updateHistory(entry.id, 60_000L, 100_000L, false, playedAt = 20_000L))

        assertFalse(
            database.importRemoteProgress(
                WatchProgress(entry.id, 10_000L, 100_000L, false, playedAt = 19_000L, eventId = "server-old"),
            ),
        )
        assertEquals(60_000L, database.mediaById(entry.id)?.resumePositionMs)
        val (_, tombstone) = requireNotNull(database.removeFromFeed(entry.id, playedAt = 21_000L))
        assertFalse(
            database.importRemoteProgress(
                WatchProgress(entry.id, 80_000L, 100_000L, false, playedAt = local.progress.playedAt, eventId = "server-stale"),
            ),
        )
        assertTrue(database.localPersonalizedFeed(true, 30).sections.isEmpty())
        assertTrue(tombstone.progress.removed)
    }

    @Test
    fun authoritativeRemoteSnapshotImportsPresentProgressSuppressesAbsenceAndAllowsReplay() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))
        database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 100L)
        assertTrue(database.acknowledgeProgressMutation(database.pendingProgressMutations(providerId).single()))

        // cacheRemoteFeed reconciles the membership snapshot before importing canonical progress.
        database.reconcileRemoteContinuationSnapshot(
            providerId = providerId,
            presentRootIds = setOf(entry.id),
            generatedAt = 300L,
            snapshotComplete = true,
        )
        assertTrue(
            database.importRemoteProgress(
                WatchProgress(entry.id, 50_000L, 100_000L, false, playedAt = 200L, eventId = "remote-50"),
            ),
        )
        assertEquals(50_000L, database.watchProgress(entry.id)?.positionMs)

        database.reconcileRemoteContinuationSnapshot(
            providerId = providerId,
            presentRootIds = emptySet(),
            generatedAt = 400L,
            snapshotComplete = true,
        )
        assertTrue(database.localPersonalizedFeed(true, 30).sections.isEmpty())

        assertTrue(
            database.importRemoteProgress(
                WatchProgress(entry.id, 70_000L, 100_000L, false, playedAt = 500L, eventId = "remote-replay"),
            ),
        )
        assertEquals(entry.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
    }

    @Test
    fun incompleteRemoteContinuationPageDoesNotSuppressLocallySyncedRowsOutsideItsLimit() {
        val providerId = database.saveProvider(ProviderProfile(name = "Server", type = ProviderType.CATALOG_SERVER))
        val entry = media(providerId, "movie", ContentType.MOVIE, "Movie").copy(
            metadata = mapOf("openiptv:server_id" to "1:movie:movie"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(entry))
        database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 100L)
        database.acknowledgeProgressMutation(database.pendingProgressMutations(providerId).single())

        database.reconcileRemoteContinuationSnapshot(
            providerId = providerId,
            presentRootIds = emptySet(),
            generatedAt = 200L,
            snapshotComplete = false,
        )

        assertEquals(entry.id, database.localPersonalizedFeed(true, 30).sections.single().items.single().media.id)
    }

    @Test
    fun offlineFeedPromotesNextEpisodeAndKeepsOneCardPerSeriesAcrossRestart() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.M3U))
        val series = media(providerId, "series", ContentType.SERIES, "Series")
        val episodes = (1..3).map { number ->
            Episode(
                id = "$providerId:episode:e$number",
                providerId = providerId,
                seriesRemoteId = series.remoteId,
                seasonNumber = 1,
                episodeNumber = number,
                name = "Episode $number",
                streamUrl = "https://example.invalid/e$number.mp4",
                durationMs = 100_000L,
            )
        }
        database.replaceCatalog(providerId, emptyList(), listOf(series))
        database.upsertSeriesEpisodes(series, mapOf(1 to episodes))
        database.updateHistory(episodes[0].id, 100_000L, 100_000L, true, playedAt = 10_000L)
        database.updateHistory(episodes[1].id, 40_000L, 100_000L, false, playedAt = 9_000L)

        database.close()
        database = IptvDatabase(context)
        val item = database.localPersonalizedFeed(true, 30).sections.single().items.single()

        assertEquals(FeedContinuationType.CONTINUE, item.continuationType)
        assertEquals(episodes[1].id, item.media.id)
        assertEquals(series.id, item.parentSeries?.id)
        assertEquals(episodes.map(Episode::id), item.episodeQueue.map(Episode::id))
    }

    @Test
    fun offlineNextPromotionSkipsAlreadyCompletedLaterEpisodes() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.M3U))
        val series = media(providerId, "series", ContentType.SERIES, "Series")
        val episodes = (1..3).map { number ->
            Episode(
                id = "$providerId:episode:e$number",
                providerId = providerId,
                seriesRemoteId = series.remoteId,
                seasonNumber = 1,
                episodeNumber = number,
                name = "Episode $number",
                streamUrl = "https://example.invalid/e$number.mp4",
                durationMs = 100_000L,
            )
        }
        database.replaceCatalog(providerId, emptyList(), listOf(series))
        database.upsertSeriesEpisodes(series, mapOf(1 to episodes))
        database.updateHistory(episodes[1].id, 100_000L, 100_000L, true, playedAt = 9_000L)
        database.updateHistory(episodes[0].id, 100_000L, 100_000L, true, playedAt = 10_000L)

        val item = database.localPersonalizedFeed(true, 30).sections.single().items.single()

        assertEquals(FeedContinuationType.NEXT, item.continuationType)
        assertEquals(episodes[2].id, item.media.id)
    }

    @Test
    fun removingLatestSeriesProgressDoesNotResurfaceAnOlderEpisode() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.M3U))
        val series = media(providerId, "series", ContentType.SERIES, "Series")
        val episodes = (1..2).map { number ->
            Episode(
                id = "$providerId:episode:e$number",
                providerId = providerId,
                seriesRemoteId = series.remoteId,
                seasonNumber = 1,
                episodeNumber = number,
                name = "Episode $number",
                streamUrl = "https://example.invalid/e$number.mp4",
                durationMs = 100_000L,
            )
        }
        database.replaceCatalog(providerId, emptyList(), listOf(series))
        database.upsertSeriesEpisodes(series, mapOf(1 to episodes))
        database.updateHistory(episodes[0].id, 20_000L, 100_000L, false, playedAt = 10_000L)
        database.updateHistory(episodes[1].id, 30_000L, 100_000L, false, playedAt = 20_000L)
        database.removeFromFeed(episodes[1].id, playedAt = 30_000L)

        assertTrue(database.localPersonalizedFeed(true, 30).sections.isEmpty())
    }

    @Test
    fun distinctSeriesRankingCannotBeCrowdedOutByOneLongHistory() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.M3U))
        val longSeries = media(providerId, "long", ContentType.SERIES, "Long Series")
        val shortSeries = media(providerId, "short", ContentType.SERIES, "Short Series")
        val longEpisodes = (1..120).map { number ->
            Episode(
                id = "$providerId:episode:long-$number",
                providerId = providerId,
                seriesRemoteId = longSeries.remoteId,
                seasonNumber = 1,
                episodeNumber = number,
                name = "Long $number",
                streamUrl = "https://example.invalid/long-$number.mp4",
                durationMs = 100_000L,
            )
        }
        val shortEpisode = Episode(
            id = "$providerId:episode:short-1",
            providerId = providerId,
            seriesRemoteId = shortSeries.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Short 1",
            streamUrl = "https://example.invalid/short-1.mp4",
            durationMs = 100_000L,
        )
        database.replaceCatalog(providerId, emptyList(), listOf(longSeries, shortSeries))
        database.upsertSeriesEpisodes(longSeries, mapOf(1 to longEpisodes))
        database.upsertSeriesEpisodes(shortSeries, mapOf(1 to listOf(shortEpisode)))
        longEpisodes.forEachIndexed { index, episode ->
            database.updateHistory(episode.id, 1_000L, 100_000L, false, playedAt = 10_000L + index)
        }
        database.updateHistory(shortEpisode.id, 2_000L, 100_000L, false, playedAt = 5_000L)

        val items = database.localPersonalizedFeed(true, 2).sections.single().items
        assertEquals(setOf(longSeries.id, shortSeries.id), items.mapNotNull { it.parentSeries?.id }.toSet())
    }

    @Test
    fun localPersonalizedFeedFiltersProviderBeforeApplyingLimit() {
        val firstProvider = database.saveProvider(ProviderProfile(name = "First", type = ProviderType.M3U))
        val selectedProvider = database.saveProvider(ProviderProfile(name = "Selected", type = ProviderType.M3U))
        val firstMovies = (1..30).map { index ->
            media(firstProvider, "first-$index", ContentType.MOVIE, "First $index")
        }
        val selectedMovies = (1..35).map { index ->
            media(selectedProvider, "selected-$index", ContentType.MOVIE, "Selected $index")
        }
        database.replaceCatalog(firstProvider, emptyList(), firstMovies)
        database.replaceCatalog(selectedProvider, emptyList(), selectedMovies)
        firstMovies.forEachIndexed { index, entry ->
            database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 10_000L + index)
        }
        selectedMovies.forEachIndexed { index, entry ->
            database.updateHistory(entry.id, 10_000L, 100_000L, false, playedAt = 1_000L + index)
        }

        val selected = database.localPersonalizedFeed(
            includeLocked = true,
            limit = 30,
            providerId = selectedProvider,
        ).sections.single().items

        assertEquals(30, selected.size)
        assertEquals(setOf(selectedProvider), selected.map { it.media.providerId }.toSet())
    }

    @Test
    fun successfulSeriesRefreshRetiresMissingEpisodesWithoutDeletingTheirProgress() {
        val providerId = database.saveProvider(ProviderProfile(name = "Series", type = ProviderType.M3U))
        val series = media(providerId, "series", ContentType.SERIES, "Series")
        val first = Episode(
            id = "$providerId:episode:e1",
            providerId = providerId,
            seriesRemoteId = series.remoteId,
            seasonNumber = 1,
            episodeNumber = 1,
            name = "Episode 1",
            streamUrl = "https://example.invalid/e1.mp4",
        )
        val removed = first.copy(
            id = "$providerId:episode:e2",
            episodeNumber = 2,
            name = "Episode 2",
            streamUrl = "https://example.invalid/e2.mp4",
        )
        database.replaceCatalog(providerId, emptyList(), listOf(series))
        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(first, removed)))
        database.updateHistory(removed.id, 10_000L, 100_000L, false, playedAt = 10_000L)

        database.upsertSeriesEpisodes(series, mapOf(1 to listOf(first)))

        assertEquals(listOf(first.id), database.episodeQueue(series).map(Episode::id))
        assertEquals(10_000L, database.watchProgress(removed.id)?.positionMs)
    }

    private fun recording(suffix: String) = Recording(
        mediaId = "media:$suffix",
        title = "Recording $suffix",
        sourceUri = "https://media.invalid/$suffix.ts",
        startAt = 0L,
        endAt = 60_000L,
    )

    private fun media(
        providerId: Long,
        remoteId: String,
        type: ContentType,
        name: String,
        hidden: Boolean = false,
        locked: Boolean = false,
        channelNumber: Int? = null,
        plot: String = "",
        favorite: Boolean = false,
        resumePositionMs: Long = 0L,
        durationMs: Long? = null,
        lastPlayedAt: Long? = null,
        metadata: Map<String, String> = emptyMap(),
    ): MediaEntry = MediaEntry(
        id = "$providerId:${type.name.lowercase()}:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = type,
        name = name,
        hidden = hidden,
        locked = locked,
        channelNumber = channelNumber,
        plot = plot,
        favorite = favorite,
        resumePositionMs = resumePositionMs,
        durationMs = durationMs,
        lastPlayedAt = lastPlayedAt,
        metadata = metadata,
    )

    private fun program(providerId: Long, channelId: String, title: String, startAt: Long, endAt: Long): Program =
        Program(
            id = "$providerId:$channelId:$startAt",
            providerId = providerId,
            channelId = channelId,
            title = title,
            startAt = startAt,
            endAt = endAt,
        )

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "open-iptv-db-test-${UUID.randomUUID()}").apply { mkdirs() }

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
        }
    }
}
