package dev.mohamed.openiptv.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.data.AccountFavoriteMutation
import dev.mohamed.openiptv.data.AccountFavoriteOperation
import dev.mohamed.openiptv.data.PendingAccountFavoriteMutation
import dev.mohamed.openiptv.data.HiddenChannelOperation
import dev.mohamed.openiptv.data.HiddenChannelPreference
import dev.mohamed.openiptv.data.PendingHiddenChannelMutation
import dev.mohamed.openiptv.data.PendingPersonalizationInteraction
import dev.mohamed.openiptv.data.PendingProgressMutation
import dev.mohamed.openiptv.data.PendingSubtitlePreferenceMutation
import dev.mohamed.openiptv.data.PersonalizationInteractionEvent
import dev.mohamed.openiptv.data.PersonalizationInteractionType
import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.data.ProgressOutboxOperation
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountSyncClientTest {
    @Test
    fun mixedBatchUsesOneBoundedRequestAndMinimumSubtitleSelection() = runBlocking {
        val batch = mixedBatch()
        val access = CapturingSyncAccess { body ->
            val expected = batch.eventKinds()
            JSONObject().put(
                "results",
                org.json.JSONArray().also { results ->
                    expected.forEach { (eventId, kind) ->
                        results.put(
                            JSONObject()
                                .put("event_id", eventId)
                                .put("kind", kind)
                                .put("accepted", true)
                                .put("already_accepted", false)
                                .put("state_applied", true),
                        )
                    }
                },
            ).toString()
        }

        val response = client(access).post(batch, ACCOUNT_NAMESPACE)

        assertEquals("https://catalog.example.test/v1/me/sync", access.url)
        assertEquals("POST", access.method)
        assertEquals(ACCOUNT_NAMESPACE, access.expectedNamespace)
        val body = JSONObject(access.body)
        assertEquals(
            setOf("progress", "favorites", "subtitle_preferences", "hidden_channels", "recommendation_events"),
            body.keys().asSequence().toSet(),
        )
        assertFalse(body.has("profile_id"))
        assertEquals("UPSERT", body.getJSONArray("progress").getJSONObject(0).getString("operation"))
        assertEquals("REMOVE", body.getJSONArray("favorites").getJSONObject(0).getString("operation"))
        val selection = body.getJSONArray("subtitle_preferences")
            .getJSONObject(0)
            .getJSONObject("selection")
        assertEquals(setOf("kind", "embedded"), selection.keys().asSequence().toSet())
        assertEquals("EMBEDDED", selection.getString("kind"))
        val embedded = selection.getJSONObject("embedded")
        assertEquals(setOf("language"), embedded.keys().asSequence().toSet())
        assertEquals("en", embedded.getString("language"))
        val hiddenChannel = body.getJSONArray("hidden_channels").getJSONObject(0)
        assertEquals("1:live:13", hiddenChannel.getString("media_id"))
        assertEquals("REMOVE", hiddenChannel.getString("operation"))
        assertEquals("hidden-channel-1", hiddenChannel.getString("event_id"))
        val recommendation = body.getJSONArray("recommendation_events").getJSONObject(0)
        assertEquals("details_open", recommendation.getString("event_type"))
        assertEquals(5, response.results.size)
        assertTrue(response.results.all { it.stateApplied })
    }

    @Test
    fun missingProgressDoesNotBlockValidHistoryOrOtherPreferences() = runBlocking {
        val source = mixedBatch()
        val missing = source.progress.single().copy(
            id = 9L, mediaId = "42:movie:missing", serverMediaId = "1:movie:missing",
            progress = source.progress.single().progress.copy(mediaId = "42:movie:missing", eventId = "missing-event"),
        )
        val batch = source.copy(progress = source.progress + missing)
        val acknowledged = mutableSetOf<String>()
        var requests = 0
        val access = CapturingSyncAccess { raw ->
            requests++
            val body = JSONObject(raw)
            val progress = body.optJSONArray("progress")
            if (progress != null && (0 until progress.length()).any {
                progress.getJSONObject(it).getString("media_id") == "1:movie:missing"
            }) throw AccountCatalogHttpException(404, retryable = false)
            val results = org.json.JSONArray()
            val kinds = mapOf("progress" to "progress", "favorites" to "favorite",
                "subtitle_preferences" to "subtitle_preference", "hidden_channels" to "hidden_channel",
                "recommendation_events" to "recommendation_event")
            kinds.forEach { (field, kind) ->
                body.optJSONArray(field)?.let { items ->
                    repeat(items.length()) { index ->
                        val event = items.getJSONObject(index).getString("event_id")
                        acknowledged += event
                        results.put(JSONObject().put("event_id", event).put("kind", kind).put("accepted", true))
                    }
                }
            }
            JSONObject().put("results", results).toString()
        }
        val response = client(access).postRecoveringMissingTargets(batch, ACCOUNT_NAMESPACE)
        assertEquals(source.eventKinds().keys, acknowledged)
        assertEquals(source.eventKinds().keys, response.results.map { it.eventId }.toSet())
        assertEquals(listOf(missing), response.unavailableProgress)
        assertEquals(5, requests)
    }

    @Test
    fun missingTargetsInEveryOtherOutboxLeaveTheirHealthySiblingsSyncable() = runBlocking {
        val source = mixedBatch()
        for (missingKind in listOf("favorite", "subtitle_preference", "hidden_channel", "recommendation_event")) {
            val missingEvent = source.eventKinds().entries.single { it.value == missingKind }.key
            val accepted = hashSetOf<String>()
            var requests = 0
            val access = CapturingSyncAccess { raw ->
                requests++
                val results = org.json.JSONArray()
                val body = JSONObject(raw)
                val events = buildList {
                    syncKinds.forEach { (field, kind) ->
                        body.optJSONArray(field)?.let { items ->
                            repeat(items.length()) { add(items.getJSONObject(it).getString("event_id") to kind) }
                        }
                    }
                }
                if (events.any { it.first == missingEvent }) throw AccountCatalogHttpException(404, retryable = false)
                events.forEach { (event, kind) ->
                    accepted += event
                    results.put(JSONObject().put("event_id", event).put("kind", kind).put("accepted", true))
                }
                JSONObject().put("results", results).toString()
            }

            val response = client(access).postRecoveringMissingTargets(source, ACCOUNT_NAMESPACE)

            assertEquals(source.eventKinds().keys - missingEvent, accepted)
            assertEquals(accepted, response.results.map { it.eventId }.toSet())
            assertEquals(mapOf(missingEvent to missingKind), response.unavailable.eventKinds())
            assertTrue("Recovery must remain bounded", requests <= 2 * source.size - 1)
        }
    }

    @Test
    fun routeLevelNotFoundAcknowledgesNothingAndRetainsEveryOriginalMutation() = runBlocking {
        val batch = mixedBatch()
        var requests = 0
        val access = CapturingSyncAccess {
            requests++
            throw AccountCatalogHttpException(404, retryable = false)
        }

        val response = client(access).postRecoveringMissingTargets(batch, ACCOUNT_NAMESPACE)

        assertTrue(response.results.isEmpty())
        assertEquals(batch, response.unavailable)
        assertEquals(2 * batch.size - 1, requests)
    }

    @Test
    fun accountSwitchDuringRecoveryCannotSendASubBatchUnderTheNewAccount() = runBlocking {
        var requests = 0
        lateinit var access: CapturingSyncAccess
        access = CapturingSyncAccess {
            requests++
            access.active = "acct-" + "b".repeat(48)
            throw AccountCatalogHttpException(404, retryable = false)
        }

        val failure = runCatching {
            client(access).postRecoveringMissingTargets(mixedBatch(), ACCOUNT_NAMESPACE)
        }.exceptionOrNull()

        assertTrue(failure is dev.mohamed.openiptv.account.StaleAccountGenerationException)
        assertEquals(1, requests)
    }

    @Test
    fun authenticationAndRetryableFailuresDoNotSplitOrDiscardProgress() {
        for (status in listOf(401, 403, 404, 429, 503)) {
            var requests = 0
            val access = CapturingSyncAccess {
                requests++
                throw AccountCatalogHttpException(status, retryable = status == 404 || status >= 429)
            }
            assertThrows(AccountCatalogHttpException::class.java) {
                runBlocking { client(access).postRecoveringMissingTargets(mixedBatch(), ACCOUNT_NAMESPACE) }
            }
            assertEquals(1, requests)
        }
    }

    @Test
    fun partialAcknowledgementRejectsTheEntireResponseBoundary() {
        val batch = mixedBatch()
        val access = CapturingSyncAccess {
            """{"results":[{"event_id":"progress-1","kind":"progress","accepted":true,"already_accepted":false,"state_applied":true}]}"""
        }

        assertThrows(AccountSyncProtocolException::class.java) {
            runBlocking { client(access).post(batch, ACCOUNT_NAMESPACE) }
        }
    }

    private fun mixedBatch(): AccountSyncBatch {
        val scope = PersonalizationScope(42L, ACCOUNT_NAMESPACE)
        return AccountSyncBatch(
            progress = listOf(
                PendingProgressMutation(
                    id = 1L,
                    providerId = 42L,
                    mediaId = "42:movie:10",
                    serverMediaId = "1:movie:10",
                    operation = ProgressOutboxOperation.PUT,
                    progress = WatchProgress(
                        mediaId = "42:movie:10",
                        positionMs = 12_000L,
                        durationMs = 90_000L,
                        completed = false,
                        playedAt = 1_786_528_800_123L,
                        eventId = "progress-1",
                    ),
                    attemptCount = 0,
                    accountNamespace = ACCOUNT_NAMESPACE,
                ),
            ),
            favorites = listOf(
                PendingAccountFavoriteMutation(
                    id = 2L,
                    mutation = AccountFavoriteMutation(
                        scope = scope,
                        mediaId = "42:movie:11",
                        serverMediaId = "1:movie:11",
                        operation = AccountFavoriteOperation.DELETE,
                        eventId = "favorite-1",
                        installationId = "installation-1",
                        sessionId = "session-1",
                        eventAt = 1_786_528_800_124L,
                    ),
                    attemptCount = 0,
                ),
            ),
            subtitlePreferences = listOf(
                PendingSubtitlePreferenceMutation(
                    id = 3L,
                    providerId = 42L,
                    localMediaId = "42:movie:12",
                    serverMediaId = "1:movie:12",
                    preference = SubtitlePreference(
                        namespace = ACCOUNT_NAMESPACE,
                        mediaId = "42:movie:12",
                        kind = SubtitlePreferenceKind.EMBEDDED,
                        track = SubtitleTrackDescriptor(language = "EN"),
                        changedAt = 1_786_528_800_125L,
                        eventId = "subtitle-1",
                    ),
                    attemptCount = 0,
                ),
            ),
            hiddenChannels = listOf(
                PendingHiddenChannelMutation(
                    id = 4L,
                    preference = HiddenChannelPreference(
                        scope = scope,
                        mediaId = "42:live:13",
                        serverMediaId = "1:live:13",
                        hidden = false,
                        changedAt = 1_786_528_800_126L,
                        eventId = "hidden-channel-1",
                    ),
                    operation = HiddenChannelOperation.REMOVE,
                    attemptCount = 0,
                ),
            ),
            recommendationEvents = listOf(
                PendingPersonalizationInteraction(
                    id = 5L,
                    event = PersonalizationInteractionEvent(
                        scope = scope,
                        eventId = "recommendation-1",
                        installationId = "installation-1",
                        sessionId = "session-1",
                        canonicalWorkId = "work-10",
                        playableMediaId = "1:movie:10",
                        type = PersonalizationInteractionType.DETAILS_OPEN,
                        occurredAt = 1_786_528_800_127L,
                    ),
                    payloadHash = "hash-1",
                    attemptCount = 0,
                ),
            ),
        )
    }

    private fun client(access: AccountCatalogAccess) = AccountSyncClient(
        profile = ProviderProfile(
            id = 42L,
            name = "Account catalog",
            type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test",
        ),
        access = access,
    )

    private class CapturingSyncAccess(
        private val responseBody: (String) -> String,
    ) : AccountCatalogAccess {
        var url: String = ""
        var method: String = ""
        var body: String = ""
        var expectedNamespace: String? = null

        var active: String = ACCOUNT_NAMESPACE

        override fun activeNamespace(catalogBaseUrl: String): String = active

        override fun isActive(namespace: String): Boolean = namespace == active

        override suspend fun get(
            url: String,
            expectedNamespace: String?,
            headers: Map<String, String>,
        ): AccountCatalogResponse = error("No read expected")

        override suspend fun sendJson(
            url: String,
            method: String,
            body: String,
            expectedNamespace: String?,
        ): AccountCatalogResponse {
            this.url = url
            this.method = method
            this.body = body
            this.expectedNamespace = expectedNamespace
            return AccountCatalogResponse(ACCOUNT_NAMESPACE, responseBody(body))
        }
    }

    private companion object {
        val syncKinds = mapOf(
            "progress" to "progress", "favorites" to "favorite",
            "subtitle_preferences" to "subtitle_preference", "hidden_channels" to "hidden_channel",
            "recommendation_events" to "recommendation_event",
        )
        const val ACCOUNT_NAMESPACE = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
