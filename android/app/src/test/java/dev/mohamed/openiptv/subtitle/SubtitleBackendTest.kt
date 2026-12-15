package dev.mohamed.openiptv.subtitle

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleBackendTest {
    @Test
    fun episodeSearchParametersUseStructuredIdentityAndNormalizedLanguages() {
        val parameters = buildOpenSubtitlesSearchParameters(
            identity = SubtitleMediaIdentity(
                title = "  The Example Show  ",
                year = 2024,
                seasonNumber = 2,
                episodeNumber = 7,
                type = SubtitleMediaType.EPISODE,
                imdbId = "tt0012345",
                tmdbId = 987L,
            ),
            languages = listOf("EN_us", "en-US", "ar", "invalid!"),
        )

        assertEquals(null, parameters["query"])
        assertEquals("episode", parameters["type"])
        assertEquals("2024", parameters["year"])
        assertEquals("2", parameters["season_number"])
        assertEquals("7", parameters["episode_number"])
        assertEquals("12345", parameters["parent_imdb_id"])
        assertEquals("987", parameters["parent_tmdb_id"])
        assertEquals(null, parameters["imdb_id"])
        assertEquals(null, parameters["tmdb_id"])
        assertEquals("en-us,ar", parameters["languages"])
    }

    @Test
    fun movieSearchParametersUseDirectMediaIds() {
        val parameters = buildOpenSubtitlesSearchParameters(
            identity = SubtitleMediaIdentity(
                title = "Example Movie",
                type = SubtitleMediaType.MOVIE,
                imdbId = "tt7654321",
                tmdbId = 456L,
            ),
            languages = emptyList(),
        )

        assertEquals("7654321", parameters["imdb_id"])
        assertEquals("456", parameters["tmdb_id"])
        assertEquals(null, parameters["query"])
        assertEquals(null, parameters["parent_imdb_id"])
        assertEquals(null, parameters["parent_tmdb_id"])
    }

    @Test
    fun searchWithoutReliableIdsUsesTheCanonicalTitleQuery() {
        val parameters = buildOpenSubtitlesSearchParameters(
            identity = SubtitleMediaIdentity(
                title = "Lost",
                year = 2004,
                seasonNumber = 1,
                episodeNumber = 14,
                type = SubtitleMediaType.EPISODE,
            ),
            languages = listOf("ar", "en"),
        )

        assertEquals("Lost", parameters["query"])
        assertEquals("2004", parameters["year"])
        assertEquals("1", parameters["season_number"])
        assertEquals("14", parameters["episode_number"])
        assertEquals("ar,en", parameters["languages"])
    }

    @Test
    fun searchResultLabelFallsBackToTheProviderFileName() {
        val result = SubtitleSearchResult(
            id = "subtitle:9",
            fileId = 9L,
            fileName = "Example.Show.S02E07.WEB-DL.srt",
            language = "en",
        )

        assertEquals("en · Example.Show.S02E07.WEB-DL.srt", result.displayLabel)
    }

    @Test
    fun rankerPrioritizesTheCorrectEpisodeOverRawPopularity() {
        val identity = SubtitleMediaIdentity(
            title = "Example Show",
            year = 2024,
            seasonNumber = 2,
            episodeNumber = 7,
            type = SubtitleMediaType.EPISODE,
        )
        val correctEpisode = result(
            id = "correct",
            featureTitle = "Example Show",
            year = 2024,
            season = 2,
            episode = 7,
            language = "en",
            downloads = 5,
        )
        val popularWrongEpisode = result(
            id = "wrong",
            featureTitle = "Example Show",
            year = 2024,
            season = 9,
            episode = 99,
            language = "en",
            downloads = Long.MAX_VALUE,
        )

        val ranked = SubtitleResultRanker.rank(
            listOf(popularWrongEpisode, correctEpisode),
            identity,
            preferredLanguages = listOf("en"),
        )

        assertEquals(listOf("correct", "wrong"), ranked.map(SubtitleSearchResult::id))
    }

    @Test
    fun srtParserPreservesMarkupAndMultilineCueText() {
        val cues = SubtitleTextParser.parse(
            """
                1
                00:00:01,000 --> 00:00:02,250
                <i>Hello</i>
                world
            """.trimIndent(),
            SubtitleFormat.SRT,
        )

        assertEquals(1, cues.size)
        assertEquals(1_000L, cues.single().startTimeMs)
        assertEquals(2_250L, cues.single().endTimeMs)
        assertEquals("<i>Hello</i>\nworld", cues.single().text)
    }

    @Test
    fun webVttParserSkipsMetadataAndKeepsCueSettings() {
        val cues = SubtitleTextParser.parse(
            """
                WEBVTT

                NOTE generated metadata
                ignored

                speaker-1
                00:01.000 --> 00:03.500 align:start position:10%
                Hello
            """.trimIndent(),
            SubtitleFormat.WEBVTT,
        )

        assertEquals(1, cues.size)
        assertEquals("speaker-1", cues.single().identifier)
        assertEquals("align:start position:10%", cues.single().settings)
    }

    @Test
    fun timestampShifterMovesSrtBothDirectionsAndClampsAtZero() {
        val source = "1\n00:00:01,000 --> 00:00:02,000\nHello"

        assertTrue(
            SubtitleTimestampShifter.shift(source, SubtitleFormat.SRT, 250L)
                .contains("00:00:01,250 --> 00:00:02,250"),
        )
        assertTrue(
            SubtitleTimestampShifter.shift(source, SubtitleFormat.SRT, -1_500L)
                .contains("00:00:00,000 --> 00:00:00,500"),
        )
    }

    @Test
    fun archiveDecoderPrefersSrtAndNormalizesUtf8Text() {
        val archive = zipOf(
            "fallback.vtt" to "WEBVTT\r\n\r\n00:01.000 --> 00:02.000\r\nFallback",
            "nested/preferred.srt" to "1\r\n00:00:01,000 --> 00:00:02,000\r\nPreferred",
        )

        val decoded = SubtitlePayloadDecoder.decode(archive, "download.zip")

        assertEquals(SubtitleFormat.SRT, decoded.format)
        assertTrue(decoded.text.contains("Preferred"))
        assertTrue('\r' !in decoded.text)
    }

    @Test
    fun archiveDecoderBoundsIgnoredEntriesAgainstZipBombs() {
        val oversizedIgnoredEntry = "x".repeat(SubtitlePayloadDecoder.MAX_NORMALIZED_BYTES + 1)
        val archive = zipOf(
            "ignored.bin" to oversizedIgnoredEntry,
            "subtitle.srt" to "1\n00:00:01,000 --> 00:00:02,000\nToo late",
        )

        val error = assertThrows(SubtitleProviderException::class.java) {
            SubtitlePayloadDecoder.decode(archive, "download.zip")
        }

        assertEquals(SubtitleProviderErrorCode.DOWNLOAD_TOO_LARGE, error.code)
    }

    private fun result(
        id: String,
        featureTitle: String,
        year: Int,
        season: Int,
        episode: Int,
        language: String,
        downloads: Long,
    ) = SubtitleSearchResult(
        id = id,
        fileId = if (id == "correct") 1L else 2L,
        fileName = "$id.srt",
        language = language,
        featureTitle = featureTitle,
        featureYear = year,
        seasonNumber = season,
        episodeNumber = episode,
        featureType = SubtitleMediaType.EPISODE,
        downloadCount = downloads,
    )

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            entries.forEach { (name, text) ->
                archive.putNextEntry(ZipEntry(name))
                archive.write(text.toByteArray(Charsets.UTF_8))
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
