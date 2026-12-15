package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.RemoteHiddenChannelPreference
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
class HiddenChannelPersistenceTest {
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
    fun localProviderPreferenceSurvivesCatalogReplacementAndDatabaseReopen() {
        val providerId = database.saveProvider(ProviderProfile(name = "Local", type = ProviderType.M3U))
        val channel = channel(providerId, "news")
        database.replaceCatalog(providerId, emptyList(), listOf(channel))

        assertTrue(
            database.writeHiddenChannelPreference(
                HiddenChannelPreference(
                    scope = PersonalizationScope(providerId, LEGACY_PERSONALIZATION_NAMESPACE),
                    mediaId = channel.id,
                    serverMediaId = "",
                    hidden = true,
                    changedAt = 1_000L,
                    eventId = "local-hide-1",
                ),
                queueAccountSync = false,
            ),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(channel.copy(name = "News refreshed")))
        assertTrue(requireNotNull(database.mediaById(channel.id)).userHidden)
        assertTrue(database.queryMedia(ContentType.LIVE, LibraryFilter(), limit = 10).isEmpty())
        assertEquals(
            listOf(channel.id),
            database.queryMedia(
                ContentType.LIVE,
                LibraryFilter(showHidden = true),
                limit = 10,
            ).map(MediaEntry::id),
        )

        database.close()
        database = IptvDatabase(context)

        assertTrue(requireNotNull(database.mediaById(channel.id)).userHidden)
        assertEquals(
            true,
            database.hiddenChannelPreference(providerId, channel.id)?.hidden,
        )
    }

    @Test
    fun accountPreferenceIsNamespacedQueuedAndReconciledWithCanonicalTombstone() {
        val account = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val otherAccount = "acct-fedcba9876543210fedcba9876543210fedcba9876543210"
        database.switchPersonalizationUserState(account, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Account catalog",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )

        val channel = channel(providerId, "sports").copy(
            metadata = mapOf("openiptv:server_id" to "1:LIVE:sports"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(channel))
        val scope = PersonalizationScope(providerId, account)

        assertTrue(
            database.writeHiddenChannelPreference(
                HiddenChannelPreference(
                    scope = scope,
                    mediaId = channel.id,
                    serverMediaId = "1:LIVE:sports",
                    hidden = true,
                    changedAt = 2_000L,
                    eventId = "account-hide-1",
                ),
                queueAccountSync = true,
            ),
        )
        val pending = database.pendingHiddenChannelMutations(scope).single()
        assertEquals(HiddenChannelOperation.UPSERT, pending.operation)
        assertTrue(requireNotNull(database.mediaById(channel.id)).userHidden)

        database.switchPersonalizationUserState(otherAccount, seedFromLegacyIfNew = false)
        assertNull(database.mediaById(channel.id))
        assertThrows(IllegalStateException::class.java) {
            database.hiddenChannelPreference(providerId, channel.id, otherAccount)
        }
        // A worker can finish the exact queue item captured under its original owner.
        database.recordHiddenChannelMutationAttempt(pending)
        assertEquals(1, database.pendingHiddenChannelMutations(scope).single().attemptCount)
        database.switchPersonalizationUserState(account, seedFromLegacyIfNew = false)
        assertTrue(requireNotNull(database.mediaById(channel.id)).userHidden)

        assertTrue(database.acknowledgeHiddenChannelMutation(pending))
        assertEquals(
            1,
            database.mergeRemoteHiddenChannelPreferences(
                scope,
                listOf(
                    RemoteHiddenChannelPreference(
                        serverMediaId = "1:LIVE:sports",
                        hidden = false,
                        changedAt = 3_000L,
                        eventId = "account-unhide-2",
                    ),
                ),
            ),
        )
        assertFalse(requireNotNull(database.mediaById(channel.id)).userHidden)
        assertFalse(requireNotNull(database.hiddenChannelPreference(providerId, channel.id, account)).hidden)
    }

    @Test
    fun largeSnapshotBatchPreservesHideAndUnhidePreferencesAcrossAccountSwitches() {
        val account = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val otherAccount = "acct-fedcba9876543210fedcba9876543210fedcba9876543210"
        database.switchPersonalizationUserState(account, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Account catalog", type = ProviderType.CATALOG_SERVER),
        )

        val channels = (1..405).map { channel(providerId, "channel-$it") }
        database.replaceCatalog(providerId, emptyList(), channels)
        val hidden = channels.first()
        val unhidden = channels.last()
        listOf(hidden to true, unhidden to false).forEach { (entry, hide) ->
            database.writeHiddenChannelPreference(
                HiddenChannelPreference(
                    scope = PersonalizationScope(providerId, account),
                    mediaId = entry.id,
                    serverMediaId = "",
                    hidden = hide,
                    changedAt = 1_000L,
                    eventId = "preference-${entry.remoteId}",
                ),
                queueAccountSync = false,
            )
        }

        // Incoming flags disagree with both the hide and the durable unhide tombstone.
        val refreshed = channels.map { it.copy(userHidden = it.id == unhidden.id) }
        database.upsertMediaSnapshots(refreshed, expectedPersonalizationNamespace = account)
        assertTrue(requireNotNull(database.mediaById(hidden.id)).userHidden)
        assertFalse(requireNotNull(database.mediaById(unhidden.id)).userHidden)

        database.switchPersonalizationUserState(otherAccount, seedFromLegacyIfNew = false)
        assertThrows(IllegalStateException::class.java) {
            database.upsertMediaSnapshots(channels, expectedPersonalizationNamespace = otherAccount)
        }
        assertNull(database.mediaById(hidden.id))

        database.switchPersonalizationUserState(account, seedFromLegacyIfNew = false)
        database.upsertMediaSnapshots(refreshed, expectedPersonalizationNamespace = account)
        assertTrue(requireNotNull(database.mediaById(hidden.id)).userHidden)
        assertFalse(requireNotNull(database.mediaById(unhidden.id)).userHidden)
    }

    @Test
    fun migrationFromSixteenAddsMaterializedColumnAndDurablePreferenceTables() {
        database.close()
        val path = context.getDatabasePath("open_iptv.db")
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.CREATE_IF_NECESSARY).use { legacy ->
            legacy.createLegacyProvidersTable(version = 16)
            legacy.createLegacyMediaTable(version = 16)
            legacy.createLegacyMediaUserStateTable(version = 16)
            legacy.version = 16
        }

        database = IptvDatabase(context)
        val db = database.readableDatabase
        val mediaColumns = db.rawQuery("PRAGMA table_info(media)", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
        }
        val hiddenTables = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'hidden_channel_%'",
            null,
        ).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

        assertTrue("user_hidden" in mediaColumns)
        assertEquals(setOf("hidden_channel_preferences", "hidden_channel_outbox"), hiddenTables)
        assertEquals(IptvDatabase.DATABASE_VERSION, db.version)
    }

    private fun channel(providerId: Long, remoteId: String) = MediaEntry(
        id = "$providerId:LIVE:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = remoteId,
    )

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.cacheDir, "hidden-channel-db-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }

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

        override fun deleteDatabase(name: String): Boolean = getDatabasePath(name).delete()

        fun deleteAll() {
            root.deleteRecursively()
        }
    }
}
