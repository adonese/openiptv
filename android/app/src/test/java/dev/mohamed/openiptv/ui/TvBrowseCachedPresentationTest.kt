package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentationCache
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.parseProviderTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TvBrowseCachedPresentationTest {
    @Test
    fun cachedHomeMatchesTheOracleAndRefreshesProgressWithoutParsingTitlesAgain() {
        var parsedTitles = 0
        val cache = MediaPresentationCache(parseBatch = { titles ->
            parsedTitles += titles.size
            titles.map(::parseProviderTitle)
        })
        val movie = MediaEntry("movie", 1, "movie", ContentType.MOVIE, name = "AR - Film (2025) FHD")
        val episode = movie.copy(id = "episode", type = ContentType.EPISODE, name = "EN - Episode 1 HD")
        val series = movie.copy(id = "series", type = ContentType.SERIES, name = "EN - Series (2026) FHD")
        val feed = listOf(
            FeedItem("film", FeedContinuationType.CONTINUE, movie),
            FeedItem("episode", FeedContinuationType.CONTINUE, episode, parentSeries = series),
            FeedItem("blank-parent", FeedContinuationType.NEXT, episode, parentSeries = series.copy(name = "")),
        )
        val rows = listOf(HomeRow("Movies", listOf(movie), ContentType.MOVIE))
        fun adapter(items: List<FeedItem>, cached: Boolean) = tvHomeBrowseAdapter(
            "home", listOf(FeedSection("continue", "Continue watching", items)), rows, emptyMap(),
            presentationCache = cache.takeIf { cached },
        )

        assertEquals(adapter(feed, false), adapter(feed, true))
        val parsedBeforeRefresh = parsedTitles
        val refreshed = feed.map { item ->
            item.copy(progress = WatchProgress(item.media.id, 40_000, 100_000, false, 1L))
        }
        val updated = adapter(refreshed, true)
        assertEquals(adapter(refreshed, false), updated)
        assertEquals(parsedBeforeRefresh, parsedTitles)
        assertEquals(0.4f, updated.shelves.first().items.first().progress!!, 0.0001f)
        assertEquals(refreshed.first(), updated.continuationByItemKey.values.first())
    }

    @Test
    fun preparedSearchPreservesProviderEditionsTechnicalVariantsAndSourceOrder() {
        val movie = MediaEntry("movie", 1, "movie", ContentType.MOVIE, name = "MAX - Film (2025) FHD")
        val entries = listOf(
            movie,
            movie.copy(id = "duplicate", remoteId = "duplicate"),
            movie.copy(id = "other-provider", providerId = 2),
            movie.copy(id = "other-edition", name = "FR - Film (2025) FHD"),
        )
        val prepared = entries.zip(MediaPresentationCache().presentations(entries)).toMap()
        val shelves = tvSearchBrowseShelves("search", entries, emptyMap(), "film", presentation = prepared::getValue)
        assertEquals(tvSearchBrowseShelves("search", entries, emptyMap(), "film"), shelves)
        // Every source stays reachable through the one card's editions, in the server's order.
        val groups = tvSearchResultGroups(entries, prepared::getValue)
        assertEquals(listOf("movie"), shelves.single().items.map { it.entry.id })
        assertEquals(entries.map(MediaEntry::id), groups.single().editions.map(MediaEntry::id))
    }

    @Test
    fun preparedRecommendationIdentitiesPreserveDeduplicationAcrossShelves() {
        val movie = MediaEntry("movie", 1, "movie", ContentType.MOVIE, name = "EN - Film (2025) FHD")
        val continued = FeedItem("continued", FeedContinuationType.CONTINUE, movie)
        val duplicate = continued.copy(id = "duplicate", media = movie.copy(id = "duplicate", providerId = 2))
        val different = continued.copy(id = "different", media = movie.copy(id = "different", name = "Other film"))
        val sections = listOf(
            FeedSection("continue_watching", "Continue", listOf(continued)),
            FeedSection("recommended_for_you", "For you", listOf(duplicate, different)),
            FeedSection(
                "semantic-drama", "Drama", listOf(continued, duplicate, different),
                semantic = FeedSectionSemantic("GENRE", "Drama", ContentType.MOVIE),
            ),
        )
        val entries = sections.flatMap { it.items }.map { it.parentSeries ?: it.media }
        val titles = entries.zip(MediaPresentationCache().presentations(entries)).toMap()
        val preparedKeys: (FeedItem) -> List<String> = { item ->
            item.feedIdentityKeys(titles.getValue(item.parentSeries ?: item.media).displayTitle)
        }
        val primarySections = sections.primaryPersonalizedSections()
        assertEquals(
            tvPrimaryPersonalizedShelves(primarySections),
            tvPrimaryPersonalizedShelves(primarySections, identityKeys = preparedKeys),
        )
        val semantic = tvPersonalizedSemanticShelves(sections, identityKeys = preparedKeys)
        assertEquals(tvPersonalizedSemanticShelves(sections), semantic)
        assertEquals(listOf("continued", "different"), semantic.single().entries.map { it.item.id })
    }

    @Test
    fun cachedTitleDoesNotFreezeCurrentProgramProgressOrNextProgram() {
        val entry = MediaEntry("live", 1, "live", ContentType.LIVE, name = "EN - Channel")
        val cache = MediaPresentationCache()
        val title = cache.presentations(listOf(entry)).single()
        val guide = listOf(
            Program("first", 1, "live", "First show", startAt = 1_000, endAt = 11_000),
            Program("next", 1, "live", "Next show", startAt = 11_000, endAt = 21_000),
            Program("later", 1, "live", "Later show", startAt = 21_000, endAt = 31_000),
        )
        val first = tvBrowseMediaItem("live", "shelf", entry, guide, 6_000, presentation = title)
        val next = tvBrowseMediaItem("live", "shelf", entry, guide, 13_500, presentation = title)

        assertEquals("Channel", first.displayTitle)
        assertEquals("Now · First show", first.metadata)
        assertEquals("Next · Next show", first.supportingText)
        assertEquals(0.5f, first.progress!!, 0.0001f)
        assertEquals("Now · Next show", next.metadata)
        assertEquals("Next · Later show", next.supportingText)
        assertEquals(0.25f, next.progress!!, 0.0001f)
        assertEquals(TvDiscoveryTestTags.ProgramProgress, next.progressTestTag)
        assertSame(title, cache.presentations(listOf(entry)).single())
    }

    @Test
    fun cachedTitleDoesNotFreezeResumeHiddenStateGenreOrRating() {
        val cache = MediaPresentationCache()
        val entry = MediaEntry("movie", 1, "movie", ContentType.MOVIE,
            name = "AR - Movie (2025)", durationMs = 10_000_000, resumePositionMs = 1_000_000,
            genre = "Drama", rating = 8.0)
        val title = cache.presentations(listOf(entry)).single()
        val before = tvBrowseMediaItem("movies", "shelf", entry, emptyList(), presentation = title)
        val updated = entry.copy(resumePositionMs = 4_000_000, userHidden = true, genre = "Mystery", rating = 9.0)
        val reusedTitle = cache.presentations(listOf(updated)).single()
        val after = tvBrowseMediaItem("movies", "shelf", updated, emptyList(), presentation = reusedTitle)

        assertSame(title, reusedTitle)
        assertEquals(0.1f, before.progress!!, 0.0001f)
        assertEquals("Resume · 2h 30m left", before.supportingText)
        assertEquals(0.4f, after.progress!!, 0.0001f)
        assertEquals("Hidden channel", after.supportingText)
        assertEquals(updated, after.entry)
        assertEquals(tvBrowseMediaItem("movies", "shelf", updated, emptyList()), after)
        assertEquals(TvDiscoveryTestTags.ResumeProgress, after.progressTestTag)
    }
}
