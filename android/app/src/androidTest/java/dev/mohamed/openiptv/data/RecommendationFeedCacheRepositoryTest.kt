package dev.mohamed.openiptv.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AuthException
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.AccountSyncTargetsUnavailableException
import dev.mohamed.openiptv.provider.ProviderFactory
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.os.Handler
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.json.JSONArray

@RunWith(AndroidJUnit4::class)
class RecommendationFeedCacheRepositoryTest {
    private lateinit var base: Context
    private lateinit var context: TempDatabaseContext
    private lateinit var database: IptvDatabase

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext
        context = TempDatabaseContext(base)
        database = IptvDatabase(context)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteAll()
    }

    @Test
    fun ownedReadSuspendsBeforeWaitingForAccountDatabaseLock() {
        val repo = repository()
        val field = IptvRepository::class.java.getDeclaredField("personalizationAccountLock")
        field.isAccessible = true
        val lock = requireNotNull(field.get(repo))
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mainContinued = CountDownLatch(1)
        val readFinished = CountDownLatch(1)
        val holder = Thread {
            synchronized(lock) {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }.apply { start() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var responsive = false
        try {
            assertTrue(held.await(2, TimeUnit.SECONDS))
            Handler(Looper.getMainLooper()).post {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        repo.providersSnapshot()
                    } finally {
                        readFinished.countDown()
                    }
                }
                mainContinued.countDown()
            }
            responsive = mainContinued.await(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            holder.join(2_000)
            assertTrue(readFinished.await(5, TimeUnit.SECONDS))
            scope.cancel()
        }
        assertTrue("An account database lock must not block remote input on Main", responsive)
    }

    @Test
    fun missingAccountProgressIsRetainedLocallyWhileOtherHistoryAndFavoritesSync() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        val accepted = hashSetOf<String>()
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String) = account
            override fun isActive(namespace: String) = namespace == account
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                assertEquals(account, expectedNamespace)
                val body = if ("/favorites" in url) {
                    """{"items":[{"media_id":"700:movie:good"}]}"""
                } else """{"items":[]}"""
                return AccountCatalogResponse(account, body)
            }
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
                assertEquals(account, expectedNamespace)
                val request = JSONObject(body)
                val progress = request.optJSONArray("progress")
                if (progress != null && (0 until progress.length()).any {
                    progress.getJSONObject(it).getString("media_id") == "700:movie:missing"
                }) throw AccountCatalogHttpException(404, retryable = false)
                val results = JSONArray()
                for ((field, kind) in mapOf("progress" to "progress", "favorites" to "favorite")) {
                    val items = request.optJSONArray(field) ?: continue
                    repeat(items.length()) { index ->
                        val event = items.getJSONObject(index).getString("event_id")
                        accepted += event
                        results.put(JSONObject().put("event_id", event).put("kind", kind).put("accepted", true))
                    }
                }
                return AccountCatalogResponse(account, JSONObject().put("results", results).toString())
            }
        }
        val repo = repository(access)
        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val providerId = database.saveProvider(provider("https://catalog.example.test"))
        val media = listOf("good", "missing").map { id ->
            dev.mohamed.openiptv.domain.MediaEntry(
                id = "$providerId:movie:$id", providerId = providerId, remoteId = id,
                type = dev.mohamed.openiptv.domain.ContentType.MOVIE, name = id,
                metadata = mapOf("openiptv:server_id" to "700:movie:$id"),
            )
        }
        database.replaceCatalog(providerId, emptyList(), media)
        media.forEach { database.updateHistory(it.id, 25_000L, 100_000L, false, 5_000L, accountNamespace = account) }
        val missingCheckpoint = database.watchProgress(media.last().id)
        database.toggleFavorite(media.first().id, personalizationNamespace = account)
        database.queueCurrentFavoritesForAccount(providerId, account, "install", "session")
        val expected = database.pendingProgressMutations(providerId, account)
            .filter { it.mediaId == media.first().id }.map { it.progress.eventId }.toSet() +
            database.pendingAccountFavoriteMutations(PersonalizationScope(providerId, account)).map { it.mutation.eventId }

        repo.drainProgressOutbox(providerId, account)

        assertEquals(expected, accepted)
        assertTrue(database.pendingProgressMutations(providerId, account).isEmpty())
        assertTrue(database.pendingAccountFavoriteMutations(PersonalizationScope(providerId, account)).isEmpty())
        assertEquals(missingCheckpoint, database.watchProgress(media.last().id))
        assertEquals(1, database.accountSynchronizationCounts(account).quarantinedProgressFailures)
        assertTrue(requireNotNull(database.mediaById(media.first().id)).favorite)
    }

    @Test
    fun missingPreferencesKeepTheirOriginalRowsWhileProgressAndLaterFavoritesSync() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        val access = MissingTargetSyncAccess(account) { it.contains("missing") }
        val repo = repository(access)
        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val providerId = database.saveProvider(provider("https://catalog.example.test"))
        val scope = PersonalizationScope(providerId, account)
        val movies = (0 until 25).map { "a-missing-$it" } + listOf("z-good", "subtitle-missing", "subtitle-good")
        val media = movies.map { syncMedia(providerId, it) } +
            listOf("live-missing", "live-good").map { syncMedia(providerId, it, live = true) }
        database.replaceCatalog(providerId, emptyList(), media)
        media.filter { it.remoteId.startsWith("a-missing-") || it.remoteId == "z-good" }.forEach {
            database.toggleFavorite(it.id, personalizationNamespace = account)
        }
        database.queueCurrentFavoritesForAccount(providerId, account, "install", "session")
        database.updateHistory("$providerId:movie:z-good", 25_000L, 100_000L, false, 5_000L, accountNamespace = account)
        for (id in listOf("subtitle-missing", "subtitle-good")) {
            database.queueSubtitlePreference(dev.mohamed.openiptv.subtitle.SubtitlePreference(
                namespace = account, mediaId = "$providerId:movie:$id",
                kind = dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind.OFF,
                changedAt = 10_000L, eventId = id,
            ))
        }
        for (id in listOf("live-missing", "live-good")) {
            database.writeHiddenChannelPreference(
                HiddenChannelPreference(scope, "$providerId:live:$id", "700:live:$id", true, 10_000L, id),
                queueAccountSync = true,
            )
        }
        val originalFavorites = database.pendingAccountFavoriteMutations(scope)
        val originalSubtitles = database.pendingSubtitlePreferences(scope)
        val originalHidden = database.pendingHiddenChannelMutations(scope)
        val expectedAccepted = setOf(
            database.pendingProgressMutations(providerId, account).single().progress.eventId,
            originalFavorites.single { it.mutation.serverMediaId.endsWith(":z-good") }.mutation.eventId,
            "subtitle-good", "live-good",
        )

        val failure = runCatching { repo.drainProgressOutbox(providerId, account) }.exceptionOrNull()

        assertTrue("Missing preferences should request a deferred retry", failure is AccountSyncTargetsUnavailableException)
        assertEquals(expectedAccepted, access.accepted)
        assertTrue(database.pendingProgressMutations(providerId, account).isEmpty())
        val pendingFavorites = database.pendingAccountFavoriteMutations(scope)
        assertEquals(
            originalFavorites.filter { it.mutation.serverMediaId.contains("missing") }.map { it.mutation.eventId }.toSet(),
            pendingFavorites.map { it.mutation.eventId }.toSet(),
        )
        assertTrue("Missing rows must be attempted only once per bounded drain", pendingFavorites.all { it.attemptCount == 1 })
        assertEquals(
            originalSubtitles.single { it.serverMediaId.contains("missing") }.preference,
            database.pendingSubtitlePreferences(scope).single().preference,
        )
        assertEquals(
            originalHidden.single { it.preference.serverMediaId.contains("missing") }.preference,
            database.pendingHiddenChannelMutations(scope).single().preference,
        )
        assertTrue(pendingFavorites.all { requireNotNull(database.mediaById(it.mutation.mediaId)).favorite })
        assertTrue(requireNotNull(database.mediaById("$providerId:live:live-missing")).userHidden)
        assertEquals(0, database.accountSynchronizationCounts(account).quarantinedProgressFailures)
    }

    @Test
    fun aMissingSyncRouteRetainsProgressAndPreferencesWithoutQuarantineOrAcknowledgements() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        val access = MissingTargetSyncAccess(account) { true }
        val repo = repository(access)
        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val providerId = database.saveProvider(provider("https://catalog.example.test"))
        val media = syncMedia(providerId, "one")
        val scope = PersonalizationScope(providerId, account)
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        database.updateHistory(media.id, 25_000L, 100_000L, false, 5_000L, accountNamespace = account)
        database.toggleFavorite(media.id, personalizationNamespace = account)
        database.queueCurrentFavoritesForAccount(providerId, account, "install", "session")
        val checkpoint = database.watchProgress(media.id)
        val progressEvent = database.pendingProgressMutations(providerId, account).single().progress.eventId
        val favoriteEvent = database.pendingAccountFavoriteMutations(scope).single().mutation.eventId

        val failure = runCatching { repo.drainProgressOutbox(providerId, account) }.exceptionOrNull()

        assertTrue(failure is AccountSyncTargetsUnavailableException)
        assertTrue(access.accepted.isEmpty())
        assertEquals(progressEvent, database.pendingProgressMutations(providerId, account).single().progress.eventId)
        assertEquals(favoriteEvent, database.pendingAccountFavoriteMutations(scope).single().mutation.eventId)
        assertEquals(checkpoint, database.watchProgress(media.id))
        assertTrue(requireNotNull(database.mediaById(media.id)).favorite)
        assertEquals(0, database.accountSynchronizationCounts(account).quarantinedProgressFailures)
        assertEquals(0, access.reads)
        assertEquals("A missing route must stop after isolating this two-item batch", 3, access.requests)
    }

    @Test
    fun aLargeMissingFavoriteBacklogMakesForwardProgressAcrossBoundedRetries() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        val access = MissingTargetSyncAccess(account) { it.contains("missing") }
        val repo = repository(access)
        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val providerId = database.saveProvider(provider("https://catalog.example.test"))
        val scope = PersonalizationScope(providerId, account)
        val media = ((0 until 200).map { "a-missing-$it" } + "z-good").map { syncMedia(providerId, it) }
        database.replaceCatalog(providerId, emptyList(), media)
        media.forEach { database.toggleFavorite(it.id, personalizationNamespace = account) }
        database.queueCurrentFavoritesForAccount(providerId, account, "install", "session")
        val good = database.pendingAccountFavoriteMutations(scope, limit = 500)
            .single { it.mutation.serverMediaId.endsWith(":z-good") }

        repeat(10) {
            val before = access.requests
            val failure = runCatching { repo.drainPersonalizationOutbox(scope) }.exceptionOrNull()
            assertTrue(failure is AccountSyncTargetsUnavailableException)
            assertTrue(access.accepted.isEmpty())
            assertEquals("No-success recovery stops after one 20-item batch", 39, access.requests - before)
        }
        val pending = database.pendingAccountFavoriteMutations(scope, limit = 500)
        assertEquals(201, pending.size)
        assertEquals(0, pending.single { it.mutation.eventId == good.mutation.eventId }.attemptCount)
        assertTrue("A retry must not repeatedly select the same missing head", pending
            .filter { it.mutation.eventId != good.mutation.eventId }.all { it.attemptCount == 1 })

        val next = runCatching { repo.drainPersonalizationOutbox(scope) }.exceptionOrNull()

        assertTrue(next is AccountSyncTargetsUnavailableException)
        assertEquals(setOf(good.mutation.eventId), access.accepted)
        assertEquals(200, database.pendingAccountFavoriteMutations(scope, limit = 500).size)
        assertTrue(requireNotNull(database.mediaById(good.mutation.mediaId)).favorite)
    }

    @Test
    fun lazyEpisodeProgressRetriesAfterTheSeriesEpisodeListMaterializes() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        var episodeLoaded = false
        var writes = 0
        var acceptedEvent = ""
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String) = account
            override fun isActive(namespace: String) = namespace == account
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                val body = if (url.contains("/episodes")) {
                    episodeLoaded = true
                    """{"items":[{"id":"700:episode:one","series_remote_id":"show","season_number":1,"episode_number":1,"name":"Episode one"}],
                        "exact_work":{"revision":1,"root":{"id":"700:series:show","provider_id":700,"media_type":"SERIES",
                        "remote_id":"show","name":"Show","canonical_title":"show","current_generation":1},
                        "root_ids":["700:series:show"],"witnesses":[{"media_type":"SERIES","canonical_title":"show"}]}}"""
                } else """{"items":[]}"""
                return AccountCatalogResponse(account, body)
            }
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
                writes++
                if (!episodeLoaded) throw AccountCatalogHttpException(404, retryable = false)
                val progress = JSONObject(body).getJSONArray("progress").getJSONObject(0)
                acceptedEvent = progress.getString("event_id")
                assertEquals("700:episode:one", progress.getString("media_id"))
                assertEquals(25_000L, progress.getLong("position_ms"))
                return AccountCatalogResponse(account, JSONObject().put("results", JSONArray().put(
                    JSONObject().put("event_id", acceptedEvent).put("kind", "progress").put("accepted", true),
                )).toString())
            }
        }
        val repo = repository(access)
        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val providerId = database.saveProvider(provider("https://catalog.example.test"))
        val parent = dev.mohamed.openiptv.domain.MediaEntry(
            id = "$providerId:series:show", providerId = providerId, remoteId = "show",
            type = dev.mohamed.openiptv.domain.ContentType.SERIES, name = "Show",
            metadata = mapOf("openiptv:server_id" to "700:series:show"),
        )
        val episode = parent.copy(
            id = "$providerId:episode:one", remoteId = "one", type = dev.mohamed.openiptv.domain.ContentType.EPISODE,
            metadata = mapOf("openiptv:server_id" to "700:episode:one", "series_id" to parent.id, "series_remote_id" to "show"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(parent, episode))
        val checkpoint = requireNotNull(database.updateHistory(
            episode.id, 25_000L, 100_000L, false, 5_000L, accountNamespace = account,
        )).progress

        repo.drainProgressOutbox(providerId, account)

        assertEquals(2, writes)
        assertEquals(checkpoint.eventId, acceptedEvent)
        assertEquals(checkpoint, database.watchProgress(episode.id))
        assertTrue(database.pendingProgressMutations(providerId, account).isEmpty())
        assertEquals(0, database.accountSynchronizationCounts(account).quarantinedProgressFailures)
    }

    @Test
    fun failedLazyEpisodeRecoveryCannotKeepAnAlreadyAcceptedFavoriteInTheOutbox() = runBlocking {
        for (status in listOf(404, 503)) {
            val account = "acct-" + (if (status == 404) "a" else "b").repeat(48)
            var episodeReads = 0
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String) = account
                override fun isActive(namespace: String) = namespace == account
                override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                    assertEquals(account, expectedNamespace)
                    if (url.contains("/episodes")) {
                        episodeReads++
                        throw AccountCatalogHttpException(status, retryable = status == 503)
                    }
                    return AccountCatalogResponse(account, """{"items":[]}""")
                }
                override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
                    assertEquals(account, expectedNamespace)
                    val request = JSONObject(body)
                    if (request.has("progress")) throw AccountCatalogHttpException(404, retryable = false)
                    val favorite = request.getJSONArray("favorites").getJSONObject(0)
                    return AccountCatalogResponse(account, JSONObject().put("results", JSONArray().put(
                        JSONObject().put("event_id", favorite.getString("event_id"))
                            .put("kind", "favorite").put("accepted", true),
                    )).toString())
                }
            }
            val repo = repository(access)
            repo.activateAccountPersonalization(account, status.toLong(), seedFromLegacyIfNew = false, recoverSchedules = false)
            val providerId = database.saveProvider(provider("https://catalog.example.test"))
            val parent = dev.mohamed.openiptv.domain.MediaEntry(
                id = "$providerId:series:show", providerId = providerId, remoteId = "show",
                type = dev.mohamed.openiptv.domain.ContentType.SERIES, name = "Show",
                metadata = mapOf("openiptv:server_id" to "700:series:show"),
            )
            val episode = parent.copy(
                id = "$providerId:episode:one", remoteId = "one", type = dev.mohamed.openiptv.domain.ContentType.EPISODE,
                metadata = mapOf("openiptv:server_id" to "700:episode:one", "series_id" to parent.id, "series_remote_id" to "show"),
            )
            val movie = syncMedia(providerId, "good")
            database.replaceCatalog(providerId, emptyList(), listOf(parent, episode, movie))
            val checkpoint = requireNotNull(database.updateHistory(
                episode.id, 25_000L, 100_000L, false, 5_000L, accountNamespace = account,
            )).progress
            database.toggleFavorite(movie.id, personalizationNamespace = account)
            database.queueCurrentFavoritesForAccount(providerId, account, "install", "session")

            val failure = runCatching { repo.drainProgressOutbox(providerId, account) }.exceptionOrNull()

            assertEquals(1, episodeReads)
            assertTrue(database.pendingAccountFavoriteMutations(PersonalizationScope(providerId, account)).isEmpty())
            assertEquals(checkpoint, database.watchProgress(episode.id))
            if (status == 503) {
                assertTrue(failure is dev.mohamed.openiptv.network.HttpException)
                assertEquals(checkpoint.eventId, database.pendingProgressMutations(providerId, account).single().progress.eventId)
                assertEquals(0, database.accountSynchronizationCounts(account).quarantinedProgressFailures)
            } else {
                assertNull(failure)
                assertTrue(database.pendingProgressMutations(providerId, account).isEmpty())
                assertEquals(1, database.accountSynchronizationCounts(account).quarantinedProgressFailures)
            }
        }
    }

    @Test
    fun managedCatalogRevisionKeepsPendingAccountProgressButRebindingClearsIt() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String) = account
            override fun isActive(namespace: String) = namespace == account
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse = error("No network expected")
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse = error("No network expected")
        }
        val secrets = ProviderSecrets(customHeaders = mapOf("X-OpenIPTV-Provider-ID" to "700", "X-OpenIPTV-Provider-Revision" to "1"))
        val repo = repository(access, secrets)
        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val providerId = database.saveProvider(provider("https://catalog.example.test"))
        val media = dev.mohamed.openiptv.domain.MediaEntry(
            id = "$providerId:movie:one", providerId = providerId, remoteId = "one",
            type = dev.mohamed.openiptv.domain.ContentType.MOVIE, name = "One",
            metadata = mapOf("openiptv:server_id" to "700:movie:one"),
        )
        database.replaceCatalog(providerId, emptyList(), listOf(media))
        database.updateHistory(media.id, 25_000L, 100_000L, false, 5_000L, accountNamespace = account)
        val pending = database.pendingProgressMutations(providerId, account).single()

        repo.saveManagedProvider(requireNotNull(database.provider(providerId)), secrets.copy(
            customHeaders = secrets.customHeaders + ("X-OpenIPTV-Provider-Revision" to "2"),
        ), account)

        assertNull(database.mediaById(media.id))
        assertEquals(listOf(pending), database.pendingProgressMutations(providerId, account))
        assertEquals(pending.progress, database.watchProgress(media.id))
        repo.saveManagedProvider(requireNotNull(database.provider(providerId)), secrets.copy(
            customHeaders = secrets.customHeaders + ("X-OpenIPTV-Provider-ID" to "701"),
        ), account)
        assertTrue(database.pendingProgressMutations(providerId, account).isEmpty())
    }

    @Test
    fun providerStateAndManualSavesFollowThePublishedAccountBoundary() = runBlocking {
        val account = "acct-" + "a".repeat(48)
        val guestId = database.saveProvider(provider("https://guest.example.test"))
        database.switchPersonalizationUserState(account, false)
        val accountId = database.saveProvider(provider("https://account.example.test"))
        database.switchPersonalizationUserState(LEGACY_PERSONALIZATION_NAMESPACE, false)
        val repo = repository()
        repo.initialize()
        val guestBoundary = repo.personalizationBoundary.value
        assertEquals(listOf(guestId), repo.providers.value.map { it.id })

        repo.activateAccountPersonalization(account, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        assertEquals(account, repo.personalizationBoundary.value.namespace)
        assertEquals(account, repo.durablePersonalizationNamespace())
        assertEquals(listOf(accountId), repo.providers.value.map { it.id })
        assertEquals(listOf(accountId), repo.providersSnapshot().map { it.id })
        assertNull(repo.providerSnapshot(guestId))
        assertNull(repo.providerConfiguration(guestId))
        var rejected = false
        try {
            repo.saveProvider(provider("https://stale-edit.example.test"), ProviderSecrets(),
                syncImmediately = false, expectedBoundary = guestBoundary)
        } catch (_: CancellationException) {
            rejected = true
        }
        assertTrue("A save captured before account switch must be rejected", rejected)
        assertEquals(listOf(accountId), repo.providersSnapshot().map { it.id })
        repo.deactivateAccountPersonalization(account)
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repo.personalizationBoundary.value.namespace)
        assertEquals(listOf(guestId), repo.providers.value.map { it.id })
        assertNull(repo.providerConfiguration(accountId))
    }

    @Test
    fun accountHomeAndFreshnessCachesRejectForeignScopesAndLateWrites() {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        val query = "home-v2?limit=12"
        val entryA = AccountHomeCacheEntry("\"home-a\"", "{\"owner\":\"a\"}", 1_000L)
        val entryB = AccountHomeCacheEntry("\"home-b\"", "{\"owner\":\"b\"}", 2_000L)
        val stampA = RecommendationRefreshState(query, "snapshot-a", 1_000L, 1_000L, 0L)
        val stampB = stampA.copy(snapshotId = "snapshot-b")
        database.switchPersonalizationUserState(accountA, false)
        val scopeA = PersonalizationScope(database.saveProvider(provider("https://same.example.test")), accountA)
        database.replaceAccountHomeCache(scopeA, query, entryA)
        database.replaceRecommendationRefreshState(scopeA, stampA)
        database.switchPersonalizationUserState(accountB, false)
        val scopeB = PersonalizationScope(database.saveProvider(provider("https://same.example.test")), accountB)
        database.replaceAccountHomeCache(scopeB, query, entryB)
        database.replaceRecommendationRefreshState(scopeB, stampB)

        // The original account scope cannot be replayed; changing just its namespace
        // cannot claim the old provider either. Reject writes before replacing any cache.
        for (foreign in listOf(scopeA, scopeA.copy(profileId = accountB), scopeB.copy(profileId = accountA))) {
            assertNull(database.accountHomeCache(foreign, query))
            assertNull(database.recommendationRefreshState(foreign))
            assertThrows(IllegalStateException::class.java) {
                database.replaceAccountHomeCache(foreign, query, entryA)
            }
            assertThrows(IllegalStateException::class.java) {
                database.replaceRecommendationRefreshState(foreign, stampA)
            }
        }
        database.close()
        database = IptvDatabase(context)
        assertEquals(entryB, database.accountHomeCache(scopeB, query))
        assertEquals(stampB, database.recommendationRefreshState(scopeB))
        assertNull(database.accountHomeCache(scopeA, query))
        database.switchPersonalizationUserState(accountA, false)
        assertEquals(entryA, database.accountHomeCache(scopeA, query))
        assertEquals(stampA, database.recommendationRefreshState(scopeA))
        assertNull(database.accountHomeCache(scopeB, query))
        database.switchPersonalizationUserState(LEGACY_PERSONALIZATION_NAMESPACE, false)
        assertNull(database.accountHomeCache(scopeA, query))
        assertNull(database.accountHomeCache(scopeB, query))
        assertNull(database.recommendationRefreshState(scopeA))
        assertNull(database.recommendationRefreshState(scopeB))
    }

    @Test
    fun rejectedAuthorizationClearsRemoteShelvesWithoutRemovingFavorites() = runBlocking {
        val namespace = "acct-" + "a".repeat(48)
        database.switchPersonalizationUserState(namespace, false)
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            var failure: RuntimeException? = null
            val requests = AtomicInteger()
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String) = namespace
                override fun isActive(namespace: String) = namespace == activeNamespace("")
                override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = null
                override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                    requests.incrementAndGet()
                    failure?.let { throw it }
                    return AccountCatalogResponse(namespace, server.accountFeedBody(),
                        headers = mapOf("etag" to listOf("\"authorized-home\"")))
                }
            }
            val providerId = database.saveProvider(provider(server.baseUrl))
            val scope = PersonalizationScope(providerId, namespace)
            val repo = repository(access)
            repo.activateAccountPersonalization(namespace, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
            for (denial in listOf(AccountCatalogHttpException(401, false),
                AccountCatalogHttpException(403, false), AuthException("Sign-in required", false))) {
                failure = null
                val authorized = repo.remotePersonalizedFeed(forceRemote = true)
                assertEquals(listOf("work-one", "work-two"), authorized.recommendationWorkIds())
                val mediaId = authorized.sections.first().items.first().media.id
                if (database.mediaById(mediaId)?.favorite != true) {
                    database.toggleFavorite(mediaId, personalizationNamespace = namespace)
                }
                failure = denial
                val beforeDenial = requests.get()
                // Repeating without force must revalidate, never reuse the formerly fresh stamp.
                for (force in listOf(true, false)) {
                    var caught: Throwable? = null
                    try { repo.remotePersonalizedFeed(forceRemote = force) } catch (error: RuntimeException) { caught = error }
                    assertTrue("Authorization rejection must propagate", caught === denial)
                    assertTrue(repo.localPersonalizedFeed().recommendationWorkIds().isEmpty())
                    assertNull(database.lastCompleteRecommendationSnapshot(scope))
                    assertNull(database.recommendationRefreshState(scope))
                    for (table in listOf("account_home_cache", "recommendation_sections", "recommendation_items")) {
                        database.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE provider_id=?",
                            arrayOf(providerId.toString())).use { cursor ->
                            assertTrue(cursor.moveToFirst())
                            assertEquals(0L, cursor.getLong(0))
                        }
                    }
                    assertTrue(database.mediaById(mediaId)?.favorite == true)
                }
                assertEquals(beforeDenial + 2, requests.get())
            }
        }
    }

    @Test
    fun largeAccountHomeRetainsItsValidatorAcrossRestartAndRevalidatesWithoutRewriting() = runBlocking {
        val namespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        database.switchPersonalizationUserState(namespace, false)
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            val body = JSONObject(server.accountFeedBody()).apply {
                val template = getJSONArray("sections").getJSONObject(0).getJSONArray("items").getJSONObject(0)
                put("sections", JSONArray((0 until 35).map { row ->
                    JSONObject().put("id", "row-$row").put("title", "Shelf $row")
                        .put("items", JSONArray((0 until 30).map { index ->
                            JSONObject(template.toString()).apply {
                                put("id", "item-$index")
                                put("canonical_work_id", "work-$index")
                                put("offer_id", "offer-$index")
                                put("rank", index)
                                put("row_index", row)
                                getJSONObject("media").apply {
                                    put("id", "1:movie:$index")
                                    put("remote_id", "$index")
                                    put("name", "Movie $index")
                                    put("plot", "A catalog description قصة 🎬. ".repeat(100))
                                }
                            }
                        }))
                }))
            }.toString()
            assertTrue(body.toByteArray(Charsets.UTF_8).size > 2_618_789)
            val requests = AtomicInteger()
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String) = namespace
                override fun isActive(namespace: String) = namespace == activeNamespace("")
                override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = null
                override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                    assertEquals(namespace, expectedNamespace)
                    return if (requests.incrementAndGet() == 1) {
                        AccountCatalogResponse(namespace, body, headers = mapOf("etag" to listOf("\"large-home\"")))
                    } else {
                        assertEquals("\"large-home\"", headers["If-None-Match"])
                        AccountCatalogResponse(namespace, "", statusCode = 304)
                    }
                }
            }
            val providerId = database.saveProvider(provider(server.baseUrl))
            val repo = repository(access)
            repo.activateAccountPersonalization(namespace, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
            val first = repo.remotePersonalizedFeed()
            assertFalse(first.refreshFailed)
            assertEquals(35, first.sections.size)
            assertEquals(30, first.sections.sumOf { it.items.size })
            val scope = PersonalizationScope(providerId, namespace)
            assertEquals(1_050, database.lastCompleteRecommendationSnapshot(scope)?.snapshot?.sections?.sumOf { it.items.size })
            val committed = requireNotNull(database.lastCompleteRecommendationSnapshot(scope)).storedAt
            database.close()
            database = IptvDatabase(context)
            val restarted = repository(access)
            restarted.activateAccountPersonalization(namespace, 2L, seedFromLegacyIfNew = false, recoverSchedules = false)
            assertEquals(first.recommendationWorkIds(), restarted.localPersonalizedFeed().recommendationWorkIds())
            val queryKey = requireNotNull(database.recommendationRefreshState(scope)).queryKey
            assertEquals(body, database.accountHomeCache(scope, queryKey)?.responseBody)
            database.writableDatabase.execSQL("CREATE TEMP TRIGGER reject_large_home_rewrite BEFORE INSERT ON recommendation_items BEGIN SELECT RAISE(ABORT,'snapshot rewrite'); END")
            val revalidated = restarted.remotePersonalizedFeed(forceRemote = true)
            assertFalse(revalidated.refreshFailed)
            assertEquals(first.recommendationWorkIds(), revalidated.recommendationWorkIds())
            assertEquals(committed, database.lastCompleteRecommendationSnapshot(scope)?.storedAt)
            assertEquals(2, requests.get())
        }
    }

    @Test
    fun unchangedAccountHomeDoesNotRewriteMediaOrSnapshotRows() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        database.switchPersonalizationUserState(accountNamespace, false)
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            val requests = AtomicInteger()
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
                override fun isActive(namespace: String): Boolean = namespace == accountNamespace
                override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = null
                override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                    assertTrue("/v1/me/home?" in url)
                    assertEquals(accountNamespace, expectedNamespace)
                    return if (requests.incrementAndGet() == 1) {
                        AccountCatalogResponse(accountNamespace, server.accountFeedBody(), headers = mapOf("etag" to listOf("\"home-v2\"")))
                    } else {
                        assertEquals("\"home-v2\"", headers["If-None-Match"])
                        AccountCatalogResponse(accountNamespace, "", statusCode = 304)
                    }
                }
            }
            val providerId = database.saveProvider(provider(server.baseUrl))
            val repo = repository(access)
            repo.activateAccountPersonalization(accountNamespace, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
            val first = repo.remotePersonalizedFeed()
            assertFalse(first.refreshFailed)
            assertEquals(listOf("work-one", "work-two"), first.recommendationWorkIds())
            val scope = PersonalizationScope(providerId, accountNamespace)
            val committed = requireNotNull(database.lastCompleteRecommendationSnapshot(scope)).storedAt
            val triggers = listOf("reject_recommendation_rewrite", "reject_media_insert", "reject_media_update")
            database.writableDatabase.execSQL("CREATE TEMP TRIGGER ${triggers[0]} BEFORE INSERT ON recommendation_items BEGIN SELECT RAISE(ABORT,'snapshot rewrite'); END")
            database.writableDatabase.execSQL("CREATE TEMP TRIGGER ${triggers[1]} BEFORE INSERT ON media BEGIN SELECT RAISE(ABORT,'media insert'); END")
            database.writableDatabase.execSQL("CREATE TEMP TRIGGER ${triggers[2]} BEFORE UPDATE ON media BEGIN SELECT RAISE(ABORT,'media update'); END")
            try {
                val unchanged = repo.remotePersonalizedFeed(forceRemote = true)
                assertFalse(unchanged.refreshFailed)
                assertEquals(first.recommendationWorkIds(), unchanged.recommendationWorkIds())
                assertEquals(committed, database.lastCompleteRecommendationSnapshot(scope)?.storedAt)
                assertEquals(2, requests.get())
                assertEquals(0, server.feedRequests.get())
            } finally {
                triggers.forEach { database.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $it") }
            }
        }
    }

    @Test
    fun unchangedAccountHomeRestoresTheRequestedQueryAfterAnotherQueryReplacesTheSnapshot() = runBlocking {
        val namespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        database.switchPersonalizationUserState(namespace, false)
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            val requests = AtomicInteger()
            val fullBody = server.accountFeedBody()
            val filteredBody = JSONObject(fullBody).apply {
                getJSONArray("sections").getJSONObject(0).getJSONArray("items").remove(1)
            }.toString()
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = namespace
                override fun isActive(namespace: String): Boolean = namespace == activeNamespace("")
                override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = null
                override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                    return when (requests.incrementAndGet()) {
                        1 -> AccountCatalogResponse(namespace, fullBody, headers = mapOf("etag" to listOf("\"full\"")))
                        2 -> AccountCatalogResponse(namespace, filteredBody, headers = mapOf("etag" to listOf("\"filtered\"")))
                        else -> {
                            assertTrue("include_locked=true" in url)
                            assertEquals("\"full\"", headers["If-None-Match"])
                            AccountCatalogResponse(namespace, "", statusCode = 304)
                        }
                    }
                }
            }
            database.saveProvider(provider(server.baseUrl))
            val repo = repository(access)
            repo.activateAccountPersonalization(namespace, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
            assertEquals(listOf("work-one", "work-two"), repo.remotePersonalizedFeed(includeLocked = true).recommendationWorkIds())
            assertEquals(listOf("work-one"), repo.remotePersonalizedFeed(includeLocked = false).recommendationWorkIds())
            val restored = repo.remotePersonalizedFeed(includeLocked = true)
            assertFalse(restored.refreshFailed)
            assertEquals(listOf("work-one", "work-two"), restored.recommendationWorkIds())
            assertEquals(restored.recommendationWorkIds(), repo.localPersonalizedFeed().recommendationWorkIds())
            assertEquals(3, requests.get())
        }
    }

    @Test
    fun sameAccountReauthenticationRejectsAnOldEpochResponseBeforeAnyCacheWrite() = runBlocking {
        val namespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        database.switchPersonalizationUserState(namespace, false)
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = namespace
                override fun isActive(namespace: String): Boolean = true
                override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = null
                override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                    started.complete(Unit)
                    release.await()
                    return AccountCatalogResponse(namespace, server.accountFeedBody())
                }
            }
            val providerId = database.saveProvider(provider(server.baseUrl))
            val repo = repository(access)
            repo.activateAccountPersonalization(namespace, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
            val oldRequest = async { repo.remotePersonalizedFeed(forceRemote = true) }
            started.await()
            repo.activateAccountPersonalization(namespace, 2L, seedFromLegacyIfNew = false, recoverSchedules = false)
            release.complete(Unit)
            var cancelled = false
            try { oldRequest.await() } catch (_: CancellationException) { cancelled = true }
            assertTrue(cancelled)
            assertNull(database.lastCompleteRecommendationSnapshot(PersonalizationScope(providerId, namespace)))
            assertNull(database.recommendationRefreshState(PersonalizationScope(providerId, namespace)))
        }
    }

    @Test
    fun failureWithoutAnySnapshotRemainsFailedDuringBackoff() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            database.saveProvider(provider(server.baseUrl))
            server.failFeed = true
            val repo = repository()
            assertTrue(repo.remotePersonalizedFeed().refreshFailed)
            val requests = server.feedRequests.get()
            val retry = repo.remotePersonalizedFeed()
            assertTrue(retry.refreshFailed)
            assertTrue(retry.recommendationWorkIds().isEmpty())
            assertEquals(requests, server.feedRequests.get())
        }
    }

    @Test
    fun firstPaintAndReopenReuseFreshDurableFeedUntilExplicitRefresh() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L).use { server ->
            database.saveProvider(provider(server.baseUrl))
            repository().remotePersonalizedFeed()
            assertEquals(1, server.feedRequests.get())
            database.close()
            database = IptvDatabase(context)
            val restarted = repository()
            assertEquals(listOf("work-one", "work-two"), restarted.localPersonalizedFeed().recommendationWorkIds())
            assertEquals(1, server.feedRequests.get())
            restarted.remotePersonalizedFeed()
            restarted.remotePersonalizedFeed()
            assertEquals(1, server.feedRequests.get())
            restarted.remotePersonalizedFeed(forceRemote = true)
            assertEquals(2, server.feedRequests.get())
        }
    }

    @Test
    fun concurrentRefreshesShareOneTransportAndFailureHasDurableBackoff() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L, delayMillis = 300L).use { server ->
            database.saveProvider(provider(server.baseUrl))
            val repository = repository()
            coroutineScope {
                (1..8).map { async { repository.remotePersonalizedFeed(forceRemote = true) } }.awaitAll()
            }
            assertEquals(1, server.feedRequests.get())
            server.failFeed = true
            assertTrue(repository.remotePersonalizedFeed(forceRemote = true).refreshFailed)
            val failedCount = server.feedRequests.get()
            assertTrue(repository.remotePersonalizedFeed().refreshFailed)
            assertEquals(failedCount, server.feedRequests.get())
            database.close()
            database = IptvDatabase(context)
            assertTrue(repository().remotePersonalizedFeed().refreshFailed)
            assertEquals(failedCount, server.feedRequests.get())
        }
    }

    @Test
    fun nextPageReturnsNewItemsWithoutReplacingTheCompleteFirstPage() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L, paginated = true).use { server ->
            val providerId = database.saveProvider(provider(server.baseUrl))
            val repository = repository()
            val first = repository.remotePersonalizedFeed()
            val cursor = requireNotNull(first.sections.first { it.id == "recommended_for_you" }.nextCursor)
            assertEquals(providerId, decodeRecommendationCursor(cursor)?.providerId)
            val page = repository.remotePersonalizedFeedPage(cursor)
            assertEquals(listOf("work-three"), page.recommendationWorkIds())
            assertEquals(listOf("work-one", "work-two"), repository.localPersonalizedFeed().recommendationWorkIds())
            assertEquals(2, server.feedRequests.get())
        }
    }

    @Test
    fun multipleProvidersRetainEveryCardThroughCachedFirstPaintAndUnevenPages() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(now, now + 600_000L, feedPages = listOf(listOf("a", "b"), listOf("e", "f"), listOf("h")), cursorPrefix = "first").use { firstServer ->
            FeedServer(now, now + 600_000L, feedPages = listOf(listOf("c", "d"), listOf("g")), cursorPrefix = "second").use { secondServer ->
                val firstProvider = database.saveProvider(provider(firstServer.baseUrl))
                val secondProvider = database.saveProvider(provider(secondServer.baseUrl))
                val repo = repository()
                val first = repo.remotePersonalizedFeed(limit = 2)
                assertEquals(listOf("work-a", "work-c", "work-b", "work-d"), first.recommendationWorkIds())
                // The same lossless merge must be used on first paint after a process restart.
                assertEquals(first.recommendationWorkIds(), repository().localPersonalizedFeed(limit = 2).recommendationWorkIds())
                val firstCursor = requireNotNull(first.sections.single().nextCursor)
                assertEquals(listOf(firstProvider, secondProvider), recommendationCursorOwners(firstCursor)?.map { it.providerId })

                val second = repo.remotePersonalizedFeedPage(firstCursor, limit = 2)
                assertEquals(listOf("work-e", "work-g", "work-f"), second.recommendationWorkIds())
                val secondCursor = requireNotNull(second.sections.single().nextCursor)
                assertEquals(listOf(firstProvider), recommendationCursorOwners(secondCursor)?.map { it.providerId })

                val last = repo.remotePersonalizedFeedPage(secondCursor, limit = 2)
                assertEquals(listOf("work-h"), last.recommendationWorkIds())
                assertNull(last.sections.single().nextCursor)
                val all = first.recommendationWorkIds() + second.recommendationWorkIds() + last.recommendationWorkIds()
                assertEquals(('a'..'h').map { "work-$it" }, all.sorted())
                assertEquals(all.size, all.distinct().size)
                assertEquals(listOf(null, "first-1", "first-2"), firstServer.requestedCursors.toList())
                assertEquals(listOf(null, "second-1"), secondServer.requestedCursors.toList())
                assertEquals(first.recommendationWorkIds(), repo.localPersonalizedFeed(limit = 2).recommendationWorkIds())
            }
        }
    }

    @Test
    fun versionSeventeenMigrationPreservesRowsAndRemovesGlobalWorkUniqueness() {
        val providerId = database.saveProvider(provider("http://127.0.0.1:1"))
        database.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath("open_iptv.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { legacy ->
            legacy.execSQL("DROP INDEX recommendation_items_work")
            legacy.execSQL("CREATE UNIQUE INDEX recommendation_items_work ON recommendation_items(provider_id, profile_id, canonical_work_id)")
            legacy.execSQL("DROP TABLE recommendation_refresh_state")
            // Rebuild just the two v17 cache tables. No DROP COLUMN: older Android SQLite lacks it.
            legacy.execSQL("ALTER TABLE recommendation_items RENAME TO old_cache_items")
            legacy.execSQL("ALTER TABLE recommendation_sections RENAME TO old_cache_sections")
            legacy.execSQL("CREATE TABLE recommendation_sections AS SELECT provider_id, profile_id, section_id, title, position FROM old_cache_sections")
            legacy.execSQL("CREATE TABLE recommendation_items AS SELECT provider_id, profile_id, section_id, item_id, delivery_id, canonical_work_id, offer_id, playable_media_id, position, rank, reason_code, reason_parameters_json, allowed_actions_json FROM old_cache_items")
            legacy.execSQL("DROP TABLE old_cache_items")
            legacy.execSQL("DROP TABLE old_cache_sections")
            legacy.execSQL("CREATE UNIQUE INDEX recommendation_items_work ON recommendation_items(provider_id, profile_id, canonical_work_id)")
            legacy.execSQL("INSERT INTO recommendation_sections VALUES($providerId, 'default', 'row', 'Row', 0)")
            legacy.execSQL("INSERT INTO recommendation_items VALUES($providerId, 'default', 'row', 'item', 'delivery', 'work', 'offer', 'media', 0, 0, 'EXPLORE', '{}', '[]')")
            legacy.version = 17
        }
        database = IptvDatabase(context)
        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        database.readableDatabase.rawQuery("SELECT source_section_id, source_row_index, item_id FROM recommendation_items", null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("", cursor.getString(0))
            assertTrue(cursor.isNull(1))
            assertEquals("item", cursor.getString(2))
        }
        database.readableDatabase.rawQuery("PRAGMA index_info(recommendation_items_work)", null).use { cursor ->
            val columns = buildList { while (cursor.moveToNext()) add(cursor.getString(2)) }
            assertEquals(listOf("provider_id", "profile_id", "section_id", "canonical_work_id"), columns)
        }
    }

    @Test
    fun completedPlaybackStaysExcludedFromOfflineRecommendationCache() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(generatedAt = now, expiresAt = now + 60_000L).use { server ->
            database.saveProvider(provider(server.baseUrl))
            val online = repository().remotePersonalizedFeed()
            val watched = online.sections.flatMap { it.items }.first { it.canonicalWorkId == "work-one" }
            database.updateHistory(watched.media.id, 100_000L, 100_000L, ended = true, playedAt = now + 1)
            database.close()
            database = IptvDatabase(context)
            server.failFeed = true
            assertEquals(listOf("work-two"), repository().remotePersonalizedFeed().recommendationWorkIds())
        }
    }

    @Test
    fun serverFailureAfterReopenUsesSnapshotThenReconcilesCatalogAndSuppression() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(generatedAt = now, expiresAt = now + 60_000L).use { server ->
            val providerId = database.saveProvider(provider(server.baseUrl))
            val online = repository().remotePersonalizedFeed()
            assertEquals(listOf("work-one", "work-two"), online.recommendationWorkIds())
            assertEquals(listOf(0, 0), online.recommendationRowIndexes())
            assertNotNull(
                database.lastCompleteRecommendationSnapshot(
                    PersonalizationScope(providerId, LEGACY_PERSONALIZATION_NAMESPACE),
                ),
            )

            // Reopening the database models an application restart; the server then becomes
            // unavailable, forcing the repository through its durable snapshot path.
            database.close()
            database = IptvDatabase(context)
            server.failFeed = true
            val restartedOffline = repository().remotePersonalizedFeed(forceRemote = true)
            assertEquals(listOf("work-one", "work-two"), restartedOffline.recommendationWorkIds())
            assertEquals(listOf(0, 0), restartedOffline.recommendationRowIndexes())
            assertEquals("snapshot-restart", restartedOffline.snapshotId)
            assertFalse(restartedOffline.stale)

            val first = restartedOffline.sections.flatMap { it.items }.first { it.canonicalWorkId == "work-one" }
            database.writableDatabase.delete("media", "id=?", arrayOf(first.media.id))
            database.recordRecommendationFeedback(
                RecommendationFeedback(
                    event = PersonalizationInteractionEvent(
                        scope = PersonalizationScope(providerId, LEGACY_PERSONALIZATION_NAMESPACE),
                        eventId = "feedback-two",
                        installationId = "installation-test",
                        sessionId = "session-test",
                        canonicalWorkId = "work-two",
                        playableMediaId = restartedOffline.sections.flatMap { it.items }
                            .first { it.canonicalWorkId == "work-two" }.media.id,
                        deliveryId = "delivery-two",
                        snapshotId = "snapshot-restart",
                        feedRevision = "feed-revision-restart",
                        algorithmVersion = "model-restart",
                        sectionId = "recommended_for_you",
                        rank = 1,
                        type = PersonalizationInteractionType.NOT_INTERESTED,
                        occurredAt = now + 1L,
                    ),
                ),
                createdAt = now + 1L,
            )

            val reconciledOffline = repository().remotePersonalizedFeed()
            assertTrue(reconciledOffline.recommendationWorkIds().isEmpty())
        }
    }

    @Test
    fun expiredSnapshotIsMarkedStaleDuringOfflineFallback() = runBlocking {
        val now = System.currentTimeMillis()
        FeedServer(generatedAt = now - 20_000L, expiresAt = now - 10_000L).use { server ->
            database.saveProvider(provider(server.baseUrl))
            repository().remotePersonalizedFeed()
            server.failFeed = true

            val offline = repository().remotePersonalizedFeed(forceRemote = true)

            assertTrue(offline.stale)
            assertEquals(now - 10_000L, offline.expiresAt)
            assertEquals(listOf("work-one", "work-two"), offline.recommendationWorkIds())
        }
    }

    @Test
    fun versionTenCacheAddsOfferIdentityWithoutDroppingRows() {
        // Keep the rest of the real database schema. A recommendation-only database
        // is not a v10 installation and cannot exercise later progress migrations.
        database.writableDatabase
        database.close()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("open_iptv.db").path, null).use { legacy ->
            legacy.execSQL("DROP TABLE recommendation_items")
            legacy.execSQL(
                """
                CREATE TABLE recommendation_items(
                    provider_id INTEGER NOT NULL,
                    profile_id TEXT NOT NULL,
                    section_id TEXT NOT NULL,
                    item_id TEXT NOT NULL,
                    delivery_id TEXT NOT NULL,
                    canonical_work_id TEXT NOT NULL,
                    playable_media_id TEXT NOT NULL,
                    position INTEGER NOT NULL,
                    rank INTEGER NOT NULL,
                    reason_code TEXT NOT NULL,
                    reason_parameters_json TEXT NOT NULL DEFAULT '{}',
                    allowed_actions_json TEXT NOT NULL DEFAULT '[]',
                    PRIMARY KEY(provider_id, profile_id, section_id, item_id)
                )
                """.trimIndent(),
            )
            legacy.execSQL(
                """
                INSERT INTO recommendation_items(
                    provider_id, profile_id, section_id, item_id, delivery_id,
                    canonical_work_id, playable_media_id, position, rank, reason_code
                ) VALUES(1, 'default', 'row', 'item', 'delivery', 'work', 'media', 0, 0, 'EXPLORE')
                """.trimIndent(),
            )
            legacy.version = 10
        }

        database = IptvDatabase(context)

        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        database.readableDatabase.rawQuery(
            "SELECT offer_id, item_id FROM recommendation_items",
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("", cursor.getString(0))
            assertEquals("item", cursor.getString(1))
            assertFalse(cursor.moveToNext())
        }
    }

    @Test
    fun versionElevenDeliveryIndexMigratesFromUniqueToSnapshotScoped() {
        val providerId = database.saveProvider(provider("http://127.0.0.1:1"))
        val scope = PersonalizationScope(providerId)
        val legacySnapshot = CachedRecommendationSnapshot(
            scope = scope,
            snapshotId = "snapshot-legacy-delivery",
            feedRevision = "revision-legacy-delivery",
            algorithmVersion = "model-legacy-delivery",
            generatedAt = 1_000L,
            expiresAt = 5_000L,
            sections = listOf(
                CachedRecommendationSection(
                    sectionId = "legacy-row",
                    title = "Legacy row",
                    items = listOf(
                        CachedRecommendationItem(
                            itemId = "item-legacy",
                            deliveryId = "delivery-snapshot",
                            canonicalWorkId = "work-legacy",
                            offerId = "offer-legacy",
                            playableMediaId = "1:movie:legacy",
                            rank = 0,
                            reasonCode = RecommendationReasonCode.EXPLORE,
                        ),
                    ),
                ),
            ),
        )
        database.replaceRecommendationSnapshot(legacySnapshot, storedAt = 1_100L)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("open_iptv.db").path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { legacy ->
            legacy.execSQL("DROP INDEX IF EXISTS recommendation_items_delivery")
            legacy.execSQL(
                "CREATE UNIQUE INDEX recommendation_items_delivery " +
                    "ON recommendation_items(provider_id, profile_id, delivery_id)",
            )
            legacy.version = 11
        }

        database = IptvDatabase(context)

        assertEquals(IptvDatabase.DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(legacySnapshot, database.lastCompleteRecommendationSnapshot(scope, now = 2_000L)?.snapshot)
        database.readableDatabase.rawQuery("PRAGMA index_list(recommendation_items)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == "recommendation_items_delivery") {
                    found = true
                    assertEquals(0, cursor.getInt(2))
                }
            }
            assertTrue(found)
        }
        database.readableDatabase.rawQuery("PRAGMA index_info(recommendation_items_delivery)", null).use { cursor ->
            val columns = buildList {
                while (cursor.moveToNext()) add(cursor.getString(2))
            }
            assertEquals(listOf("provider_id", "profile_id", "delivery_id", "item_id"), columns)
        }
        val sharedDeliverySnapshot = legacySnapshot.copy(
            snapshotId = "snapshot-shared-delivery",
            feedRevision = "revision-shared-delivery",
            generatedAt = 2_000L,
            expiresAt = 6_000L,
            sections = listOf(
                legacySnapshot.sections.single().copy(
                    items = legacySnapshot.sections.single().items.map { item ->
                        item.copy(itemId = "item-one", canonicalWorkId = "work-one", offerId = "offer-one")
                    },
                ),
                CachedRecommendationSection(
                    sectionId = "second-row",
                    title = "Second row",
                    items = listOf(
                        legacySnapshot.sections.single().items.single().copy(
                            itemId = "item-two",
                            canonicalWorkId = "work-two",
                            offerId = "offer-two",
                            playableMediaId = "1:movie:two",
                        ),
                    ),
                ),
            ),
        )
        database.replaceRecommendationSnapshot(sharedDeliverySnapshot, storedAt = 2_100L)
        database.close()
        database = IptvDatabase(context)
        assertEquals(sharedDeliverySnapshot, database.lastCompleteRecommendationSnapshot(scope, now = 3_000L)?.snapshot)
    }

    private fun syncMedia(providerId: Long, id: String, live: Boolean = false): dev.mohamed.openiptv.domain.MediaEntry {
        val type = if (live) dev.mohamed.openiptv.domain.ContentType.LIVE else dev.mohamed.openiptv.domain.ContentType.MOVIE
        val label = if (live) "live" else "movie"
        return dev.mohamed.openiptv.domain.MediaEntry(
            id = "$providerId:$label:$id", providerId = providerId, remoteId = id, type = type, name = id,
            metadata = mapOf("openiptv:server_id" to "700:$label:$id"),
        )
    }

    private class MissingTargetSyncAccess(
        private val account: String,
        private val missing: (String) -> Boolean,
    ) : AccountCatalogAccess {
        val accepted = hashSetOf<String>()
        var reads = 0
        var requests = 0
        override fun activeNamespace(catalogBaseUrl: String) = account
        override fun isActive(namespace: String) = namespace == account
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(account, expectedNamespace)
            reads++
            return AccountCatalogResponse(account, """{"items":[]}""")
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
            assertEquals(account, expectedNamespace)
            requests++
            val request = JSONObject(body)
            val events = buildList {
                for ((field, kind) in mapOf(
                    "progress" to "progress", "favorites" to "favorite", "subtitle_preferences" to "subtitle_preference",
                    "hidden_channels" to "hidden_channel", "recommendation_events" to "recommendation_event",
                )) {
                    val items = request.optJSONArray(field) ?: continue
                    repeat(items.length()) { add(items.getJSONObject(it) to kind) }
                }
            }
            if (events.any { missing(it.first.optString("media_id")) }) {
                throw AccountCatalogHttpException(404, retryable = false)
            }
            val results = JSONArray()
            events.forEach { (event, kind) ->
                val id = event.getString("event_id")
                accepted += id
                results.put(JSONObject().put("event_id", id).put("kind", kind).put("accepted", true))
            }
            return AccountCatalogResponse(account, JSONObject().put("results", results).toString())
        }
    }

    private fun repository(
        access: AccountCatalogAccess? = null,
        secrets: ProviderSecrets = ProviderSecrets(username = "client", password = "secret"),
    ): IptvRepository {
        val settings = SettingsStore(base)
        val http = HttpClient(base)
        return IptvRepository(
            context = context,
            database = database,
            vault = FixedSecretStore(secrets),
            settings = settings,
            providerFactory = ProviderFactory(base, settings, http) { access },
            accountCatalogAccess = { access },
            personalizationHttp = http,
        )
    }

    private fun provider(serverUrl: String) = ProviderProfile(
        name = "Recommendation cache server",
        type = ProviderType.CATALOG_SERVER,
        serverUrl = serverUrl,
    )

    private fun dev.mohamed.openiptv.domain.PersonalizedFeed.recommendationWorkIds(): List<String> =
        sections.filterNot { it.id == CONTINUATION_SECTION_ID }
            .flatMap { it.items }
            .map { it.canonicalWorkId }

    private fun dev.mohamed.openiptv.domain.PersonalizedFeed.recommendationRowIndexes(): List<Int?> =
        sections.filterNot { it.id == CONTINUATION_SECTION_ID }
            .flatMap { it.items }
            .map { it.rowIndex }

    private class FixedSecretStore(private val secrets: ProviderSecrets) : ProviderSecretStore {
        override fun prepare(value: ProviderSecrets): PreparedProviderSecret = PreparedProviderSecret("test-only-ciphertext")
        override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Not used")
        override fun get(providerId: Long): ProviderSecrets = secrets
        override fun delete(providerId: Long) = Unit
    }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "open-iptv-feed-cache-test-${UUID.randomUUID()}").apply { mkdirs() }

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

        fun deleteAll() = root.deleteRecursively()
    }
}

private class FeedServer(
    private val generatedAt: Long,
    private val expiresAt: Long,
    private val delayMillis: Long = 0L,
    private val paginated: Boolean = false,
    private val feedPages: List<List<String>>? = null,
    private val cursorPrefix: String = "page",
) : AutoCloseable {
    private val running = java.util.concurrent.atomic.AtomicBoolean(true)
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "recommendation-feed-cache-server")
    private val expectedAuth = "Basic " + Base64.encodeToString(
        "client:secret".toByteArray(StandardCharsets.UTF_8),
        Base64.NO_WRAP,
    )
    val feedRequests = AtomicInteger()
    val requestedCursors = java.util.Collections.synchronizedList(mutableListOf<String?>())
    @Volatile var failFeed: Boolean = false
    val baseUrl = "http://127.0.0.1:${server.localPort}"

    init { thread.start() }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
        val requestLine = reader.readLine().orEmpty()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) break
            val separator = line.indexOf(':')
            if (separator > 0) headers[line.substring(0, separator).lowercase()] = line.substring(separator + 1).trim()
        }
        if (headers["authorization"] != expectedAuth) {
            write(socket, "401 Unauthorized", "{\"error\":\"unauthorized\"}")
            return
        }
        if (!requestLine.startsWith("GET /v1/feed?")) {
            write(socket, "404 Not Found", "{\"error\":\"not found\"}")
            return
        }
        feedRequests.incrementAndGet()
        if (delayMillis > 0) Thread.sleep(delayMillis)
        if (failFeed) {
            write(socket, "503 Service Unavailable", "{\"error\":\"feed unavailable\"}")
            return
        }
        if (feedPages != null) {
            val cursor = java.net.URI(requestLine.split(' ')[1]).rawQuery.split('&')
                .firstOrNull { it.startsWith("cursor=") }
                ?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            requestedCursors += cursor
            val pageIndex = if (cursor == null) 0 else cursor.removePrefix("$cursorPrefix-").toIntOrNull()
            if (pageIndex == null || pageIndex !in feedPages.indices ||
                (cursor != null && cursor != "$cursorPrefix-$pageIndex")) {
                write(socket, "400 Bad Request", "{\"error\":\"wrong provider cursor\"}")
                return
            }
            val body = JSONObject(feedBody()).apply {
                getJSONArray("sections").getJSONObject(0).apply {
                    put("items", JSONArray(feedPages[pageIndex].mapIndexed { index, id -> JSONObject(item(id, index)) }))
                    put("next_cursor", if (pageIndex < feedPages.lastIndex) "$cursorPrefix-${pageIndex + 1}" else JSONObject.NULL)
                }
            }
            write(socket, "200 OK", body.toString())
            return
        }
        write(socket, "200 OK", feedBody(page = "cursor=" in requestLine))
    }

    fun accountFeedBody(): String = JSONObject(feedBody()).apply { remove("profile_id") }.toString()

    fun feedBody(page: Boolean = false): String = """
        {
          "profile_id": "default",
          "snapshot_id": "snapshot-restart",
          "feed_revision": "feed-revision-restart",
          "algorithm_version": "model-restart",
          "generated_at": "$generatedAt",
          "expires_at": "$expiresAt",
          "sections": [{
            "id": "recommended_for_you",
            "title": "Recommended for you",
            "next_cursor": ${if (paginated && !page) "\"page-two\"" else "null"},
            "items": [
              ${if (page) item("three", 2) else item("one", 0) + "," + item("two", 1)}
            ]
          }]
        }
    """.trimIndent()

    private fun item(id: String, rank: Int): String = """
        {
          "id": "item-$id",
          "canonical_work_id": "work-$id",
          "offer_id": "offer-$id",
          "delivery_id": "delivery-snapshot-restart",
          "row_index": 0,
          "rank": $rank,
          "reason_code": "BECAUSE_GENRE",
          "reason_parameters": {"genre": "Drama"},
          "allowed_actions": ["PLAY", "NOT_INTERESTED"],
          "media": {
            "id": "1:movie:$id",
            "provider_id": 1,
            "remote_id": "$id",
            "type": "MOVIE",
            "name": "Movie $id",
            "stream_url": "https://streams.invalid/$id.m3u8",
            "active": true
          }
        }
    """.trimIndent()

    private fun write(socket: Socket, status: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        socket.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            writer.write("HTTP/1.1 $status\r\n")
            writer.write("Content-Type: application/json\r\n")
            writer.write("Content-Length: ${bytes.size}\r\n")
            writer.write("Connection: close\r\n\r\n")
            writer.write(body)
        }
    }
}
