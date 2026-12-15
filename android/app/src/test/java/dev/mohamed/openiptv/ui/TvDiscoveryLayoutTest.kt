package dev.mohamed.openiptv.ui

import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
import dev.mohamed.openiptv.domain.MediaEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDiscoveryLayoutTest {
    @Test
    fun sharedTelevisionBrowseMakesTheNextCollectionDiscoverableBelowTheFullDescription() {
        listOf(640.dp, 784.dp, 960.dp, 1_280.dp).forEach { width ->
            val geometry = tvFocusCarouselGeometry(width)
            assertTrue(geometry.featuredWidth > geometry.posterWidth)
            // The selected preview is deliberately large; the next heading and an artwork edge
            // remain visible as the vertical continuation cue.
            val nextArtworkVisibleHeight = tvBrowseNextShelfCardCueHeight(width) - geometry.verticalCardPadding
            assertTrue(nextArtworkVisibleHeight >= 40.dp)
        }
        assertTrue(tvBrowseFirstShelfBottom(960.dp) < 460.dp)
    }

    @Test
    fun televisionHidesTheMeaninglessLoneAllCategory() {
        assertTrue(!shouldShowLibraryCategoryRow(AppDeviceClass.Television, emptyList()))
        assertTrue(shouldShowLibraryCategoryRow(AppDeviceClass.Phone, emptyList()))
        assertTrue(
            shouldShowLibraryCategoryRow(
                AppDeviceClass.Television,
                listOf(Category(providerId = 1, remoteId = "drama", name = "Drama", type = ContentType.MOVIE)),
            ),
        )
    }

    @Test
    fun searchGroupsEveryProviderEditionAndNamesTheirLanguages() {
        val original = media("first", ContentType.SERIES, "The Pitt")
        val duplicate = original.copy(id = "duplicate", remoteId = "duplicate")
        val otherProvider = original.copy(id = "other-provider", providerId = 2, remoteId = "other-provider")
        val otherEdition = original.copy(
            id = "subtitled",
            remoteId = "subtitled",
            name = "AR-SUBS - The Pitt",
        )

        val groups = groupSearchResults(listOf(duplicate, otherEdition, otherProvider, original))
        assertEquals(1, groups.size)
        assertEquals(listOf("duplicate", "subtitled", "other-provider", "first"), groups.single().editions.map(MediaEntry::id))
        assertEquals("duplicate", groups.single().primary.id)
        assertEquals("Series", searchResultMetadata(groups.single().primary))
        assertEquals(
            "Series · AR/DE",
            searchResultMetadata(
                otherEdition,
                listOf(otherEdition, original.copy(name = "DE - The Pitt")),
            ),
        )
        assertEquals(
            "Live TV · UK",
            searchResultMetadata(media("bbc", ContentType.LIVE, "UK: BBC NEWS HEVC")),
        )
    }

    @Test
    fun aPreviewMeasurementKeepsTheShownSearchCard() {
        fun previewed(entry: MediaEntry, height: Int) = entry.copy(
            observedVideoWidth = height * 16 / 9,
            observedVideoHeight = height,
            videoTrackObservedAt = System.currentTimeMillis(),
            videoTrackVerificationScope = MEDIA3_PREVIEW_SOURCE,
        )
        val focused = media("focused", ContentType.MOVIE, "Heat")
        val copy = focused.copy(id = "copy", remoteId = "copy")
        val other = media("other", ContentType.MOVIE, "Heat (1986)")
        fun cardKeys(entries: List<MediaEntry>) =
            tvSearchBrowseShelves("search:all", entries, emptyMap(), "heat").flatMap { shelf -> shelf.items.map(TvBrowseItem::key) }

        // Focusing the card previews its first edition, which records the measured resolution.
        assertEquals(
            cardKeys(listOf(focused, copy, other)),
            cardKeys(listOf(previewed(focused, 576), copy, other)),
        )
    }

    @Test
    fun discoveryResumePresentationIsPositiveOnlyAndBounded() {
        val resumable = media("resume", ContentType.MOVIE, "Resume Movie").copy(
            resumePositionMs = 1_500_000L,
            durationMs = 6_000_000L,
        )
        val nearlyComplete = resumable.copy(resumePositionMs = 5_700_000L)
        val unknownDuration = resumable.copy(durationMs = null)
        val barelyStarted = resumable.copy(resumePositionMs = 90_000L)

        assertEquals(.25f, resumable.discoveryResumeFraction() ?: 0f, .001f)
        assertEquals("Resume · 1h 15m left", resumable.discoveryResumeLabel())
        assertNull(nearlyComplete.discoveryResumeFraction())
        assertNull(nearlyComplete.discoveryResumeLabel())
        assertNull(unknownDuration.discoveryResumeFraction())
        assertEquals("Resume", unknownDuration.discoveryResumeLabel())
        // A minute and a half in says nothing yet; Resume itself still works.
        assertNull(barelyStarted.discoveryResumeLabel())
        assertNull(barelyStarted.copy(durationMs = null).discoveryResumeLabel())
    }

    @Test
    fun personalizedRailInterleavesSectionsSoHiddenGemsAreNotBuried() {
        val continueItems = (1..8).map { index ->
            FeedItem(
                id = "continue-$index",
                continuationType = FeedContinuationType.CONTINUE,
                media = media("continue-$index", ContentType.MOVIE, "Continue $index"),
                canonicalWorkId = "continue-work-$index",
            )
        }
        val hiddenGem = FeedItem(
            id = "hidden-1",
            continuationType = FeedContinuationType.START,
            media = media("hidden-1", ContentType.MOVIE, "Hidden One"),
            canonicalWorkId = "hidden-work-1",
        )

        val rail = tvPersonalizedRailEntries(
            sections = listOf(
                FeedSection("continue", "Continue watching", continueItems),
                FeedSection("hidden_gems", "Hidden gems", listOf(hiddenGem)),
            ),
            limit = 4,
        )

        assertEquals(listOf("continue", "hidden_gems", "continue", "continue"), rail.map { it.sectionId })
        assertEquals("hidden-1", rail[1].item.id)
    }

    @Test
    fun personalizedRailCollapsesDuplicateOffersByExternalIdentity() {
        val first = FeedItem(
            id = "dune-one",
            continuationType = FeedContinuationType.START,
            media = media("dune-one", ContentType.MOVIE, "Dune").copy(
                year = 2021,
                metadata = mapOf("imdb_id" to "tt1160419"),
            ),
            canonicalWorkId = "provider-work-one",
        )
        val duplicateOffer = first.copy(
            id = "dune-two",
            media = first.media.copy(id = "dune-two", remoteId = "dune-two"),
            canonicalWorkId = "provider-work-two",
        )

        val rail = tvPersonalizedRailEntries(
            sections = listOf(
                FeedSection("continue_watching", "Continue watching", listOf(first)),
                FeedSection("new_for_you", "New for you", listOf(duplicateOffer)),
            ),
        )

        assertEquals(listOf("dune-one"), rail.map { it.item.id })
    }

    @Test
    fun primaryPersonalizedContentSeparatesResumingFromRecommendations() {
        val continuing = FeedItem(
            id = "continue-one",
            continuationType = FeedContinuationType.CONTINUE,
            media = media("continue-one", ContentType.MOVIE, "Dune"),
            canonicalWorkId = "dune",
        )
        val duplicateRecommendation = continuing.copy(
            id = "dune-recommendation",
            continuationType = FeedContinuationType.START,
            media = media("dune-recommendation", ContentType.MOVIE, "Dune"),
        )
        val recommendation = FeedItem(
            id = "arrival",
            continuationType = FeedContinuationType.START,
            media = media("arrival", ContentType.MOVIE, "Arrival"),
            canonicalWorkId = "arrival",
        )
        val modern = FeedItem(
            id = "modern",
            continuationType = FeedContinuationType.START,
            media = media("modern", ContentType.MOVIE, "Modern Film"),
            canonicalWorkId = "modern",
        )
        val exploration = FeedItem(
            id = "exploration",
            continuationType = FeedContinuationType.START,
            media = media("exploration", ContentType.MOVIE, "Something Different"),
            canonicalWorkId = "exploration",
        )

        val shelves = tvPrimaryPersonalizedShelves(
            sections = listOf(
                FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue watching", listOf(continuing)),
                FeedSection("because_you_watched", "Because you watched", listOf(duplicateRecommendation, recommendation)),
                FeedSection("new_for_you", "Modern Picks", listOf(modern)),
                FeedSection("explore", "Explore Something Different", listOf(exploration)),
            ),
        )

        assertEquals(
            listOf("Continue watching", "Picks for you", "More to explore"),
            shelves.map(TvPersonalizedShelf::title),
        )
        assertEquals(listOf("continue-one"), shelves[0].entries.map { entry -> entry.item.id })
        assertEquals(listOf("arrival"), shelves[1].entries.map { entry -> entry.item.id })
        assertEquals(listOf("modern", "exploration"), shelves[2].entries.map { entry -> entry.item.id })
    }

    @Test
    fun semanticSectionsBecomeNamedShelvesAndSparseRowsStayHidden() {
        val comedy = listOf(
            FeedItem("comedy-1", FeedContinuationType.START, media("comedy-1", ContentType.MOVIE, "Funny One")),
            FeedItem("comedy-2", FeedContinuationType.START, media("comedy-2", ContentType.MOVIE, "Funny Two")),
        )
        val shelves = tvPersonalizedSemanticShelves(
            listOf(
                FeedSection("new_for_you", "New for you", listOf(comedy.first())),
                FeedSection(
                    "semantic-movie-genre-comedy",
                    "Comedy",
                    comedy,
                    semantic = FeedSectionSemantic("GENRE", "comedy", ContentType.MOVIE),
                ),
                FeedSection(
                    "semantic-movie-origin-ir",
                    "From Iran",
                    listOf(comedy.first()),
                    semantic = FeedSectionSemantic("ORIGIN_COUNTRY", "IR", ContentType.MOVIE),
                ),
            ),
        )

        assertEquals(listOf("semantic-movie-genre-comedy"), shelves.map(TvPersonalizedShelf::sectionId))
        assertEquals("Comedy", shelves.single().title)
        assertEquals(listOf("comedy-1", "comedy-2"), shelves.single().entries.map { it.item.id })
    }

    @Test
    fun returningSeriesDetailsNamesThePreferredEpisodeAndProgress() {
        val episode = Episode(
            id = "episode:14",
            providerId = 1,
            seriesRemoteId = "lost",
            seasonNumber = 1,
            episodeNumber = 14,
            name = "The Candidate",
            streamUrl = "https://example.invalid/lost/14.mkv",
            durationMs = 100_000L,
            resumePositionMs = 40_000L,
        )

        // The split view's episode label names the episode; progress sits on Resume and the row.
        assertEquals("S1 · E14 · 1 min", episode.detailsInfoLabel())
        assertEquals("Resume S1 E14", episode.primaryActionLabel())
        // 40 s in is too little to word progress; the bar on the row still shows it.
        assertEquals("Resume", episode.progressLabel())
    }

    private fun media(id: String, type: ContentType, name: String, plot: String = "") = MediaEntry(
        id = id,
        providerId = 1,
        remoteId = id,
        type = type,
        name = name,
        plot = plot,
    )
}
