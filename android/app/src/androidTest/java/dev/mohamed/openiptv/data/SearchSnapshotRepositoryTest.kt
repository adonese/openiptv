package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchSnapshotRepositoryTest {
    private lateinit var context: SearchDatabaseContext
    private lateinit var database: IptvDatabase
    private lateinit var repository: IptvRepository
    private lateinit var access: SearchAccountAccess
    private lateinit var executor: ExecutorService
    private var providerId = 0L

    @Before
    fun setUp() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        context = SearchDatabaseContext(base)
        database = IptvDatabase(context)
        executor = Executors.newFixedThreadPool(3)
        access = SearchAccountAccess()
        val settings = SettingsStore(base)
        val http = HttpClient(base) { false }
        val vault = object : ProviderSecretStore {
            override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Unused")
            override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Unused")
            override fun get(providerId: Long) = ProviderSecrets()
            override fun delete(providerId: Long) = Unit
        }
        repository = IptvRepository(
            context, database, vault, settings, ProviderFactory(base, settings, http) { access },
            personalizationHttp = http, accountCatalogAccess = { access },
        )
        repository.activateAccountPersonalization(ACCOUNT, 1L, false, recoverSchedules = false)
        providerId = database.saveProvider(
            ProviderProfile(name = "Search snapshot fixture", type = ProviderType.CATALOG_SERVER, serverUrl = BASE),
        )
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        runBlocking { stopBackgroundReads() }
        database.close()
        context.deleteAll()
    }

    @Test
    fun filteredFirstPageDoesNotConsumeTheVisibleResultBudget() = runBlocking {
        val hiddenChannel = MediaEntry(
            id = "$providerId:live:user-hidden", providerId = providerId, remoteId = "user-hidden",
            type = ContentType.LIVE, name = "Hidden by viewer",
        )
        database.upsertMediaSnapshots(listOf(hiddenChannel))
        database.writeHiddenChannelPreference(
            HiddenChannelPreference(
                scope = PersonalizationScope(providerId, ACCOUNT), mediaId = hiddenChannel.id,
                serverMediaId = "1:live:user-hidden", hidden = true, changedAt = 1L, eventId = "search-hidden",
            ),
            queueAccountSync = false,
        )
        access.read = { params ->
            if (params["cursor"] == null) page(
                movie("hidden").put("hidden", true), movie("locked").put("locked", true),
                movie("decoration").put("name", "### CHANNELS ###"),
                JSONObject().put("id", "1:live:user-hidden").put("provider_id", 1L).put("remote_id", "user-hidden")
                    .put("type", "LIVE").put("name", hiddenChannel.name),
                cursor = "visible-page",
            ) else page(movie("z-ranked-first"), movie("a-ranked-second"))
        }

        val snapshots = withTimeout(5_000L) {
            repository.searchSnapshots("fixture", providerId, limit = 2, includeLocked = false).toList()
        }

        assertEquals(2, access.requests.size)
        assertTrue(access.requests.all { it["include_locked"] == "false" })
        assertTrue(snapshots.first().items.isEmpty())
        assertEquals(listOf("z-ranked-first", "a-ranked-second"), snapshots.last().items.map(MediaEntry::remoteId))
        assertTrue(snapshots.last().isComplete)
    }

    @Test
    fun laterPageFailureRetainsPublishedCardsAndRemainsRetryable() = runBlocking {
        val snapshots = mutableListOf<SearchSnapshot>()
        access.read = { params ->
            if (params["cursor"] == null) page(movie("first"), cursor = "unavailable")
            else throw AccountCatalogHttpException(503, retryable = true)
        }

        val failure = runCatching {
            withTimeout(5_000L) {
                repository.searchSnapshots("fixture", providerId).collect { snapshots += it }
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertFalse(failure is CancellationException)
        assertEquals(2, access.requests.size)
        assertEquals(listOf("first"), snapshots.last().items.map(MediaEntry::remoteId))
        assertTrue(snapshots.none { it.isComplete })
    }

    @Test
    fun staleCursorRemovesTheOldPublishedSnapshotBeforeFailure() = runBlocking {
        assertSnapshotInvalidated {
            throw AccountCatalogHttpException(409, retryable = false, errorCode = "stale_cursor")
        }
    }

    @Test
    fun changedGenerationNeverPublishesAMixedRankedSnapshot() = runBlocking {
        assertSnapshotInvalidated { page(movie("new-generation"), generation = 2L) }
    }

    @Test
    fun configurationChangeWhilePageIsHeldRejectsThatPage() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = CompletableDeferred<Unit>()
        val snapshots = CopyOnWriteArrayList<SearchSnapshot>()
        access.read = { params ->
            if (params["cursor"] == null) page(movie("first"), cursor = "held")
            else {
                entered.complete(Unit)
                release.await()
                page(movie("stale-config"))
            }
        }
        val result = async {
            runCatching {
                repository.searchSnapshots("fixture", providerId).collect {
                    snapshots += it
                    if (it.items.isNotEmpty()) first.complete(Unit)
                }
            }.exceptionOrNull()
        }
        try {
            withTimeout(5_000L) { entered.await(); first.await() }
            val profile = requireNotNull(database.provider(providerId))
            database.saveProvider(profile.copy(name = "Reconfigured source"))
            release.complete(Unit)

            assertNotNull(withTimeout(5_000L) { result.await() })
            assertTrue(snapshots.none { snapshot -> snapshot.items.any { it.remoteId == "stale-config" } })
            assertNull(database.mediaById("$providerId:movie:stale-config"))
            assertTrue(snapshots.none { it.isComplete })
        } finally {
            release.complete(Unit)
            result.cancelAndJoin()
        }
    }

    @Test
    fun sameOwnerNewSessionRevokesPageAndQueuedCacheWriteWhileWriterIsHeld() = runBlocking {
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val writer = executor.submit {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL("UPDATE providers SET name=name WHERE id=?", arrayOf<Any>(providerId))
                writerEntered.countDown()
                check(releaseWriter.await(15, TimeUnit.SECONDS))
            } finally {
                db.endTransaction()
            }
        }
        val nextEntered = CompletableDeferred<Unit>()
        val releaseNext = CompletableDeferred<Unit>()
        val firstPublished = CompletableDeferred<Unit>()
        access.read = { params ->
            if (params["cursor"] == null) page(movie("not-yet-cached"), cursor = "held")
            else {
                nextEntered.complete(Unit)
                releaseNext.await()
                page(movie("old-session"))
            }
        }
        val snapshots = CopyOnWriteArrayList<SearchSnapshot>()
        val result = async {
            runCatching {
                repository.searchSnapshots("fixture", providerId).collect {
                    snapshots += it
                    if (it.items.isNotEmpty()) firstPublished.complete(Unit)
                }
            }.exceptionOrNull()
        }
        var transition: java.util.concurrent.Future<*>? = null
        try {
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))
            withTimeout(5_000L) { nextEntered.await(); firstPublished.await() }
            val firstId = "$providerId:movie:not-yet-cached"
            assertNull(database.mediaById(firstId))
            assertEquals(firstId, withTimeout(2_000L) { repository.cachedMedia(firstId) }?.id)
            assertEquals("The cache writer must still be blocked", 1L, releaseWriter.count)
            val queueLock = IptvRepository::class.java.getDeclaredField("searchMediaLock")
                .apply { isAccessible = true }.get(repository)
            val queued = IptvRepository::class.java.getDeclaredField("searchMediaToPersist")
                .apply { isAccessible = true }.get(repository) as Set<*>
            withTimeout(5_000L) {
                while (synchronized(queueLock) { firstId in queued }) delay(10L)
            }

            transition = executor.submit {
                repository.activateAccountPersonalization(ACCOUNT, 2L, false, recoverSchedules = false)
            }
            val generation = IptvRepository::class.java.getDeclaredField("accountReadGeneration")
                .apply { isAccessible = true }.get(repository) as AtomicLong
            withTimeout(5_000L) {
                while (generation.get() % 2L == 0L) delay(10L)
            }
            assertTrue(runCatching { repository.cachedMedia(firstId) }.exceptionOrNull() is CancellationException)
            releaseNext.complete(Unit)
            assertTrue(withTimeout(5_000L) { result.await() } is CancellationException)
            assertEquals(1L, releaseWriter.count)
            releaseWriter.countDown()
            writer.get(5, TimeUnit.SECONDS)
            transition.get(5, TimeUnit.SECONDS)
            // A new-session admission by the same serial actor proves the old queued writer has
            // finished; cancellation of the actor cannot accidentally make this assertion pass.
            access.read = { page(movie("new-session")) }
            withTimeout(5_000L) {
                repository.searchSnapshots("new session", providerId, limit = 1).toList()
                while (database.mediaById("$providerId:movie:new-session") == null) delay(10L)
            }

            assertEquals(ACCOUNT, repository.personalizationBoundary.value.namespace)
            assertEquals(2L, repository.personalizationBoundary.value.epoch)
            assertNull(database.mediaById(firstId))
            assertNull(database.mediaById("$providerId:movie:old-session"))
            assertNotNull(database.mediaById("$providerId:movie:new-session"))
            assertTrue(snapshots.none { it.isComplete })
        } finally {
            releaseNext.complete(Unit)
            releaseWriter.countDown()
            result.cancelAndJoin()
            writer.get(5, TimeUnit.SECONDS)
            transition?.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun favoritingAnUncachedSearchOfferAdmitsOnlyThatOfferAndQueuesItsAccountIdentity() = runBlocking {
        // Pause optional bulk admission so the selected action must make its own durable row.
        val cacheWorker = IptvRepository::class.java.getDeclaredField("searchPersistenceWorker")
            .apply { isAccessible = true }.get(repository) as Job
        cacheWorker.cancelAndJoin()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val writer = executor.submit {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL("UPDATE providers SET name=name WHERE id=?", arrayOf<Any>(providerId))
                writerEntered.countDown()
                check(releaseWriter.await(15, TimeUnit.SECONDS))
            } finally {
                db.endTransaction()
            }
        }
        try {
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))
            access.read = { page(movie("fresh-favorite"), movie("unselected")) }
            val snapshots = withTimeout(5_000L) {
                repository.searchSnapshots("fixture", providerId).toList()
            }
            val mediaId = "$providerId:movie:fresh-favorite"
            assertEquals(mediaId, snapshots.last().items.first().id)
            assertNull(database.mediaById(mediaId))
            val boundary = repository.personalizationBoundary.value
            val mutation = async { runCatching { repository.toggleFavorite(mediaId, expectedBoundary = boundary) } }
            try {
                assertNull("The IO mutation stays pending while SQLite is held",
                    kotlinx.coroutines.withTimeoutOrNull(250L) { mutation.await() })
                assertEquals(1L, releaseWriter.count)
                releaseWriter.countDown()
                writer.get(5, TimeUnit.SECONDS)

                assertTrue(withTimeout(5_000L) { mutation.await() }.getOrThrow())
                assertTrue(requireNotNull(database.mediaById(mediaId)).favorite)
                assertNull("Selecting one offer must not synchronously import unrelated search cards",
                    database.mediaById("$providerId:movie:unselected"))
                val queued = database.pendingAccountFavoriteMutations(PersonalizationScope(providerId, ACCOUNT)).single().mutation
                assertEquals(mediaId, queued.mediaId)
                assertEquals("1:movie:fresh-favorite", queued.serverMediaId)
                assertEquals(PersonalizationScope(providerId, ACCOUNT), queued.scope)
                assertEquals(AccountFavoriteOperation.PUT, queued.operation)
            } finally {
                releaseWriter.countDown()
                mutation.cancelAndJoin()
            }
        } finally {
            releaseWriter.countDown()
            writer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun admittedSearchOfferRefreshesAfterProviderRevisionChanges() = runBlocking {
        assertAdmittedSearchGrantInvalidated {
            val profile = requireNotNull(database.provider(providerId))
            database.saveProvider(profile.copy(name = "Updated admitted source"))
        }
    }

    @Test
    fun admittedSearchOfferRefreshesAfterSameOwnerSessionChanges() = runBlocking {
        assertAdmittedSearchGrantInvalidated {
            repository.activateAccountPersonalization(ACCOUNT, 2L, false, recoverSchedules = false)
        }
    }

    private suspend fun assertAdmittedSearchGrantInvalidated(changeAuthority: () -> Unit) = coroutineScope {
        val remoteId = "admitted-authority"
        val mediaId = "$providerId:movie:$remoteId"
        access.read = { page(movie(remoteId)) }
        withTimeout(5_000L) {
            repository.searchSnapshots("admitted", providerId).toList()
            // A completed selected action guarantees this offer has been admitted even if the
            // optional writer had not reached it yet. The grant must use this updated user state.
            assertTrue(repository.toggleFavorite(mediaId))
            assertTrue(requireNotNull(database.mediaById(mediaId)).favorite)
            assertTrue(requireNotNull(repository.media(mediaId)).favorite)
        }
        assertEquals("An admitted Search offer must not need a second metadata request", 1, access.requests.size)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        access.read = {
            entered.complete(Unit)
            release.await()
            movie(remoteId).toString()
        }
        changeAuthority()
        val lookup = async { repository.media(mediaId) }
        try {
            withTimeout(5_000L) { entered.await() }
            assertFalse("The old Search grant cannot satisfy a new authority", lookup.isCompleted)
            assertEquals(2, access.requests.size)
            release.complete(Unit)
            assertEquals(mediaId, withTimeout(5_000L) { lookup.await() }?.id)
            assertTrue(requireNotNull(database.mediaById(mediaId)).favorite)
        } finally {
            release.complete(Unit)
            lookup.cancelAndJoin()
        }
    }

    @Test
    fun filteredCatalogWithAnEndlessCursorIsBounded() = runBlocking {
        val maximumRequests = 24
        access.read = {
            val request = access.requests.size
            assertTrue("Endless pagination must stop before requesting page 25", request <= maximumRequests)
            // Stay below the 1,200-row scan budget so only the independent page ceiling can
            // terminate this response stream. Full DTO throughput is not this test contract.
            page(movie("filtered-$request").put("hidden", true), cursor = "page-$request")
        }

        val snapshots = withTimeout(10_000L) {
            repository.searchSnapshots("fixture", providerId, limit = 2).toList()
        }

        assertEquals(maximumRequests, access.requests.size)
        assertEquals("50", access.requests.first()["limit"])
        assertTrue(access.requests.drop(1).all { it["limit"] == "250" })
        assertTrue(snapshots.last().items.isEmpty())
        assertTrue(snapshots.last().isComplete)
    }

    private suspend fun assertSnapshotInvalidated(next: suspend () -> String) {
        access.read = { params ->
            if (params["cursor"] == null) page(movie("old-generation"), cursor = "old-cursor") else next()
        }
        val snapshots = mutableListOf<SearchSnapshot>()

        val failure = runCatching {
            withTimeout(5_000L) {
                repository.searchSnapshots("fixture", providerId).collect { snapshots += it }
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(listOf("old-generation"), snapshots.first().items.map(MediaEntry::remoteId))
        assertTrue("The stale snapshot must be cleared while the retry failure is surfaced", snapshots.last().items.isEmpty())
        assertTrue(snapshots.none { it.isComplete })
        assertEquals(2, access.requests.size)
    }

    private suspend fun stopBackgroundReads() {
        val scope = IptvRepository::class.java.getDeclaredField("guideRequestScope")
            .apply { isAccessible = true }.get(repository) as CoroutineScope
        withTimeout(5_000L) { scope.coroutineContext[Job]?.cancelAndJoin() }
    }

    private class SearchAccountAccess : AccountCatalogAccess {
        val requests = CopyOnWriteArrayList<Map<String, String>>()
        @Volatile var read: suspend (Map<String, String>) -> String = { page() }
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == BASE
        override fun activeNamespace(catalogBaseUrl: String) = ACCOUNT
        override fun isActive(namespace: String) = namespace == ACCOUNT
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            val params = URI(url).rawQuery.orEmpty().split('&').filter(String::isNotBlank).associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }
            requests += params
            return AccountCatalogResponse(ACCOUNT, read(params))
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
            error("Search must not write through account transport")
    }

    private class SearchDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "search-snapshot-test-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
        fun deleteAll() = root.deleteRecursively()
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val BASE = "https://search-snapshot.invalid"
        private fun movie(id: String) = JSONObject().put("id", "1:movie:$id").put("provider_id", 1L).put("remote_id", id)
            .put("type", "MOVIE").put("name", id).put("stream_url", "https://video.invalid/$id.mp4")
        private fun page(vararg entries: JSONObject, cursor: String = "", generation: Long = 1L) = JSONObject()
            .put("items", JSONArray(entries.toList())).put("next_cursor", cursor)
            .put("catalog_generation", generation).toString()
    }
}
