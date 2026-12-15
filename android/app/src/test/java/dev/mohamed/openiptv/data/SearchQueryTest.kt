package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchQueryTest {
    @Test
    fun tokenizesPossessiveTitles() {
        assertEquals(listOf(listOf("angel"), listOf("egg")), SearchQuery.aliasGroups("Angel's Egg"))
    }

    @Test
    fun tokenizesAccentInsensitiveTitles() {
        assertEquals(listOf(listOf("amelie")), SearchQuery.aliasGroups("Amélie"))
        assertEquals("amelie", SearchQuery.compact("Amélie"))
    }

    @Test
    fun aliasesSimplePluralTitleTokens() {
        val groups = SearchQuery.aliasGroups("angels egg")

        assertTrue(groups.first().contains("angel"))
        assertTrue(groups.last().contains("egg"))
    }

    @Test
    fun aliasesResolutionBadges() {
        val aliases = SearchQuery.aliasGroups("4K UHD").flatten()

        assertTrue(aliases.contains("4k"))
        assertTrue(aliases.contains("uhd"))
        assertTrue(aliases.contains("\u1D41\u1D34\u1D30"))
    }

    @Test
    fun aliasesFullHdTermsBackToFhdBadges() {
        val fullHdAliases = SearchQuery.aliasGroups("full hd").flatten()
        val numericAliases = SearchQuery.aliasGroups("1080p").flatten()

        assertTrue(fullHdAliases.contains("fhd"))
        assertTrue(fullHdAliases.contains("1080"))
        assertTrue(numericAliases.contains("fhd"))
        assertTrue(numericAliases.contains("hd"))
    }

    @Test
    fun filtersVoiceCommandNoiseBeforeSearchTokens() {
        val groups = SearchQuery.aliasGroups("show me live stream bbc news hd now")

        assertEquals("bbc", groups[0].first())
        assertEquals("news", groups[1].first())
        assertTrue(groups[2].contains("hd"))
    }

    @Test
    fun keepsTvWhenItIsPartOfATitleButDropsCommandStyleTv() {
        assertEquals(listOf("apple", "tv"), SearchQuery.searchTokens("Apple TV"))
        assertEquals(listOf("bbc", "news"), SearchQuery.searchTokens("watch tv bbc news"))
    }

    @Test
    fun filtersContentTypeNoiseBeforeSearchTokens() {
        val groups = SearchQuery.aliasGroups("find movies avatar series")

        assertEquals(listOf(listOf("avatar")), groups)
    }

    @Test
    fun extractsContentTypeIntentFromNaturalQueries() {
        assertEquals(setOf(ContentType.MOVIE), SearchQuery.contentTypes("find movies"))
        assertEquals(setOf(ContentType.LIVE), SearchQuery.contentTypes("tv channels"))
        assertEquals(setOf(ContentType.MOVIE), SearchQuery.contentTypes("tv movie avatar"))
        assertEquals(setOf(ContentType.MOVIE), SearchQuery.contentTypes("television movies avatar"))
        assertEquals(setOf(ContentType.SERIES), SearchQuery.contentTypes("tv show avatar"))
        assertEquals(setOf(ContentType.SERIES), SearchQuery.contentTypes("television show avatar"))
        assertEquals(setOf(ContentType.SERIES, ContentType.EPISODE), SearchQuery.contentTypes("tv episode pilot"))
        assertEquals(setOf(ContentType.SERIES), SearchQuery.contentTypes("show"))
        assertEquals(setOf(ContentType.SERIES), SearchQuery.contentTypes("the show"))
        assertEquals(emptySet<ContentType>(), SearchQuery.contentTypes("show me"))
        assertEquals(emptySet<ContentType>(), SearchQuery.contentTypes("show avatar"))
        assertEquals(setOf(ContentType.LIVE), SearchQuery.contentTypes("ch 101"))
        assertEquals(setOf(ContentType.LIVE), SearchQuery.contentTypes("chan 101"))
        assertEquals(setOf(ContentType.LIVE), SearchQuery.contentTypes("ch101"))
        assertEquals(setOf(ContentType.LIVE), SearchQuery.contentTypes("channel101"))
        assertEquals(setOf(ContentType.SERIES, ContentType.EPISODE), SearchQuery.contentTypes("shows and episodes"))
        assertEquals(emptySet<ContentType>(), SearchQuery.contentTypes("Apple TV"))
    }

    @Test
    fun allNoiseQueryHasNoTextAliasGroups() {
        assertEquals(emptyList<List<String>>(), SearchQuery.aliasGroups("find movies"))
        assertEquals(emptyList<List<String>>(), SearchQuery.aliasGroups("movies and shows"))
        assertEquals(listOf(listOf("avatar")), SearchQuery.aliasGroups("tv movie avatar"))
        assertEquals(listOf(listOf("avatar")), SearchQuery.aliasGroups("tv show avatar"))
        assertEquals(listOf(listOf("avatar")), SearchQuery.aliasGroups("television show avatar"))
        assertEquals(emptyList<List<String>>(), SearchQuery.aliasGroups("the show"))
        assertEquals(listOf(listOf("101")), SearchQuery.aliasGroups("ch 101"))
        assertEquals(listOf(listOf("101")), SearchQuery.aliasGroups("ch101"))
        assertEquals(listOf(listOf("101")), SearchQuery.aliasGroups("chan101"))
        assertEquals(listOf(listOf("101")), SearchQuery.aliasGroups("channel101"))
        assertEquals(emptyList<List<String>>(), SearchQuery.aliasGroups("show me please"))
    }

    @Test
    fun filtersConnectorWordsBeforeSearchTokens() {
        assertEquals(listOf("fast", "furious"), SearchQuery.searchTokens("fast and furious"))
        assertEquals(listOf("news", "sports"), SearchQuery.searchTokens("news or sports"))
        listOf("v", "vs", "versus").forEach { separator ->
            assertEquals(
                listOf("palace", "man", "city"),
                SearchQuery.searchTokens("Palace $separator Man City"),
            )
        }
    }
}
