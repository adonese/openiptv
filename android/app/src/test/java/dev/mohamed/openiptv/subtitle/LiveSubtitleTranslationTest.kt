package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSubtitleTranslationTest {
    private fun cue(startS: Long, text: String = "line $startS") = CapturedSubtitleCue(startS * 1000, startS * 1000 + 900, text)

    @Test
    fun trackKeyIsStableAndSafe() {
        assertEquals("3|en|english-sdh", embeddedSubtitleTrackKey("3", "EN", "English (SDH)"))
        assertEquals("0:3|ar|", embeddedSubtitleTrackKey("0:3", "ar", ""))
        assertTrue(embeddedSubtitleTrackKey("x".repeat(300), "en", "y").length <= 200)
    }

    @Test
    fun batchesWhenFullDueOrStaleAndSkipsPastLines() {
        val far = (100L until 110L).map { cue(it) }
        // Ten lines starting 100 s ahead, waiting 1 s: wait.
        assertTrue(liveTranslationBatch(far, positionMs = 0L, waitingSinceMs = 0L, nowMs = 1_000L).isEmpty())
        // The earliest line is within 15 s of the playhead: send.
        assertEquals(10, liveTranslationBatch(far, positionMs = 90_000L, waitingSinceMs = 0L, nowMs = 1_000L).size)
        // Waited 4 s: send.
        assertEquals(10, liveTranslationBatch(far, positionMs = 0L, waitingSinceMs = 0L, nowMs = 4_000L).size)
        // 25 lines: send, at most 60.
        val many = (100L until 200L).map { cue(it) }
        assertEquals(60, liveTranslationBatch(many, positionMs = 0L, waitingSinceMs = 0L, nowMs = 0L).size)
        // Lines that already left the screen are dropped.
        val batch = liveTranslationBatch((10L until 20L).map { cue(it) }, positionMs = 15_000L, waitingSinceMs = 0L, nowMs = 0L)
        assertEquals(15_000L, batch.first().startMs)
        assertTrue(liveTranslationBatch(listOf(cue(1)), positionMs = 60_000L, waitingSinceMs = 0L, nowMs = 9_000L).isEmpty())
    }

    @Test
    fun displayFallsBackToTheSourceLineAndBuildsSubRip() {
        val lines = listOf(cue(2, "Where were you?"), cue(1, "-Hi.\n-Hello."))
        val translations = mapOf(lines[0].liveKey() to "أين كنت؟")
        val display = liveDisplayCues(lines, translations)
        assertEquals(listOf("أين كنت؟", "-Hi.\n-Hello."), display.map { it.text })
        assertEquals(
            "1\n00:00:01,000 --> 00:00:01,900\n-Hi.\n-Hello.\n\n2\n00:00:02,000 --> 00:00:02,900\nأين كنت؟\n\n",
            liveSubtitleSrt(display),
        )
    }

    @Test
    fun requestAndResponseFollowTheCatalogContract() {
        val request = SubtitleCueTranslationRequest(
            serverMediaId = "1:episode:89846", trackKey = "3|en|english", trackLanguage = "en", trackLabel = "English",
            targetLanguage = "ar", cues = listOf(cue(47, " Here's what I don't get.  \r\n")),
            previous = listOf("earlier"), title = "Ozark", seasonNumber = 1, episodeNumber = 3,
        ).toJson()
        assertEquals("1:episode:89846", request.getString("media_id"))
        assertEquals("3|en|english", request.getJSONObject("track").getString("key"))
        assertEquals("ar", request.getString("target_language"))
        assertEquals(3, request.getJSONObject("context").getInt("episode"))
        assertEquals("earlier", request.getJSONArray("previous").getString(0))
        val sent = request.getJSONArray("cues").getJSONObject(0)
        assertEquals(47_000L, sent.getLong("start_ms"))
        assertEquals("Here's what I don't get.", sent.getString("text"))

        val parsed = parseSubtitleCueTranslations(
            JSONObject()
                .put("label", "Arabic · translated from English")
                .put(
                    "cues",
                    org.json.JSONArray()
                        .put(JSONObject().put("start_ms", 47_000).put("end_ms", 47_900).put("source_text", "Here's what I don't get.").put("text", "هذا ما لا أفهمه."))
                        .put(JSONObject().put("start_ms", 5).put("end_ms", 1).put("text", "bad")),
                ).toString(),
        )
        assertEquals("Arabic · translated from English", parsed.label)
        assertEquals(1, parsed.cues.size)
        assertEquals(cue(47, "Here's what I don't get.").liveKey(), parsed.cues.single().liveKey())
    }
}
