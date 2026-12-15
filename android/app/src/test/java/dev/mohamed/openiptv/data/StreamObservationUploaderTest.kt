package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.streamObservationSpec
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StreamObservationUploaderTest {
    @Test fun transferAndSummaryUseTheSameAttemptAcrossCompactMediaTags() {
        val spec = PlaybackSpec(mediaId = "one", title = "one", uri = "https://example.com/one",
            playbackAttempt = 123, playbackAttemptStartedAt = 456)
        val id = spec.telemetrySessionId("playback", "installation")
        assertEquals(id, spec.streamObservationSpec().telemetrySessionId("playback", "installation"))
        assertNotEquals(id, spec.copy(playbackAttempt = 124).telemetrySessionId("playback", "installation"))
        assertNotEquals(id, spec.telemetrySessionId("preview", "installation"))
    }

    private class Fixture {
        var active = "account-a"
        val queue = mutableListOf(event("one"), event("two"))
        val sent = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        var respond: suspend (String) -> AccountCatalogResponse = { body -> ack(body) }
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String? = active
            override fun isActive(namespace: String): Boolean = active == namespace
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse? = null
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
                assertEquals("https://catalog.example/v1/me/stream-observations", url)
                assertEquals("POST", method)
                assertEquals("account-a", expectedNamespace)
                sent += body
                return respond(body)
            }
        }
        val uploader = StreamObservationUploader(
            "https://catalog.example", access,
            batch = { namespace -> queue.filter { it.namespace == namespace }.take(10) },
            acknowledge = { namespace, ids ->
                acknowledged += ids
                queue.removeAll { it.namespace == namespace && it.id in ids }
            },
            discard = { namespace, ids ->
                discarded += ids
                queue.removeAll { it.namespace == namespace && it.id in ids }
            },
        )
        fun ack(body: String): AccountCatalogResponse {
            val request = JSONObject(body)
            assertEquals(1, request.getInt("schema_version"))
            val items = request.getJSONArray("observations")
            val ids = JSONArray().apply { repeat(items.length()) { put(items.getJSONObject(it).getString("event_id")) } }
            return AccountCatalogResponse("account-a", JSONObject().put("schema_version", 1).put("accepted_event_ids", ids).toString())
        }
    }

    @Test fun retriesIdenticalEventsAfterLostResponse() = runTest {
        val fixture = Fixture()
        fixture.respond = { throw IOException("connection lost") }
        assertTrue(runCatching { fixture.uploader.drain("account-a") }.exceptionOrNull() is IOException)
        assertEquals(2, fixture.queue.size)
        fixture.respond = fixture::ack
        assertTrue(fixture.uploader.drain("account-a"))
        assertEquals(fixture.sent.first(), fixture.sent.last())
        assertEquals(listOf("one", "two"), fixture.acknowledged)
        assertTrue(fixture.discarded.isEmpty())
    }

    @Test fun rejectsIncompleteAndForeignAcknowledgementsWithoutDeleting() = runTest {
        for (ids in listOf(listOf("one"), listOf("one", "one"), listOf("one", "foreign"))) {
            val fixture = Fixture()
            fixture.respond = { AccountCatalogResponse("account-a", JSONObject().put("schema_version", 1).put("accepted_event_ids", JSONArray(ids)).toString()) }
            assertTrue(runCatching { fixture.uploader.drain("account-a") }.isFailure)
            assertEquals(2, fixture.queue.size)
            assertTrue(fixture.acknowledged.isEmpty())
        }
    }

    @Test fun accountSwitchDuringRequestKeepsOriginalQueue() = runTest {
        val fixture = Fixture()
        fixture.respond = { body -> fixture.active = "account-b"; fixture.ack(body) }
        assertTrue(runCatching { fixture.uploader.drain("account-a") }.exceptionOrNull() is StaleAccountGenerationException)
        assertEquals(2, fixture.queue.size)
        assertTrue(fixture.uploader.drain("account-a"))
        assertEquals(1, fixture.sent.size)
    }

    @Test fun responseFromWrongAccountIsNotAcknowledged() = runTest {
        val fixture = Fixture()
        fixture.respond = { fixture.ack(it).copy(namespace = "account-b") }
        assertTrue(runCatching { fixture.uploader.drain("account-a") }.exceptionOrNull() is StaleAccountGenerationException)
        assertEquals(2, fixture.queue.size)
    }

    @Test fun permanentlyRejectedEventDoesNotBlockHealthyEvents() = runTest {
        val fixture = Fixture()
        fixture.respond = { body ->
            if (body.contains("one")) throw AccountCatalogHttpException(400, false)
            fixture.ack(body)
        }
        assertTrue(fixture.uploader.drain("account-a"))
        assertEquals(listOf("one"), fixture.discarded)
        assertEquals(listOf("two"), fixture.acknowledged)
        assertTrue(fixture.queue.isEmpty())
    }

    @Test fun rolloutAuthRateLimitAndCancellationFailuresRetainQueue() = runTest {
        for (error in listOf(
            AccountCatalogHttpException(404, false), AccountCatalogHttpException(401, false),
            AccountCatalogHttpException(429, true), AccountCatalogHttpException(503, true),
            CancellationException("cancelled"),
        )) {
            val fixture = Fixture()
            fixture.respond = { throw error }
            assertSame(error, runCatching { fixture.uploader.drain("account-a") }.exceptionOrNull())
            assertEquals(2, fixture.queue.size)
            assertTrue(fixture.discarded.isEmpty())
        }
    }

    @Test fun limitsEachDrainPass() = runTest {
        val fixture = Fixture()
        fixture.queue.clear()
        repeat(101) { fixture.queue += event("event-$it") }
        assertFalse(fixture.uploader.drain("account-a"))
        assertEquals(10, fixture.sent.size)
        assertEquals(1, fixture.queue.size)
        assertTrue(fixture.uploader.drain("account-a"))
    }

    @Test fun playbackSessionsUseTheirOwnRouteAndArray() = runTest {
        val urls = mutableListOf<String>()
        val queue = mutableListOf(event("session-1"))
        val access = object : AccountCatalogAccess {
            override fun activeNamespace(catalogBaseUrl: String): String? = "account-a"
            override fun isActive(namespace: String): Boolean = namespace == "account-a"
            override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse? = null
            override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse {
                urls += url
                val sessions = JSONObject(body).getJSONArray("sessions")
                val ids = JSONArray().apply { repeat(sessions.length()) { put(sessions.getJSONObject(it).getString("event_id")) } }
                return AccountCatalogResponse("account-a", JSONObject().put("schema_version", 1).put("accepted_event_ids", ids).toString())
            }
        }
        val uploader = StreamObservationUploader(
            "https://catalog.example", access,
            batch = { queue.toList() },
            acknowledge = { _, ids -> queue.removeAll { it.id in ids } },
            discard = { _, _ -> },
            path = "/v1/me/playback-sessions",
            arrayKey = "sessions",
        )
        assertTrue(uploader.drain("account-a"))
        assertEquals(listOf("https://catalog.example/v1/me/playback-sessions"), urls)
        assertTrue(queue.isEmpty())
    }

    @Test fun playbackSessionPayloadMatchesTheCatalogContract() {
        val payload = playbackSessionPayload(
            summary = dev.mohamed.openiptv.playback.PlaybackSessionSummary(
                startKind = "next_episode", container = "mp4", outcome = "started", errorCode = "",
                requestedAtMs = 1_000L, endedAtMs = 61_000L, prepareMs = null, firstFrameMs = 1_800L, playedMs = 58_000L,
                stallCount = 1, stallMs = 900L, longestStallMs = 900L, seekWaitCount = 0, seekWaitMs = 0L,
            ),
            eventId = "e", sessionId = "s", installationId = "i", mediaId = "1:episode:447604",
            contentType = "EPISODE", networkType = "wifi", appVersion = "1.0",
        )
        assertEquals(
            setOf(
                "event_id", "session_id", "installation_id", "media_id", "content_type", "start_kind", "container",
                "network_type", "outcome", "error_code", "requested_at", "ended_at", "prepare_ms", "first_frame_ms",
                "played_ms", "stall_count", "stall_ms", "longest_stall_ms", "seek_wait_count", "seek_wait_ms", "app_version",
            ),
            payload.keys().asSequence().toSet(),
        )
        assertTrue(payload.isNull("prepare_ms"))
        assertEquals(1_800L, payload.getLong("first_frame_ms"))
    }

    companion object {
        private fun event(id: String) = QueuedStreamObservation(id, "account-a", JSONObject().put("event_id", id).toString())
    }
}
