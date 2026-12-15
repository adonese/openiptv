package dev.mohamed.openiptv.provider

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.IptvDatabase
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PreparedProviderSecret
import dev.mohamed.openiptv.data.ProviderReadTimeoutException
import dev.mohamed.openiptv.data.ProviderSecretStore
import dev.mohamed.openiptv.data.SettingsStore
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogBrowseTimeoutTest {
    @Test
    fun allProvidersCanonicalCatalogSnapshotTimesOutAndRetainsCachedCards() =
        assertBrowseTimesOut { repository, _ ->
            repository.librarySnapshotPage(ContentType.MOVIE, LibraryFilter(), pageSize = 30)
        }

    @Test
    fun selectedCatalogNextPageTimesOut() = assertBrowseTimesOut { repository, providerId ->
        repository.libraryMediaPage(
            ContentType.MOVIE, LibraryFilter(providerId = providerId), pageSize = 30, cursor = "next",
        )
    }

    @Test
    fun selectedCatalogCategoryLookupTimesOut() = assertBrowseTimesOut { repository, providerId ->
        repository.categories(providerId, ContentType.MOVIE)
    }

    @Test
    fun selectedCatalogSearchTimesOut() = assertBrowseTimesOut { repository, providerId ->
        repository.search("movie", providerId)
    }

    private fun assertBrowseTimesOut(request: suspend (IptvRepository, Long) -> Unit) = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val context = BrowseDatabaseContext(base)
        val database = IptvDatabase(context)
        try {
            StalledProviderServer().use { server ->
                val providerId = database.saveProvider(
                    ProviderProfile(name = "Slow catalog", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                )
                val cached = MediaEntry(
                    id = "$providerId:movie:cached", providerId = providerId, remoteId = "cached",
                    type = ContentType.MOVIE, name = "Cached movie",
                )
                database.replaceCatalog(providerId, emptyList(), listOf(cached))
                val settings = SettingsStore(base)
                val http = HttpClient(base)
                val repository = IptvRepository(
                    context = context,
                    database = database,
                    vault = BrowseSecretStore(),
                    settings = settings,
                    providerFactory = ProviderFactory(base, settings, http),
                    personalizationHttp = http,
                    providerUiReadTimeoutMs = 1_000L,
                )

                val failure = runCatching {
                    withTimeout(5_000L) { request(repository, providerId) }
                }.exceptionOrNull()

                assertTrue("The UI budget must be reported as a read failure: $failure", failure is ProviderReadTimeoutException)
                assertEquals(0L, server.responseStarted.count)
                assertTrue("The timed-out response must close", server.connectionClosed.await(2, TimeUnit.SECONDS))
                assertEquals(cached.name, database.mediaById(cached.id)?.name)
            }
        } finally {
            database.close()
            context.deleteAll()
        }
    }

    private class BrowseSecretStore : ProviderSecretStore {
        override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Unused")
        override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Unused")
        override fun get(providerId: Long) = ProviderSecrets(username = "fixture", password = "fixture")
        override fun delete(providerId: Long) = Unit
    }

    private class BrowseDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.cacheDir, "browse-timeout-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getDatabasePath(name: String) = File(root, name)

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openDatabase(
            getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler,
        )

        fun deleteAll() { root.deleteRecursively() }
    }
}
