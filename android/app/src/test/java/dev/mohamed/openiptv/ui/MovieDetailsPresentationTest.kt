package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA_TRAILER_METADATA
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MovieDetailsPresentationTest {
    private val movie = MediaEntry("1:movie:horizon", 1L, "horizon", ContentType.MOVIE, name = "The Last Horizon",
        year = 2026, genre = "Adventure, Drama, Mystery", rating = 7.4, durationMs = 112 * 60_000L,
        cast = "Rhea Ames, David Okafor, Lise Varga", director = "Mara Ellison", releaseDate = "2026-03-12",
        plot = "A cartographer follows her late father's last unfinished map.")

    @Test
    fun factsLineIsYearTwoGenresAndRuntimeWithoutTheRating() {
        assertEquals("2026 · Adventure / Drama · 1h 52m", movie.movieFactsLine())
        assertFalse(movie.movieFactsLine().contains("★"))
        assertEquals("2026", movie.copy(genre = "", durationMs = null).movieFactsLine())
        // The year parsed from a provider title counts when the provider has no year field.
        assertEquals("2021 · 1h 52m", movie.copy(name = "The Harbour (2021)", year = null, genre = "", releaseDate = "").movieFactsLine())
        assertEquals("", movie.copy(year = null, releaseDate = "", genre = "", durationMs = 0L).movieFactsLine())
    }

    @Test
    fun qualityIsNamedOnlyWhenItStandsOut() {
        fun quality(height: Int) = movie.copy(
            metadata = declaredMediaTechnicalMetadata(width = height * 16 / 9, height = height, source = "XTREAM_VOD_INFO"),
        ).standoutQualityBadgeLabel()
        assertNull(quality(576))
        assertNull(quality(720))
        assertNull(quality(1_080))
        assertNull(quality(1_440))
        assertEquals("4K", quality(2_160))
        assertEquals("8K", quality(4_320))
        assertNull(movie.standoutQualityBadgeLabel())
        // Observed playback tracks win over declarations, as on cards.
        assertEquals("4K", movie.copy(observedVideoWidth = 3_840, observedVideoHeight = 2_160,
            videoTrackVerificationScope = "MEDIA3_SELECTED_TRACK", videoTrackObservedAt = 1L).standoutQualityBadgeLabel())
    }

    @Test
    fun starringNamesTheFirstTwoCastMembersOnce() {
        assertEquals("Starring Rhea Ames, David Okafor", movie.movieStarringLine())
        assertEquals("Starring Rhea Ames", movie.copy(cast = " Rhea Ames ,, rhea ames ").movieStarringLine())
        assertEquals("Starring منى زكي, أحمد حلمي", movie.copy(cast = "منى زكي، أحمد حلمي، هند صبري").movieStarringLine())
        assertNull(movie.copy(cast = " ").movieStarringLine())
    }

    @Test
    fun actionsFollowWhetherTheMovieIsStarted() {
        val unstarted = movie.movieDetailsActionState()
        assertEquals(MovieDetailsActionState("Play", startOver = false, progress = null, timeLeft = null), unstarted)

        val started = movie.copy(durationMs = 100 * 60_000L, resumePositionMs = 42 * 60_000L).movieDetailsActionState()
        assertEquals("Resume", started.primaryLabel)
        assertTrue(started.startOver)
        assertEquals(.42f, started.progress!!, .001f)
        assertEquals("58 min left", started.timeLeft)

        assertEquals("1h 12m left", movie.copy(durationMs = 120 * 60_000L, resumePositionMs = 48 * 60_000L)
            .movieDetailsActionState().timeLeft)
        assertEquals("1 min left", movie.copy(durationMs = 10 * 60_000L, resumePositionMs = 9 * 60_000L + 10_000L)
            .movieDetailsActionState().timeLeft)

        // A checkpoint without a known length still resumes and starts over, without a bar.
        val unknownLength = movie.copy(durationMs = null, resumePositionMs = 42 * 60_000L).movieDetailsActionState()
        assertEquals(MovieDetailsActionState("Resume", startOver = true, progress = null, timeLeft = null), unknownLength)
        // Past the end (92%) the movie counts as watched, as a series episode does: Replay plays
        // it from the beginning, with no separate Start over, bar or time left.
        val nearlyDone = movie.copy(durationMs = 100 * 60_000L, resumePositionMs = 95 * 60_000L).movieDetailsActionState()
        assertEquals(
            MovieDetailsActionState("Replay", startOver = false, progress = null, timeLeft = null, primaryFromStart = true),
            nearlyDone,
        )
    }

    @Test
    fun moreHoldsTrailerOnlyWithAKeyVersionsOnlyWhenListedAndAlwaysAbout() {
        assertEquals(listOf(MovieMoreItem.About), movie.movieMoreItems())
        assertEquals(listOf(MovieMoreItem.OtherVersions(2), MovieMoreItem.About), movie.movieMoreItems(otherVersions = 2))
        val withTrailer = movie.copy(metadata = mapOf(MEDIA_TRAILER_METADATA to "dQw4w9WgXcQ"))
        assertEquals(
            listOf(MovieMoreItem.Trailer("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), MovieMoreItem.About),
            withTrailer.movieMoreItems(),
        )
        // Something that is not a YouTube key is not offered as a trailer.
        assertEquals(listOf(MovieMoreItem.About),
            movie.copy(metadata = mapOf(MEDIA_TRAILER_METADATA to "not a key")).movieMoreItems())
    }

    @Test
    fun onlyCatalogTitlesCanBeRated() {
        assertFalse(movie.canRateInCatalog())
        assertTrue(movie.copy(metadata = mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to "7:movie:horizon")).canRateInCatalog())
    }

    @Test
    fun aboutListsEveryFactOnce() {
        val facts = movie.aboutFacts()
        assertEquals(
            listOf(
                "Cast" to "Rhea Ames, David Okafor, Lise Varga",
                "Director" to "Mara Ellison",
                "Genre" to "Adventure, Drama, Mystery",
                "Released" to "12 Mar 2026",
                "Runtime" to "1h 52m",
                "Rating" to "7.4",
            ),
            facts,
        )
        assertEquals(facts.map { it.first }.distinct(), facts.map { it.first })
        // Without a release date the year stands in; a non-ISO date is shown as the provider wrote it.
        assertTrue(("Year" to "2026") in movie.copy(releaseDate = "").aboutFacts())
        assertTrue(("Released" to "March 2026") in movie.copy(releaseDate = "March 2026").aboutFacts())
        assertEquals(emptyList<Pair<String, String>>(),
            MediaEntry("1:movie:bare", 1L, "bare", ContentType.MOVIE, name = "Bare").aboutFacts())
    }

    @Test
    fun movieAboutKeepsTheQualityAndSubtitlesThePageNoLongerPrints() {
        val fullHd = movie.copy(
            name = "AR-SUBS - The Last Horizon (2026)",
            metadata = declaredMediaTechnicalMetadata(width = 1_920, height = 1_080, source = "XTREAM_VOD_INFO"),
        )
        val facts = fullHd.movieAboutFacts().toMap()
        assertEquals(fullHd.aboutFacts(), fullHd.movieAboutFacts().take(fullHd.aboutFacts().size))
        assertTrue(facts.getValue("Quality").startsWith("Full HD"))
        assertEquals(fullHd.subtitleDetailBadgeLabel(), facts["Subtitles"])
        assertNull(fullHd.standoutQualityBadgeLabel())
        assertFalse("Quality" in movie.movieAboutFacts().toMap())
    }
}
