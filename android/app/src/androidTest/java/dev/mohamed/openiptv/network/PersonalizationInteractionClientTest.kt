package dev.mohamed.openiptv.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.DEFAULT_PERSONALIZATION_PROFILE_ID
import dev.mohamed.openiptv.data.PendingPersonalizationInteraction
import dev.mohamed.openiptv.data.PersonalizationInteractionEvent
import dev.mohamed.openiptv.data.PersonalizationInteractionType
import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.data.recommendationPlaybackEvent
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import dev.mohamed.openiptv.playback.SafePlaybackFailure
import dev.mohamed.openiptv.sync.PersonalizationHttpDisposition
import dev.mohamed.openiptv.sync.personalizationHttpDisposition
import java.security.MessageDigest
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType

@RunWith(AndroidJUnit4::class)
class PersonalizationInteractionClientTest {
    @Test
    fun allTitleRatingsSerializeMediaTargetsWithoutInventedAttribution() {
        for (type in listOf(PersonalizationInteractionType.LOVED_IT, PersonalizationInteractionType.LIKED_IT,
            PersonalizationInteractionType.NOT_MY_THING, PersonalizationInteractionType.CLEAR_RATING)) {
            val base = interaction(type = type, context = emptyMap())
            val item = base.copy(event = base.event.copy(canonicalWorkId = "", deliveryId = null,
                snapshotId = null, algorithmVersion = null, sectionId = null, rank = null))
            val json = JSONObject(encodePersonalizationInteractionBatch(listOf(item))).getJSONArray("events").getJSONObject(0)
            assertEquals(type.name.lowercase(Locale.US), json.getString("event_type"))
            assertEquals("server:movie:one", json.getString("media_id"))
            assertFalse(json.has("canonical_work_id"))
            assertFalse(json.has("delivery_id"))
        }
    }

    @Test
    fun exactWireJsonUsesFrozenContractAndNeverSerializesLocalContextOrFeedRevision() {
        val interaction = interaction(
            type = PersonalizationInteractionType.PLAYBACK_FAILURE,
            context = mapOf(
                WIRE_ITEM_ID to "item-one",
                WIRE_OFFER_ID to "offer-one",
                WIRE_ROW_INDEX to "3",
                WIRE_FAILURE_CATEGORY to "network",
                WIRE_FAILURE_CODE to "timeout",
                WIRE_FAILURE_HTTP_STATUS to "504",
                "playback_phase" to "opening",
            ),
        )

        val root = JSONObject(encodePersonalizationInteractionBatch(listOf(interaction)))
        assertEquals(DEFAULT_PERSONALIZATION_PROFILE_ID, root.getString("profile_id"))
        val event = root.getJSONArray("events").getJSONObject(0)
        assertEquals(
            setOf(
                "event_id", "profile_id", "installation_id", "session_id", "canonical_work_id",
                "offer_id", "media_id", "item_id", "delivery_id", "snapshot_id", "model_version",
                "section_id", "row_index", "rank", "event_type", "event_at", "failure_category",
                "failure_code", "failure_http_status",
            ),
            event.keys().asSequence().toSet(),
        )
        assertEquals("event-1", event.getString("event_id"))
        assertEquals("default", event.getString("profile_id"))
        assertEquals("server:movie:one", event.getString("media_id"))
        assertEquals("content-v1", event.getString("model_version"))
        assertEquals("playback_failure", event.getString("event_type"))
        assertEquals("2023-11-14T22:13:20.123Z", event.getString("event_at"))
        assertFalse(event.has("context"))
        assertFalse(event.has("payload_hash"))
        assertFalse(event.has("feed_revision"))
        assertFalse(event.toString().contains("https://"))
        assertFalse(event.toString().contains("Authorization", ignoreCase = true))
    }

    @Test
    fun playbackTelemetrySerializesExactAllowlistedFieldsForEveryOutcome() {
        val origin = RecommendationPlaybackOrigin(
            providerId = 7L,
            profileId = DEFAULT_PERSONALIZATION_PROFILE_ID,
            itemId = "item-one",
            localMediaId = "7:movie:one",
            canonicalWorkId = "work-one",
            playableMediaId = "server:movie:one",
            offerId = "offer-one",
            deliveryId = "delivery-one",
            snapshotId = "snapshot-one",
            feedRevision = "local-feed-revision",
            algorithmVersion = "content-v1",
            sectionId = "your-genres",
            rowIndex = 2,
            rank = 4,
        )
        val signals = listOf(
            RecommendationPlaybackSignal.QualifiedPlay(30_000L),
            RecommendationPlaybackSignal.Progress(50, 50_000L, 100_000L, 35_000L),
            RecommendationPlaybackSignal.Completion(100_000L, 100_000L, 80_000L),
            RecommendationPlaybackSignal.Failure(SafePlaybackFailure("http", "bad_http_status", 503)),
        )
        val interactions = signals.mapIndexed { index, signal ->
            val event = recommendationPlaybackEvent(
                installationId = "installation-1",
                sessionId = "session-1",
                origin = origin,
                attemptKey = "attempt-$index",
                attemptStartedAt = 1_700_000_000_000L,
                signal = signal,
            )
            PendingPersonalizationInteraction(index.toLong(), event, "payload-$index", 0)
        }

        val events = JSONObject(encodePersonalizationInteractionBatch(interactions)).getJSONArray("events")
        val commonKeys = setOf(
            "event_id", "profile_id", "installation_id", "session_id", "canonical_work_id",
            "offer_id", "media_id", "item_id", "delivery_id", "snapshot_id", "model_version",
            "section_id", "row_index", "rank", "event_type", "event_at",
        )
        val qualified = events.getJSONObject(0)
        assertEquals(commonKeys + "engaged_ms", qualified.keys().asSequence().toSet())
        assertEquals("qualified_play", qualified.getString("event_type"))
        assertEquals(30_000L, qualified.getLong("engaged_ms"))

        val progress = events.getJSONObject(1)
        assertEquals(
            commonKeys + setOf("position_ms", "duration_ms", "engaged_ms"),
            progress.keys().asSequence().toSet(),
        )
        assertEquals("progress", progress.getString("event_type"))
        assertEquals(50_000L, progress.getLong("position_ms"))

        val completion = events.getJSONObject(2)
        assertEquals(
            commonKeys + setOf("position_ms", "duration_ms", "engaged_ms"),
            completion.keys().asSequence().toSet(),
        )
        assertEquals("completion", completion.getString("event_type"))

        val failure = events.getJSONObject(3)
        assertEquals(
            commonKeys + setOf("failure_category", "failure_code", "failure_http_status"),
            failure.keys().asSequence().toSet(),
        )
        assertEquals("playback_failure", failure.getString("event_type"))
        assertEquals("http", failure.getString("failure_category"))
        assertEquals("bad_http_status", failure.getString("failure_code"))
        assertEquals(503, failure.getInt("failure_http_status"))
        assertFalse(events.toString().contains("feed_revision"))
        assertFalse(events.toString().contains("context"))
        assertFalse(events.toString().contains("https://"))
        assertFalse(events.toString().contains("Authorization", ignoreCase = true))
    }

    @Test
    fun undoUsesTopLevelTargetAndExposureRequiresItemIdentity() {
        val undo = interaction(
            type = PersonalizationInteractionType.UNDO_FEEDBACK,
            context = mapOf(WIRE_UNDO_EVENT_ID to "hide-1"),
        )
        assertEquals(
            "hide-1",
            JSONObject(encodePersonalizationInteractionBatch(listOf(undo)))
                .getJSONArray("events").getJSONObject(0).getString("undo_event_id"),
        )

        val incompleteExposure = interaction(
            type = PersonalizationInteractionType.RECOMMENDATION_EXPOSURE,
            context = emptyMap(),
        )
        assertThrows(PersonalizationOutboxBlockedException::class.java) {
            encodePersonalizationInteractionBatch(listOf(incompleteExposure))
        }
    }

    @Test
    fun searchSelectionAllowsMediaOnlyIdentityButRejectsAContentlessEvent() {
        val attributed = interaction(
            type = PersonalizationInteractionType.SEARCH_SELECTION,
            context = emptyMap(),
        )
        val mediaOnly = attributed.copy(
            event = attributed.event.copy(
                canonicalWorkId = "",
                deliveryId = null,
                snapshotId = null,
                algorithmVersion = null,
                sectionId = null,
                rank = null,
                context = emptyMap(),
            ),
        )

        val event = JSONObject(encodePersonalizationInteractionBatch(listOf(mediaOnly)))
            .getJSONArray("events")
            .getJSONObject(0)
        assertEquals("search_selection", event.getString("event_type"))
        assertEquals("server:movie:one", event.getString("media_id"))
        assertFalse(event.has("canonical_work_id"))
        assertFalse(event.has("delivery_id"))

        val contentless = mediaOnly.copy(
            event = mediaOnly.event.copy(playableMediaId = null),
        )
        assertThrows(PersonalizationOutboxBlockedException::class.java) {
            encodePersonalizationInteractionBatch(listOf(contentless))
        }
    }

    @Test
    fun responseAcceptsStoredAndDuplicateResultsIncludingPartialAcknowledgement() {
        val response = decodePersonalizationInteractionResponse(
            """
            {
              "profile_id":"default",
              "results":[
                {"event_id":"event-1","stored":true,"duplicate":false,"state_applied":true,"canonical_event_at":"2026-08-13T10:00:00Z"},
                {"event_id":"event-2","stored":false,"duplicate":true,"state_applied":false,"canonical_event_at":"2026-08-13T10:00:01Z"}
              ]
            }
            """.trimIndent(),
            setOf("event-1", "event-2", "event-3"),
        )

        assertEquals(listOf("event-1", "event-2"), response.results.map { it.eventId })
        assertTrue(response.results.first().stored)
        assertTrue(response.results.last().duplicate)
    }

    @Test
    fun responseRejectsUnknownDuplicateAndAmbiguousAcknowledgements() {
        fun decode(results: String) = decodePersonalizationInteractionResponse(
            "{\"profile_id\":\"default\",\"results\":$results}",
            setOf("event-1"),
        )
        assertThrows(PersonalizationInteractionProtocolException::class.java) {
            decode("[{\"event_id\":\"other\",\"stored\":true,\"duplicate\":false,\"canonical_event_at\":\"now\"}]")
        }
        assertThrows(PersonalizationInteractionProtocolException::class.java) {
            decode(
                "[" +
                    "{\"event_id\":\"event-1\",\"stored\":true,\"duplicate\":false,\"canonical_event_at\":\"now\"}," +
                    "{\"event_id\":\"event-1\",\"stored\":false,\"duplicate\":true,\"canonical_event_at\":\"now\"}]",
            )
        }
        assertThrows(PersonalizationInteractionProtocolException::class.java) {
            decode("[{\"event_id\":\"event-1\",\"stored\":false,\"duplicate\":false,\"canonical_event_at\":\"now\"}]")
        }
    }

    @Test
    fun eventIdsAreStableAndHttpDispositionNeverDropsPermanentEvents() {
        assertEquals(
            stablePersonalizationEventId("exposure", "session", "delivery", "item"),
            stablePersonalizationEventId("exposure", "session", "delivery", "item"),
        )
        assertTrue(
            stablePersonalizationEventId("exposure", "session", "delivery", "item") !=
                stablePersonalizationEventId("exposure", "session", "delivery", "other"),
        )
        listOf(408, 425, 429, 500, 503).forEach {
            assertEquals(PersonalizationHttpDisposition.RETRY, personalizationHttpDisposition(it))
        }
        listOf(400, 401, 403, 404, 409, 422).forEach {
            assertEquals(PersonalizationHttpDisposition.BLOCKED, personalizationHttpDisposition(it))
        }
    }

    @Test
    fun clientPostsAuthenticatedJsonAndParsesStoredAndDuplicateResults() {
        InteractionServer(
            responseBody = """
                {"profile_id":"default","results":[
                  {"event_id":"event-1","stored":true,"duplicate":false,"state_applied":true,"canonical_event_at":"2026-08-13T10:00:00Z"},
                  {"event_id":"event-2","stored":false,"duplicate":true,"state_applied":false,"canonical_event_at":"2026-08-13T10:00:01Z"}
                ]}
            """.trimIndent(),
        ).use { server ->
            val client = PersonalizationInteractionClient(
                ProviderProfile(
                    id = 7L,
                    name = "Server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = server.baseUrl,
                ),
                ProviderSecrets(accessToken = "test-bearer-token"),
                HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
            )
            val response = kotlinx.coroutines.runBlocking {
                client.post(
                    listOf(
                        interaction(PersonalizationInteractionType.DETAILS_OPEN, emptyMap()),
                        interaction(PersonalizationInteractionType.NOT_INTERESTED, emptyMap(), "event-2", 2L),
                    ),
                )
            }

            assertEquals(listOf("event-1", "event-2"), response.results.map { it.eventId })
            assertEquals("POST /v1/interactions HTTP/1.1", server.requestLine)
            assertEquals("Bearer test-bearer-token", server.headers["authorization"])
            assertTrue(server.headers["content-type"].orEmpty().startsWith("application/json"))
            assertEquals(2, JSONObject(server.body).getJSONArray("events").length())
        }
    }

    private fun interaction(
        type: PersonalizationInteractionType,
        context: Map<String, String>,
        eventId: String = "event-1",
        id: Long = 1L,
    ): PendingPersonalizationInteraction {
        val event = PersonalizationInteractionEvent(
            scope = PersonalizationScope(7L, DEFAULT_PERSONALIZATION_PROFILE_ID),
            eventId = eventId,
            installationId = "installation-1",
            sessionId = "session-1",
            canonicalWorkId = "work-one",
            playableMediaId = "server:movie:one",
            deliveryId = "delivery-one",
            snapshotId = "snapshot-one",
            feedRevision = "feed-secret-not-on-wire",
            algorithmVersion = "content-v1",
            sectionId = "for-you",
            rank = 4,
            type = type,
            occurredAt = 1_700_000_000_123L,
            context = context,
        )
        return PendingPersonalizationInteraction(
            id = id,
            event = event,
            payloadHash = sha256(event.toString()),
            attemptCount = 0,
        )
    }

    private fun sha256(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray())
        .joinToString("") { byte -> "%02x".format(Locale.US, byte.toInt() and 0xff) }
}

private class InteractionServer(private val responseBody: String) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "personalization-interaction-test-server")
    @Volatile var requestLine: String = ""
    val headers = mutableMapOf<String, String>()
    @Volatile var body: String = ""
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
        body = String(chars, 0, read)
        val bytes = responseBody.toByteArray()
        socket.getOutputStream().apply {
            write(
                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            write(bytes)
            flush()
        }
    }
}
