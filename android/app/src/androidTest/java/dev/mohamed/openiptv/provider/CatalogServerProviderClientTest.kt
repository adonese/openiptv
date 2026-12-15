package dev.mohamed.openiptv.provider

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.data.LibrarySnapshotChangedException
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_CANONICAL_TITLE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_DISPLAY_TITLE
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_TAGS
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_BURNED_IN
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_LANGUAGES
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_SIZE_BYTES
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_HEIGHT
import dev.mohamed.openiptv.domain.MEDIA_TECHNICAL_VIDEO_WIDTH
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.RecommendationAction
import dev.mohamed.openiptv.domain.RecommendationReasonCode
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.videoQualityDetailLabel
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import dev.mohamed.openiptv.ui.tvPrimaryPersonalizedShelves
import dev.mohamed.openiptv.ui.visibleContinuationSections
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogServerProviderClientTest {
    @Test
    fun guestAndForeignOwnedProfilesCannotAcquireAccountCatalogCapability() = runBlocking {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val access = object : AccountCatalogAccess {
            override fun isTrustedCatalogBase(catalogBaseUrl: String) = true
            override fun activeNamespace(catalogBaseUrl: String) = accountA
            override fun isActive(namespace: String) = namespace == accountA
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse =
                error("A foreign provider must not send an account request")
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
                error("A foreign provider must not send an account mutation")
        }
        val http = HttpClient(context)
        val factory = ProviderFactory(context, dev.mohamed.openiptv.data.SettingsStore(context), http) { access }
        for (owner in listOf(dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, accountB)) {
            val profile = ProviderProfile(
                id = 42L,
                name = "Foreign source",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
                ownerNamespace = owner,
            )
            val secrets = ProviderSecrets(username = "saved", password = "must-not-send")
            assertTrue(runCatching { factory.create(profile, secrets) }.exceptionOrNull() is StaleAccountGenerationException)
            val client = CatalogServerProviderClient(profile, secrets, http, accountCatalogAccess = access)
            assertTrue(runCatching { client.remoteCategories() }.exceptionOrNull() is StaleAccountGenerationException)
            assertTrue(runCatching { client.personalizedFeed(false, 10) }.exceptionOrNull() is StaleAccountGenerationException)
            assertTrue(runCatching { client.accountFavorites(accountA) }.exceptionOrNull() is StaleAccountGenerationException)
        }
    }

    @Test
    fun signedInBrowseUsesAccountCapabilityAndRejectsStaleClients() = runBlocking {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        var active: String? = accountA
        val requests = mutableListOf<String>()
        val access = object : AccountCatalogAccess {
            override fun isTrustedCatalogBase(catalogBaseUrl: String) = true
            override fun activeNamespace(catalogBaseUrl: String) = active
            override fun isActive(namespace: String) = namespace == active
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
                assertEquals(accountA, expectedNamespace)
                assertTrue(headers.isEmpty())
                requests += URI(url).path
                val body = if (URI(url).path == "/v1/status") {
                    """{"provider":{"id":1,"name":"Owned catalog"},"counts":{"MOVIE":1}}"""
                } else {
                    """{"items":[],"catalog_generation":1}"""
                }
                return AccountCatalogResponse(accountA, body)
            }
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = error("Unexpected write")
        }
        val client = CatalogServerProviderClient(
            ProviderProfile(id = 42L, name = "Account", type = ProviderType.CATALOG_SERVER, serverUrl = "https://catalog.example.test", ownerNamespace = accountA),
            ProviderSecrets(),
            HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )
        assertTrue(client.validate().valid)
        client.remoteCategories()
        client.remoteMediaSnapshot(ContentType.MOVIE, LibraryFilter(), 10, true, false)
        client.footballFixtures(1_000L, 2_000L)
        assertEquals(listOf("/v1/status", "/v1/categories", "/v1/media", "/v1/football/fixtures"), requests)
        active = accountB
        val failure = runCatching { client.remoteCategories() }.exceptionOrNull()
        assertTrue(failure is StaleAccountGenerationException)
        assertTrue(runCatching { client.personalizedFeed(false, 10) }.exceptionOrNull() is StaleAccountGenerationException)
        assertEquals(4, requests.size)
    }

    @Test
    fun unavailableAccountNeverFallsBackToSavedCatalogCredentials() = runBlocking {
        val access = object : AccountCatalogAccess {
            override fun isTrustedCatalogBase(catalogBaseUrl: String) = true
            override fun activeNamespace(catalogBaseUrl: String): String? = null
            override fun isActive(namespace: String) = false
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse? = error("Account is unavailable")
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = error("Account is unavailable")
        }
        val client = CatalogServerProviderClient(
            ProviderProfile(id = 42L, name = "Account", type = ProviderType.CATALOG_SERVER, serverUrl = "https://catalog.example.test"),
            ProviderSecrets(username = "legacy", password = "must-not-send"),
            HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )
        assertTrue(runCatching { client.remoteCategories() }.exceptionOrNull() is StaleAccountGenerationException)
    }

    @Test
    fun missingAccountCredentialExplainsSignInWithoutSendingLegacyCredentials() = runBlocking {
        val account = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val access = object : AccountCatalogAccess {
            override fun isTrustedCatalogBase(catalogBaseUrl: String) = true
            override fun activeNamespace(catalogBaseUrl: String): String? = null
            override fun isActive(namespace: String) = false
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse? = error("Missing sign-in must not send a request")
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse? = error("Missing sign-in must not send a request")
        }
        val client = CatalogServerProviderClient(
            ProviderProfile(id = 42L, name = "Account", type = ProviderType.CATALOG_SERVER, serverUrl = "https://catalog.example.test", ownerNamespace = account),
            ProviderSecrets(username = "legacy", password = "must-not-send"),
            HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )
        val failure = runCatching { client.remoteCategories() }.exceptionOrNull()
        assertTrue(failure is dev.mohamed.openiptv.account.AccountReauthenticationRequired)
        assertTrue(failure!!.message!!.contains("Sign in again"))
    }

    @Test
    fun persistedNamespaceNeverCrossRoutesProgressOrFavoritesAfterAccountSwitch() = runBlocking {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        var accountRequests = 0
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountB
            override fun isActive(namespace: String): Boolean = namespace == accountB

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse {
                accountRequests += 1
                error("A stale namespace must fail before an account request")
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse {
                accountRequests += 1
                error("A stale namespace must fail before an account request")
            }
        }
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountA,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(username = "legacy", password = "secret"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )
        val progress = dev.mohamed.openiptv.domain.WatchProgress(
            mediaId = "42:movie:200",
            positionMs = 12_000L,
            durationMs = 90_000L,
            completed = false,
            playedAt = 1_786_528_800_123L,
            eventId = "stale-event",
        )
        val favorite = AccountFavoriteWrite(
            eventId = "stale-favorite",
            installationId = "installation-one",
            sessionId = "session-one",
            eventAt = 1_786_528_800_123L,
            favorite = true,
        )

        val failures = listOf(
            try {
                client.pushProgress("1:movie:200", progress, accountA)
                null
            } catch (failure: Throwable) {
                failure
            },
            try {
                client.removeProgress("1:movie:200", progress, LEGACY_PERSONALIZATION_NAMESPACE)
                null
            } catch (failure: Throwable) {
                failure
            },
            try {
                client.pushAccountFavorite("1:movie:200", favorite, accountA)
                null
            } catch (failure: Throwable) {
                failure
            },
            try {
                client.accountFavorites(accountA)
                null
            } catch (failure: Throwable) {
                failure
            },
        )

        assertTrue(failures.all { it is StaleAccountGenerationException })
        assertEquals(0, accountRequests)
    }

    @Test
    fun signedInFavoritesUseDedicatedMeRoutesAndNeverLegacyProfileWire() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        data class WriteRequest(val url: String, val method: String, val body: String)
        val writes = mutableListOf<WriteRequest>()
        val reads = mutableListOf<String>()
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
                return AccountCatalogResponse(
                    accountNamespace,
                    """{"items":[{"media_id":"1:movie:200","event_at":"2026-08-18T10:00:00Z","revision":2,
                        "media":{"id":"1:movie:200","provider_id":1,"type":"MOVIE","name":"Favorite movie","active":true}}]}""",
                )
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                writes += WriteRequest(url, method, body)
                return AccountCatalogResponse(accountNamespace, """{"applied":true}""")
            }
        }
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountNamespace,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(accessToken = "provider-token-must-not-be-used"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )
        val write = AccountFavoriteWrite(
            eventId = "favorite-event",
            installationId = "installation-one",
            sessionId = "session-one",
            eventAt = 1_786_528_800_123L,
            favorite = true,
        )

        assertTrue(client.pushAccountFavorite("1:movie:200", write, accountNamespace).applied)
        assertTrue(
            client.pushAccountFavorite(
                "1:movie:200",
                write.copy(favorite = false),
                accountNamespace,
            ).applied,
        )
        val snapshot = client.accountFavorites(accountNamespace)

        assertEquals(listOf("PUT", "DELETE"), writes.map(WriteRequest::method))
        assertTrue(writes.all { "/v1/me/favorites/1%3Amovie%3A200" in it.url })
        writes.forEach { request ->
            val body = org.json.JSONObject(request.body)
            assertEquals(
                setOf("event_id", "installation_id", "session_id", "event_at"),
                body.keys().asSequence().toSet(),
            )
            assertFalse(body.has("profile_id"))
        }
        assertEquals(listOf("1:movie:200"), snapshot.serverMediaIds.toList())
        assertEquals("Favorite movie", snapshot.media.single().name)
        assertEquals("1:movie:200", snapshot.media.single().metadata["openiptv:server_id"])
        assertTrue(snapshot.complete)
        assertEquals(1, reads.size)
        assertTrue("/v1/me/favorites?limit=500" in reads.single())
        assertFalse("profile_id" in reads.single())
    }

    @Test
    fun signedInProgressPaginatesCompleteCanonicalHistoryAndMapsStableLocalIds() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val reads = mutableListOf<String>()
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
                val body = if ("cursor=next-page" in url) {
                    """
                        {"items":[{"media_id":"1:episode:900","media_type":"EPISODE",
                          "position_ms":0,"duration_ms":2800000,"completed":true,"removed":true,
                          "played_at":"2026-08-20T10:01:00.456Z","event_id":"episode-event",
                          "updated_at":"2026-08-20T10:01:01Z","revision":2}]}
                    """.trimIndent()
                } else {
                    """
                        {"items":[{"media_id":"1:movie:200","media_type":"MOVIE",
                          "position_ms":12000,"duration_ms":90000,"completed":false,"removed":false,
                          "played_at":"2026-08-20T10:00:00.123Z","event_id":"movie-event",
                          "updated_at":"2026-08-20T10:00:01Z","revision":1}],
                          "next_cursor":"next-page"}
                    """.trimIndent()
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
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountNamespace,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(accessToken = "provider-token-must-not-be-used"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )

        val first = client.accountProgress(accountNamespace)
        val second = client.accountProgress(accountNamespace, cursor = first.nextCursor)

        assertEquals("42:movie:200", first.items.single().progress.mediaId)
        assertEquals(12_000L, first.items.single().progress.positionMs)
        assertEquals("next-page", first.nextCursor)
        assertEquals("42:episode:900", second.items.single().progress.mediaId)
        assertTrue(second.items.single().progress.completed)
        assertTrue(second.items.single().progress.removed)
        assertEquals("", second.nextCursor)
        assertEquals(2, reads.size)
        assertTrue(reads[0].contains("/v1/me/progress?"))
        assertTrue(reads[0].contains("limit=500"))
        assertTrue(reads[0].contains("snapshot=1"))
        assertFalse("cursor=" in reads[0])
        assertTrue(reads[1].contains("limit=500"))
        assertTrue(reads[1].contains("cursor=next-page"))
        assertTrue(reads.all { "profile_id" !in it })
    }

    @Test
    fun signedInProgressRejectsMalformedAndCollidingStableIds() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val responses = listOf(
            """
                {"items":[{"media_id":"garbage:movie:200","media_type":"MOVIE",
                  "position_ms":1,"duration_ms":2,"completed":false,"removed":false,
                  "played_at":"2026-08-20T10:00:00Z","event_id":"bad-provider"}]}
            """.trimIndent(),
            """
                {"items":[
                  {"media_id":"1:movie:200","media_type":"MOVIE","position_ms":1,
                   "duration_ms":2,"completed":false,"removed":false,
                   "played_at":"2026-08-20T10:00:00Z","event_id":"first"},
                  {"media_id":"2:movie:200","media_type":"MOVIE","position_ms":2,
                   "duration_ms":2,"completed":false,"removed":false,
                   "played_at":"2026-08-20T10:00:01Z","event_id":"second"}]}
            """.trimIndent(),
        )
        responses.forEach { responseBody ->
            val access = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
                override fun isActive(namespace: String): Boolean = namespace == accountNamespace
                override suspend fun get(
                    url: String,
                    expectedNamespace: String?,
                    headers: Map<String, String>,
                ): AccountCatalogResponse = AccountCatalogResponse(accountNamespace, responseBody)

                override suspend fun sendJson(
                    url: String,
                    method: String,
                    body: String,
                    expectedNamespace: String?,
                ): AccountCatalogResponse = error("No write expected")
            }
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Account server",
                    ownerNamespace = accountNamespace,
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = "https://catalog.example.test",
                ),
                secrets = ProviderSecrets(),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
                accountCatalogAccess = access,
            )

            val failure = runCatching { client.accountProgress(accountNamespace) }.exceptionOrNull()
            assertTrue(failure is ProviderException)
        }
    }

    @Test
    fun signedInSubtitlePreferencesUseSemanticAccountOnlyWireContract() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        val serverMediaId = "1:episode:episode-7"
        var writtenBody = ""
        var writtenUrl = ""
        var readUrl = ""
        val canonical = """
            {"media_id":"$serverMediaId","selection":{"kind":"EMBEDDED","embedded":{
              "track_id":"manifest-en","language":"en-us","label":"english sdh",
              "mime_type":"text/vtt","role_flags":1088,"selection_flags":1,
              "accessibility_channel":1}},"delay_ms":0,"removed":false,
              "changed_at":"2026-08-20T10:00:00.123Z","event_id":"subtitle-event",
              "updated_at":"2026-08-20T10:00:01Z","revision":3}
        """.trimIndent()
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                readUrl = url
                return AccountCatalogResponse(accountNamespace, "{\"items\":[$canonical]}")
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                assertEquals("PUT", method)
                writtenUrl = url
                writtenBody = body
                return AccountCatalogResponse(
                    accountNamespace,
                    "{\"applied\":true,\"preference\":$canonical}",
                )
            }
        }
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountNamespace,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(accessToken = "provider-token-must-not-be-used"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )
        val preference = SubtitlePreference(
            namespace = accountNamespace,
            mediaId = "42:episode:episode-7",
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = SubtitleTrackDescriptor(
                trackId = "manifest-en",
                language = "en-us",
                label = "english sdh",
                mimeType = "text/vtt",
                roleFlags = 1_088,
                selectionFlags = 1,
                accessibilityChannel = 1,
            ),
            changedAt = 1_776_679_200_123L,
            eventId = "subtitle-event",
        )

        val accepted = client.pushSubtitlePreference(serverMediaId, preference, accountNamespace)
        val snapshot = client.subtitlePreferences(accountNamespace)

        assertEquals(serverMediaId, accepted.serverMediaId)
        assertEquals(SubtitlePreferenceKind.EMBEDDED, accepted.preference.kind)
        assertEquals("en-us", snapshot.single().preference.track?.language)
        assertTrue("/v1/me/subtitle-preferences/1%3Aepisode%3Aepisode-7" in writtenUrl)
        assertTrue("/v1/me/subtitle-preferences?limit=500" in readUrl)
        val body = org.json.JSONObject(writtenBody)
        assertEquals(setOf("selection", "delay_ms", "changed_at", "event_id"), body.keys().asSequence().toSet())
        assertEquals("EMBEDDED", body.getJSONObject("selection").getString("kind"))
        assertFalse(body.toString().contains("profile_id"))
        assertFalse(body.toString().contains("path"))
        assertFalse(body.toString().contains("url"))
        assertFalse(body.toString().contains("token"))
    }

    @Test
    fun selectedVideoTrackObservationUsesOnlyDimensionsOnTheAccountWire() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        var writtenBody = ""
        var writtenUrl = ""
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse = error("Video observation does not use GET")

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse {
                assertEquals("PUT", method)
                assertEquals(accountNamespace, expectedNamespace)
                writtenUrl = url
                writtenBody = body
                return AccountCatalogResponse(
                    accountNamespace,
                    """{"media_id":"1:movie:200","video_metadata":{"width":3840,"height":2160,"observed_at":"2026-08-21T05:00:00Z","source":"MEDIA3_SELECTED_TRACK"}}""",
                )
            }
        }
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountNamespace,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(accessToken = "provider-token-must-not-be-used"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )

        client.pushVideoTrackObservation("1:movie:200", 3_840, 2_160, accountNamespace)

        assertTrue("/v1/me/video-observations/1%3Amovie%3A200" in writtenUrl)
        val body = org.json.JSONObject(writtenBody)
        assertEquals(setOf("width", "height"), body.keys().asSequence().toSet())
        assertEquals(3_840, body.getInt("width"))
        assertEquals(2_160, body.getInt("height"))
        assertFalse(body.toString().contains("title"))
        assertFalse(body.toString().contains("url"))
        client.pushVideoTrackObservation("1:movie:200", 3_840, 2_160, accountNamespace, "MEDIA3_MANIFEST")
        val manifestBody = org.json.JSONObject(writtenBody)
        assertEquals(setOf("width", "height", "source"), manifestBody.keys().asSequence().toSet())
        assertEquals("MEDIA3_MANIFEST", manifestBody.getString("source"))
    }

    @Test
    fun legacyPrivateCatalogAlsoAcceptsSelectedTrackDimensions() = runBlocking {
        LocalCatalogServer().use { server ->
            server.client().pushVideoTrackObservation(
                serverMediaId = "1:movie:200",
                width = 1_920,
                height = 1_080,
                expectedNamespace = LEGACY_PERSONALIZATION_NAMESPACE,
            )

            val request = server.videoObservationRequests().single()
            assertEquals("PUT", request.method)
            assertEquals("/v1/video-observations/1:movie:200", request.path)
            val body = org.json.JSONObject(request.body)
            assertEquals(setOf("width", "height"), body.keys().asSequence().toSet())
            assertEquals(1_920, body.getInt("width"))
            assertEquals(1_080, body.getInt("height"))
        }
    }

    @Test
    fun signedInHomeUsesOneConditionalRequestAndReusesValidatedBody() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        data class Request(val url: String, val headers: Map<String, String>)
        val requests = mutableListOf<Request>()
        val body =
            """
            {
              "generated_at":"2026-08-18T10:01:00Z",
              "snapshot_id":"snapshot-1",
              "feed_revision":"feed-1",
              "algorithm_version":"model-1",
              "sections":[
                {"id":"CONTINUATION","title":"Continue watching","items":[{
                  "id":"continue-1","media_id":"1:movie:100","provider_id":1,
                  "kind":"MOVIE","continuation_type":"RESUME","source_section_id":"CONTINUATION",
                  "media":{"id":"1:movie:100","provider_id":1,"remote_id":"100",
                    "type":"MOVIE","name":"Continue movie","active":true}
                }]},
                {"id":"RECOMMENDED_FOR_YOU","title":"For you","items":[{
                  "id":"recommend-1","media_id":"1:movie:200","provider_id":1,
                  "kind":"MOVIE","canonical_work_id":"work-200","offer_id":"offer-200",
                  "delivery_id":"delivery-1","reason_code":"EXPLORE","source_section_id":"RECOMMENDATIONS",
                  "media":{"id":"1:movie:200","provider_id":1,"remote_id":"200",
                    "type":"MOVIE","name":"Recommended movie","active":true}
                }]}
              ]
            }
            """.trimIndent()
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse {
                assertEquals(accountNamespace, expectedNamespace)
                requests += Request(url, headers)
                return if (requests.size == 1) {
                    AccountCatalogResponse(
                        namespace = accountNamespace,
                        body = body,
                        statusCode = 200,
                        headers = mapOf(
                            "etag" to listOf("\"home-17\""),
                            "x-request-id" to listOf("request-17"),
                        ),
                    )
                } else {
                    AccountCatalogResponse(accountNamespace, "", statusCode = 304)
                }
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse = error("No write expected")
        }
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountNamespace,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(accessToken = "provider-token-must-not-be-used"),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )

        val initial = client.personalizedFeedSnapshot(includeLocked = false, limit = 12)
        val validated = client.personalizedFeedSnapshot(
            includeLocked = false,
            limit = 12,
            cached = initial.httpCache,
        )

        assertEquals(accountNamespace, initial.feed.profileId)
        assertEquals(
            listOf("continue_watching", "recommended_for_you"),
            initial.feed.sections.map { it.id },
        )
        assertEquals(initial.feed, validated.feed)
        // Actual parser output preserves wire attribution while normalizing outer sections.
        val continued = initial.feed.sections[0].items.single()
        val recommended = initial.feed.sections[1].items.single()
        assertEquals("CONTINUATION", continued.sectionId)
        assertEquals("RECOMMENDATIONS", recommended.sectionId)
        val visible = initial.feed.sections.visibleContinuationSections(
            providerId = null, preferAuthoritativeRecommendations = true,
        )
        val projected = tvPrimaryPersonalizedShelves(visible)
        assertEquals(listOf("continue_watching", "picks_for_you"), projected.map { it.sectionId })
        assertEquals(continued, projected[0].entries.single().item)
        org.junit.Assert.assertSame(continued.media, projected[0].entries.single().item.media)
        org.junit.Assert.assertSame(recommended, projected[1].entries.single().item)
        val aggregateOnly = listOf(dev.mohamed.openiptv.domain.FeedSection(
            "personalized", "For you", listOf(continued, recommended),
        )).visibleContinuationSections(providerId = null, preferAuthoritativeRecommendations = true)
        val aggregateProjection = tvPrimaryPersonalizedShelves(aggregateOnly)
        assertEquals(projected.map { it.sectionId }, aggregateProjection.map { it.sectionId })
        assertEquals(continued, aggregateProjection[0].entries.single().item)
        org.junit.Assert.assertSame(continued.media, aggregateProjection[0].entries.single().item.media)
        org.junit.Assert.assertSame(recommended, aggregateProjection[1].entries.single().item)
        assertFalse(initial.notModified)
        assertTrue(validated.notModified)
        assertEquals(2, requests.size)
        assertTrue(requests.all { "/v1/me/home?" in it.url })
        assertTrue(requests.all { "profile_id" !in it.url && "limit=12" in it.url && "include_locked=false" in it.url })
        assertTrue(requests.first().headers.isEmpty())
        assertEquals(mapOf("If-None-Match" to "\"home-17\""), requests.last().headers)
        assertEquals("\"home-17\"", initial.httpCache?.etag)
        assertEquals(body, validated.httpCache?.responseBody)
    }

    @Test
    fun signedInRecommendationPageSendsOpaqueCursorAndParsesTheNextOne() = runBlocking {
        val accountNamespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
        var requestUrl = ""
        var requestHeaders = emptyMap<String, String>()
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String = accountNamespace
            override fun isActive(namespace: String): Boolean = namespace == accountNamespace

            override suspend fun get(
                url: String,
                expectedNamespace: String?,
                headers: Map<String, String>,
            ): AccountCatalogResponse {
                requestUrl = url
                requestHeaders = headers
                return AccountCatalogResponse(
                    namespace = accountNamespace,
                    body = """
                        {"generated_at":"2026-08-18T10:01:00Z","sections":[{
                          "id":"semantic-movie-genre-comedy","title":"Comedy","next_cursor":"page-3",
                          "semantic":{"dimension":"GENRE","value":"comedy","content_type":"MOVIE"},
                          "items":[{"id":"item-1","media_id":"1:movie:1","provider_id":1,
                            "kind":"MOVIE","canonical_work_id":"work-1","delivery_id":"delivery-1",
                            "media":{"id":"1:movie:1","provider_id":1,"remote_id":"1",
                              "type":"MOVIE","name":"Comedy One","active":true}}]
                        }]}
                    """.trimIndent(),
                    headers = mapOf("etag" to listOf("\"page-etag\"")),
                )
            }

            override suspend fun sendJson(
                url: String,
                method: String,
                body: String,
                expectedNamespace: String?,
            ): AccountCatalogResponse = error("No write expected")
        }
        val client = CatalogServerProviderClient(
            profile = ProviderProfile(
                id = 42L,
                name = "Account server",
                ownerNamespace = accountNamespace,
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.test",
            ),
            secrets = ProviderSecrets(),
            http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            accountCatalogAccess = access,
        )

        val page = client.personalizedFeedSnapshot(
            includeLocked = true,
            limit = 30,
            cursor = "snapshot/page 2",
            cached = PersonalizedFeedHttpCache("\"old-etag\"", "{}"),
        )

        assertTrue("/v1/me/recommendations?" in requestUrl)
        assertEquals("snapshot/page 2", android.net.Uri.parse(requestUrl).getQueryParameter("cursor"))
        assertTrue(requestHeaders.isEmpty())
        assertEquals("page-3", page.feed.sections.single().nextCursor)
        assertEquals("GENRE", page.feed.sections.single().semantic?.dimension)
        assertEquals(ContentType.MOVIE, page.feed.sections.single().semantic?.contentType)
        assertEquals(null, page.httpCache)
    }

    @Test
    fun personalizedFeedParsesExactBackendEpisodeShapeAndNormalizesContinuationSection() = runBlocking {
        LocalCatalogServer().use { server ->
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )

            val feed = client.personalizedFeed(includeLocked = false, limit = 30)
            val section = feed.sections.single()
            val item = section.items.single()

            assertEquals("continue_watching", section.id)
            assertEquals(FeedContinuationType.NEXT, item.continuationType)
            assertEquals("42:episode:901", item.media.id)
            assertEquals("42:series:300", item.parentSeries?.id)
            assertEquals("1:episode:901", item.media.metadata[CatalogServerProviderClient.METADATA_SERVER_ID])
            assertEquals("42:episode:901", item.episode?.id)
            assertEquals("false", server.lastFeedQuery()["include_locked"])
            assertEquals("30", server.lastFeedQuery()["limit"])
        }
    }

    @Test
    fun recommendationWithoutContinuationTypeDefaultsToStart() = runBlocking {
        LocalCatalogServer(recommendationOnly = true).use { server ->
            val feed = server.client().personalizedFeed(includeLocked = true, limit = 30)

            val section = feed.sections.single()
            val item = section.items.single()
            assertEquals("recommended_for_you", section.id)
            assertEquals(FeedContinuationType.START, item.continuationType)
            assertEquals(ContentType.MOVIE, item.media.type)
            assertEquals("42:movie:200", item.media.id)
            assertEquals("legacy-v1", feed.profileId)
            assertEquals("snapshot-17", feed.snapshotId)
            assertEquals("catalog-656-profile-17", feed.feedRevision)
            assertEquals("content-v1", feed.algorithmVersion)
            assertEquals(false, feed.stale)
            assertEquals("work-200", item.canonicalWorkId)
            assertEquals("offer-200", item.offerId)
            assertEquals("delivery-17-0", item.deliveryId)
            assertEquals("snapshot-17", item.snapshotId)
            assertEquals("content-v1", item.algorithmVersion)
            assertEquals("recommended_for_you", item.sectionId)
            assertEquals(3, item.rowIndex)
            assertEquals(0, item.rank)
            assertEquals(RecommendationReasonCode.BECAUSE_GENRE, item.reasonCode)
            assertEquals(mapOf("genre" to "Drama"), item.reasonParameters)
            assertEquals(
                linkedSetOf(RecommendationAction.PLAY, RecommendationAction.DETAILS, RecommendationAction.NOT_INTERESTED),
                item.allowedActions,
            )
            assertEquals("default", server.lastFeedQuery()["profile_id"])
        }
    }

    @Test
    fun feedLimitIsClampedToFrozenBackendMaximum() = runBlocking {
        LocalCatalogServer(recommendationOnly = true).use { server ->
            server.client().personalizedFeed(includeLocked = true, limit = 100)

            assertEquals("50", server.lastFeedQuery()["limit"])
        }
    }

    @Test
    fun feedTimestampAcceptsRfc3339NanoFractionsAndTimezoneOffsets() = runBlocking {
        val base = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, Calendar.AUGUST, 12, 10, 0, 0)
        }.timeInMillis
        val cases = listOf(
            "2026-08-12T10:00:00.1Z" to base + 100L,
            "2026-08-12T10:00:00.123Z" to base + 123L,
            "2026-08-12T10:00:00.123456Z" to base + 123L,
            "2026-08-12T10:00:00.123456789+04:00" to base - 4 * 60 * 60_000L + 123L,
        )

        cases.forEach { (timestamp, expected) ->
            LocalCatalogServer(feedGeneratedAt = timestamp).use { server ->
                assertEquals(timestamp, expected, server.client().personalizedFeed().generatedAt)
            }
        }
    }

    @Test
    fun progressPutAndSeriesDeleteUseExactBackendBodiesAndCanonicalAck() = runBlocking {
        LocalCatalogServer().use { server ->
            val signedOutAccess = object : AccountCatalogAccess {
                override fun activeNamespace(catalogBaseUrl: String): String? = null
                override fun isActive(namespace: String): Boolean =
                    namespace == LEGACY_PERSONALIZATION_NAMESPACE

                override suspend fun get(
                    url: String,
                    expectedNamespace: String?,
                    headers: Map<String, String>,
                ): AccountCatalogResponse = error("Legacy progress must not use account GET")

                override suspend fun sendJson(
                    url: String,
                    method: String,
                    body: String,
                    expectedNamespace: String?,
                ): AccountCatalogResponse = error("Legacy progress must not use account JSON")
            }
            val client = server.client(signedOutAccess)
            val put = dev.mohamed.openiptv.domain.WatchProgress(
                mediaId = "42:movie:200",
                positionMs = 12_000L,
                durationMs = 90_000L,
                completed = false,
                playedAt = 1_786_528_800_123L,
                eventId = "put-event",
            )
            val putAck = client.pushProgress(
                "1:movie:200",
                put,
                LEGACY_PERSONALIZATION_NAMESPACE,
            )
            val delete = dev.mohamed.openiptv.domain.WatchProgress(
                mediaId = "42:series:300",
                positionMs = 0L,
                durationMs = 0L,
                completed = false,
                playedAt = 1_786_528_801_123L,
                eventId = "delete-event",
                removed = true,
            )
            val deleteAck = client.removeProgress(
                "1:series:300",
                delete,
                LEGACY_PERSONALIZATION_NAMESPACE,
            )

            val requests = server.progressRequests()
            assertEquals(listOf("PUT", "DELETE"), requests.map(ProgressRequest::method))
            assertEquals(listOf("/v1/progress/1:movie:200", "/v1/progress/1:series:300"), requests.map(ProgressRequest::path))
            val putBody = org.json.JSONObject(requests[0].body)
            assertEquals(setOf("position_ms", "duration_ms", "completed", "played_at", "event_id"), putBody.keys().asSequence().toSet())
            assertEquals(12_000L, putBody.getLong("position_ms"))
            assertEquals("put-event", putBody.getString("event_id"))
            val deleteBody = org.json.JSONObject(requests[1].body)
            assertEquals(setOf("played_at", "event_id"), deleteBody.keys().asSequence().toSet())
            assertEquals("delete-event", deleteBody.getString("event_id"))
            assertEquals("put-event", putAck.eventId)
            assertFalse(putAck.removed)
            assertEquals("delete-event", deleteAck.eventId)
            assertTrue(deleteAck.removed)
        }
    }

    @Test
    fun localFeedPublishesImmediatelyWhileThreeSecondRemoteRefreshStillSucceeds() = runBlocking {
        LocalCatalogServer(feedDelayMs = 3_000L).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = "Delayed feed", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val local = MediaEntry(
                    id = "$providerId:movie:local",
                    providerId = providerId,
                    remoteId = "local",
                    type = ContentType.MOVIE,
                    name = "Local resume",
                    streamUrl = "https://media.invalid/local.mp4",
                    durationMs = 100_000L,
                    metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:movie:local"),
                )
                repository.database.upsertMediaSnapshots(listOf(local))
                repository.database.updateHistory(local.id, 10_000L, 100_000L, false, playedAt = 10_000L)

                val localStarted = System.nanoTime()
                val immediate = repository.localPersonalizedFeed()
                val localElapsedMs = (System.nanoTime() - localStarted) / 1_000_000L
                assertTrue(localElapsedMs < 1_000L)
                assertEquals(local.id, immediate.sections.single().items.single().media.id)

                val remoteStarted = System.nanoTime()
                val refreshed = repository.remotePersonalizedFeed()
                val remoteElapsedMs = (System.nanoTime() - remoteStarted) / 1_000_000L
                assertTrue(remoteElapsedMs >= 2_500L)
                assertEquals(1, refreshed.sections.count { it.id == "continue_watching" })
                assertTrue(refreshed.sections.flatMap { it.items }.any { it.media.remoteId == "901" })
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun partialFeedEpisodeDoesNotRetireTheRestOfTheCachedQueue() = runBlocking {
        LocalCatalogServer().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = "Queue cache", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val parent = MediaEntry(
                    id = "$providerId:series:300",
                    providerId = providerId,
                    remoteId = "300",
                    type = ContentType.SERIES,
                    name = "Series",
                    metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:series:300"),
                )
                val episodes = (900..902).mapIndexed { index, remoteId ->
                    Episode(
                        id = "$providerId:episode:$remoteId",
                        providerId = providerId,
                        seriesRemoteId = "300",
                        seasonNumber = 1,
                        episodeNumber = index + 1,
                        name = "Episode ${index + 1}",
                        streamUrl = "https://media.invalid/$remoteId.mp4",
                        metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:episode:$remoteId"),
                    )
                }
                repository.database.upsertMediaSnapshots(listOf(parent))
                repository.database.upsertSeriesEpisodes(parent, mapOf(1 to episodes))

                repository.remotePersonalizedFeed()

                assertEquals(episodes.map(Episode::id), repository.database.episodeQueue(parent).map(Episode::id))
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun removeSeriesRecommendationQueuesDeleteAndImportsCanonicalTombstone() = runBlocking {
        LocalCatalogServer().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = "Series removal", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val series = MediaEntry(
                    id = "$providerId:series:300",
                    providerId = providerId,
                    remoteId = "300",
                    type = ContentType.SERIES,
                    name = "Series recommendation",
                    metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:series:300"),
                )
                repository.database.upsertMediaSnapshots(listOf(series))
                val (_, write) = requireNotNull(repository.database.removeFromFeed(series.id, playedAt = 10_000L))
                val pending = repository.database.pendingProgressMutations(providerId).single()
                assertTrue(write.queuedForServer)
                assertEquals("1:series:300", pending.serverMediaId)
                assertEquals(dev.mohamed.openiptv.data.ProgressOutboxOperation.DELETE, pending.operation)

                repository.drainProgressOutbox(providerId)

                assertTrue(repository.database.pendingProgressMutations(providerId).isEmpty())
                assertTrue(repository.database.watchProgress(series.id)?.removed == true)
                assertEquals("DELETE", server.progressRequests().single().method)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun missingEpisodeProgressRefreshesSeriesCacheThenRetriesOnce() = runBlocking {
        LocalCatalogServer(progressEpisode404Once = true).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = "Episode recovery", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val parent = MediaEntry(
                    id = "$providerId:series:300",
                    providerId = providerId,
                    remoteId = "300",
                    type = ContentType.SERIES,
                    name = "Series",
                    metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:series:300"),
                )
                val episode = Episode(
                    id = "$providerId:episode:900",
                    providerId = providerId,
                    seriesRemoteId = "300",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    name = "Pilot",
                    streamUrl = "https://media.invalid/900.mp4",
                    durationMs = 100_000L,
                    metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:episode:900"),
                )
                repository.database.upsertMediaSnapshots(listOf(parent))
                repository.database.upsertSeriesEpisodes(parent, mapOf(1 to listOf(episode)))
                repository.database.updateHistory(episode.id, 20_000L, 100_000L, false, playedAt = 20_000L)

                repository.drainProgressOutbox(providerId)

                assertEquals(2, server.progressRequests().size)
                assertEquals(1, server.episodeRequestCount())
                assertTrue(repository.database.pendingProgressMutations(providerId).isEmpty())
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun conflictPoisonIsQuarantinedWithoutBlockingLaterMedia() = runBlocking {
        LocalCatalogServer(conflictProgressMediaId = "1:movie:poison").use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = "Poison queue", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                fun movie(remoteId: String) = MediaEntry(
                    id = "$providerId:movie:$remoteId",
                    providerId = providerId,
                    remoteId = remoteId,
                    type = ContentType.MOVIE,
                    name = remoteId,
                    durationMs = 100_000L,
                    metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "1:movie:$remoteId"),
                )
                val poison = movie("poison")
                val healthy = movie("healthy")
                repository.database.upsertMediaSnapshots(listOf(poison, healthy))
                repository.database.updateHistory(poison.id, 10_000L, 100_000L, false, playedAt = 10_000L)
                repository.database.updateHistory(healthy.id, 20_000L, 100_000L, false, playedAt = 20_000L)

                repository.drainProgressOutbox(providerId)

                assertTrue(repository.database.pendingProgressMutations(providerId).isEmpty())
                assertEquals(listOf("1:movie:poison", "1:movie:healthy"), server.progressRequests().map { it.path.substringAfterLast('/') })
                repository.database.readableDatabase.rawQuery(
                    "SELECT http_status FROM progress_sync_failures WHERE provider_id=?",
                    arrayOf(providerId.toString()),
                ).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(409, cursor.getInt(0))
                }
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun remoteMediaPageForwardsCursorLimitAndGlobalSort() = runBlocking {
        LocalCatalogServer().use { server ->
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )

            val page = client.remoteMediaPage(
                type = ContentType.LIVE,
                filter = LibraryFilter(sortMode = SortMode.NAME_DESC),
                cursor = "",
                pageSize = 1,
                includeLocked = false,
                includeStale = false,
            )

            assertEquals(listOf("100"), page.items.map { it.remoteId })
            assertEquals("1", page.nextCursor)
            assertEquals(
                mapOf(
                    "limit" to "1",
                    "include_stale" to "false",
                    "include_locked" to "false",
                    "type" to "LIVE",
                    "sort" to "name_desc",
                ),
                server.lastMediaQuery(),
            )
        }
    }

    @Test
    fun repositoryKeepsServerSearchOrderAcrossPagesAndCache() = runBlocking {
        LocalCatalogServer(searchResults = true).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                ProviderProfile(name = "Authoritative search", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val query = "spider:---man"
                val expected = listOf("9100", "9101", "9102")
                assertEquals(expected, repository.search(query, providerId, limit = 3).map(MediaEntry::remoteId))
                assertEquals(expected, repository.search(query, limit = 3).map(MediaEntry::remoteId))
                assertEquals(query, server.lastMediaQuery()["q"])

                val filter = LibraryFilter(providerId = providerId, query = query, sortMode = SortMode.NAME_ASC)
                assertEquals(expected, repository.media(ContentType.MOVIE, filter, limit = 3).map(MediaEntry::remoteId))
                assertEquals(expected, repository.media(ContentType.MOVIE, filter.copy(providerId = null), limit = 3).map(MediaEntry::remoteId))
                val first = repository.librarySnapshotPage(ContentType.MOVIE, filter, pageSize = 2)
                assertEquals(expected.take(2), first.media.items.map(MediaEntry::remoteId))
                assertEquals("search-page-2", first.media.nextCursor)
                val second = repository.libraryMediaPage(ContentType.MOVIE, filter, pageSize = 2, cursor = first.media.nextCursor!!)
                assertEquals(expected.drop(2), second.items.map(MediaEntry::remoteId))

                val recentFilter = filter.copy(sortMode = SortMode.RECENTLY_WATCHED)
                assertEquals(expected, repository.media(ContentType.MOVIE, recentFilter, limit = 3).map(MediaEntry::remoteId))
                val recentFirst = repository.librarySnapshotPage(ContentType.MOVIE, recentFilter, pageSize = 2)
                assertEquals(expected.take(2), recentFirst.media.items.map(MediaEntry::remoteId))
                val recentSecond = repository.libraryMediaPage(
                    ContentType.MOVIE, recentFilter, pageSize = 2, cursor = recentFirst.media.nextCursor!!,
                )
                assertEquals(expected.drop(2), recentSecond.items.map(MediaEntry::remoteId))

                // The cache now contains matching titles, but must not run a
                // second search or silently substitute those rows on failure.
                val cached = repository.cachedLibraryBootstrapPage(ContentType.MOVIE, filter, pageSize = 2)
                assertTrue(cached.media.items.isEmpty())
                assertTrue(repository.cachedMedia(ContentType.MOVIE, filter, limit = 3).isEmpty())
                server.failMedia = true
                assertTrue(runCatching { repository.search(query, providerId, limit = 3) }.isFailure)
                assertTrue(runCatching { repository.media(ContentType.MOVIE, filter, limit = 3) }.isFailure)
                assertTrue(runCatching { repository.librarySnapshotPage(ContentType.MOVIE, filter, pageSize = 2) }.isFailure)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun mixedProviderSearchPreservesEachSourceOrderAndKeepsLocalSearchAvailable() = runBlocking {
        LocalCatalogServer(searchResults = true).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (catalogId) = repository.saveProvider(
                ProviderProfile(name = "First search source", type = ProviderType.CATALOG_SERVER, serverUrl = server.baseUrl),
                ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            val (localId) = repository.saveProvider(
                ProviderProfile(name = "Second search source", type = ProviderType.M3U),
                ProviderSecrets(),
                syncImmediately = false,
            )
            try {
                val local = MediaEntry(
                    id = "$localId:movie:local", providerId = localId, remoteId = "local",
                    type = ContentType.MOVIE, name = "Spider-Man",
                )
                repository.database.upsertMediaSnapshots(listOf(local))
                val expected = listOf(catalogId to "9100", catalogId to "9101", localId to "local")
                val filter = LibraryFilter(query = "spider man", sortMode = SortMode.NAME_ASC)

                assertEquals(expected, repository.search(filter.query, limit = 3).map { it.providerId to it.remoteId })
                assertEquals(expected, repository.media(ContentType.MOVIE, filter, limit = 3).map { it.providerId to it.remoteId })
                assertEquals(listOf(local.id), repository.search(filter.query, localId, limit = 3).map(MediaEntry::id))

                server.failMedia = true
                assertEquals(listOf(local.id), repository.search(filter.query, limit = 3).map(MediaEntry::id))
            } finally {
                repository.deleteProvider(catalogId)
                repository.deleteProvider(localId)
            }
        }
    }

    @Test
    fun remoteMediaFlattensNestedPresentationAndExternalIdsWithoutChangingRawName() = runBlocking {
        LocalCatalogServer().use { server ->
            val movie = server.client().remoteMedia(
                type = ContentType.MOVIE,
                limit = 1,
                includeLocked = true,
                includeStale = false,
            ).single()

            assertEquals("AR-SUBS - Inception (2010) (US)", movie.name)
            assertEquals("Inception", movie.metadata[MEDIA_PRESENTATION_DISPLAY_TITLE])
            assertEquals("Inception", movie.metadata[MEDIA_PRESENTATION_CANONICAL_TITLE])
            assertEquals("LANGUAGE:AR|SUBTITLE:SUBS", movie.metadata[MEDIA_PRESENTATION_TAGS])
            assertEquals("LIKELY", movie.metadata[MEDIA_SUBTITLE_BURNED_IN])
            assertEquals("ar", movie.metadata[MEDIA_SUBTITLE_LANGUAGES])
            assertEquals("27205", movie.metadata["tmdb_id"])
            assertEquals("tt1375666", movie.metadata["imdb_id"])
        }
    }

    @Test
    fun remoteCatalogBootstrapReturnsCategoriesAndFirstPageFromOneGeneration() = runBlocking {
        LocalCatalogServer().use { server ->
            val snapshot = server.client().remoteCatalogSnapshot(
                type = ContentType.MOVIE,
                filter = LibraryFilter(sortMode = SortMode.NAME_ASC),
                pageSize = 2,
                includeLocked = false,
                includeStale = false,
            )

            assertEquals(1L, snapshot.catalogGeneration)
            assertEquals(1L, snapshot.media.catalogGeneration)
            assertEquals(listOf("live-cat", "movie-cat"), snapshot.categories.map { it.remoteId })
            val liveCategory = snapshot.categories.first()
            assertEquals("UK| Live", liveCategory.name)
            assertEquals("UK", liveCategory.prefix)
            assertEquals("Live", liveCategory.description)
            assertEquals("sports", liveCategory.groupId)
            assertEquals("Sports", liveCategory.groupName)
            assertEquals(2, liveCategory.groupSortOrder)
            assertEquals(listOf("200"), snapshot.media.items.map { it.remoteId })
            assertEquals(1, server.firstPageMediaRequestCount())
            assertEquals(
                mapOf(
                    "type" to "MOVIE",
                    "include_locked" to "false",
                    "include_stale" to "false",
                    "limit" to "2",
                    "sort" to "name_asc",
                ),
                server.lastMediaQuery(),
            )
        }
    }

    @Test
    fun footballFixturesParseAllCorrelatedChannelsAndMapThemToTheLocalProvider() = runBlocking {
        LocalCatalogServer().use { server ->
            val fromAt = 1_787_040_000_000L
            val toAt = fromAt + 24 * 3_600_000L

            val fixtures = server.client().footballFixtures(fromAt, toAt)

            assertEquals(1, fixtures.size)
            val fixture = fixtures.single()
            assertEquals("fixture-one", fixture.id)
            assertEquals("premier-league", fixture.leagueId)
            assertEquals("Premier League", fixture.league)
            assertEquals("Arsenal vs Chelsea", fixture.matchTitle)
            assertEquals("Fixture publisher", fixture.broadcaster)
            assertEquals(listOf("42:live:100", "42:live:101"), fixture.channels.map { it.localMediaId })
            assertEquals(listOf("Sports One", "Event Feed"), fixture.channels.map { it.name })
            assertEquals(listOf("EXPLICIT", "EXPLICIT"), fixture.channels.map { it.matchSource })
            assertTrue(server.lastFixtureQuery().getValue("from").endsWith("Z"))
            assertTrue(server.lastFixtureQuery().getValue("to").endsWith("Z"))
        }
    }

    @Test
    fun fetchCatalogMapsServerRowsAndSeriesEpisodesToLocalProviderIds() = runBlocking {
        LocalCatalogServer().use { server ->
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = "${server.baseUrl}/openapi.yaml",
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )

            val validation = client.validate()
            val catalog = client.fetchCatalog { _, _, _ -> }
            val live = catalog.media.first { it.remoteId == "100" }
            val movie = catalog.media.single { it.type == ContentType.MOVIE }
            val series = catalog.media.single { it.type == ContentType.SERIES }
            val playback = client.resolvePlayback(live)
            val programs = client.programs(live, 0L, Long.MAX_VALUE)
            val details = client.seriesDetails(series)
            val episode = details.seasons.getValue(1).single()
            val program = programs.single()

            assertTrue(validation.valid)
            assertEquals(2, catalog.categories.size)
            assertEquals(4, catalog.media.size)
            assertEquals("42:live:100", live.id)
            assertEquals("1:live:100", live.metadata[CatalogServerProviderClient.METADATA_SERVER_ID])
            assertEquals("true", live.metadata[CatalogServerProviderClient.METADATA_SERVER_HAS_CATCHUP])
            assertTrue("The catalog resolves catch-up playback", live.hasCatchup)
            assertEquals("http://media.example/live/100.ts", playback.uri)
            assertTrue(playback.isLive)
            assertTrue(playback.startOverAvailable)
            // The current programme starts over from its beginning through the catalog.
            assertTrue(client.supportsProgramArchivePlayback(live, program))
            val archive = client.resolvePlayback(live, program)
            assertEquals("http://media.example/timeshift/100.ts", archive.uri)
            assertFalse(archive.isLive)
            assertEquals("Morning News", archive.subtitle)
            assertEquals(program.startAt.toString(), server.lastCatchupQuery["start"])
            assertEquals(program.endAt.toString(), server.lastCatchupQuery["end"])
            // A programme older than the channel's seven-day archive is refused before any request.
            val expired = program.copy(startAt = program.startAt - 8 * 86_400_000L, endAt = program.endAt - 8 * 86_400_000L)
            assertFalse(client.supportsProgramArchivePlayback(live, expired))
            var archiveFailure: Throwable? = null
            try {
                client.resolvePlayback(live, expired)
            } catch (error: Throwable) {
                archiveFailure = error
            }
            assertTrue(archiveFailure is ProviderException)
            assertEquals("42:program:100:program-1", program.id)
            assertEquals("news", program.channelId)
            assertEquals("Morning News", program.title)
            assertTrue(program.endAt > program.startAt)
            assertEquals("42:series:300", series.id)
            assertEquals("Up to 4K UHD", series.videoQualityDetailLabel())
            assertEquals("3840", movie.metadata[MEDIA_TECHNICAL_VIDEO_WIDTH])
            assertEquals("2160", movie.metadata[MEDIA_TECHNICAL_VIDEO_HEIGHT])
            assertEquals("8250000000", movie.metadata[MEDIA_TECHNICAL_SIZE_BYTES])
            assertEquals("42:episode:900", episode.id)
            assertEquals("http://media.example/series/900.mp4", episode.streamUrl)
            assertEquals("1920", episode.metadata[MEDIA_TECHNICAL_VIDEO_WIDTH])
            assertEquals("1080", episode.metadata[MEDIA_TECHNICAL_VIDEO_HEIGHT])
            assertEquals("1500000000", episode.metadata[MEDIA_TECHNICAL_SIZE_BYTES])
            assertEquals(
                listOf(MediaSegmentType.RECAP, MediaSegmentType.INTRO),
                episode.segments.map { it.type },
            )
            assertEquals(62_000L, episode.segments.last().endMs)

            val directSegments = client.mediaSegments(
                MediaEntry(
                    id = episode.id,
                    providerId = episode.providerId,
                    remoteId = "900",
                    type = ContentType.EPISODE,
                    name = episode.name,
                    metadata = episode.metadata,
                ),
            )
            assertEquals(
                listOf(MediaSegmentType.OUTRO, MediaSegmentType.CREDITS),
                directSegments.map { it.type },
            )
            assertEquals("NORMALIZED_BACKEND", directSegments.first().source)
        }
    }

    @Test
    fun repositoryLoadsCurrentProgramsForCatalogServerCards() = runBlocking {
        LocalCatalogServer().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Catalog current-program test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val live = repository.media(
                    type = ContentType.LIVE,
                    filter = LibraryFilter(providerId = providerId),
                    limit = 10,
                ).first { it.remoteId == "100" }

                val programs = repository.currentPrograms(listOf(live)).getValue(live.id)

                assertEquals("Morning News", programs.single().title)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun repositorySeriesDetailsReconcilesEpisodeProgressForEveryEntryPath() = runBlocking {
        LocalCatalogServer().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Catalog series-progress test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val series = repository.media(
                    type = ContentType.SERIES,
                    filter = LibraryFilter(providerId = providerId),
                    limit = 10,
                ).single()
                val first = requireNotNull(repository.seriesDetails(series.id))
                val episode = first.seasons.getValue(1).single()
                repository.database.updateHistory(
                    episode.id,
                    positionMs = 40_000L,
                    durationMs = 100_000L,
                    ended = false,
                    playedAt = 200L,
                )

                val refreshedEpisode = requireNotNull(repository.seriesDetails(series.id))
                    .seasons.getValue(1).single()

                assertEquals(
                    listOf(MediaSegmentType.RECAP, MediaSegmentType.INTRO),
                    refreshedEpisode.segments.map { it.type },
                )
                assertEquals(40_000L, refreshedEpisode.resumePositionMs)
                assertEquals(200L, refreshedEpisode.lastPlayedAt)
                assertEquals(40_000L, refreshedEpisode.watchProgress?.positionMs)
                assertFalse(refreshedEpisode.watchProgress?.completed == true)

                repository.database.updateHistory(
                    episode.id,
                    positionMs = 100_000L,
                    durationMs = 100_000L,
                    ended = true,
                    playedAt = 300L,
                )
                val watchedEpisode = requireNotNull(repository.seriesDetails(series.id))
                    .seasons.getValue(1).single()
                assertEquals(0L, watchedEpisode.resumePositionMs)
                assertEquals(100_000L, watchedEpisode.watchProgress?.positionMs)
                assertTrue(watchedEpisode.watchProgress?.completed == true)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun repositorySurfacesRemoteProgramFailureWhenNoCachedGuideDataExists() = runBlocking {
        LocalCatalogServer(failPrograms = true).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Catalog guide failure test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val live = repository.media(
                    type = ContentType.LIVE,
                    filter = LibraryFilter(providerId = providerId),
                    limit = 1,
                ).single()

                var failure: Throwable? = null
                try {
                    repository.programs(live, 0L, Long.MAX_VALUE)
                } catch (error: Throwable) {
                    failure = error
                }

                assertTrue("Remote EPG failure must reach the Guide retry path", failure != null)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun repositoryMapsStaleBoundCursorToSnapshotChange() = runBlocking {
        LocalCatalogServer().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Catalog stale cursor test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                var snapshotChanged = false
                try {
                    repository.libraryMediaPage(
                        type = ContentType.MOVIE,
                        filter = LibraryFilter(providerId = providerId),
                        pageSize = 1,
                        cursor = "stale-generation",
                    )
                } catch (_: LibrarySnapshotChangedException) {
                    snapshotChanged = true
                }

                assertTrue("HTTP 409 must invalidate the accumulated library snapshot", snapshotChanged)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun multiPageMediaRestartsAfterOneStaleCursor() = runBlocking {
        LocalCatalogServer(staleOnceOnSecondPage = true).use { server ->
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )

            val media = client.remoteMedia(
                type = ContentType.LIVE,
                limit = 2,
                includeLocked = true,
                includeStale = false,
            )

            assertEquals(listOf("100", "101"), media.map(MediaEntry::remoteId))
            assertEquals(1, server.staleResponseCount())
        }
    }

    @Test
    fun detailLookupUsesProviderIdAdvertisedByServerStatus() = runBlocking {
        LocalCatalogServer(backendProviderId = 7L).use { server ->
            val client = CatalogServerProviderClient(
                profile = ProviderProfile(
                    id = 42L,
                    name = "Local server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )

            val media = client.remoteMediaById("42:live:100")

            assertEquals("100", media?.remoteId)
            assertEquals("7:live:100", media?.metadata?.get(CatalogServerProviderClient.METADATA_SERVER_ID))
            assertEquals(1_920, media?.observedVideoWidth)
            assertEquals(1_080, media?.observedVideoHeight)
            assertEquals("MEDIA3_SELECTED_TRACK", media?.videoTrackVerificationScope)
            assertEquals("/v1/media/7:live:100", server.lastDetailPath)
        }
    }

    @Test
    fun repositoryRestartsAllProviderSnapshotWhenCatalogGenerationChanges() = runBlocking {
        LocalCatalogServer(publishOnceDuringLibrarySnapshot = true).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (localProviderId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Local generation retry test",
                    type = ProviderType.M3U,
                ),
                secrets = ProviderSecrets(),
                syncImmediately = false,
            )
            val (catalogProviderId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Catalog generation retry test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val local = MediaEntry(
                    id = "$localProviderId:live:local",
                    providerId = localProviderId,
                    remoteId = "local",
                    type = ContentType.LIVE,
                    name = "Local channel",
                    streamUrl = "https://media.example/local.m3u8",
                )
                repository.database.upsertMediaSnapshots(listOf(local))

                val snapshot = repository.librarySnapshotPage(
                    type = ContentType.LIVE,
                    filter = LibraryFilter(),
                    pageSize = 10,
                )

                assertTrue(snapshot.categories.any { it.remoteId == "live-cat" })
                assertTrue(snapshot.media.items.any { it.id == local.id })
                assertTrue(snapshot.media.items.any { it.providerId == catalogProviderId && it.remoteId == "100" })
                assertEquals(2, server.firstPageMediaRequestCount())
                assertEquals("Snapshot loading must not pay for separate status requests", 0, server.statusRequestCount())
            } finally {
                repository.deleteProvider(catalogProviderId)
                repository.deleteProvider(localProviderId)
            }
        }
    }

    @Test
    fun repositoryTombstonesOnlyDefiniteRemoteAbsenceAndPreservesUserState() = runBlocking {
        LocalCatalogServer().use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (providerId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Catalog tombstone test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val live = repository.media(
                    type = ContentType.LIVE,
                    filter = LibraryFilter(providerId = providerId),
                    limit = 1,
                ).single()
                assertTrue(repository.toggleFavorite(live.id))

                server.detailMode = DetailMode.FAILURE
                val cachedFallback = repository.media(live.id)
                assertEquals(live.id, cachedFallback?.id)
                assertTrue(cachedFallback?.favorite == true)
                assertEquals(
                    listOf(live.id),
                    repository.media(
                        ContentType.LIVE,
                        LibraryFilter(providerId = providerId, favoritesOnly = true),
                        limit = 10,
                    ).map(MediaEntry::id),
                )

                server.detailMode = DetailMode.MISSING
                assertTrue(repository.media(live.id) == null)
                assertTrue(
                    repository.media(
                        ContentType.LIVE,
                        LibraryFilter(providerId = providerId, favoritesOnly = true),
                        limit = 10,
                    ).isEmpty(),
                )

                server.detailMode = DetailMode.AVAILABLE
                val rematerialized = repository.media(
                    ContentType.LIVE,
                    LibraryFilter(providerId = providerId),
                    limit = 1,
                ).single()
                assertTrue("A remote return should restore durable local user state", rematerialized.favorite)
            } finally {
                repository.deleteProvider(providerId)
            }
        }
    }

    @Test
    fun allProvidersKeepsHealthyResultsWhenOneProviderFails() = runBlocking {
        LocalCatalogServer(failMedia = true).use { server ->
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
            val repository = app.container.repository
            val (localProviderId) = repository.saveProvider(
                profile = ProviderProfile(name = "Healthy local test", type = ProviderType.M3U),
                secrets = ProviderSecrets(),
                syncImmediately = false,
            )
            val (failingProviderId) = repository.saveProvider(
                profile = ProviderProfile(
                    name = "Failing catalog test",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                secrets = ProviderSecrets(username = "client", password = "secret"),
                syncImmediately = false,
            )
            try {
                val healthy = MediaEntry(
                    id = "$localProviderId:movie:healthy",
                    providerId = localProviderId,
                    remoteId = "healthy",
                    type = ContentType.MOVIE,
                    name = "Healthy movie",
                    streamUrl = "https://media.example/healthy.mp4",
                )
                repository.database.upsertMediaSnapshots(listOf(healthy))
                val warning = async(start = CoroutineStart.UNDISPATCHED) { repository.warnings.first() }

                val results = repository.media(ContentType.MOVIE, LibraryFilter(), limit = 10)

                assertTrue(results.any { it.id == healthy.id })
                assertTrue(warning.await().message.contains("showing results"))
            } finally {
                repository.deleteProvider(failingProviderId)
                repository.deleteProvider(localProviderId)
            }
        }
    }
}

private enum class DetailMode { AVAILABLE, MISSING, FAILURE }

private data class ProgressRequest(val method: String, val path: String, val body: String)

private class LocalCatalogServer(
    private val failPrograms: Boolean = false,
    @Volatile var failMedia: Boolean = false,
    private val searchResults: Boolean = false,
    staleOnceOnSecondPage: Boolean = false,
    private val backendProviderId: Long = 1L,
    publishOnceDuringLibrarySnapshot: Boolean = false,
    private val feedGeneratedAt: String = "2026-08-12T10:00:00Z",
    private val recommendationOnly: Boolean = false,
    private val feedDelayMs: Long = 0L,
    progressEpisode404Once: Boolean = false,
    private val conflictProgressMediaId: String = "",
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-catalog-server")
    private val expectedAuth = "Basic " + Base64.encodeToString("client:secret".toByteArray(), Base64.NO_WRAP)
    private var lastMediaQuery: Map<String, String> = emptyMap()
    private var lastFeedQuery: Map<String, String> = emptyMap()
    private var lastFixtureQuery: Map<String, String> = emptyMap()
    private var lastCatchupQueryValue: Map<String, String> = emptyMap()
    val lastCatchupQuery: Map<String, String> get() = synchronized(this) { lastCatchupQueryValue }
    private val staleSecondPagePending = AtomicBoolean(staleOnceOnSecondPage)
    private val staleResponses = AtomicInteger(0)
    private val publishDuringSnapshotPending = AtomicBoolean(publishOnceDuringLibrarySnapshot)
    private val oldCategorySnapshotPending = AtomicBoolean(publishOnceDuringLibrarySnapshot)
    private val generation = AtomicInteger(1)
    private val statusRequests = AtomicInteger(0)
    private val firstPageMediaRequests = AtomicInteger(0)
    private val progressRequests = mutableListOf<ProgressRequest>()
    private val videoObservationRequests = mutableListOf<ProgressRequest>()
    private val episodeRequests = AtomicInteger(0)
    private val episodeProgressMissing = AtomicBoolean(progressEpisode404Once)
    @Volatile var detailMode: DetailMode = DetailMode.AVAILABLE
    @Volatile var lastDetailPath: String = ""
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    @Synchronized
    fun lastMediaQuery(): Map<String, String> = lastMediaQuery

    @Synchronized
    fun lastFeedQuery(): Map<String, String> = lastFeedQuery

    @Synchronized
    fun lastFixtureQuery(): Map<String, String> = lastFixtureQuery

    fun staleResponseCount(): Int = staleResponses.get()

    fun statusRequestCount(): Int = statusRequests.get()

    fun firstPageMediaRequestCount(): Int = firstPageMediaRequests.get()

    fun episodeRequestCount(): Int = episodeRequests.get()

    fun client(accountCatalogAccess: AccountCatalogAccess? = null) = CatalogServerProviderClient(
        profile = ProviderProfile(
            id = 42L,
            name = "Local server",
            ownerNamespace = accountCatalogAccess?.activeNamespace(baseUrl) ?: dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE,
            type = ProviderType.CATALOG_SERVER,
            serverUrl = baseUrl,
        ),
        secrets = ProviderSecrets(username = "client", password = "secret"),
        http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = accountCatalogAccess,
    )

    @Synchronized
    fun progressRequests(): List<ProgressRequest> = progressRequests.toList()

    @Synchronized
    fun videoObservationRequests(): List<ProgressRequest> = videoObservationRequests.toList()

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
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        val method = requestLine.substringBefore(' ')
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) break
            val separator = line.indexOf(':')
            if (separator > 0) headers[line.substring(0, separator).lowercase()] = line.substring(separator + 1).trim()
        }
        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val requestBody = CharArray(contentLength).let { buffer ->
            var offset = 0
            while (offset < buffer.size) {
                val read = reader.read(buffer, offset, buffer.size - offset)
                if (read < 0) break
                offset += read
            }
            String(buffer, 0, offset)
        }
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val uri = URI.create("http://127.0.0.1$target")
        if (uri.path != "/openapi.yaml" && headers["authorization"] != expectedAuth) {
            writeResponse(socket, """{"error":"unauthorized"}""", status = "401 Unauthorized")
            return
        }
        if (uri.path == "/v1/media" && queryParams(uri)["cursor"] == "stale-generation") {
            writeResponse(
                socket,
                """{"error":"catalog changed; refresh the first page","code":"stale_cursor","catalog_generation":2}""",
                status = "409 Conflict",
            )
            return
        }
        if (
            uri.path == "/v1/media" &&
            queryParams(uri)["cursor"] == "1" &&
            staleSecondPagePending.compareAndSet(true, false)
        ) {
            staleResponses.incrementAndGet()
            writeResponse(
                socket,
                """{"error":"catalog changed; refresh the first page","code":"stale_cursor","catalog_generation":2}""",
                status = "409 Conflict",
            )
            return
        }
        if (failMedia && uri.path in setOf("/v1/media", "/v1/catalog")) {
            writeResponse(socket, """{"error":"catalog unavailable"}""", status = "503 Service Unavailable")
            return
        }
        if (failPrograms && uri.path.endsWith("/programs")) {
            writeResponse(socket, """{"error":"upstream unavailable"}""", status = "503 Service Unavailable")
            return
        }
        if (uri.path.startsWith("/v1/progress/")) {
            synchronized(this) { progressRequests += ProgressRequest(method, uri.path, requestBody) }
            val progressMediaId = uri.path.substringAfter("/v1/progress/")
            if (progressMediaId == conflictProgressMediaId) {
                writeResponse(socket, """{"error":"event id already used"}""", status = "409 Conflict")
                return
            }
            if (progressMediaId.contains(":episode:") && episodeProgressMissing.compareAndSet(true, false)) {
                writeResponse(socket, """{"error":"media not found"}""", status = "404 Not Found")
                return
            }
            writeResponse(socket, progressResponse(method, uri.path, requestBody))
            return
        }
        if (uri.path.startsWith("/v1/video-observations/")) {
            synchronized(this) { videoObservationRequests += ProgressRequest(method, uri.path, requestBody) }
            val mediaID = uri.path.substringAfter("/v1/video-observations/")
            val dimensions = org.json.JSONObject(requestBody)
            writeResponse(
                socket,
                """{"media_id":"$mediaID","video_metadata":{"width":${dimensions.getInt("width")},"height":${dimensions.getInt("height")},"observed_at":"2026-08-21T05:00:00Z","source":"MEDIA3_SELECTED_TRACK"}}""",
            )
            return
        }
        if (uri.path == "/v1/media/now-next") {
            // This fake is an older catalog without the batched guide read, as the per-channel
            // program tests expect: it answers 404, and callers fall back to one read per channel.
            writeResponse(socket, """{"error":"not found"}""", status = "404 Not Found")
            return
        }
        val liveDetailPath = "/v1/media/$backendProviderId:live:100"
        if (uri.path == liveDetailPath) {
            lastDetailPath = uri.path
            when (detailMode) {
                DetailMode.MISSING -> {
                    writeResponse(socket, """{"error":"media not found"}""", status = "404 Not Found")
                    return
                }
                DetailMode.FAILURE -> {
                    writeResponse(socket, """{"error":"catalog unavailable"}""", status = "503 Service Unavailable")
                    return
                }
                DetailMode.AVAILABLE -> Unit
            }
        }
        val body = when (uri.path) {
            "/v1/status" -> {
                statusRequests.incrementAndGet()
                statusBody()
            }
            "/v1/categories" -> categoriesBody()
            "/v1/football/fixtures" -> queryParams(uri).let { query ->
                synchronized(this) { lastFixtureQuery = query }
                fixturesBody()
            }
            "/v1/catalog" -> queryParams(uri).let { query ->
                rememberMediaQuery(query)
                firstPageMediaRequests.incrementAndGet()
                if (publishDuringSnapshotPending.compareAndSet(true, false)) generation.incrementAndGet()
                catalogBody(query)
            }
            "/v1/feed" -> queryParams(uri).let { query ->
                rememberFeedQuery(query)
                if (feedDelayMs > 0L) Thread.sleep(feedDelayMs)
                feedBody()
            }
            "/v1/media" -> queryParams(uri).let { query ->
                rememberMediaQuery(query)
                if (query["cursor"].isNullOrBlank()) {
                    firstPageMediaRequests.incrementAndGet()
                    if (publishDuringSnapshotPending.compareAndSet(true, false)) generation.incrementAndGet()
                }
                mediaBody(query)
            }
            "/v1/media/1:live:100/programs" -> programsBody(queryParams(uri))
            "/v1/media/1:live:100/catchup" -> queryParams(uri).let { query ->
                synchronized(this) { lastCatchupQueryValue = query }
                """{"media_id":"1:live:100","stream_url":"http://media.example/timeshift/100.ts",""" +
                    """"container_extension":"ts","start_at":"2026-11-05T19:00:00Z","end_at":"2026-11-05T20:00:00Z",""" +
                    """"duration_minutes":60,"live":true}"""
            }
            liveDetailPath -> liveDetailBody()
            "/v1/media/1:series:300" ->
                JSONObject(mediaBody(mapOf("type" to "SERIES"))).getJSONArray("items").getJSONObject(0).toString()
            "/v1/media/1:series:300/episodes" -> {
                episodeRequests.incrementAndGet()
                episodesBody()
            }
            "/v1/media/1:episode:900/segments" -> segmentsBody()
            "/openapi.yaml" -> "openapi: 3.0.3\n"
            else -> """{"error":"not found"}"""
        }
        writeResponse(socket, body, if (uri.path == "/openapi.yaml") "application/yaml" else "application/json")
    }

    @Synchronized
    private fun rememberMediaQuery(query: Map<String, String>) {
        lastMediaQuery = query
    }

    @Synchronized
    private fun rememberFeedQuery(query: Map<String, String>) {
        lastFeedQuery = query
    }

    private fun feedBody(): String = if (recommendationOnly) {
        """
        {
          "profile_id": "default",
          "snapshot_id": "snapshot-17",
          "feed_revision": "catalog-656-profile-17",
          "algorithm_version": "content-v1",
          "generated_at": "$feedGeneratedAt",
          "expires_at": "2026-08-13T10:00:00Z",
          "stale": false,
          "sections": [{
            "id": "RECOMMENDED_FOR_YOU",
            "title": "Recommended for you",
            "items": [{
              "id": "recommendation:1:movie:200",
              "media_id": "1:movie:200",
              "provider_id": 1,
              "kind": "MOVIE",
              "reason": "Because you watched drama",
              "canonical_work_id": "work-200",
              "offer_id": "offer-200",
              "delivery_id": "delivery-17-0",
              "row_index": 3,
              "rank": 0,
              "reason_code": "BECAUSE_GENRE",
              "reason_parameters": {"genre": "Drama"},
              "allowed_actions": ["PLAY", "DETAILS", "NOT_INTERESTED", "FUTURE_ACTION"],
              "media": {
                "id": "1:movie:200",
                "provider_id": 1,
                "remote_id": "200",
                "type": "MOVIE",
                "name": "Movie",
                "stream_url": "http://media.example/movie/200.mp4",
                "duration_ms": 7200000,
                "active": true
              }
            }]
          }]
        }
        """.trimIndent()
    } else """
        {
          "profile_id": "default",
          "generated_at": "$feedGeneratedAt",
          "sections": [{
            "id": "CONTINUATION",
            "title": "Continue watching",
            "items": [{
              "id": "continuation:1:episode:901",
              "media_id": "1:episode:901",
              "provider_id": 1,
              "kind": "EPISODE",
              "continuation_type": "NEXT",
              "reason": "Up next",
              "episode": {
                "id": "1:episode:901",
                "series_id": "1:series:300",
                "series_remote_id": "300",
                "series_name": "Series",
                "season_number": 1,
                "episode_number": 2,
                "name": "Episode 2",
                "stream_url": "http://media.example/series/901.mp4",
                "container_extension": "mp4",
                "duration_ms": 3600000,
                "headers": {"User-Agent": "LocalCatalogTest"}
              },
              "parent_series": {
                "id": "1:series:300",
                "provider_id": 1,
                "remote_id": "300",
                "type": "SERIES",
                "name": "Series",
                "logo_url": "http://media.example/series.png",
                "active": true
              }
            }]
          }]
        }
    """.trimIndent()

    private fun progressResponse(method: String, path: String, requestBody: String): String {
        val request = org.json.JSONObject(requestBody)
        val mediaId = path.substringAfter("/v1/progress/")
        val removed = method == "DELETE"
        val type = mediaId.split(':').getOrNull(1)?.uppercase() ?: "MOVIE"
        val playedAt = request.getString("played_at")
        val eventId = request.getString("event_id")
        return """
            {
              "applied": true,
              "state": {
                "media_id": "$mediaId",
                "media_type": "$type",
                "position_ms": ${if (removed) 0L else request.optLong("position_ms")},
                "duration_ms": ${if (removed) 0L else request.optLong("duration_ms")},
                "completed": ${if (removed) false else request.optBoolean("completed")},
                "removed": $removed,
                "played_at": "$playedAt",
                "event_id": "$eventId",
                "updated_at": "$playedAt",
                "revision": 1
              }
            }
        """.trimIndent()
    }

    private fun statusBody(): String = """
        {
          "provider": {"id": $backendProviderId, "name": "Backend Provider", "type": "XTREAM", "generation": ${generation.get()}},
          "counts": {"LIVE": 2, "MOVIE": 1, "SERIES": 1},
          "health_counts": {"unknown": 4},
          "sync_running": false,
          "checks_running": false,
          "config": {}
        }
    """.trimIndent()

    private fun categoriesBody(): String {
        val snapshotGeneration = if (oldCategorySnapshotPending.compareAndSet(true, false)) {
            1
        } else {
            generation.get()
        }
        return """
        {
          "items": [
            {"id": 1, "provider_id": 1, "remote_id": "live-cat", "name": "UK| Live", "prefix": "UK", "description": "Live", "type": "LIVE", "sort_order": 0, "hidden": false, "locked": false, "active": true, "group_id": "sports", "group_name": "Sports", "group_sort_order": 2},
            {"id": 2, "provider_id": 1, "remote_id": "movie-cat", "name": "Movies", "prefix": "", "description": "Movies", "type": "MOVIE", "sort_order": 1, "hidden": false, "locked": false, "active": true}
          ],
          "catalog_generation": $snapshotGeneration
        }
        """.trimIndent()
    }

    private fun fixturesBody(): String = """
        {
          "generated_at": "2026-08-22T10:00:00Z",
          "items": [
            {
              "id": "fixture-one",
              "league_id": "premier-league",
              "league": "Premier League",
              "kickoff_at": "2026-08-23T15:00:00Z",
              "home_team": "Arsenal",
              "away_team": "Chelsea",
              "broadcaster": "Fixture publisher",
              "channels": [
                {
                  "channel_id": "1:live:100",
                  "channel_remote_id": "100",
                  "name": "Sports One",
                  "match_source": "EXPLICIT"
                },
                {
                  "channel_id": "1:live:101",
                  "channel_remote_id": "101",
                  "name": "Event Feed",
                  "match_source": "EXPLICIT"
                }
              ],
              "channel_id": "1:live:100",
              "channel_remote_id": "100"
            },
            {"id": "invalid", "league": "Premier League"}
          ]
        }
    """.trimIndent()

    private fun catalogBody(query: Map<String, String>): String = JSONObject()
        .put("catalog_generation", generation.get())
        .put("categories", JSONObject(categoriesBody()).getJSONArray("items"))
        .put("media", JSONObject(mediaBody(query)))
        .toString()

    private fun mediaBody(query: Map<String, String>): String =
        if (searchResults && query["q"].orEmpty().isNotBlank()) {
            val next = if (query["cursor"] == "search-page-2") "" else "search-page-2"
            val items = if (next.isEmpty()) {
                listOf("9102" to "Alpha")
            } else {
                listOf("9100" to "Zed", "9101" to "Spider-Man")
            }
            JSONObject().put("items", org.json.JSONArray(items.map { (id, name) ->
                JSONObject().put("id", "1:movie:$id").put("provider_id", 1).put("remote_id", id)
                    .put("type", "MOVIE").put("name", name).put("active", true)
                    .put("stream_url", "http://media.example/movie/$id.mp4")
            })).put("next_cursor", next).put("catalog_generation", generation.get()).toString()
        } else when (query["type"] to query["cursor"].orEmpty()) {
            "LIVE" to "" -> """
                {
                  "items": [
                    {
                      "id": "1:live:100",
                      "provider_id": 1,
                      "remote_id": "100",
                      "type": "LIVE",
                      "category_remote_id": "live-cat",
                      "name": "News",
                      "stream_url": "http://media.example/live/100.ts",
                      "logo_url": "http://media.example/news.png",
                      "added_at": "2026-06-30T06:00:00Z",
                      "container_extension": "ts",
                      "epg_channel_id": "news",
                      "channel_number": 1,
                      "has_catchup": true,
                      "catchup_days": 7,
                      "headers": {"User-Agent": "LocalCatalogTest"},
                      "metadata": {"xtream:category_names": "Live"},
                      "hidden": false,
                      "locked": false,
                      "active": true,
                      "health": {"status": "unknown", "consecutive_failures": 0}
                    }
                  ],
                  "next_cursor": "1",
                  "catalog_generation": ${generation.get()}
                }
            """.trimIndent()
            "LIVE" to "1" -> """
                {"items": [{"id": "1:live:101", "provider_id": 1, "remote_id": "101", "type": "LIVE", "name": "Sports", "stream_url": "http://media.example/live/101.ts", "active": true}], "catalog_generation": ${generation.get()}}
            """.trimIndent()
            "MOVIE" to "" -> """
                {
                  "items": [{
                    "id": "1:movie:200",
                    "provider_id": 1,
                    "remote_id": "200",
                    "type": "MOVIE",
                    "category_remote_id": "movie-cat",
                    "name": "AR-SUBS - Inception (2010) (US)",
                    "stream_url": "http://media.example/movie/200.mp4",
                    "duration_ms": 7200000,
                    "presentation": {
                      "display_title": "Inception",
                      "canonical_title": "Inception",
                      "prefix": "AR-SUBS",
                      "tags": ["LANGUAGE:AR", "SUBTITLE:SUBS"],
                      "year": 2010,
                      "country": "US",
                      "subtitle_hint": {
                        "burned_in": "LIKELY",
                        "languages": ["ar"],
                        "confidence": 0.96,
                        "provenance": "provider_title"
                      },
                      "confidence": 0.96,
                      "provenance": "provider_title",
                      "parser_version": "provider-title-v1"
                    },
                    "external_ids": {"tmdb": 27205, "imdb": "tt1375666"},
                    "technical_info": {
                      "width": 3840,
                      "height": 2160,
                      "size_bytes": 8250000000,
                      "source": "XTREAM_VOD_INFO",
                      "observed_at": "2026-08-24T05:00:00Z"
                    },
                    "active": true
                  }],
                  "catalog_generation": ${generation.get()}
                }
            """.trimIndent()
            "SERIES" to "" -> """
                {"items": [{"id": "1:series:300", "provider_id": 1, "remote_id": "300", "type": "SERIES", "category_remote_id": "movie-cat", "name": "Series", "technical_info":{"width":3840,"height":2160,"source":"XTREAM_SERIES_INFO","scope":"EPISODE_AGGREGATE"}, "active": true}], "catalog_generation": ${generation.get()}}
            """.trimIndent()
            else -> """{"items": [], "catalog_generation": ${generation.get()}}"""
        }

    private fun liveDetailBody(): String = """
        {
          "id": "$backendProviderId:live:100",
          "provider_id": $backendProviderId,
          "remote_id": "100",
          "type": "LIVE",
          "category_remote_id": "live-cat",
          "name": "News",
          "stream_url": "http://media.example/live/100.ts",
          "container_extension": "ts",
          "epg_channel_id": "news",
          "channel_number": 1,
          "has_catchup": true,
          "catchup_days": 7,
          "video_metadata": {
            "width": 1920,
            "height": 1080,
            "observed_at": "2026-08-21T05:00:00Z",
            "source": "MEDIA3_SELECTED_TRACK"
          },
          "active": true
        }
    """.trimIndent()

    private fun programsBody(query: Map<String, String>): String {
        if (query["limit"] != "500" || query["source"] != "simple") return """{"items": []}"""
        val start = System.currentTimeMillis() - 30_000L
        val end = System.currentTimeMillis() + 30_000L
        return """
            {
              "items": [
                {
                  "id": "program-1",
                  "media_id": "1:live:100",
                  "stream_remote_id": "100",
                  "epg_channel_id": "news",
                  "channel_id": "news",
                  "title": "Morning News",
                  "description": "Top stories",
                  "start": "$start",
                  "end": "$end",
                  "start_at": "$start",
                  "end_at": "$end",
                  "lang": "en",
                  "now_playing": true,
                  "has_archive": false
                }
              ]
            }
        """.trimIndent()
    }

    private fun episodesBody(): String = """
        {
          "items": [
            {
              "id": "1:episode:900",
              "provider_id": 1,
              "series_remote_id": "300",
              "season_number": 1,
              "episode_number": 1,
              "name": "Pilot",
              "stream_url": "http://media.example/series/900.mp4",
              "container_extension": "mp4",
              "duration_ms": 3600000,
              "headers": {"User-Agent": "LocalCatalogTest"},
              "technical_info": {
                "width": 1920,
                "height": 1080,
                "size_bytes": 1500000000,
                "source": "XTREAM_SERIES_INFO",
                "scope": "EPISODE"
              },
              "segments": [
                {"type": "INTRO", "start_ms": 12000, "end_ms": 62000, "source": "NORMALIZED_BACKEND", "confidence": 0.97},
                {"type": "RECAP", "start_ms": 0, "end_ms": 10000, "source": "NORMALIZED_BACKEND"},
                {"type": "VENDOR_SPECIAL", "start_ms": 0, "end_ms": 5000, "source": "IGNORED"},
                {"type": "INTRO", "start_ms": 90000, "end_ms": 90000, "source": "IGNORED"}
              ]
            }
          ]
        }
    """.trimIndent()

    private fun segmentsBody(): String = """
        {
          "items": [
            {"type": "CREDITS", "start_ms": 3540000, "end_ms": 3600000, "source": "NORMALIZED_BACKEND", "confidence": 0.91},
            {"type": "OUTRO", "start_ms": 3480000, "end_ms": 3540000, "source": "NORMALIZED_BACKEND"},
            {"type": "OUTRO", "start_ms": -1, "end_ms": 1000, "source": "IGNORED"}
          ]
        }
    """.trimIndent()

    private fun queryParams(uri: URI): Map<String, String> =
        uri.rawQuery
            .orEmpty()
            .split('&')
            .mapNotNull { part ->
                val index = part.indexOf('=')
                if (index <= 0) null else decode(part.substring(0, index)) to decode(part.substring(index + 1))
            }
            .toMap()

    private fun decode(value: String): String =
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())

    private fun writeResponse(socket: Socket, responseBody: String, contentType: String = "application/json", status: String = "200 OK") {
        val body = responseBody.toByteArray(Charsets.UTF_8)
        val headers = (
            "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }
}
