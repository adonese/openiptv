package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.providerTitleForDisplay
import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodeCaptionTest {
    @Test
    fun distinctEpisodeNameRemainsVisible() {
        assertEquals("S01 E02 · A New Chapter", caption("A New Chapter"))
    }

    @Test
    fun matchingFilenameContextDoesNotRepeatSeriesOrEpisodeNumbers() {
        assertEquals("S01 E02 · A New Chapter", caption("The Example Show - S01E02 - A New Chapter 1080P"))
        assertEquals("S01 E02 · A New Chapter", caption("The Example Show S01 E02 A New Chapter"))
    }

    @Test
    fun filenameWithoutAnEpisodeNameShowsOnlyTheExactEpisodeContext() {
        assertEquals("S01 E02", caption("The Example Show - S01E02"))
        assertEquals("S01 E02", caption("The Example Show - S01E02 - 1080P HEVC.mkv"))
        assertEquals("S01 E02", caption("The Example Show"))
        assertEquals("S01 E02", caption(""))
    }

    @Test
    fun genericEpisodeNameDoesNotRepeatTheEpisodeNumber() {
        assertEquals("S01 E02", caption("Episode 2"))
        assertEquals("S01 E02 · Arrival", caption("Episode 2 - Arrival"))
    }

    @Test
    fun wordedAndCrossEpisodeMarkersUseTheSameConservativeCleanup() {
        assertEquals("S01 E02 · Arrival", caption("The Example Show - Season 1 Episode 2 - Arrival"))
        assertEquals("S01 E02 · Arrival", caption("The Example Show - 1x02 - Arrival"))
    }

    @Test
    fun aMismatchedSeasonOrEpisodeIsNotSilentlyRemoved() {
        assertEquals("S01 E02 · The Example Show - S01E03 - Arrival", caption("The Example Show - S01E03 - Arrival"))
        assertEquals("S01 E02 · The Example Show - S02E02 - Arrival", caption("The Example Show - S02E02 - Arrival"))
        assertEquals("S01 E02 · Episode 3", caption("Episode 3"))
    }

    @Test
    fun aRealTitleStartingWithTheSeriesNameIsPreservedWithoutAMatchingMarker() {
        assertEquals(
            "S01 E02 · Dark Matter",
            episodeContextLabel(1, 2, "Dark Matter", seriesTitle = "Dark"),
        )
        assertEquals(
            "S01 E02 · Dark Matter",
            episodeContextLabel(1, 2, "S01E02 - Dark Matter", seriesTitle = "Dark"),
        )
        assertEquals("S01 E02 · The Example Showdown", caption("The Example Showdown"))
    }

    @Test
    fun inTitleEpisodeAndQualityWordsArePreserved() {
        assertEquals("S01 E02 · Looking for S01E02", caption("Looking for S01E02"))
        assertEquals("S01 E02 · A Story in HD", caption("A Story in HD"))
    }

    @Test
    fun anUnknownPrefixIsPreservedRatherThanBeingGuessedAway() {
        assertEquals("S01 E02 · UNKNOWN - The Example Show S01E02", caption("UNKNOWN - The Example Show S01E02"))
    }

    @Test
    fun theSeriesCanFollowTheMatchingEpisodeMarker() {
        assertEquals("S01 E02 · A New Chapter", caption("S01E02 - The Example Show - A New Chapter [1080P]"))
        assertEquals("S01 E02", caption("S01E02 - The Example Show"))
    }

    @Test
    fun fileSuffixesAreRemovedOnlyAfterAMatchingEpisodeMarker() {
        assertEquals("S01 E02 · Arrival", caption("S01E02 - Arrival.mp4"))
        assertEquals("S01 E02 · Arrival.mp4", caption("Arrival.mp4"))
    }

    @Test
    fun specialsKeepSeasonZeroAndTheSameTitleRules() {
        assertEquals("S00 E01 · Special", episodeContextLabel(0, 1, "S00E01 - Special"))
    }

    @Test
    fun libraryCaptionsKeepTheirExplicitSeasonAndEpisodeLabels() {
        assertEquals(
            "Season 1 · Episode 2 · A New Chapter",
            episodeContextLabel(1, 2, "The Example Show - S01E02 - A New Chapter", "The Example Show", compact = false),
        )
        assertEquals("Season 1 · Episode 2", episodeContextLabel(1, 2, "Episode 2", compact = false))
    }

    @Test
    fun yearAndCountryQualifiersAfterTheSeriesNameAreRepeatedContext() {
        assertEquals(
            "S02 E01 · Re-launch",
            episodeContextLabel(2, 1, "New Girl (2011) (US) - S02E01 - Re-launch", seriesTitle = "New Girl"),
        )
        assertEquals("S01 E02", caption("The Example Show [2019] - S01E02"))
        // Without a matching marker the qualifiers are not context and stay visible.
        assertEquals("S01 E02 · The Example Show (US) - Arrival", caption("The Example Show (US) - Arrival"))
        assertEquals("S01 E02 · The Example Show (US) - S01E03", caption("The Example Show (US) - S01E03"))
    }

    @Test
    fun detailsEpisodeRowsShowOnlyTheEpisodeNumberAndDistinctName() {
        assertEquals("E1 · Re-launch", episodeRowLabel(2, 1, "New Girl (2011) (US) - S02E01 - Re-launch", "New Girl"))
        assertEquals("Episode 3", episodeRowLabel(1, 3, "South Park - S01E03", "South Park"))
        assertEquals("E4 · Pilot", episodeRowLabel(1, 4, "Pilot", "Any Show"))
        assertEquals("E2 · The Example Show - S01E03 - Arrival", episodeRowLabel(1, 2, "The Example Show - S01E03 - Arrival", "The Example Show"))
        assertEquals("Pilot", episodeRowLabel(1, 0, "Pilot", "Any Show"))
        assertEquals(
            "Episode 1",
            episodeRowLabel(1, 1, "AR-AS-S - Romantics Anonymous (2025) (KR) - S01E01 - Episode 1", "AR-AS-S - Romantics Anonymous"),
        )
        assertEquals("S01 E02", caption("The Example Show - S01E02 - Episode 2"))
        assertEquals("S01 E02 · Episode 3", caption("The Example Show - S01E02 - Episode 3"))
    }

    @Test
    fun displayCleanedEpisodeAndSeriesTitlesStillShareTheirContext() {
        // Rows pass both titles through providerTitleForDisplay, which drops "AR-AS-S" codes.
        assertEquals(
            "Episode 1",
            episodeRowLabel(
                1, 1,
                providerTitleForDisplay("AR-AS-S - Romantics Anonymous (2025) (KR) - S01E01 - Episode 1"),
                providerTitleForDisplay("AR-AS-S - Romantics Anonymous (2025) (KR)"),
            ),
        )
        assertEquals(
            "E2 · It Didn't Have to Be Magic",
            episodeRowLabel(
                1, 2,
                providerTitleForDisplay("AR-ANM-S - Frieren (2023) (JP) - S01E02 - It Didn't Have to Be Magic"),
                providerTitleForDisplay("AR-ANM-S - Frieren (2023) (JP)"),
            ),
        )
    }

    private fun caption(title: String): String =
        episodeContextLabel(1, 2, title, seriesTitle = "The Example Show")
}
