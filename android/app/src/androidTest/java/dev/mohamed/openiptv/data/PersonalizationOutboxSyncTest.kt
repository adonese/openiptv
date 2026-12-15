package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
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
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.PersonalizationInteractionProtocolException
import dev.mohamed.openiptv.provider.ProviderFactory
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.OpenSubtitlesClient
import dev.mohamed.openiptv.subtitle.SubtitleCache
import dev.mohamed.openiptv.subtitle.SubtitleCredentialStore
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceStore
import dev.mohamed.openiptv.subtitle.SubtitleRepository
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult
import dev.mohamed.openiptv.subtitle.SubtitleSelectionStore
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PersonalizationOutboxSyncTest {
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
    fun newProviderValidationBindsOnlyDraftsAndRejectsStaleAccountBoundaries() = kotlinx.coroutines.runBlocking {
        val accountA = "acct-" + "a".repeat(48)
        val accountB = "acct-" + "b".repeat(48)
        val draft = ProviderProfile(name = "Account catalog draft", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test")
        val guestId = database.saveProvider(draft)
        val guest = requireNotNull(database.provider(guestId))
        var active = accountA
        var requests = 0
        var duringRead: (suspend () -> Unit)? = null
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String) = active
            override fun isActive(namespace: String) = namespace == active
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = null
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                val captured = active
                assertEquals(captured, expectedNamespace)
                requests++
                duringRead?.invoke()
                return AccountCatalogResponse(captured, """{"provider":{"name":"Owned"},"counts":{"LIVE":1}}""")
            }
        }
        val settings = SettingsStore(base)
        val http = HttpClient(base)
        val repository = IptvRepository(context, database, FixedSecretStore(ProviderSecrets()), settings,
            ProviderFactory(base, settings, http) { access }, personalizationHttp = http, accountCatalogAccess = { access })
        repository.activateAccountPersonalization(accountA, 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
        val boundaryA = repository.personalizationBoundary.value
        assertTrue(repository.validate(draft, ProviderSecrets(), expectedBoundary = boundaryA).valid)
        assertEquals(1, requests)
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, database.providerForOwner(guestId, LEGACY_PERSONALIZATION_NAMESPACE)?.ownerNamespace)

        var foreignRejected = false
        try {
            repository.validate(guest, ProviderSecrets(), expectedBoundary = boundaryA)
        } catch (_: java.util.concurrent.CancellationException) {
            foreignRejected = true
        }
        assertTrue(foreignRejected)
        assertEquals(1, requests)
        duringRead = {
            active = accountB
            repository.activateAccountPersonalization(accountB, 2L, seedFromLegacyIfNew = false, recoverSchedules = false)
        }
        var switchedRejected = false
        try {
            repository.validate(draft, ProviderSecrets(), expectedBoundary = boundaryA)
        } catch (_: java.util.concurrent.CancellationException) {
            switchedRejected = true
        }
        assertTrue(switchedRejected)
        assertEquals(2, requests)
        var staleRejected = false
        try {
            repository.validate(draft, ProviderSecrets(), expectedBoundary = boundaryA)
        } catch (_: java.util.concurrent.CancellationException) {
            staleRejected = true
        }
        assertTrue(staleRejected)
        assertEquals(2, requests)
        assertTrue(repository.providersSnapshot().isEmpty())
    }

    @Test
    fun storedAndDuplicateResultsAcknowledgeExactlyTheirDurableRows() {
        SyncServer { ids ->
            successResponse(
                ids.mapIndexed { index, id ->
                    result(id, stored = index == 0, duplicate = index != 0)
                },
            )
        }.use { server ->
            val fixture = fixture(server.baseUrl)
            fixture.enqueue("stored-1")
            fixture.enqueue("duplicate-2")

            kotlinx.coroutines.runBlocking { fixture.repository.drainPersonalizationOutbox(fixture.scope) }

            assertTrue(database.pendingPersonalizationInteractions(fixture.scope).isEmpty())
            assertEquals(listOf("ACKNOWLEDGED", "ACKNOWLEDGED"), outboxStates())
            assertEquals(listOf(1, 1), outboxAttempts())
            assertEquals(0L, scheduleCount())
            assertEquals("POST /v1/interactions HTTP/1.1", server.requestLine)
            assertEquals("Bearer fixture-token", server.headers["authorization"])
        }
    }

    @Test
    fun partialResponseAcknowledgesOnlyNamedResultAndKeepsRemainderScheduled() {
        SyncServer { ids -> successResponse(listOf(result(ids.first(), stored = true, duplicate = false))) }
            .use { server ->
                val fixture = fixture(server.baseUrl)
                fixture.enqueue("accepted-1")
                fixture.enqueue("missing-2")

                assertThrows(PersonalizationInteractionProtocolException::class.java) {
                    kotlinx.coroutines.runBlocking { fixture.repository.drainPersonalizationOutbox(fixture.scope) }
                }

                assertEquals(listOf("missing-2"), database.pendingPersonalizationInteractions(fixture.scope).map { it.event.eventId })
                assertEquals(listOf("ACKNOWLEDGED", "PENDING"), outboxStates())
                assertEquals(listOf(1, 1), outboxAttempts())
                assertEquals(1L, scheduleCount())
                assertFalse(database.claimPersonalizationSyncSchedule(fixture.scope))
            }
    }

    @Test
    fun conflictKeepsEveryEventPendingAndStopsTheClaimedSchedule() {
        SyncServer(status = "409 Conflict") { "{\"error\":\"event id conflict\"}" }.use { server ->
            val fixture = fixture(server.baseUrl)
            fixture.enqueue("conflict-1")
            fixture.enqueue("later-2")

            val failure = assertThrows(HttpException::class.java) {
                kotlinx.coroutines.runBlocking { fixture.repository.drainPersonalizationOutbox(fixture.scope) }
            }

            assertEquals(409, failure.statusCode)
            assertEquals(listOf("conflict-1", "later-2"), database.pendingPersonalizationInteractions(fixture.scope).map { it.event.eventId })
            assertEquals(listOf("PENDING", "PENDING"), outboxStates())
            assertEquals(listOf(1, 1), outboxAttempts())
            assertEquals(1L, scheduleCount())
            assertFalse(database.claimPersonalizationSyncSchedule(fixture.scope))
        }
    }

    @Test
    fun missingUnifiedSyncEndpointDoesNotDropTheLocalSubtitleOutbox() {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        var syncCalls = 0
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                assertTrue(
                    "/v1/me/favorites" in url ||
                        "/v1/me/progress" in url ||
                        "/v1/me/subtitle-preferences" in url,
                )
                return AccountCatalogResponse(accountNamespace, "{\"items\":[]}")
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                assertEquals("POST", method)
                assertTrue(url.endsWith("/v1/me/sync"))
                val subtitle = JSONObject(body)
                    .getJSONArray("subtitle_preferences")
                    .getJSONObject(0)
                assertEquals("subtitle-off", subtitle.getString("event_id"))
                syncCalls += 1
                throw AccountCatalogHttpException(404, retryable = false)
            }
        }
        database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Older catalog server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )
        val media = MediaEntry(
            id = "$providerId:movie:one",
            providerId = providerId,
            remoteId = "one",
            type = ContentType.MOVIE,
            name = "One",
            metadata = mapOf("openiptv:server_id" to "1:movie:one"),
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
        val settings = SettingsStore(base)
        val http = HttpClient(base)
        val factory = ProviderFactory(base, settings, http) { access }
        val repository = IptvRepository(
            context = context,
            database = database,
            vault = FixedSecretStore(ProviderSecrets()),
            settings = settings,
            providerFactory = factory,
            personalizationHttp = http,
            accountCatalogAccess = { access },
        )
        repository.activateAccountPersonalization(
            namespace = accountNamespace,
            epoch = 1L,
            seedFromLegacyIfNew = false,
            recoverSchedules = false,
        )
        assertThrows(AccountCatalogHttpException::class.java) {
            kotlinx.coroutines.runBlocking { repository.drainPersonalizationOutbox(scope) }
        }

        assertEquals(1, syncCalls)
        assertEquals(1, database.pendingSubtitlePreferences(scope).size)
        assertThrows(AccountCatalogHttpException::class.java) {
            kotlinx.coroutines.runBlocking { repository.drainPersonalizationOutbox(scope) }
        }

        assertEquals(2, syncCalls)
        assertEquals(1, database.pendingSubtitlePreferences(scope).size)
    }

    @Test
    fun accountPullsFollowImmediateUploadsOnlyWhenDueOrForced() = kotlinx.coroutines.runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        var now = 1_000_000L
        val reads = mutableListOf<String>()
        val uploaded = mutableListOf<String>()
        var failReads = false
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                reads += url
                if (failReads) throw AccountCatalogHttpException(503, retryable = true)
                return AccountCatalogResponse(accountNamespace, "{\"items\":[]}")
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                assertEquals("POST", method)
                assertTrue(url.endsWith("/v1/me/sync"))
                val preferences = requireNotNull(JSONObject(body).optJSONArray("subtitle_preferences"))
                val results = JSONArray()
                repeat(preferences.length()) { index ->
                    val eventId = preferences.getJSONObject(index).getString("event_id")
                    uploaded += eventId
                    results.put(
                        JSONObject().put("event_id", eventId).put("kind", "subtitle_preference")
                            .put("accepted", true).put("already_accepted", false).put("state_applied", true),
                    )
                }
                return AccountCatalogResponse(accountNamespace, JSONObject().put("results", results).toString())
            }
        }
        database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Throttled pull server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )
        val media = (0 until 5).map { index ->
            MediaEntry(
                id = "$providerId:movie:$index",
                providerId = providerId,
                remoteId = "$index",
                type = ContentType.MOVIE,
                name = "Movie $index",
                metadata = mapOf("openiptv:server_id" to "1:movie:$index"),
            )
        }
        database.replaceCatalog(providerId, emptyList(), media)
        val settings = SettingsStore(base)
        val http = HttpClient(base)
        val repository = IptvRepository(
            context = context,
            database = database,
            vault = FixedSecretStore(ProviderSecrets()),
            settings = settings,
            providerFactory = ProviderFactory(base, settings, http) { access },
            personalizationHttp = http,
            accountCatalogAccess = { access },
            elapsedRealtimeMs = { now },
        )
        repository.activateAccountPersonalization(
            namespace = accountNamespace,
            epoch = 1L,
            seedFromLegacyIfNew = false,
            recoverSchedules = false,
        )
        val scope = PersonalizationScope(providerId, accountNamespace)
        fun queueUpload(index: Int) {
            val queued = database.queueSubtitlePreference(
                SubtitlePreference(
                    namespace = accountNamespace,
                    mediaId = media[index].id,
                    kind = SubtitlePreferenceKind.OFF,
                    changedAt = 1_000L + index,
                    eventId = "subtitle-$index",
                ),
            )
            assertEquals(scope, queued)
        }
        suspend fun drainUpload(index: Int) {
            queueUpload(index)
            repository.drainPersonalizationOutbox(scope)
            assertEquals("subtitle-$index", uploaded.last())
            assertTrue(database.pendingSubtitlePreferences(scope).isEmpty())
        }

        drainUpload(0)
        val pullReads = reads.size
        listOf("/v1/me/favorites", "/v1/me/hidden-channels", "/v1/me/progress", "/v1/me/subtitle-preferences")
            .forEach { route -> assertEquals(route, 1, reads.count { route in it }) }

        now += ACCOUNT_PULL_INTERVAL_MS - 1L
        drainUpload(1)
        assertEquals("A drain inside the interval uploads without pulling", pullReads, reads.size)

        now += 1L
        drainUpload(2)
        assertEquals("A drain after the interval pulls again", 2 * pullReads, reads.size)

        repository.scheduleAccountPersonalizationRefresh(accountNamespace, setOf(providerId))
        drainUpload(3)
        assertEquals("A forced account refresh ignores the interval", 3 * pullReads, reads.size)

        repository.scheduleAccountPersonalizationRefresh(accountNamespace, setOf(providerId))
        failReads = true
        queueUpload(4)
        val failure = runCatching { repository.drainPersonalizationOutbox(scope) }.exceptionOrNull()
        assertTrue(failure is AccountCatalogHttpException)
        assertEquals("subtitle-4", uploaded.last())
        assertTrue(database.pendingSubtitlePreferences(scope).isEmpty())
        failReads = false
        val readsBeforeRetry = reads.size
        repository.drainPersonalizationOutbox(scope)
        assertEquals("A failed pull must not count as a successful one", readsBeforeRetry + pullReads, reads.size)
        assertEquals((0 until 5).map { "subtitle-$it" }, uploaded)
    }

    @Test
    fun accountRefreshHydratesEveryProgressPageBeforeCatalogMediaExists() =
        kotlinx.coroutines.runBlocking {
            val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
            val progressReads = mutableListOf<String>()
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
                override fun isActive(namespace: String): Boolean = namespace == accountNamespace

                override suspend fun get(
                    url: String,
                    expectedNamespace: String?,
                    headers: Map<String, String>,
                ): AccountCatalogResponse {
                    assertEquals(accountNamespace, expectedNamespace)
                    val body = when {
                        "/v1/me/progress" in url -> {
                            progressReads += url
                            if ("cursor=page-two" in url) {
                                """
                                    {"items":[{"media_id":"1:episode:900","media_type":"EPISODE",
                                      "position_ms":0,"duration_ms":2800000,"completed":true,
                                      "removed":false,"played_at":"2026-08-20T10:01:00Z",
                                      "event_id":"completed-event"}]}
                                """.trimIndent()
                            } else {
                                """
                                    {"items":[{"media_id":"1:movie:200","media_type":"MOVIE",
                                      "position_ms":12000,"duration_ms":90000,"completed":false,
                                      "removed":false,"played_at":"2026-08-20T10:00:00Z",
                                      "event_id":"resume-event"}],"next_cursor":"page-two"}
                                """.trimIndent()
                            }
                        }
                        "/v1/me/favorites" in url || "/v1/me/subtitle-preferences" in url ||
                            "/v1/me/hidden-channels" in url ->
                            "{\"items\":[]}"
                        else -> error("Unexpected account route: $url")
                    }
                    return AccountCatalogResponse(accountNamespace, body)
                }

                override suspend fun sendJson(
                    url: String,
                    method: String,
                    body: String,
                    expectedNamespace: String?,
                ): AccountCatalogResponse = error("No write expected")
            }
            database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
            val providerId = database.saveProvider(
                ProviderProfile(
                    name = "Account history server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = "https://catalog.example.test",
                ),
            )
            val settings = SettingsStore(base)
            val http = HttpClient(base)
            val repository = IptvRepository(
                context = context,
                database = database,
                vault = FixedSecretStore(ProviderSecrets()),
                settings = settings,
                providerFactory = ProviderFactory(base, settings, http) { access },
                personalizationHttp = http,
                accountCatalogAccess = { access },
            )
            repository.activateAccountPersonalization(
                namespace = accountNamespace,
                epoch = 1L,
                seedFromLegacyIfNew = false,
                recoverSchedules = false,
            )
            val scope = PersonalizationScope(providerId, accountNamespace)

            repository.drainPersonalizationOutbox(scope)

            assertEquals(2, progressReads.size)
            assertFalse("cursor=" in progressReads[0])
            assertTrue("cursor=page-two" in progressReads[1])
            assertEquals(12_000L, database.watchProgress("$providerId:movie:200")?.positionMs)
            assertTrue(database.watchProgress("$providerId:episode:900")?.completed == true)
            assertTrue(
                database.localPersonalizedFeed(
                    includeLocked = true,
                    limit = 30,
                    providerId = null,
                ).sections.isEmpty(),
            )
        }

    @Test
    fun accountFavoritesPopulateAnUnbrowsedLibraryAndPlaybackState() = kotlinx.coroutines.runBlocking {
        val namespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val isolated = IsolatedSubtitleContext(base)
        val storage = TempDatabaseContext(isolated)
        val db = IptvDatabase(storage)
        try {
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = namespace
                override fun isActive(namespace: String): Boolean = namespace == activeNamespace("")
                override suspend fun get(
                    url: String,
                    expectedNamespace: String?,
                    headers: Map<String, String>,
                ): AccountCatalogResponse {
                    assertEquals(namespace, expectedNamespace)
                    val body = if ("/v1/me/favorites" in url) {
                        """{"items":[{"media_id":"1:movie:200","media":{
                            "id":"1:movie:200","provider_id":1,"type":"MOVIE",
                            "name":"Synced favorite","active":true,
                            "stream_url":"https://media.example/movie.mp4"}}]}"""
                    } else {
                        """{"items":[]}"""
                    }
                    return AccountCatalogResponse(namespace, body)
                }
                override suspend fun sendJson(
                    url: String,
                    method: String,
                    body: String,
                    expectedNamespace: String?,
                ): AccountCatalogResponse = error("This read-only refresh must not write to the account")
            }
            db.switchPersonalizationUserState(namespace, seedFromLegacyIfNew = false)
            val providerId = db.saveProvider(ProviderProfile(
                name = "Favorite sync fixture", type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ))
            val settings = SettingsStore(isolated)
            val http = HttpClient(isolated)
            val repository = IptvRepository(
                context = isolated, database = db, vault = FixedSecretStore(ProviderSecrets()),
                settings = settings, providerFactory = ProviderFactory(isolated, settings, http) { access },
                personalizationHttp = http, accountCatalogAccess = { access },
            )
            repository.activateAccountPersonalization(namespace, epoch = 1L, seedFromLegacyIfNew = false, recoverSchedules = false)
            val scope = PersonalizationScope(providerId, namespace)
            repository.drainPersonalizationOutbox(scope)
            // Repeat the canonical pull through the forced account refresh; merging is idempotent.
            repository.scheduleAccountPersonalizationRefresh(namespace, setOf(providerId))
            repository.drainPersonalizationOutbox(scope)

            val favorites = db.queryMedia(ContentType.MOVIE, dev.mohamed.openiptv.domain.LibraryFilter(favoritesOnly = true), 30)
            assertEquals(listOf("Synced favorite"), favorites.map(MediaEntry::name))
            assertTrue(repository.playback(favorites.single().id).favorite)
            assertTrue(db.pendingAccountFavoriteMutations(scope).isEmpty())
        } finally {
            db.close()
            storage.deleteAll()
            isolated.deleteAll()
        }
    }

    @Test
    fun coldRepositorySchedulesAccountHydrationFromDurableProviders() {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse = error("No worker execution expected")

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse = error("No worker execution expected")
        }
        database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
        val providerId = database.saveProvider(
            ProviderProfile(
                name = "Cold account server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )
        database.switchPersonalizationUserState(LEGACY_PERSONALIZATION_NAMESPACE, seedFromLegacyIfNew = false)
        database.saveProvider(
            ProviderProfile(
                name = "Equivalent local-only server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
        )
        val settings = SettingsStore(base)
        val http = HttpClient(base)
        val repository = IptvRepository(
            context = context,
            database = database,
            vault = FixedSecretStore(ProviderSecrets()),
            settings = settings,
            providerFactory = ProviderFactory(base, settings, http) { access },
            personalizationHttp = http,
            accountCatalogAccess = { access },
        )
        // Deliberately do not call repository.initialize(); AccountSession reaches this path first
        // during a cold launcher gate.
        repository.activateAccountPersonalization(
            namespace = accountNamespace,
            epoch = 1L,
            seedFromLegacyIfNew = false,
            recoverSchedules = false,
        )

        repository.scheduleAccountPersonalizationRefresh(accountNamespace, setOf(providerId))

        assertEquals(1L, scheduleCount())
        assertEquals(
            providerId,
            database.readableDatabase.rawQuery(
                "SELECT provider_id FROM personalization_sync_schedule",
                null,
            ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) },
        )
        assertFalse(database.claimPersonalizationSyncSchedule(PersonalizationScope(providerId, accountNamespace)))
    }

    @Test
    fun suspendedAccountKeepsOfflinePlaybackInTheAccountOutbox() =
        kotlinx.coroutines.runBlocking {
            val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
            var authorized = true
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String? =
                    accountNamespace.takeIf { authorized }

                override fun isActive(namespace: String): Boolean =
                    authorized && namespace == accountNamespace

                override suspend fun get(
                    url: String,
                    expectedNamespace: String?,
                    headers: Map<String, String>,
                ): AccountCatalogResponse = error("No network read expected")

                override suspend fun sendJson(
                    url: String,
                    method: String,
                    body: String,
                    expectedNamespace: String?,
                ): AccountCatalogResponse = error("No network write expected")
            }
            database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
            val providerId = database.saveProvider(
                ProviderProfile(
                    name = "Offline account server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = "https://catalog.example.test",
                ),
            )
            val media = MediaEntry(
                id = "$providerId:movie:offline",
                providerId = providerId,
                remoteId = "offline",
                type = ContentType.MOVIE,
                name = "Offline movie",
                metadata = mapOf("openiptv:server_id" to "1:movie:offline"),
            )
            database.replaceCatalog(providerId, emptyList(), listOf(media))
            val settings = SettingsStore(base)
            val http = HttpClient(base)
            val repository = IptvRepository(
                context = context,
                database = database,
                vault = FixedSecretStore(ProviderSecrets()),
                settings = settings,
                providerFactory = ProviderFactory(base, settings, http) { access },
                personalizationHttp = http,
                accountCatalogAccess = { access },
            )
            repository.activateAccountPersonalization(
                namespace = accountNamespace,
                epoch = 7L,
                seedFromLegacyIfNew = false,
                recoverSchedules = false,
            )

            authorized = false
            repository.suspendAccountPersonalization(accountNamespace)
            repository.updateHistory(
                mediaId = media.id,
                positionMs = 42_000L,
                durationMs = 120_000L,
                ended = false,
                playedAt = 1_700_000_000_000L,
                expectedBoundary = PersonalizationBoundary(accountNamespace, 7L),
            )

            assertEquals(accountNamespace, database.activePersonalizationUserStateNamespace())
            assertTrue(repository.isCurrentPersonalizationNamespace(accountNamespace))
            assertFalse(repository.isActivePersonalizationNamespace(accountNamespace))
            assertEquals(
                42_000L,
                database.pendingProgressMutations(providerId, accountNamespace).single().progress.positionMs,
            )
            assertThrows(IllegalStateException::class.java) {
                database.pendingProgressMutations(providerId, "legacy-v1")
            }
            assertEquals(
                0L,
                database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM progress_sync_schedule WHERE account_namespace=?",
                    arrayOf(accountNamespace),
                ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) },
            )

            authorized = true
            repository.recoverAccountPersonalizationSchedules(accountNamespace)

            assertTrue(repository.isActivePersonalizationNamespace(accountNamespace))
            assertEquals(
                1L,
                database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM progress_sync_schedule WHERE account_namespace=?",
                    arrayOf(accountNamespace),
                ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) },
            )

            // A new repository instance starts with no bearer-derived in-memory context, but the
            // non-secret SQLite affinity still identifies the owner of the materialized cache.
            authorized = false
            val recreatedRepository = IptvRepository(
                context = context,
                database = database,
                vault = FixedSecretStore(ProviderSecrets()),
                settings = settings,
                providerFactory = ProviderFactory(base, settings, http) { access },
                personalizationHttp = http,
                accountCatalogAccess = { access },
            )
            assertEquals("legacy-v1", recreatedRepository.activePersonalizationNamespace())
            val durableNamespace = recreatedRepository.durablePersonalizationNamespace()
            assertEquals(accountNamespace, durableNamespace)
            recreatedRepository.activateAccountPersonalization(
                namespace = durableNamespace,
                epoch = 8L,
                seedFromLegacyIfNew = false,
                recoverSchedules = false,
            )
            recreatedRepository.suspendAccountPersonalization(durableNamespace)
            assertTrue(recreatedRepository.isCurrentPersonalizationNamespace(accountNamespace))
            assertFalse(recreatedRepository.isActivePersonalizationNamespace(accountNamespace))
            assertEquals(accountNamespace, database.activePersonalizationUserStateNamespace())
        }

    @Test
    fun adoptedLegacyPreferenceQueuesOneDeterministicEventAndPersistsItToServer() =
        kotlinx.coroutines.runBlocking {
            val accountNamespace = "acct-fedcba9876543210fedcba9876543210fedcba9876543210"
            var syncPosts = 0
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
                override fun isActive(namespace: String): Boolean = namespace == accountNamespace

                override suspend fun get(
                    url: String,
                    expectedNamespace: String?,
                    headers: Map<String, String>,
                ): AccountCatalogResponse {
                    assertEquals(accountNamespace, expectedNamespace)
                    return AccountCatalogResponse(accountNamespace, "{\"items\":[]}")
                }

                override suspend fun sendJson(
                    url: String,
                    method: String,
                    body: String,
                    expectedNamespace: String?,
                ): AccountCatalogResponse {
                    assertEquals(accountNamespace, expectedNamespace)
                    assertEquals("POST", method)
                    assertTrue(url.endsWith("/v1/me/sync"))
                    val eventId = JSONObject(body)
                        .getJSONArray("subtitle_preferences")
                        .getJSONObject(0)
                        .getString("event_id")
                    syncPosts += 1
                    return AccountCatalogResponse(
                        accountNamespace,
                        """{"results":[{"event_id":"$eventId","kind":"subtitle_preference","accepted":true,"already_accepted":false,"state_applied":true}]}""",
                    )
                }
            }
            database.switchPersonalizationUserState(accountNamespace, seedFromLegacyIfNew = false)
            val providerId = database.saveProvider(
                ProviderProfile(
                    name = "Subtitle adoption server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = "https://catalog.example.test",
                ),
            )
            val media = MediaEntry(
                id = "$providerId:episode:legacy-subtitle",
                providerId = providerId,
                remoteId = "legacy-subtitle",
                type = ContentType.EPISODE,
                name = "Legacy subtitle",
                metadata = mapOf("openiptv:server_id" to "1:episode:legacy-subtitle"),
            )
            database.replaceCatalog(providerId, emptyList(), listOf(media))
            val settings = SettingsStore(base)
            val http = HttpClient(base)
            val repository = IptvRepository(
                context = context,
                database = database,
                vault = FixedSecretStore(ProviderSecrets()),
                settings = settings,
                providerFactory = ProviderFactory(base, settings, http) { access },
                personalizationHttp = http,
                accountCatalogAccess = { access },
            )
            repository.activateAccountPersonalization(
                namespace = accountNamespace,
                epoch = 1L,
                seedFromLegacyIfNew = false,
                recoverSchedules = false,
            )
            val subtitleContext = IsolatedSubtitleContext(base)
            val cache = SubtitleCache(subtitleContext)
            val selections = SubtitleSelectionStore(subtitleContext)
            val preferences = SubtitlePreferenceStore(subtitleContext)
            val result = SubtitleSearchResult(
                id = "legacy-result",
                fileId = 91_001L,
                fileName = "legacy.srt",
                language = "en",
            )
            selections.select(
                mediaId = media.id,
                artifact = cache.store(
                    result,
                    "1\n00:00:01,000 --> 00:00:02,000\nLegacy\n".toByteArray(),
                    result.fileName,
                ),
            )
            val subtitleRepository = SubtitleRepository(
                credentialStore = SubtitleCredentialStore(subtitleContext),
                client = OpenSubtitlesClient(http),
                cache = cache,
                selectionStore = selections,
                preferenceStore = preferences,
                adoptedPreferenceSink = repository::enqueueAdoptedSubtitlePreference,
            )

            val adopted = requireNotNull(subtitleRepository.preference(media.id, accountNamespace))
            repeat(3) { assertEquals(adopted, subtitleRepository.preference(media.id, accountNamespace)) }
            val scope = PersonalizationScope(providerId, accountNamespace)
            kotlinx.coroutines.withTimeout(5_000L) {
                while (preferences.hasPendingLegacyAdoption(accountNamespace, media.id)) kotlinx.coroutines.delay(10L)
            }
            val pending = database.pendingSubtitlePreferences(scope).single()
            assertEquals(0L, adopted.changedAt)
            assertTrue(adopted.eventId.startsWith("legacy:"))
            assertEquals(adopted.eventId, pending.preference.eventId)

            repository.drainPersonalizationOutbox(scope)

            assertEquals(1, syncPosts)
            assertTrue(database.pendingSubtitlePreferences(scope).isEmpty())
            repeat(3) { subtitleRepository.preference(media.id, accountNamespace) }
            assertTrue(database.pendingSubtitlePreferences(scope).isEmpty())
            repository.drainPersonalizationOutbox(scope)
            assertEquals(1, syncPosts)
            subtitleContext.deleteAll()
        }

    private fun fixture(baseUrl: String): Fixture {
        val provider = database.saveProvider(
            ProviderProfile(
                name = "Interaction server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = baseUrl,
            ),
        )
        val scope = PersonalizationScope(provider, DEFAULT_PERSONALIZATION_PROFILE_ID)
        val settings = SettingsStore(base)
        val http = HttpClient(base)
        val repository = IptvRepository(
            context = context,
            database = database,
            vault = FixedSecretStore(ProviderSecrets(accessToken = "fixture-token")),
            settings = settings,
            providerFactory = ProviderFactory(base, settings, http),
            personalizationHttp = http,
        )
        assertTrue(database.claimPersonalizationSyncSchedule(scope, scheduledAt = 10L))
        return Fixture(repository, scope)
    }

    private inner class Fixture(
        val repository: IptvRepository,
        val scope: PersonalizationScope,
    ) {
        fun enqueue(eventId: String) {
            database.enqueuePersonalizationInteraction(
                PersonalizationInteractionEvent(
                    scope = scope,
                    eventId = eventId,
                    installationId = "installation-1",
                    sessionId = "session-1",
                    canonicalWorkId = "work-$eventId",
                    playableMediaId = "1:movie:$eventId",
                    type = PersonalizationInteractionType.DETAILS_OPEN,
                    occurredAt = 1_700_000_000_000L,
                ),
                createdAt = 20L,
            )
        }
    }

    private fun outboxStates(): List<String> = database.readableDatabase.rawQuery(
        "SELECT state FROM personalization_interaction_outbox ORDER BY id",
        null,
    ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }

    private fun outboxAttempts(): List<Int> = database.readableDatabase.rawQuery(
        "SELECT attempt_count FROM personalization_interaction_outbox ORDER BY id",
        null,
    ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getInt(0) else null }.toList() }

    private fun scheduleCount(): Long = database.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM personalization_sync_schedule",
        null,
    ).use { cursor -> check(cursor.moveToFirst()); cursor.getLong(0) }

    private class FixedSecretStore(private val value: ProviderSecrets) : ProviderSecretStore {
        override fun prepare(value: ProviderSecrets): PreparedProviderSecret = error("Not used")
        override fun materialize(providerId: Long, prepared: PreparedProviderSecret) = error("Not used")
        override fun get(providerId: Long): ProviderSecrets = value
        override fun delete(providerId: Long) = Unit
    }

    private class TempDatabaseContext(base: Context) : ContextWrapper(base) {
        private val root = File(base.filesDir, "open-iptv-outbox-sync-test-${UUID.randomUUID()}").apply { mkdirs() }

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

    private class IsolatedSubtitleContext(base: Context) : ContextWrapper(base) {
        private val id = UUID.randomUUID().toString()
        private val root = File(base.cacheDir, "open-iptv-subtitle-test-$id").apply { mkdirs() }
        private val sharedPreferenceNames = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val scopedName = "$id-$name"
            sharedPreferenceNames += scopedName
            return baseContext.getSharedPreferences(scopedName, mode)
        }

        fun deleteAll() {
            sharedPreferenceNames.forEach(baseContext::deleteSharedPreferences)
            root.deleteRecursively()
        }
    }
}

private class SyncServer(
    private val status: String = "200 OK",
    private val response: (List<String>) -> String,
) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "personalization-outbox-sync-server")
    @Volatile var requestLine = ""
    val headers = mutableMapOf<String, String>()
    val baseUrl = "http://127.0.0.1:${server.localPort}"

    init { thread.start() }

    override fun close() {
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        val socket = try { server.accept() } catch (_: SocketException) { return }
        socket.use(::respond)
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        requestLine = reader.readLine().orEmpty()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) break
            val separator = line.indexOf(':')
            if (separator > 0) synchronized(headers) {
                headers[line.substring(0, separator).lowercase(Locale.US)] = line.substring(separator + 1).trim()
            }
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val chars = CharArray(length)
        var read = 0
        while (read < length) {
            val count = reader.read(chars, read, length - read)
            if (count < 0) break
            read += count
        }
        val request = JSONObject(String(chars, 0, read))
        val ids = request.getJSONArray("events").let { events ->
            List(events.length()) { index -> events.getJSONObject(index).getString("event_id") }
        }
        val bytes = response(ids).toByteArray()
        socket.getOutputStream().apply {
            write(
                ("HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            write(bytes)
            flush()
        }
    }
}

private fun successResponse(results: List<String>): String =
    "{\"profile_id\":\"default\",\"results\":[${results.joinToString(",")}] }"

private fun result(eventId: String, stored: Boolean, duplicate: Boolean): String =
    "{\"event_id\":\"$eventId\",\"stored\":$stored,\"duplicate\":$duplicate," +
        "\"state_applied\":false,\"canonical_event_at\":\"2026-08-13T10:00:00Z\"}"
