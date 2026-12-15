package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.network.HttpException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogNowNextTest {
    @Test
    fun readsNowAndNextPerChannelInStartOrder() {
        val raw = """
            {"guide_generation":2,"generated_at":"2026-11-05T21:23:26Z","items":[
              {"media_id":"1:live:497001",
               "now":{"title":"Sort Your Life Out","start_at":"2026-11-05T21:00:00Z","end_at":"2026-11-05T22:00:00Z",
                      "description":"Stacey brings calm","now_playing":true,"has_archive":false},
               "next":{"title":"BBC News","start_at":"2026-11-05T22:00:00Z","end_at":"2026-11-05T22:30:00Z","has_archive":false}},
              {"media_id":"1:live:162096","next":{"title":"Kick-off","start_at":"2026-11-05T22:00:00Z","end_at":"2026-11-05T23:45:00Z"}},
              {"media_id":" ","now":{"title":"Nobody","start_at":"2026-11-05T21:00:00Z","end_at":"2026-11-05T22:00:00Z"}},
              {"media_id":"1:live:999","now":{"title":"","start_at":"x"}}
            ]}
        """.trimIndent()

        val parsed = parseNowNextResponse(raw) { json, serverId, index ->
            val title = json.optString("title").takeIf(String::isNotBlank) ?: return@parseNowNextResponse null
            Program(
                id = "$serverId:$index",
                providerId = 1L,
                channelId = serverId,
                title = title,
                description = json.optString("description"),
                startAt = java.time.Instant.parse(json.getString("start_at")).toEpochMilli(),
                endAt = java.time.Instant.parse(json.getString("end_at")).toEpochMilli(),
                hasArchive = if (json.has("has_archive")) json.optBoolean("has_archive") else null,
            )
        }

        assertEquals(setOf("1:live:497001", "1:live:162096"), parsed.keys)
        assertEquals(listOf("Sort Your Life Out", "BBC News"), parsed.getValue("1:live:497001").map(Program::title))
        assertEquals("Stacey brings calm", parsed.getValue("1:live:497001").first().description)
        assertEquals(false, parsed.getValue("1:live:497001").first().hasArchive)
        assertEquals(listOf("Kick-off"), parsed.getValue("1:live:162096").map(Program::title))
        assertEquals(null, parsed.getValue("1:live:162096").single().hasArchive)
        assertTrue(parseNowNextResponse("""{"items":[]}""") { _, _, _ -> null }.isEmpty())
    }

    @Test
    fun requestsStayWithinTheSignedInTransportUrlLimit() {
        // The smoke test's second batch: 200 seven-digit ids encode to about 4,200 characters.
        val ids = (0 until 450).map { "1:live:${1_537_000 + it}" }
        val encode = { value: String -> java.net.URLEncoder.encode(value, "UTF-8") }

        val batches = nowNextBatches(ids, encode)

        assertEquals(ids, batches.flatten())
        batches.forEach { batch ->
            val query = encode(batch.joinToString(","))
            assertTrue("${query.length} characters", query.length <= NOW_NEXT_MAX_IDS_CHARS)
            assertTrue(batch.size <= NOW_NEXT_BATCH_SIZE)
            assertTrue("https://catalog.example.invalid/v1/media/now-next?ids=$query".length < 4_096)
        }
        // Short ids stop at 200 a request.
        assertEquals(listOf(200, 50), nowNextBatches((0 until 250).map(Int::toString), encode).map(List<String>::size))
        assertTrue(nowNextBatches(emptyList(), encode).isEmpty())
    }

    @Test
    fun aCatalogWithoutTheEndpointIsReadPerChannelForAnHour() {
        var clock = 1_000_000L
        val availability = NowNextAvailability { clock }
        val older = 1L to 3L
        val current = 2L to 1L

        assertTrue(availability.available(older))
        availability.recordFailure(older, HttpException(404, "media not found", "not_found"))
        assertFalse(availability.available(older))
        assertTrue("Other catalogs keep using it", availability.available(current))

        clock += NowNextAvailability.MISSING_ENDPOINT_BACKOFF_MS - 1
        assertFalse(availability.available(older))
        clock += 1
        assertTrue(availability.available(older))
    }

    @Test
    fun noCurrentGuideAndOtherFailuresAreAskedAgainSooner() {
        var clock = 0L
        val availability = NowNextAvailability { clock }
        val key = 1L to 1L

        availability.recordFailure(key, HttpException(503, "no current guide", "guide_unavailable"))
        clock = NowNextAvailability.NO_GUIDE_BACKOFF_MS - 1
        assertFalse(availability.available(key))
        clock = NowNextAvailability.NO_GUIDE_BACKOFF_MS
        assertTrue(availability.available(key))

        availability.recordFailure(key, IOException("offline"))
        clock += NowNextAvailability.FAILURE_BACKOFF_MS - 1
        assertFalse(availability.available(key))
        availability.recordSuccess(key)
        assertTrue(availability.available(key))

        assertTrue(NowNextAvailability.backoffAfter(HttpException(405, "method not allowed")) > NowNextAvailability.NO_GUIDE_BACKOFF_MS)
        assertTrue(NowNextAvailability.NO_GUIDE_BACKOFF_MS > NowNextAvailability.FAILURE_BACKOFF_MS)
    }
}
