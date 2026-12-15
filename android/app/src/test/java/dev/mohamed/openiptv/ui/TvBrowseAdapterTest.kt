package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvBrowseAdapterTest {
    @Test
    fun carouselTestTagsKeepTheirStableAsciiShapeWithoutRegexWorkDuringComposition() {
        assertEquals(
            "tv-focus-carousel-shelf-drama-2026",
            TvFocusCarouselTestTags.shelf("Shelf: Drama / 2026"),
        )
        assertEquals(
            "tv-focus-carousel-title-row-shelf",
            TvFocusCarouselTestTags.titleRow("العربية"),
        )
    }

    @Test
    fun homeAdapterKeepsRouteShelfItemKeysUniqueAndActionDataOutOfGeometry() {
        val continuation = FeedItem(
            id = "feed:continue",
            continuationType = FeedContinuationType.CONTINUE,
            media = media("continue", ContentType.MOVIE).copy(
                durationMs = 100_000L,
                resumePositionMs = 40_000L,
            ),
        )
        val directMovie = media("direct", ContentType.MOVIE)
        val ordinaryMovie = media("details", ContentType.MOVIE)
        val rows = listOf(
            HomeRow("Featured", listOf(directMovie), type = ContentType.MOVIE, directPlay = true),
            HomeRow("Featured", listOf(ordinaryMovie), directPlay = false),
        )

        val adapter = tvHomeBrowseAdapter(
            routeKey = "home:all",
            continuationSections = listOf(FeedSection("continue", "Continue watching", listOf(continuation))),
            rows = rows,
            programs = emptyMap(),
        )

        assertEquals(3, adapter.shelves.size)
        assertEquals(3, adapter.shelves.flatMap(TvBrowseShelf::items).map(TvBrowseItem::key).distinct().size)
        assertEquals(continuation, adapter.continuationByItemKey.values.single())
        assertEquals(1, adapter.directPlayItemKeys.size)
        assertTrue(adapter.directPlayItemKeys.single().contains(directMovie.id))
        assertEquals(setOf(ContentType.MOVIE), adapter.libraryTypeByShelfKey.values.toSet())
        assertEquals(1, adapter.shelves.count { shelf -> shelf.actionLabel == "View all" })
        assertTrue(adapter.shelves.all { shelf -> shelf.key.startsWith("tvbrowse:shelf") })
        assertTrue(adapter.shelves.flatMap(TvBrowseShelf::items).all { item -> item.key.startsWith("tvbrowse:item") })
    }

    @Test
    fun homeContinuationCaptionKeepsTheEpisodeTitleAndRemainingTimeWithoutRepeatingItsFilename() {
        val episode = Episode(
            id = "7:episode:2", providerId = 7L, seriesRemoteId = "show",
            seasonNumber = 1, episodeNumber = 2,
            name = "EN - The Example Show - S01E02 - A New Chapter 1080P",
            streamUrl = "https://stream.invalid/episode-2", durationMs = 45 * 60_000L,
        )
        val continuation = FeedItem(
            id = "feed:episode", continuationType = FeedContinuationType.CONTINUE,
            media = media("2", ContentType.EPISODE).copy(
                id = episode.id, name = episode.name,
                durationMs = episode.durationMs, resumePositionMs = 15 * 60_000L,
            ),
            episode = episode,
            parentSeries = media("show", ContentType.SERIES).copy(name = "EN - The Example Show (2025)"),
        )
        val adapter = tvHomeBrowseAdapter(
            routeKey = "home:all",
            continuationSections = listOf(FeedSection("continue", "Continue watching", listOf(continuation))),
            rows = emptyList(), programs = emptyMap(),
        )
        val card = adapter.shelves.single().items.single()

        assertEquals("The Example Show", card.displayTitle)
        assertEquals("S01 E02 · A New Chapter", card.metadata)
        assertEquals("30 min left", card.supportingText)
        assertEquals(episode.id, card.entry.id)
        assertEquals(continuation, adapter.continuationByItemKey[card.key])
    }

    @Test
    fun duplicateHomeRowTitlesReceiveStableDistinctShelfKeys() {
        val rows = listOf(
            HomeRow("Drama", listOf(media("one", ContentType.MOVIE))),
            HomeRow("Drama", listOf(media("two", ContentType.MOVIE))),
        )

        val firstProjection = tvHomeRowSourceKeys(rows)
        val secondProjection = tvHomeRowSourceKeys(rows)
        val refreshedProjection = tvHomeRowSourceKeys(
            listOf(
                rows[0].copy(items = rows[0].items + media("appended", ContentType.MOVIE).copy(providerId = 9)),
                rows[1].copy(items = emptyList()),
            ),
        )

        assertEquals(firstProjection, secondProjection)
        assertEquals(firstProjection, refreshedProjection)
        assertNotEquals(firstProjection[0], firstProjection[1])
    }

    @Test
    fun searchShelvesFollowTheServerRankingByTypeAndFilterEpochRekeysThem() {
        val live = media("live", ContentType.LIVE)
        val movie = media("movie", ContentType.MOVIE)
        val series = media("series", ContentType.SERIES)
        val laterMovie = media("later", ContentType.MOVIE)

        val shelves = tvSearchBrowseShelves(
            routeKey = "search:all",
            entries = listOf(series, movie, live, laterMovie),
            programs = emptyMap(),
            query = "",
        )
        val filtered = tvSearchBrowseShelves(
            routeKey = "search:all",
            entries = listOf(movie, laterMovie),
            programs = emptyMap(),
            query = "",
            filterKey = "movie",
        )

        // The best match's type leads; each shelf keeps the server's order.
        assertEquals(listOf("Series", "Movies", "Live TV"), shelves.map(TvBrowseShelf::title))
        assertEquals(listOf(movie.id, laterMovie.id), shelves[1].items.map { it.entry.id })
        assertEquals(
            listOf(SearchTestTags.resultRow(ContentType.SERIES), SearchTestTags.resultRow(ContentType.MOVIE), SearchTestTags.resultRow(ContentType.LIVE)),
            shelves.map(TvBrowseShelf::testTag),
        )
        assertEquals(shelves.size, shelves.map(TvBrowseShelf::key).distinct().size)
        assertNotEquals(shelves[1].key, filtered.single().key)
        assertNotEquals(shelves[1].items.first().key, filtered.single().items.first().key)
        assertTrue(shelves.flatMap(TvBrowseShelf::items).all { item -> item.testTag == TvDiscoveryTestTags.card(item.entry.id) })
    }

    @Test
    fun searchGroupsProviderEditionsIntoOneCardThatNamesWhatSetsThemApart() {
        val english = media("english", ContentType.SERIES).copy(name = "EN - Hunter x Hunter (2011)")
        val arabic = media("arabic", ContentType.SERIES).copy(name = "AR - Hunter x Hunter (2011)")
        val subtitled = media("subtitled", ContentType.SERIES).copy(name = "AR-SUBS - Hunter x Hunter (2011)")

        val item = tvSearchBrowseShelves(
            routeKey = "search:all",
            entries = listOf(english, arabic, subtitled),
            programs = emptyMap(),
            query = "hunter x hunter",
            providerLabels = mapOf(7L to "OpenIPTVServer"),
        ).single().items.single()

        assertEquals(english.id, item.entry.id)
        assertEquals("Hunter x Hunter", item.displayTitle)
        // The shelf names the type, so the card names only the provider, languages and year.
        assertEquals("OpenIPTVServer · EN/AR · 2011", item.metadata)
        assertEquals("3 versions", item.supportingText)
    }

    @Test
    fun searchAdapterMakesStructuredQualityAndSizeVisibleOnArtworkAndInFocusedMetadata() {
        val fourK = media("four-k", ContentType.MOVIE).copy(
            metadata = declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                fileSizeBytes = 2_500_000_000L,
                source = "XTREAM_VOD_INFO",
            ),
        )

        val item = tvSearchBrowseShelves(
            routeKey = "search:all",
            entries = listOf(fourK),
            programs = emptyMap(),
            query = "four",
            providerLabels = mapOf(7L to "Cinema provider"),
        ).single().items.single()

        // Like every card, a search result names only a quality that stands out; sizes stay in Details.
        assertEquals("4K", item.artworkBadgeLabel)
        assertTrue(item.metadata.startsWith("Cinema provider"))
        assertTrue(item.focusedSummaryMetadata().startsWith("4K · Cinema provider"))
        val fullHd = tvSearchBrowseShelves(
            routeKey = "search:all",
            entries = listOf(fourK.copy(metadata = declaredMediaTechnicalMetadata(
                width = 1_920, height = 1_080, fileSizeBytes = 2_500_000_000L, source = "XTREAM_VOD_INFO",
            ))),
            programs = emptyMap(),
            query = "four",
        ).single().items.single()
        assertEquals(null, fullHd.artworkBadgeLabel)
    }

    @Test
    fun searchAdapterDoesNotPromoteQualityLookingProviderTextToATechnicalBadge() {
        val titleOnly = media("title-only", ContentType.MOVIE).copy(
            name = "4K-FR - Quality Movie",
            categoryRemoteId = "uhd-movies",
        )

        val item = tvSearchBrowseShelves(
            routeKey = "search:all",
            entries = listOf(titleOnly),
            programs = emptyMap(),
            query = "quality",
        ).single().items.single()

        assertEquals(null, item.artworkBadgeLabel)
    }

    @Test
    fun cardsShowOnlyAQualityBadgeThatStandsOut() {
        fun live(id: String, height: Int) = tvBrowseMediaItem(
            routeKey = "library:live",
            sourceShelfKey = "news",
            entry = media(id, ContentType.LIVE).copy(
                metadata = declaredMediaTechnicalMetadata(
                    width = height * 16 / 9,
                    height = height,
                    source = "XTREAM_LIVE",
                ),
            ),
            programs = emptyList(),
        )
        fun vod(id: String, type: ContentType, height: Int) = tvBrowseMediaItem(
            routeKey = "library:${type.name.lowercase()}",
            sourceShelfKey = "drama",
            entry = media(id, type).copy(
                metadata = declaredMediaTechnicalMetadata(width = height * 16 / 9, height = height, source = "XTREAM_VOD_INFO"),
            ),
            programs = emptyList(),
        )

        assertEquals(null, live("sd", 576).artworkBadgeLabel)
        assertEquals(null, live("hd", 720).artworkBadgeLabel)
        assertEquals(null, live("fhd", 1_080).artworkBadgeLabel)
        assertEquals("4K", live("uhd", 2_160).artworkBadgeLabel)
        assertEquals(null, vod("film", ContentType.MOVIE, 1_080).artworkBadgeLabel)
        assertEquals(null, vod("show", ContentType.SERIES, 720).artworkBadgeLabel)
        assertEquals("4K", vod("film-4k", ContentType.MOVIE, 2_160).artworkBadgeLabel)
        assertEquals("8K", vod("show-8k", ContentType.SERIES, 4_320).artworkBadgeLabel)
    }

    @Test
    fun homeMovieCardsNameTheirRuntimeOnceAndFavoriteChannelsReadMyList() {
        val pick = FeedItem(
            id = "feed:pick",
            continuationType = FeedContinuationType.START,
            media = media("pick", ContentType.MOVIE).copy(year = 2021, genre = "Drama, Crime", durationMs = 112 * 60_000L),
            reasonCode = dev.mohamed.openiptv.domain.RecommendationReasonCode.TOP_IN_GENRE,
            reasonParameters = mapOf("genre" to "Drama"),
        )
        val adapter = tvHomeBrowseAdapter(
            routeKey = "home:all",
            continuationSections = listOf(FeedSection("because_you_watched", "History", listOf(pick))),
            rows = listOf(HomeRow("Favorite channels", listOf(media("news", ContentType.LIVE)), ContentType.LIVE)),
            programs = emptyMap(),
        )
        val card = adapter.shelves.first().items.single()

        assertEquals("2021 · Drama / Crime · 1h 52m", card.metadata)
        assertEquals("Top pick in Drama", card.supportingText)
        assertEquals(listOf("Picks for you", "My list · Live TV"), adapter.shelves.map(TvBrowseShelf::title))
        assertEquals("Recently added movies", tvHomeRowTitle("Recently added movies"))
    }

    @Test
    fun liveVipChannelUsesOneCompactArtworkBadgeAndCleanDisplayTitle() {
        val item = tvBrowseMediaItem(
            routeKey = "library:live",
            sourceShelfKey = "vip",
            entry = media("vip", ContentType.LIVE).copy(name = "VIP: TNT SPORT 1 HD"),
            programs = emptyList(),
        )

        assertEquals(VIP_BADGE_LABEL, item.artworkBadgeLabel)
        assertEquals("TNT SPORT 1", item.displayTitle)
    }

    private fun media(id: String, type: ContentType) = MediaEntry(
        id = "7:${type.name.lowercase()}:$id",
        providerId = 7,
        remoteId = id,
        type = type,
        name = id.replaceFirstChar(Char::uppercase),
    )
}
