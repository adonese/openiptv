package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.MovieVersionOrderMemory
import dev.mohamed.openiptv.data.inCatalogVersionOrder
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA_PRESENTATION_CANONICAL_TITLE
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_BURNED_IN
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_LANGUAGES
import dev.mohamed.openiptv.domain.MEDIA_SUBTITLE_PROVENANCE
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import dev.mohamed.openiptv.domain.exactMediaWorkVersions
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Movie Details › More › Other versions: the menu entry, the rows and the catalog's order. */
class MovieVersionsTest {
    private val movie = MediaEntry("7:movie:gr", 7L, "gr", ContentType.MOVIE, name = "GR - Son-In-Law (2026)",
        year = 2026, metadata = mapOf("tmdb_id" to "4242"))

    private fun copy(remoteId: String, name: String, metadata: Map<String, String> = emptyMap()) =
        movie.copy(id = "7:movie:$remoteId", remoteId = remoteId, name = name,
            metadata = mapOf("tmdb_id" to "4242") + metadata)

    private fun hinted(remoteId: String, name: String, language: String, burnedIn: String = "LIKELY") =
        copy(remoteId, name, mapOf(
            MEDIA_SUBTITLE_BURNED_IN to burnedIn,
            MEDIA_SUBTITLE_LANGUAGES to language,
            MEDIA_SUBTITLE_PROVENANCE to "provider_market_sample",
        ))

    @Test
    fun otherVersionsJoinsMoreOnlyWhenTheCatalogListsOtherCopies() {
        assertEquals(listOf(MovieMoreItem.About), movie.movieMoreItems())
        assertEquals(listOf(MovieMoreItem.About), movie.movieMoreItems(otherVersions = 0))
        // Other versions is More's first stop; the rating thumbs follow the actions.
        assertEquals(listOf(MovieMoreItem.OtherVersions(3), MovieMoreItem.About), movie.movieMoreItems(otherVersions = 3))
        assertEquals(listOf(MovieMoreItem.OtherVersions(1), MovieMoreItem.About), movie.movieMoreItems(otherVersions = 1))
        assertEquals("Other versions · 3", otherVersionsActionLabel(3))
    }

    @Test
    fun burnedInSubtitlesAreNamedInPlainWords() {
        assertEquals("Likely Greek subtitles burned in", hinted("gr", "GR - Son-In-Law (2026)", "el").burnedInSubtitleWarning())
        assertEquals("Likely Albanian subtitles burned in", hinted("al", "AL - Son-In-Law (2026)", "sq").burnedInSubtitleWarning())
        assertEquals("Likely Icelandic subtitles burned in", hinted("is", "IS - Son-In-Law (2026)", "is").burnedInSubtitleWarning())
        assertEquals("Likely Arabic subtitles burned in",
            hinted("ar", "AR-SUBS - Son-In-Law (2026)", "ar").burnedInSubtitleWarning())
        assertEquals("Greek subtitles burned in",
            hinted("gr", "GR - Son-In-Law (2026)", "el", burnedIn = "VERIFIED").burnedInSubtitleWarning())
        assertEquals("Likely Arabic and English subtitles burned in",
            hinted("mix", "Son-In-Law (2026)", "ar,en").burnedInSubtitleWarning())
        assertEquals("Likely burned-in subtitles", copy("x", "Son-In-Law (2026)",
            mapOf(MEDIA_SUBTITLE_BURNED_IN to "LIKELY")).burnedInSubtitleWarning())
        // The provider's own SUBS marker still reads as likely burned in, in the same words.
        assertEquals("Likely Arabic subtitles burned in", copy("subs", "AR-SUBS - Inception (2010)").burnedInSubtitleWarning())
        // Clean sections say nothing about subtitles at all.
        assertNull(copy("nf", "NF - Son-in-Law (2026)").burnedInSubtitleWarning())
        assertNull(copy("4k", "4K-NF - Son-in-Law (2026)").burnedInSubtitleWarning())
        assertEquals("XX", subtitleLanguageName("xx"))
    }

    @Test
    fun aRowNamesQualityAndBurnedInSubtitlesOnlyWhenReported() {
        val greek = hinted("gr", "GR - Son-In-Law (2026)", "el").let {
            it.copy(metadata = it.metadata + declaredMediaTechnicalMetadata(width = 1920, height = 1080, source = "XTREAM_VOD_INFO"))
        }
        val greekFacts = greek.movieVersionFacts()
        assertEquals("1080p", greekFacts.quality)
        assertEquals("Likely Greek subtitles burned in", greekFacts.subtitles)
        assertTrue(greekFacts.burnedIn)

        val fourK = copy("4k", "4K-NF - Son-in-Law (2026)",
            declaredMediaTechnicalMetadata(width = 3840, height = 2160, source = "XTREAM_VOD_INFO"))
        val fourKFacts = fourK.movieVersionFacts()
        assertEquals("4K", fourKFacts.quality)
        assertNull(fourKFacts.subtitles)
        assertFalse(fourKFacts.burnedIn)

        assertEquals(MovieVersionFacts(quality = null, subtitles = null, burnedIn = false),
            copy("nf", "NF - Son-in-Law (2026)").movieVersionFacts())
    }

    @Test
    fun theSourceLineAppearsOnlyWhenCopiesComeFromSeveralSources() {
        val labels = mapOf(7L to "Home catalog")
        val nf = copy("nf", "NF - Son-in-Law (2026)")
        val pt = copy("pt", "PT - O Genro 2026")
        assertNull(movieVersionSourceLabel(nf, listOf(nf, pt), labels))
        val foreign = pt.copy(id = "8:movie:pt", providerId = 8L)
        assertEquals("Home catalog", movieVersionSourceLabel(nf, listOf(nf, foreign), labels + (8L to "Second")))
        assertEquals("Second", movieVersionSourceLabel(foreign, listOf(nf, foreign), labels + (8L to "Second")))
        // A copy refreshed from its own Details loses the source name the list carried; it is
        // still the same source, so no row gains a source line.
        val named = nf.copy(metadata = nf.metadata + mapOf(
            CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "1",
            "openiptv:server_provider_name" to "OpenIPTVServer"))
        val refreshed = pt.copy(metadata = pt.metadata + (CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "1"))
        assertNull(movieVersionSourceLabel(named, listOf(named, refreshed), labels))
        assertNull(movieVersionSourceLabel(refreshed, listOf(named, refreshed), labels))
        // Two catalog sources behind one local provider do differ.
        val otherSource = refreshed.copy(metadata = refreshed.metadata + (CatalogServerProviderClient.METADATA_SERVER_PROVIDER_ID to "2"))
        assertEquals("Home catalog · Source 2", movieVersionSourceLabel(otherSource, listOf(named, otherSource), labels))
    }

    @Test
    fun thePanelExplainsAMoviesOrderAndKeepsTheSeriesWording() {
        assertEquals("Other copies of this movie, best first.", versionsPanelSubtitle(movie))
        assertEquals("The same series from your connected providers.",
            versionsPanelSubtitle(movie.copy(type = ContentType.SERIES)))
    }

    @Test
    fun copiesKeepTheCatalogsBestFirstOrder() {
        val gr = copy("gr2", "GR - Son-In-Law (2026)")
        val nf = copy("nf", "NF - Son-in-Law (2026)")
        val fourK = copy("4k", "4K-NF - Son-in-Law (2026)")
        val pt = copy("pt", "PT - O Genro 2026")
        val foreign = pt.copy(id = "8:movie:pt", providerId = 8L)
        // The database returns its own order; the catalog listed 4K, NF, PT, then GR.
        val stored = listOf(gr, foreign, nf, pt, fourK)
        val order = listOf(fourK.id, nf.id, pt.id, gr.id)
        assertEquals(listOf(fourK, nf, pt, gr, foreign), stored.inCatalogVersionOrder(order))
        assertEquals(stored, stored.inCatalogVersionOrder(emptyList()))
        // A repeated id keeps its first place.
        assertEquals(listOf(nf, fourK), listOf(fourK, nf).inCatalogVersionOrder(listOf(nf.id, fourK.id, nf.id)))
    }

    @Test
    fun theOrderMemoryHoldsTheLatestOrderPerMovieAndForgetsTheOldest() {
        val memory = MovieVersionOrderMemory(capacity = 2)
        memory.remember("a", listOf("x", "y", "x"))
        assertEquals(listOf("x", "y"), memory.order("a"))
        memory.remember("a", listOf("y", "x"))
        assertEquals(listOf("y", "x"), memory.order("a"))
        memory.remember("b", listOf("z"))
        memory.remember("c", listOf("w"))
        assertEquals(emptyList<String>(), memory.order("a"))
        assertEquals(listOf("z"), memory.order("b"))
        assertEquals(listOf("w"), memory.order("c"))
    }

    @Test
    fun movieDetailsLoadsVersionsAndPublishesThemInTheGivenOrder() {
        val request = DetailsLoadRequest(movie.id, accountBoundaryEpoch = 4L)
        val navigated = AppUiState(route = AppRoute.Details(movie.id), accountBoundaryEpoch = 4L,
            details = DetailsState(entry = movie)).prepareDetailsNavigation(movie.id)
        assertTrue(navigated.details.seriesVersionsLoading)
        val entryLoaded = requireNotNull(AppUiState(route = AppRoute.Details(movie.id), accountBoundaryEpoch = 4L)
            .applyDetailsEntryResult(request, movie))
        assertTrue(entryLoaded.details.seriesVersionsLoading)

        val fourK = copy("4k", "4K-NF - Son-in-Law (2026)")
        val nf = copy("nf", "NF - Son-in-Law (2026)")
        val pt = copy("pt", "PT - O Genro 2026")
        val loaded = requireNotNull(entryLoaded.applySeriesVersionsResult(request, listOf(fourK, nf, pt),
            currentEntry = movie))
        assertEquals(listOf(fourK, nf, pt), loaded.details.seriesVersions)
        assertFalse(loaded.details.seriesVersionsLoading)
        // The exact-work filter keeps its candidates' order, so the best copy stays first.
        assertEquals(listOf(fourK, nf, pt), exactMediaWorkVersions(movie, listOf(fourK, nf, pt)))
        // A series result cannot stand in for this movie's copies.
        assertNull(entryLoaded.applySeriesVersionsResult(request, listOf(fourK),
            currentEntry = movie.copy(type = ContentType.SERIES)))
        // Picking a copy opens its Details at once from the card already listed.
        val opened = loaded.prepareDetailsNavigation(nf.id)
        assertEquals(nf, opened.details.entry)
        assertFalse(opened.details.loading)
        assertTrue(opened.details.seriesVersionsLoading)
    }

    @Test
    fun liveChannelsAndEpisodesNeverWaitForVersions() {
        val channel = MediaEntry("7:live:bbc", 7L, "bbc", ContentType.LIVE, name = "BBC One",
            metadata = mapOf(MEDIA_PRESENTATION_CANONICAL_TITLE to "BBC One"))
        val state = AppUiState(route = AppRoute.Details(channel.id), details = DetailsState(entry = channel))
        assertFalse(state.prepareDetailsNavigation(channel.id).details.seriesVersionsLoading)
        assertFalse(requireNotNull(state.applyDetailsEntryResult(DetailsLoadRequest(channel.id), channel))
            .details.seriesVersionsLoading)
    }
}
