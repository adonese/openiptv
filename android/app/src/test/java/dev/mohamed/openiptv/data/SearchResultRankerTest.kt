package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchResultRankerTest {
    @Test
    fun titlePrefixBeatsFavoriteMetadataMatch() {
        val titleMatch = media("BBC News HD")
        val favoriteMetadataMatch = media(
            name = "World Feed",
            plot = "BBC news coverage",
            favorite = true,
        )

        val sorted = listOf(favoriteMetadataMatch, titleMatch)
            .sortedWith(SearchResultRanker.comparator("bbc news"))

        assertEquals(listOf("BBC News HD", "World Feed"), sorted.map(MediaEntry::name))
    }

    @Test
    fun exactChannelNumberGetsTopRank() {
        val channelMatch = media("News", channelNumber = 101)
        val titleMatch = media("101 Movies")

        assertTrue(SearchResultRanker.rank("101", channelMatch) < SearchResultRanker.rank("101", titleMatch))
    }

    @Test
    fun noisyQueryStillRanksByUsefulTitleTokens() {
        val titleMatch = media("BBC News HD")
        val metadataMatch = media("BBC Archive", plot = "News HD")

        val sorted = listOf(metadataMatch, titleMatch)
            .sortedWith(SearchResultRanker.comparator("show me live stream bbc news hd now"))

        assertEquals(listOf("BBC News HD", "BBC Archive"), sorted.map(MediaEntry::name))
    }

    @Test
    fun decoratedExactSeriesTitleBeatsTitlesAndMetadataThatMerelyMentionLost() {
        val intendedShow = media("AR-SUBS - Lost (2004) (US)", type = ContentType.SERIES)
        val lostInSpace = media("4K-NF - Lost in Space (US)", type = ContentType.SERIES)
        val metadataOnly = media(
            name = "4K-AMZ - Citadel (2023) (US)",
            plot = "An agent recovers lost memories.",
            type = ContentType.SERIES,
        )

        val sorted = listOf(metadataOnly, lostInSpace, intendedShow)
            .sortedWith(SearchResultRanker.comparator("Lost"))

        assertEquals(
            listOf("AR-SUBS - Lost (2004) (US)", "4K-NF - Lost in Space (US)", "4K-AMZ - Citadel (2023) (US)"),
            sorted.map(MediaEntry::name),
        )
        assertEquals(0, SearchResultRanker.rank("Lost", intendedShow))
    }

    @Test
    fun exactTitleIncludingAnArticleBeatsAUsefulTokenPrefix() {
        val intendedShow = media("MAX - The Pitt (2025) (US)", type = ContentType.SERIES)
        val tokenPrefix = media("IN-PI - Pitt Siyapa", type = ContentType.MOVIE)

        val sorted = listOf(tokenPrefix, intendedShow)
            .sortedWith(SearchResultRanker.comparator("the pitt"))

        assertEquals(listOf(intendedShow, tokenPrefix), sorted)
        assertEquals(0, SearchResultRanker.rank("the pitt", intendedShow))
    }

    @Test
    fun preparedRankerOrdersSectionsAndEntriesWithTheSameQuery() {
        val exact = media("AR-SUBS - Lost (2004) (US)", type = ContentType.SERIES)
        val prefix = media("Lost in Space", type = ContentType.SERIES)
        val unrelated = media("The Pitt", type = ContentType.SERIES)
        val rank = SearchResultRanker.ranker("Lost")

        assertEquals(listOf(0, 1, 4), listOf(exact, prefix, unrelated).map(rank))
        assertEquals(
            listOf(exact, prefix, unrelated),
            listOf(unrelated, prefix, exact).sortedWith(SearchResultRanker.comparator(rank)),
        )
        assertEquals(4, SearchResultRanker.ranker("The Pitt")(exact))
    }

    private fun media(
        name: String,
        plot: String = "",
        favorite: Boolean = false,
        channelNumber: Int? = null,
        type: ContentType = ContentType.LIVE,
    ): MediaEntry = MediaEntry(
        id = name,
        providerId = 1L,
        remoteId = name,
        type = type,
        name = name,
        plot = plot,
        favorite = favorite,
        channelNumber = channelNumber,
    )
}
