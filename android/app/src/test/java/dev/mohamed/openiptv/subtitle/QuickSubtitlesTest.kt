package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.decodeSubtitleLanguages
import dev.mohamed.openiptv.data.encodeSubtitleLanguages
import dev.mohamed.openiptv.data.quickSubtitleLanguages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuickSubtitlesTest {
    private val episode = SubtitleMediaIdentity(
        title = "Ozark", seasonNumber = 1, episodeNumber = 1, type = SubtitleMediaType.EPISODE, imdbId = "tt5071412",
    )

    private fun episodeResult(
        id: Long,
        language: String,
        season: Int = 1,
        number: Int = 1,
        downloads: Long = 100L,
        hearingImpaired: Boolean = false,
    ) = SubtitleSearchResult(
        id = "$id", fileId = id, fileName = "$id.srt", language = language, parentTitle = "Ozark",
        featureType = SubtitleMediaType.EPISODE, seasonNumber = season, episodeNumber = number,
        downloadCount = downloads, hearingImpaired = hearingImpaired,
    )

    @Test
    fun episodeOfferIsThatEpisodeInThatLanguage() {
        val results = listOf(
            episodeResult(1, "en", downloads = 9_000),
            episodeResult(2, "ar", number = 2, downloads = 9_000),
            episodeResult(3, "ar", downloads = 50),
        )
        assertEquals(3L, quickSubtitleCandidate(episode, results, "ar")?.fileId)
        assertEquals(1L, quickSubtitleCandidate(episode, results, "en")?.fileId)
        assertNull(quickSubtitleCandidate(episode, results, "fr"))
    }

    @Test
    fun plainDialogueBeatsSdhOfTheSameEpisode() {
        val results = listOf(
            episodeResult(1, "en", downloads = 1_000, hearingImpaired = true),
            episodeResult(2, "en", downloads = 900),
        )
        assertEquals(2L, quickSubtitleCandidate(episode, results, "en")?.fileId)
    }

    @Test
    fun anEpisodeWithoutNumbersIsNeverGuessed() {
        val unnumbered = episode.copy(seasonNumber = null, episodeNumber = null)
        assertNull(quickSubtitleCandidate(unnumbered, listOf(episodeResult(1, "en")), "en"))
    }

    @Test
    fun aTitleOnlyMovieSearchSkipsNamesakes() {
        val movie = SubtitleMediaIdentity(title = "Arrival", year = 2016, type = SubtitleMediaType.MOVIE)
        val results = listOf(
            SubtitleSearchResult(
                id = "1", fileId = 1L, fileName = "a.srt", language = "en", featureTitle = "The Arrival",
                featureYear = 1996, featureType = SubtitleMediaType.MOVIE, downloadCount = 9_000,
            ),
            SubtitleSearchResult(
                id = "2", fileId = 2L, fileName = "b.srt", language = "en", featureTitle = "Arrival",
                featureYear = 2016, featureType = SubtitleMediaType.MOVIE, downloadCount = 10,
            ),
            SubtitleSearchResult(
                id = "3", fileId = 3L, fileName = "c.srt", language = "pt-BR", featureTitle = "Arrival",
                featureYear = 2016, featureType = SubtitleMediaType.MOVIE,
            ),
        )
        assertEquals(2L, quickSubtitleCandidate(movie, results, "en")?.fileId)
        // A regional file still serves its language.
        assertEquals(3L, quickSubtitleCandidate(movie, results, "pt")?.fileId)
    }

    @Test
    fun playerLanguagesLeadWithThePreferredOneAndSkipAllLanguages() {
        val settings = AppSettings(
            subtitleLanguage = SubtitleLanguage.ARABIC,
            subtitleExtraLanguages = listOf(SubtitleLanguage.ENGLISH, SubtitleLanguage.ARABIC, SubtitleLanguage.ALL),
        )
        assertEquals(listOf(SubtitleLanguage.ARABIC, SubtitleLanguage.ENGLISH), settings.quickSubtitleLanguages())
        assertEquals(listOf(SubtitleLanguage.ENGLISH), AppSettings().quickSubtitleLanguages())
    }

    @Test
    fun extraLanguagesRoundTripAndDropUnknownNames() {
        val encoded = encodeSubtitleLanguages(listOf(SubtitleLanguage.ENGLISH, SubtitleLanguage.FRENCH))
        assertEquals(listOf(SubtitleLanguage.ENGLISH, SubtitleLanguage.FRENCH), decodeSubtitleLanguages(encoded))
        assertEquals(listOf(SubtitleLanguage.ENGLISH), decodeSubtitleLanguages("KLINGON,ENGLISH,ENGLISH"))
        assertEquals(emptyList<SubtitleLanguage>(), decodeSubtitleLanguages(""))
    }
}
