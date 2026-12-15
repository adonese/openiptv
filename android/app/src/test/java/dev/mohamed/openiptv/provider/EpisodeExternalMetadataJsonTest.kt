package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys as Keys
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeExternalMetadataJsonTest {
    @Test
    fun aTmdbResolvedEpisodeKeepsEveryOptionalField() {
        val metadata = episodeExternalMetadata(JSONObject("""
            {
              "id": "7:episode:55", "name": "S01E05", "plot": "A storm cuts the island off.",
              "image_url": "https://image.tmdb.org/t/p/w300/still.jpg",
              "external_title": "  The Keeper's   Daughter ",
              "air_date": "2021-03-21",
              "external_metadata": {
                "source": "tmdb",
                "language": "en-US",
                "fields": [
                  {"field": "plot", "language": "en-US"},
                  {"field": "image_url"},
                  {"field": "external_title", "language": "ar-SA"},
                  {"field": "air_date"}
                ],
                "match": {"method": "DIRECT", "confidence": 0.95},
                "attribution": "Episode data from TMDB",
                "still_urls": {
                  "w300": "https://image.tmdb.org/t/p/w300/still.jpg",
                  "w780": "https://image.tmdb.org/t/p/w780/still.jpg",
                  "original": "https://image.tmdb.org/t/p/original/still.jpg"
                }
              }
            }
        """.trimIndent()))

        assertEquals("The Keeper's Daughter", metadata[Keys.TITLE])
        assertEquals("2021-03-21", metadata[Keys.AIR_DATE])
        assertEquals("tmdb", metadata[Keys.SOURCE])
        assertEquals("en-US", metadata[Keys.LANGUAGE])
        assertEquals("plot,image_url,external_title,air_date", metadata[Keys.FIELDS])
        assertEquals("en-US", metadata[Keys.PLOT_LANGUAGE])
        assertEquals("ar-SA", metadata[Keys.TITLE_LANGUAGE])
        assertEquals("DIRECT", metadata[Keys.MATCH_METHOD])
        assertEquals("0.95", metadata[Keys.MATCH_CONFIDENCE])
        assertEquals("https://image.tmdb.org/t/p/w300/still.jpg", metadata[Keys.STILL_W300])
        assertEquals("https://image.tmdb.org/t/p/w780/still.jpg", metadata[Keys.STILL_W780])
        assertEquals("https://image.tmdb.org/t/p/original/still.jpg", metadata[Keys.STILL_ORIGINAL])
    }

    @Test
    fun providerOnlyEpisodesFromXtreamOrOlderServersAddNothing() {
        assertTrue(episodeExternalMetadata(JSONObject("""
            {"id": "7:episode:1", "name": "Pilot", "plot": "", "image_url": "", "duration_ms": 2640000}
        """.trimIndent())).isEmpty())
        assertTrue(episodeExternalMetadata(JSONObject("""
            {"external_title": null, "air_date": null, "external_metadata": null}
        """.trimIndent())).isEmpty())
    }

    @Test
    fun malformedOptionalValuesAreDroppedRatherThanGuessed() {
        val metadata = episodeExternalMetadata(JSONObject("""
            {
              "external_title": "   ",
              "air_date": "21/03/2021",
              "external_metadata": {
                "source": "tmdb; drop table",
                "language": "english please",
                "fields": [{"field": "plot", "language": "not a tag!"}, {"field": "rating"}, "plot"],
                "match": {"method": "GUESS", "confidence": 3.5},
                "still_urls": {"w300": "javascript:alert(1)", "w780": "/relative/still.jpg", "original": 7}
              }
            }
        """.trimIndent()))

        // Only the recognised field name survives; nothing else is invented.
        assertEquals(mapOf(Keys.FIELDS to "plot"), metadata)
    }

    @Test
    fun theTopLevelLanguageDescribesAnExternalPlotOrElseTheExternalTitle() {
        val plot = episodeExternalMetadata(JSONObject("""
            {"external_metadata": {"source": "tmdb", "language": "en-US", "fields": [{"field": "plot"}]}}
        """.trimIndent()))
        assertEquals("en-US", plot[Keys.PLOT_LANGUAGE])
        assertEquals(null, plot[Keys.TITLE_LANGUAGE])

        val title = episodeExternalMetadata(JSONObject("""
            {"external_title": "ليلة العاصفة",
             "external_metadata": {"source": "tmdb", "language": "ar-SA", "fields": [{"field": "external_title"}]}}
        """.trimIndent()))
        assertEquals("ar-SA", title[Keys.TITLE_LANGUAGE])
        assertEquals(null, title[Keys.PLOT_LANGUAGE])
        assertEquals("ليلة العاصفة", title[Keys.TITLE])
    }
}
