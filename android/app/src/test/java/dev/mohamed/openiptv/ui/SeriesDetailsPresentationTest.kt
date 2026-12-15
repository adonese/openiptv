package dev.mohamed.openiptv.ui

import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeExternalMetadataKeys as Keys
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesDetailsPresentationTest {
    private val show = MediaEntry("1:series:keepers", 1L, "keepers", ContentType.SERIES, name = "The Saltglass Keepers",
        logoUrl = "https://images.example.invalid/poster.jpg", backdropUrl = "https://images.example.invalid/backdrop.jpg")
    private val arabicShow = show.copy(name = "ظلال الميناء القديم")

    @Test
    fun aCodeOnlyProviderTitleYieldsToTheExternalTitle() {
        for (code in listOf("S01E05", "The Saltglass Keepers - S01E05", "Episode 5", "Ep. 5", "E05", "5", "الحلقة 5", "حلقة ٥")) {
            val episode = episode(5, name = code, metadata = mapOf(Keys.TITLE to "The Keeper's Daughter"))
            assertEquals(code, "The Keeper's Daughter", episode.detailsTitle(show.name))
            assertEquals(code, "E5 · The Keeper's Daughter", episode.rowTitle(show.name))
        }
        // A code with a different number is still only a code.
        assertEquals("The Keeper's Daughter",
            episode(5, name = "Episode 6", metadata = mapOf(Keys.TITLE to "The Keeper's Daughter")).detailsTitle(show.name))
    }

    @Test
    fun aRealProviderTitleIsKeptAndNoUsableTitleReadsEpisodeN() {
        val real = episode(5, name = "S01E05 - Low Tide", metadata = mapOf(Keys.TITLE to "Something else"))
        assertEquals("Low Tide", real.detailsTitle(show.name))
        assertEquals("E5 · Low Tide", real.rowTitle(show.name))

        assertEquals("Episode 5", episode(5, name = "S01E05").rowTitle(show.name))
        assertEquals("Episode 5", episode(5, name = "The Saltglass Keepers").rowTitle(show.name))
        assertEquals("", episode(5, name = "S01E05").detailsTitle(show.name))
        // Without an external title an Arabic code stays the provider's name, as before.
        assertEquals("E5 · الحلقة 5", episode(5, name = "الحلقة 5").rowTitle(show.name))
        // A generic external title is not a title either.
        assertEquals("Episode 5", episode(5, name = "S01E05", metadata = mapOf(Keys.TITLE to "Episode 5")).rowTitle(show.name))
        // Unnumbered episodes keep their provider name, or the external one for a bare code.
        assertEquals("Pilot", episode(0, name = "Pilot").rowTitle(show.name))
    }

    @Test
    fun longSeasonsSplitIntoRangesOfThirty() {
        assertTrue(seasonRanges(1, (1..30).map { episode(it) }).isEmpty())
        val ninety = seasonRanges(1, (1..90).map { episode(it) })
        assertEquals(listOf("1–30", "31–60", "61–90"), ninety.map(SeasonRange::label))
        assertEquals(listOf(0 until 30, 30 until 60, 60 until 90), ninety.map { it.start until it.endExclusive })
        assertEquals(listOf("range:1:0", "range:1:1", "range:1:2"), ninety.map(SeasonRange::railKey))
        assertEquals(listOf("1–30", "31"), seasonRanges(1, (1..31).map { episode(it) }).map(SeasonRange::label))
        // Absolute numbering keeps the provider's numbers; unusable numbers fall back to positions.
        assertEquals(listOf("101–130", "131–135"), seasonRanges(1, (101..135).map { episode(it) }).map(SeasonRange::label))
        assertEquals(listOf("1–30", "31–32"), seasonRanges(1, (1..32).map { episode(0) }).map(SeasonRange::label))
        assertTrue(15 in seasonRanges(1, (1..90).map { episode(it) })[0])
    }

    @Test
    fun theListLandsOnTheNextUpEpisodeNotTheFirst() {
        val episodes = (1..6).map { number ->
            if (number <= 3) watched(episode(number)) else episode(number)
        }
        assertEquals(3, seriesDetailsNextUpIndex(episodes, preferredEpisodeId = null))
        assertEquals(5, seriesDetailsNextUpIndex(episodes, preferredEpisodeId = episodes[5].id))
        val resumable = episodes.toMutableList().also {
            it[4] = it[4].copy(resumePositionMs = 600_000L, durationMs = 2_400_000L)
        }
        assertEquals(4, seriesDetailsNextUpIndex(resumable, preferredEpisodeId = null))
        assertEquals(0, seriesDetailsNextUpIndex((1..3).map { watched(episode(it)) }, null))
        assertEquals(-1, seriesDetailsNextUpIndex(emptyList(), null))
    }

    @Test
    fun englishDescriptionsOfArabicTitledSeriesAreTagged() {
        val english = episode(33, plot = "The harbour master returns early.", metadata = mapOf(Keys.PLOT_LANGUAGE to "en-US"))
        assertTrue(english.showsEnglishDescriptionTag(arabicShow.name))
        assertTrue(english.copy(metadata = mapOf(Keys.PLOT_LANGUAGE to "en")).showsEnglishDescriptionTag(arabicShow.name))
        assertFalse(english.showsEnglishDescriptionTag(show.name))
        assertFalse(english.copy(metadata = mapOf(Keys.PLOT_LANGUAGE to "ar-SA")).showsEnglishDescriptionTag(arabicShow.name))
        assertFalse(english.copy(metadata = emptyMap()).showsEnglishDescriptionTag(arabicShow.name))
        assertFalse(english.copy(plot = "").showsEnglishDescriptionTag(arabicShow.name))
        assertTrue("ظلال الميناء القديم".isArabicScriptTitle())
        assertFalse("AR-SUBS - Lost".isArabicScriptTitle())
        assertTrue("\u08A0\u08A2".isArabicScriptTitle())
        assertFalse("\u08D4".isArabicScriptTitle())
        assertTrue("ليلة العاصفة".startsRightToLeft())
        assertFalse("E5 · ليلة العاصفة".startsRightToLeft())
    }

    @Test
    fun rowsRequestW300AndTheViewerW780WithoutPosterStandIns() {
        val listed = episode(1, metadata = mapOf(
            Keys.STILL_W300 to "https://image.tmdb.org/t/p/w300/a.jpg",
            Keys.STILL_W780 to "https://image.tmdb.org/t/p/w780/a.jpg",
        ), imageUrl = "https://image.tmdb.org/t/p/w300/a.jpg")
        assertEquals("https://image.tmdb.org/t/p/w300/a.jpg", listed.detailsStillUrl(show, EpisodeStillSize.Row))
        assertEquals("https://image.tmdb.org/t/p/w780/a.jpg", listed.detailsStillUrl(show, EpisodeStillSize.Viewer))

        val providerTmdb = episode(2, imageUrl = "https://image.tmdb.org/t/p/w185/b.jpg")
        assertEquals("https://image.tmdb.org/t/p/w300/b.jpg", providerTmdb.detailsStillUrl(show, EpisodeStillSize.Row))
        assertEquals("https://image.tmdb.org/t/p/w780/b.jpg", providerTmdb.detailsStillUrl(show, EpisodeStillSize.Viewer))
        assertEquals("https://image.tmdb.org/t/p/w780/c.jpg",
            episode(3, imageUrl = "https://image.tmdb.org/t/p/original/c.jpg").detailsStillUrl(show, EpisodeStillSize.Viewer))

        // Other hosts and signed URLs are requested exactly as given.
        val other = "https://cdn.example.invalid/stills/4.jpg?token=x"
        assertEquals(other, episode(4, imageUrl = other).detailsStillUrl(show, EpisodeStillSize.Row))
        assertEquals("https://image.tmdb.org/t/p/w185/d.jpg?x=1",
            tmdbStillUrl("https://image.tmdb.org/t/p/w185/d.jpg?x=1", "w300"))

        // The cache stores "no still" as the series poster; neither poster nor backdrop is a still.
        assertEquals("", episode(5, imageUrl = show.logoUrl).detailsStillUrl(show, EpisodeStillSize.Row))
        assertEquals("", episode(6, imageUrl = show.backdropUrl).detailsStillUrl(show, EpisodeStillSize.Viewer))
        assertEquals("", episode(7).detailsStillUrl(show, EpisodeStillSize.Row))
        // A listed rendition still serves a provider row that only has the poster stand-in.
        assertEquals("https://image.tmdb.org/t/p/w780/e.jpg", episode(8, imageUrl = show.logoUrl,
            metadata = mapOf(Keys.STILL_W780 to "https://image.tmdb.org/t/p/w780/e.jpg"))
            .detailsStillUrl(show, EpisodeStillSize.Row))
    }

    @Test
    fun factsAndLabelsShowOnlyKnownValues() {
        val full = episode(5, durationMs = 3_060_000L, metadata = mapOf(Keys.AIR_DATE to "2021-03-21"))
        // Rows give the running time only; the air date stays in About this episode.
        assertEquals("51 min", full.detailsRowFacts(seriesQuality = null))
        assertEquals("S2 · E5 · 51 min · Aired 21 Mar 2021", full.copy(seasonNumber = 2).detailsInfoLabel())
        assertEquals("Specials · E5", episode(5).copy(seasonNumber = 0).detailsInfoLabel())
        assertEquals("", episode(5).detailsRowFacts(seriesQuality = null))
        assertEquals(null, formatEpisodeAirDate("2021-13-01"))
        assertEquals(null, formatEpisodeAirDate(""))
        assertEquals("1 Jan 2020", formatEpisodeAirDate("2020-01-01"))
    }

    @Test
    fun aStartedEpisodeShowsTheTimeLeftInsteadOfAPercentage() {
        val duration = 2_760_000L
        val fresh = episode(18, durationMs = duration)
        assertEquals("46 min", fresh.detailsTimeLabel())
        val barelyStarted = fresh.copy(resumePositionMs = 30_000L,
            watchProgress = WatchProgress(fresh.id, 30_000L, duration, false, 1L))
        assertEquals("45 min left", barelyStarted.detailsTimeLabel())
        val halfway = fresh.copy(resumePositionMs = 1_242_000L)
        assertEquals("25 min left", halfway.detailsTimeLabel())
        // Never "0 min left", and a started episode of unknown length still reads as started.
        assertEquals("1 min left", fresh.copy(resumePositionMs = 550_000L, durationMs = 600_000L).detailsTimeLabel())
        assertEquals("In progress", episode(3).copy(resumePositionMs = 60_000L).detailsTimeLabel())
        // Watched and near-complete episodes give their running time again.
        assertEquals("46 min", watched(fresh).detailsTimeLabel())
        assertEquals(null, episode(4).detailsTimeLabel())
    }

    @Test
    fun rowsNameOnlyAQualityThatDiffersFromTheSeries() {
        val fullHd = episode(1, durationMs = 2_400_000L, metadata = declaredMediaTechnicalMetadata(
            width = 1_920, height = 1_080, source = "XTREAM_SERIES_INFO"))
        assertEquals("40 min", fullHd.detailsRowFacts(seriesQuality = "FHD"))
        assertEquals("40 min · FHD", fullHd.detailsRowFacts(seriesQuality = "4K"))
        assertEquals("40 min · FHD", fullHd.detailsRowFacts(seriesQuality = null))
        assertEquals("40 min", episode(2, durationMs = 2_400_000L).detailsRowFacts(seriesQuality = "FHD"))
    }

    @Test
    fun theSeriesFactsLineSkipsUnknownValues() {
        // The rating stays in About; the header names the year and at most two genres.
        assertEquals("2004 · Action & Adventure / Mystery",
            show.copy(year = 2004, genre = "Action & Adventure / Mystery", rating = 8.0).seriesFactsLine())
        assertEquals("Drama", show.copy(genre = " Drama ").seriesFactsLine())
        assertEquals("Comedy / Drama", show.copy(genre = "Comedy, Drama, Crime").seriesFactsLine())
        assertEquals("", show.copy(rating = 9.0).seriesFactsLine())
    }

    @Test
    fun aShortSingleSeasonHasNoSeasonListAndALongOneListsOnlyItsRanges() {
        assertTrue(seriesDetailsRailItems(listOf(1), 1, emptyList()).isEmpty())
        assertTrue(seriesDetailsRailItems(emptyList(), null, emptyList()).isEmpty())
        val ranges = seasonRanges(1, (1..39).map { episode(it) })
        assertEquals(listOf("range:1:0", "range:1:1"), seriesDetailsRailItems(listOf(1), 1, ranges).map(SeasonRailItem::key))
        // Several seasons list each one, with the displayed season's ranges under it.
        assertEquals(listOf("season:1", "range:1:0", "range:1:1", "season:2"),
            seriesDetailsRailItems(listOf(1, 2), 1, ranges).map(SeasonRailItem::key))
        assertEquals(listOf("season:1", "season:2"), seriesDetailsRailItems(listOf(1, 2), 2, emptyList()).map(SeasonRailItem::key))
        // A partial list may still gain seasons, so its lone season stays listed until confirmed.
        assertEquals(listOf("season:4"), seriesDetailsRailItems(listOf(4), 4, emptyList(), seasonsConfirmed = false)
            .map(SeasonRailItem::key))
        assertEquals(listOf("season:1", "range:1:0", "range:1:1"),
            seriesDetailsRailItems(listOf(1), 1, ranges, seasonsConfirmed = false).map(SeasonRailItem::key))
    }

    @Test
    fun anArabicSeriesNameSpelledWithAnotherAlefStillLeavesTheEpisodeTitle() {
        assertEquals("Episode 1", episode(1, name = "أم هارون - S01E01 - Episode 1").rowTitle("ام هارون"))
        assertEquals("E5 · الوداع", episode(5, name = "أم هارون - S01E05 - الوداع").rowTitle("ام هارون"))
        assertEquals("Episode 3", episode(3, name = "إلى ليلى").rowTitle("الى ليلى"))
        // A real title that only starts like the series is kept.
        assertEquals("E2 · أم هارون الصغيرة", episode(2, name = "أم هارون الصغيرة").rowTitle("ام هارون"))
    }

    @Test
    fun episodeAboutListsRuntimeAiredAndVideoWithoutFrameRateOrProgress() {
        val full = episode(5, durationMs = 2_760_000L, metadata = mapOf(Keys.AIR_DATE to "2021-03-21") +
            declaredMediaTechnicalMetadata(width = 1_920, height = 1_080, frameRateFPS = 25.0,
                fileSizeBytes = 1_500_000_000L, source = "XTREAM_SERIES_INFO"))
            .copy(resumePositionMs = 600_000L)
        assertEquals(
            listOf("Runtime" to "46m", "Aired" to "21 Mar 2021", "Video" to "Full HD · 1.5 GB"),
            full.episodeAboutFacts(),
        )
        assertEquals(emptyList<Pair<String, String>>(), episode(6).episodeAboutFacts())
    }

    @Test
    fun theCaptionNamesTheFocusedActionInWords() {
        assertEquals("", detailsActionCaption(null, onList = false, rating = null))
        assertEquals("Start over", detailsActionCaption(DetailsActionCaption.StartOver, onList = false, rating = null))
        assertEquals("Add to My list", detailsActionCaption(DetailsActionCaption.MyList, onList = false, rating = null))
        assertEquals("Remove from My list", detailsActionCaption(DetailsActionCaption.MyList, onList = true, rating = null))
        assertEquals("More options", detailsActionCaption(DetailsActionCaption.More, onList = false, rating = null))
        val unrated = DetailsRating("Rate this series", rating = null, saving = false, onRating = {})
        assertEquals("Rate this series", detailsActionCaption(DetailsActionCaption.Rate, onList = false, rating = unrated))
        val loved = DetailsRating("Rate this series", ContentRating.LOVED_IT, saving = false, onRating = {})
        assertEquals("Your rating: Love this", detailsActionCaption(DetailsActionCaption.Rate, onList = false, rating = loved))
    }

    @Test
    fun theResumeButtonNamesSpecialsAndLeavesOutUnknownNumbers() {
        assertEquals("Play S2 E5", episode(5).copy(seasonNumber = 2).primaryActionLabel())
        assertEquals("Play Special 3", episode(3).copy(seasonNumber = 0).primaryActionLabel())
        assertEquals("Play S1", episode(0).primaryActionLabel())
        assertEquals("Play Special", episode(0).copy(seasonNumber = 0).primaryActionLabel())
        assertEquals("Play E4", episode(4).copy(seasonNumber = -1).primaryActionLabel())
        assertEquals("Resume Special 3", episode(3, durationMs = 2_760_000L)
            .copy(seasonNumber = 0, resumePositionMs = 600_000L).primaryActionLabel())
    }

    @Test
    fun episodeProgressSaysTheTimeLeftOnlyOnceTwoMinutesAreWatched() {
        val fresh = episode(18, durationMs = 2_760_000L)
        assertEquals(null, fresh.progressLabel())
        assertEquals("Resume", fresh.copy(resumePositionMs = 5_000L).progressLabel())
        assertEquals("Resume · 36 min left", fresh.copy(resumePositionMs = 600_000L).progressLabel())
        assertEquals("Watched", watched(fresh).progressLabel())
    }

    @Test
    fun largeTextShrinksThenHidesTheArt() {
        assertEquals(SeriesDetailsTextTier.Regular, seriesDetailsTextTier(1f))
        assertEquals(SeriesDetailsTextTier.Regular, seriesDetailsTextTier(1.3f))
        assertEquals(330.dp, SeriesDetailsTextTier.Regular.artWidth)
        assertEquals(3, SeriesDetailsTextTier.Regular.synopsisLines)
        assertEquals(2, SeriesDetailsTextTier.Regular.rowDescriptionLines)
        val large = seriesDetailsTextTier(1.5f)
        assertEquals(SeriesDetailsTextTier.Large, large)
        assertEquals(280.dp, large.artWidth)
        assertEquals(1, large.rowDescriptionLines)
        assertEquals(2, large.synopsisLines)
        val extraLarge = seriesDetailsTextTier(1.75f)
        assertEquals(SeriesDetailsTextTier.ExtraLarge, extraLarge)
        assertEquals(0.dp, extraLarge.artWidth)
        assertEquals(0, extraLarge.rowDescriptionLines)
        assertEquals(SeriesDetailsTextTier.ExtraLarge, seriesDetailsTextTier(2f))
        // Titles get a second line once text is large, rather than truncating in the narrow column.
        assertEquals(1, SeriesDetailsTextTier.Regular.titleLines)
        assertEquals(2, large.titleLines)
        assertEquals(2, extraLarge.titleLines)
    }

    private fun episode(
        number: Int,
        name: String = "Chapter $number",
        plot: String = "",
        imageUrl: String = "",
        durationMs: Long? = null,
        metadata: Map<String, String> = emptyMap(),
    ) = Episode("1:episode:keepers-$number-${name.hashCode()}", 1L, "keepers", 1, number, name,
        "https://example.invalid/$number.mp4", plot = plot, imageUrl = imageUrl, durationMs = durationMs, metadata = metadata)

    private fun watched(episode: Episode) = episode.copy(
        watchProgress = WatchProgress(episode.id, 2_400_000L, 2_400_000L, true, episode.episodeNumber.toLong()),
    )
}
