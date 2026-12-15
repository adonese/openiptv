package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.accountPersonalizationNamespace
import dev.mohamed.openiptv.account.accountViewerNamespace
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Household viewers share their account's providers but never each other's personalization. */
@RunWith(AndroidJUnit4::class)
class ViewerProfileIsolationTest {
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase
    private val issuer = "https://identity.example.test/realms/openiptv"
    private val main = accountPersonalizationNamespace(issuer, "subject-1")
    private val kids = accountViewerNamespace(issuer, "subject-1", "kids-1")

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
    fun viewerSharesProvidersButStartsBlankAndKeepsItsOwnFavorites() {
        database.switchPersonalizationUserState(main, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Account catalog", type = ProviderType.CATALOG_SERVER, serverUrl = "https://catalog.example.test"),
        )
        val first = movie(providerId, "first")
        val second = movie(providerId, "second")
        database.replaceCatalog(providerId, emptyList(), listOf(first, second))
        assertTrue(database.toggleFavorite(first.id, personalizationNamespace = main))

        database.registerViewerNamespace(kids, main)
        database.switchPersonalizationUserState(kids, seedFromLegacyIfNew = false)

        // The account provider and its catalog remain visible with unchanged ownership.
        assertEquals(listOf(providerId), database.providers().map(ProviderProfile::id))
        assertEquals(main, database.provider(providerId)?.ownerNamespace)
        assertEquals(kids, database.activePersonalizationUserStateNamespace())
        assertEquals(main, database.activeProviderOwnerNamespace())
        // A new viewer starts blank: nothing is copied from the primary viewer.
        assertFalse(requireNotNull(database.mediaById(first.id)).favorite)
        database.requireCapturedPersonalizationProvider(PersonalizationScope(providerId, kids))
        assertTrue(database.toggleFavorite(second.id, personalizationNamespace = kids))

        database.switchPersonalizationUserState(main, seedFromLegacyIfNew = false)
        assertTrue(requireNotNull(database.mediaById(first.id)).favorite)
        assertFalse(requireNotNull(database.mediaById(second.id)).favorite)

        database.switchPersonalizationUserState(kids, seedFromLegacyIfNew = false)
        assertFalse(requireNotNull(database.mediaById(first.id)).favorite)
        assertTrue(requireNotNull(database.mediaById(second.id)).favorite)
    }

    @Test
    fun viewerOwnershipIsDurableAndBoundToOneAccount() {
        database.registerViewerNamespace(kids, main, isKids = true)
        database.close()
        database = IptvDatabase(context)

        assertEquals(main, database.providerOwnerNamespaceFor(kids))
        // The Kids recommendation policy follows the captured namespace, never the session.
        assertTrue(database.isKidsViewerNamespace(kids))
        assertFalse(database.isKidsViewerNamespace(main))
        // Unmapped namespaces, including the primary viewer's original one, own themselves.
        assertEquals(main, database.providerOwnerNamespaceFor(main))
        val otherOwner = accountPersonalizationNamespace(issuer, "subject-2")
        assertThrows(IllegalStateException::class.java) { database.registerViewerNamespace(kids, otherOwner) }
    }

    @Test
    fun anotherAccountsViewerSeesNoneOfThisAccountsProviders() {
        database.switchPersonalizationUserState(main, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(name = "Account catalog", type = ProviderType.CATALOG_SERVER, serverUrl = "https://catalog.example.test"),
        )
        val otherOwner = accountPersonalizationNamespace(issuer, "subject-2")
        val otherKids = accountViewerNamespace(issuer, "subject-2", "kids-1")
        database.registerViewerNamespace(otherKids, otherOwner)
        database.switchPersonalizationUserState(otherKids, seedFromLegacyIfNew = false)

        assertTrue(database.providers().isEmpty())
        assertThrows(IllegalStateException::class.java) {
            database.requireCapturedPersonalizationProvider(PersonalizationScope(providerId, otherKids))
        }
    }

    private fun movie(providerId: Long, remoteId: String) = MediaEntry(
        id = "$providerId:MOVIE:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = ContentType.MOVIE,
        name = remoteId,
    )

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.cacheDir, "viewer-profile-db-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
        ): SQLiteDatabase = SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)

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
