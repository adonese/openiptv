package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.domain.EpisodeFillerKeys as Keys
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeFillerJsonTest {
    @Test
    fun anAgreedFillerEpisodeKeepsItsKindNumberAndSkippable() {
        val metadata = episodeFillerMetadata(JSONObject("""
            {
              "id": "7:episode:54", "name": "Episode 54",
              "filler": {"kind": "FILLER", "skippable": true, "number": 54, "sources": ["animefillerlist", "myanimelist"]}
            }
        """.trimIndent()))

        assertEquals(mapOf(Keys.KIND to "FILLER", Keys.SKIPPABLE to "true", Keys.NUMBER to "54"), metadata)
    }

    @Test
    fun onlyFillerOrRecapMarkedSkippableCanEverBeSkipped() {
        fun parse(filler: String) = episodeFillerMetadata(JSONObject("""{"filler": $filler}"""))

        assertEquals(mapOf(Keys.KIND to "RECAP", Keys.SKIPPABLE to "true"), parse("""{"kind": "RECAP", "skippable": true}"""))
        // A kind on its own, a disagreement, or a skippable flag on a kind never skipped.
        assertEquals(mapOf(Keys.KIND to "FILLER"), parse("""{"kind": "FILLER", "skippable": false}"""))
        assertEquals(mapOf(Keys.KIND to "FILLER"), parse("""{"kind": "FILLER"}"""))
        assertEquals(mapOf(Keys.KIND to "MIXED"), parse("""{"kind": "MIXED", "skippable": true}"""))
        assertEquals(mapOf(Keys.KIND to "CANON"), parse("""{"kind": "CANON", "skippable": true}"""))
        assertEquals(mapOf(Keys.KIND to "ANIME_CANON"), parse("""{"kind": "ANIME_CANON", "skippable": true}"""))
        // Only a real JSON true counts.
        assertEquals(mapOf(Keys.KIND to "FILLER"), parse("""{"kind": "FILLER", "skippable": "true"}"""))
    }

    @Test
    fun anUnknownOrMissingLabelAddsNothing() {
        listOf(
            """{"id": "7:episode:1", "name": "Pilot"}""",
            """{"filler": null}""",
            """{"filler": {"kind": "OVA", "skippable": true}}""",
            """{"filler": {"skippable": true, "number": 3}}""",
        ).forEach { assertTrue(it, episodeFillerMetadata(JSONObject(it)).isEmpty()) }
    }

    @Test
    fun anInvalidNumberIsDroppedAndTheKindIsReadInAnyCase() {
        assertEquals(
            mapOf(Keys.KIND to "MIXED"),
            episodeFillerMetadata(JSONObject("""{"filler": {"kind": " mixed ", "number": 0}}""")),
        )
        assertEquals(
            mapOf(Keys.KIND to "CANON"),
            episodeFillerMetadata(JSONObject("""{"filler": {"kind": "CANON", "number": null}}""")),
        )
    }
}
