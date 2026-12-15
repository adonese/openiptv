package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineSubtitleSearchUiTest {
    private fun result(id: String, language: String) = SubtitleSearchResult(
        id = id, fileId = id.hashCode().toLong(), fileName = "$id.srt", language = language,
    )

    @Test
    fun languageChoicesKeepAllLanguagesLast() {
        val choices = onlineSubtitleLanguageChoices()
        assertEquals(SubtitleLanguage.ENGLISH, choices.first())
        assertEquals(SubtitleLanguage.ALL, choices.last())
        assertEquals(SubtitleLanguage.entries.size, choices.size)
    }

    @Test
    fun summaryNamesTheLanguageTheResultsCameFrom() {
        val arabic = OnlineSubtitleUiState(
            results = listOf(result("a", "ar"), result("b", "ar")),
            resultsLanguage = SubtitleLanguage.ARABIC,
        )
        assertEquals("2 Arabic subtitles · best match first", onlineSubtitleSummaryText(arabic, SubtitleLanguage.ARABIC))
        // A new pick that is still searching describes the search, not the old list.
        assertEquals(
            "Searching French subtitles…",
            onlineSubtitleSummaryText(arabic.copy(loading = true), SubtitleLanguage.FRENCH),
        )
        val everything = OnlineSubtitleUiState(
            results = listOf(result("a", "ar"), result("b", "en"), result("c", "EN")),
            resultsLanguage = SubtitleLanguage.ALL,
        )
        assertEquals(
            "3 subtitles in 2 languages · best match first",
            onlineSubtitleSummaryText(everything, SubtitleLanguage.ALL),
        )
        assertEquals(
            "Loading subtitle…",
            onlineSubtitleSummaryText(arabic.copy(loading = true, pendingResultId = "a"), SubtitleLanguage.ARABIC),
        )
    }

    @Test
    fun emptySearchSuggestsAnotherLanguage() {
        assertEquals(
            "No Arabic subtitles found. Try another language or All languages.",
            onlineSubtitleEmptyMessage(SubtitleLanguage.ARABIC),
        )
        assertEquals("No matching subtitles found", onlineSubtitleEmptyMessage(SubtitleLanguage.ALL))
    }

    @Test
    fun resultFactsLeadWithAMachineTranslationWarningThenTheLanguage() {
        val facts = SubtitleSearchResult(
            id = "1", fileId = 1L, fileName = "Ozark.S01E01.srt", language = "ar",
            downloadCount = 12_345L, rating = 8.04, trusted = true, hearingImpaired = true, machineTranslated = true,
        ).onlineResultFacts()
        assertEquals(
            listOf("Machine translated", "Arabic", "12K downloads", "★ 8.0", "Trusted", "SDH"),
            facts.map(OnlineSubtitleFact::text),
        )
        assertEquals(OnlineSubtitleFactTone.Warning, facts.first().tone)
        val bare = SubtitleSearchResult(id = "2", fileId = 2L, fileName = "x.srt", language = "", rating = 0.0)
        assertEquals(listOf("Unknown language"), bare.onlineResultFacts().map(OnlineSubtitleFact::text))
    }

    @Test
    fun resultTitlePrefersTheReleaseName() {
        val withRelease = SubtitleSearchResult(
            id = "1", fileId = 1L, fileName = "file.srt", language = "en", releaseName = "Ozark.S01E01.720p.WEBRip",
        )
        assertEquals("Ozark.S01E01.720p.WEBRip", withRelease.onlineResultTitle())
        assertEquals("file", withRelease.copy(releaseName = "").onlineResultTitle())
    }

    @Test
    fun compactCountsStayShort() {
        assertEquals("999", compactCount(999L))
        assertEquals("1K", compactCount(1_000L))
        assertEquals("1.2K", compactCount(1_234L))
        assertEquals("12K", compactCount(12_345L))
        assertEquals("1.5M", compactCount(1_500_000L))
        assertEquals("2M", compactCount(2_000_000L))
    }

    @Test
    fun appliedDownloadReadsWithItsLanguageName() {
        val artifact = SubtitleDownloadArtifact(
            resultId = "1", fileId = 1L, language = "ar", label = "ar · Ozark.S01E01.720p",
            format = SubtitleFormat.SRT, localFile = File("x.srt"), text = "",
        )
        assertEquals("Arabic · Ozark.S01E01.720p", artifact.onlineSubtitleDisplayLabel())
        assertEquals("Arabic", artifact.copy(label = "ar").onlineSubtitleDisplayLabel())
    }
}
