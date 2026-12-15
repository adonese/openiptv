package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.account.SearchSuggestion
import dev.mohamed.openiptv.domain.ContentType
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchAssistanceLabelTest {
    @Test
    fun titleLabelsDropProviderCodesButKeepTypedQueries() {
        assertEquals("Zane rooz زن روز", searchAssistanceLabel("IR - Zane rooz (2025) (TR) زن روز", ContentType.SERIES))
        assertEquals("The Interview", searchAssistanceLabel("EN - The Interview (2014)", null))
        assertEquals("bein sports 1", searchAssistanceLabel("bein sports 1", null))
        assertEquals(
            searchAssistanceLabel("AR-KH - احلى نصيب", ContentType.SERIES),
            searchAssistanceLabel("AR-SHAM - احلى نصيب", ContentType.SERIES),
        )
    }

    @Test
    fun suggestionsRetainDifferentYearsAndTheirOriginalQueries() {
        val original = SearchSuggestion("The Bridge (2011)", "original", "The Bridge (2011)", ContentType.SERIES)
        val remake = SearchSuggestion("The Bridge (2013)", "remake", "The Bridge (2013)", ContentType.SERIES)

        val suggestions = distinctSearchSuggestions(listOf(original, remake))

        assertEquals(listOf(original, remake), suggestions)
        assertEquals(listOf("The Bridge (2011)", "The Bridge (2013)"), suggestions.map(::searchSuggestionLabel))
        assertEquals(listOf("The Bridge (2011)", "The Bridge (2013)"), suggestions.map { it.query })
    }

    @Test
    fun suggestionsUseQueryYearWhenDisplayTitleIsAlreadyClean() {
        val original = SearchSuggestion("The Bridge (2011)", "original", "The Bridge", ContentType.SERIES)
        val remake = SearchSuggestion("The Bridge (2013)", "remake", "The Bridge", ContentType.SERIES)
        assertEquals(listOf(original, remake), distinctSearchSuggestions(listOf(original, remake)))
        assertEquals("The Bridge (2013)", searchSuggestionLabel(remake))
    }

    @Test
    fun suggestionsStillCollapseProviderEditionsButKeepDifferentContentTypes() {
        val original = SearchSuggestion("AR-KH - Example (2020)", "one", "AR-KH - Example (2020)", ContentType.SERIES)
        val edition = SearchSuggestion("AR-SHAM - Example (2020)", "two", "AR-SHAM - Example (2020)", ContentType.SERIES)
        val movie = original.copy(mediaId = "movie", type = ContentType.MOVIE)
        assertEquals(listOf(original, movie), distinctSearchSuggestions(listOf(original, edition, movie)))
        assertEquals("Example (2020)", searchSuggestionLabel(original))
    }

    @Test
    fun choosingASuggestionSearchesEveryEditionOfTheTitle() {
        // The raw provider title would require "EN" and "2011" and hide the other editions.
        assertEquals("Hunter x Hunter", searchAssistanceQuery("EN - Hunter x Hunter (2011)", ContentType.SERIES))
        assertEquals("The Interview", searchAssistanceQuery("EN - The Interview (2014)", null))
        assertEquals("bein sports 1", searchAssistanceQuery("bein sports 1", null))
        assertEquals("LA - EVENT", searchAssistanceQuery("LA - EVENT", ContentType.LIVE))
        assertEquals("(2011)", searchAssistanceQuery("(2011)", ContentType.MOVIE))
    }

    @Test
    fun liveLabelsKeepChannelPrefixesTheParserDoesNotRecognize() {
        assertEquals("LA - EVENT", searchAssistanceLabel("LA - EVENT", ContentType.LIVE))
    }
}
