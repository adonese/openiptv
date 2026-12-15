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
import dev.mohamed.openiptv.domain.*
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.provider.ProviderFactory
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveRecommendationsRepositoryTest {
    private lateinit var context: TestContext
    private lateinit var database: IptvDatabase
    private lateinit var repository: IptvRepository
    private lateinit var access: Access
    private var providerId = 0L

    @Before fun setUp() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        context = TestContext(base)
        database = IptvDatabase(context)
        access = Access()
        val settings = SettingsStore(base)
        val http = HttpClient(base) { false }
        val vault = object : ProviderSecretStore {
            override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Unused")
            override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Unused")
            override fun get(providerId: Long) = ProviderSecrets()
            override fun delete(providerId: Long) = Unit
        }
        repository = IptvRepository(context, database, vault, settings,
            ProviderFactory(base, settings, http) { access },
            personalizationHttp = http, accountCatalogAccess = { access })
        repository.activateAccountPersonalization(ACCOUNT, 1L, false, recoverSchedules = false)
        providerId = database.saveProvider(ProviderProfile(name = "Live fixture",
            type = ProviderType.CATALOG_SERVER, serverUrl = BASE))
    }

    @After fun tearDown() {
        runBlocking {
            val scope = IptvRepository::class.java.getDeclaredField("guideRequestScope")
                .apply { isAccessible = true }.get(repository) as CoroutineScope
            withTimeout(5_000L) { scope.coroutineContext[Job]?.cancelAndJoin() }
        }
        database.close()
        context.root.deleteRecursively()
    }

    private fun channel(id: String, category: String = "general", number: Int = 1000) =
        MediaEntry("$providerId:live:$id", providerId, id, ContentType.LIVE,
            name = id, categoryRemoteId = category, channelNumber = number,
            streamUrl = "https://video.invalid/$id.ts")

    private fun catalog(entries: List<MediaEntry>) {
        val categories = entries.map { it.categoryRemoteId }.distinct().map {
            Category(providerId = providerId, remoteId = it, name = it, type = ContentType.LIVE)
        }
        database.replaceCatalog(providerId, categories, entries)
    }

    @Test fun savedChannelsAndRelatedCandidatesBeyondTheFirstPageWorkOffline() = runBlocking {
        val favorite = channel("favorite", "sports", 9001)
        val recent = channel("recent", "documentary", 9002)
        val related = channel("related", "sports", 9003)
        catalog((1..400).map { channel("filler-$it", number = it) } + favorite + recent + related)
        database.toggleFavorite(favorite.id, personalizationNamespace = ACCOUNT)
        database.updateHistory(recent.id, 0L, 0L, false, accountNamespace = ACCOUNT)

        val picks = repository.liveRecommendations(includeLocked = false)
        assertEquals(favorite.id, picks.first().id)
        assertTrue(picks.any { it.id == recent.id })
        assertTrue(picks.any { it.id == related.id })
        assertTrue(picks.size <= 30)
        assertEquals("Cached recommendation loading must not call the provider or EPG", 0, access.calls.get())
    }

    @Test fun hiddenLockedAndDisabledSourcesCannotReturnThroughSavedCandidates() = runBlocking {
        val favorite = channel("favorite")
        val locked = channel("locked").copy(locked = true)
        catalog(listOf(favorite, locked, channel("visible")))
        database.toggleFavorite(favorite.id, personalizationNamespace = ACCOUNT)
        hide(favorite)
        assertEquals(listOf("visible"), repository.liveRecommendations(includeLocked = false).map { it.remoteId })
        database.saveProvider(requireNotNull(database.provider(providerId)).copy(enabled = false))
        assertTrue(repository.liveRecommendations(providerId = providerId, refresh = true).isEmpty())
        assertEquals(0, access.calls.get())
    }

    @Test fun providerFailureKeepsUsableCachedLiveChoices() = runBlocking {
        val favorite = channel("favorite")
        catalog(listOf(favorite))
        database.toggleFavorite(favorite.id, personalizationNamespace = ACCOUNT)
        access.read = { throw IOException("Offline") }
        assertEquals(listOf(favorite.id), repository.liveRecommendations(refresh = true).map { it.id })
        assertTrue(access.calls.get() > 0)
    }

    @Test fun authorizationFailuresAreNotConvertedIntoAnOfflineFeed() = runBlocking {
        catalog(listOf(channel("cached")))
        access.read = { throw AccountCatalogHttpException(401, retryable = false) }
        assertNotNull(runCatching { repository.liveRecommendations(refresh = true) }.exceptionOrNull())
    }

    @Test fun hidingWhileRefreshIsHeldRemovesTheChannelBeforePublication() = runBlocking {
        val favorite = channel("favorite")
        catalog(listOf(favorite, channel("visible")))
        database.toggleFavorite(favorite.id, personalizationNamespace = ACCOUNT)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        access.read = {
            entered.complete(Unit)
            release.await()
            page()
        }
        val result = async { repository.liveRecommendations(refresh = true) }
        try {
            withTimeout(5_000) { entered.await() }
            hide(favorite)
            release.complete(Unit)
            assertFalse(withTimeout(5_000) { result.await() }.any { it.id == favorite.id })
        } finally { release.complete(Unit); result.cancelAndJoin() }
    }

    @Test fun refreshedHealthOverridesTheOlderCachedOffer() = runBlocking {
        val favorite = channel("favorite")
        catalog(listOf(favorite, channel("healthy")))
        database.toggleFavorite(favorite.id, personalizationNamespace = ACCOUNT)
        access.read = {
            page(JSONObject().put("id", "1:live:favorite").put("provider_id", 1)
                .put("remote_id", "favorite").put("type", "LIVE").put("name", "favorite")
                .put("stream_url", "https://video.invalid/favorite.ts")
                .put("health", JSONObject().put("status", "error")))
        }
        assertEquals("healthy", repository.liveRecommendations(refresh = true).first().remoteId)
    }

    @Test fun servedLabelsKeepLoopsOutUnlessTheViewerChoseThem() = runBlocking {
        val chosen = channel("chosen-loop")
        catalog(listOf(chosen, channel("loop"), channel("real")))
        database.toggleFavorite(chosen.id, personalizationNamespace = ACCOUNT)
        fun served(id: String, kind: String) = JSONObject().put("id", "1:live:$id").put("provider_id", 1)
            .put("remote_id", id).put("type", "LIVE").put("name", id).put("category_remote_id", "general")
            .put("stream_url", "https://video.invalid/$id.ts").put("live_kind", kind)
        access.read = { page(served("chosen-loop", "loop"), served("loop", "loop"), served("real", "linear")) }
        val picks = repository.liveRecommendations(refresh = true)
        assertEquals(listOf("chosen-loop", "real"), picks.map { it.remoteId })
        assertEquals("loop", picks.first().metadata[METADATA_LIVE_KIND])
    }

    @Test fun discoveryLooksPastCategoriesThatOnlyHoldLoops() = runBlocking {
        fun labelled(entry: MediaEntry, kind: String) = entry.copy(metadata = mapOf(METADATA_LIVE_KIND to kind))
        val loops = (1..150).map { labelled(channel("loop-$it", "loops-a", it), "loop") } +
            (1..5).map { labelled(channel("scenery-$it", "loops-b", 500 + it), "ambient") }
        val news = (1..3).map { labelled(channel("news-$it", "news", 9000 + it), "linear") }
        catalog(loops + news)
        val picks = repository.liveRecommendations()
        assertEquals(news.map { it.id }.toSet(), picks.map { it.id }.toSet())
        assertEquals("Cached recommendation loading must not call the provider or EPG", 0, access.calls.get())
    }

    @Test fun accountSwitchRejectsTheHeldFeedAndNeverLeaksItsHistory() = runBlocking {
        catalog(listOf(channel("private-favorite")))
        database.toggleFavorite(channel("private-favorite").id, personalizationNamespace = ACCOUNT)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        access.read = { entered.complete(Unit); release.await(); page() }
        val result = async { runCatching { repository.liveRecommendations(refresh = true) } }
        try {
            withTimeout(5_000) { entered.await() }
            access.namespace = OTHER
            repository.activateAccountPersonalization(OTHER, 2L, false, recoverSchedules = false)
            release.complete(Unit)
            assertTrue(withTimeout(5_000) { result.await() }.isFailure)
            assertTrue(repository.liveRecommendations().isEmpty())
        } finally { release.complete(Unit); result.cancelAndJoin() }
    }

    @Test fun historicalGuideConnectsRecentViewingToAProgrammeAiringOnAnotherChannel() = runBlocking {
        val now = System.currentTimeMillis()
        val viewedAt = now - 86_400_000L
        val seed = channel("seed", "seed-category", 9000)
        val unrelated = channel("unrelated", "general", 1)
        val relevant = channel("relevant", "general", 2)
        catalog(listOf(unrelated, relevant, seed))
        database.updateHistory(seed.id, 0, 0, false, playedAt = viewedAt, accountNamespace = ACCOUNT)
        database.replacePrograms(providerId, listOf(
            Program("old", providerId, seed.remoteId, "Evening debate", startAt = viewedAt - 60_000,
                endAt = viewedAt + 60_000, category = "News"),
            Program("other-now", providerId, unrelated.remoteId, "Cooking", startAt = now - 60_000,
                endAt = now + 3_600_000, category = "Food"),
            Program("relevant-now", providerId, relevant.remoteId, "Evening debate", startAt = now - 60_000,
                endAt = now + 3_600_000, category = "News"),
        ))
        val picks = repository.liveRecommendations()
        assertTrue(picks.indexOfFirst { it.id == relevant.id } < picks.indexOfFirst { it.id == unrelated.id })
        assertEquals(0, access.calls.get())
        assertEquals("old", database.programsAtViewingTimes(providerId, mapOf(seed.remoteId to viewedAt))[seed.remoteId]?.id)
        assertTrue(database.programsAtViewingTimes(providerId, mapOf(seed.remoteId to now)).isEmpty())
        access.namespace = OTHER
        repository.activateAccountPersonalization(OTHER, 2L, false, recoverSchedules = false)
        assertTrue(database.programsAtViewingTimes(providerId, mapOf(seed.remoteId to viewedAt)).isEmpty())
    }


    @Test fun freshlyFetchedGuideMatchesViewedProgrammesWithoutTreatingLanguageAsGenre() = runBlocking {
        val now = System.currentTimeMillis()
        val viewedAt = now - 86_400_000L
        fun remoteChannel(id: String, category: String, number: Int) = channel(id, category, number)
            .copy(metadata = mapOf("openiptv:server_id" to "1:live:" + id))
        val seed = remoteChannel("seed", "seed-category", 9000)
        val unrelated = remoteChannel("unrelated", "general", 1)
        val relevant = remoteChannel("relevant", "general", 2)
        catalog(listOf(unrelated, relevant, seed))
        database.updateHistory(seed.id, 0, 0, false, playedAt = viewedAt, accountNamespace = ACCOUNT)
        fun programme(id: String, title: String, start: Long, end: Long) = JSONObject()
            .put("id", id).put("title", title).put("start_at", start).put("end_at", end).put("lang", "en")
        access.read = { url ->
            when {
                "/programs" !in url -> page()
                "seed" in url -> page(programme("watched", "Evening debate", viewedAt - 60_000, viewedAt + 60_000))
                "unrelated" in url -> page(programme("other", "Cooking", now - 60_000, now + 3_600_000))
                "relevant" in url -> page(programme("matching", "Evening debate", now - 60_000, now + 3_600_000))
                else -> page()
            }
        }
        val cached = repository.liveRecommendations().map { it.id }
        assertTrue(cached.indexOf(unrelated.id) < cached.indexOf(relevant.id))
        val refreshed = repository.liveRecommendations(refresh = true).map { it.id }
        assertTrue(refreshed.containsAll(listOf(seed.id, unrelated.id, relevant.id)))
        assertTrue(refreshed.indexOf(relevant.id) < refreshed.indexOf(unrelated.id))
        assertTrue("The fresh guide must work without requiring a persisted programme row",
            database.currentAndNextPrograms(providerId, listOf(relevant.remoteId), now).isEmpty())
        val current = repository.currentPrograms(listOf(relevant))[relevant.id].orEmpty()
        assertEquals("Evening debate", current.single().title)
        assertEquals("A programme's language is not its genre", "", current.single().category)
    }

    private fun hide(entry: MediaEntry) {
        database.writeHiddenChannelPreference(HiddenChannelPreference(
            scope = PersonalizationScope(providerId, ACCOUNT), mediaId = entry.id, serverMediaId = "",
            hidden = true, changedAt = System.currentTimeMillis(), eventId = "hide-" + entry.remoteId,
        ), queueAccountSync = false)
    }

    private class Access : AccountCatalogAccess {
        @Volatile var namespace = ACCOUNT
        val calls = AtomicInteger()
        @Volatile var read: suspend (String) -> String = { page() }
        override fun isTrustedCatalogBase(catalogBaseUrl: String) = catalogBaseUrl == BASE
        override fun activeNamespace(catalogBaseUrl: String) = namespace
        override fun isActive(namespace: String) = namespace == this.namespace
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            calls.incrementAndGet()
            val owner = namespace
            return AccountCatalogResponse(owner, read(url))
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
            error("Live recommendations must not write through account transport")
    }

    private class TestContext(base: Context) : ContextWrapper(base) {
        val root = File(base.filesDir, "live-recommendations-" + UUID.randomUUID()).apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val OTHER = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val BASE = "https://live-recommendations.invalid"
        private fun page(vararg entries: JSONObject) = JSONObject()
            .put("items", JSONArray(entries.toList())).put("next_cursor", "").put("catalog_generation", 1).toString()
    }
}
