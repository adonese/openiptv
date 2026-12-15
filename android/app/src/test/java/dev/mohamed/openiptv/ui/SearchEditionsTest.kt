package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MEDIA3_PREVIEW_SOURCE
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaTechnicalScope
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchEditionsTest {
    @Test
    fun groupingKeepsProviderVersionsInServerOrderIncludingUnknownSameProviderVersions() {
        val first = series("first", "AR-SUBS - The Sopranos (1999)")
        val second = series("second", "The Sopranos (1999)", providerId = 2L)
        val third = second.copy(id = "second-unknown-version", remoteId = "second-unknown-version")
        val differentTitle = series("different-title", "The Wire (2002)")

        val groups = groupSearchResults(listOf(first, differentTitle, second, third))

        assertEquals(listOf(first.id, differentTitle.id), groups.map { it.primary.id })
        assertEquals(listOf(first, second, third), groups.first().editions)
        assertEquals(listOf(differentTitle), groups.last().editions)
    }

    @Test
    fun matchingTitlesWithDifferentYearsOrContentTypesStaySeparate() {
        val original = series("original", "The Bridge (2011)")
        val remake = series("remake", "The Bridge (2013)")
        val movie = original.copy(id = "movie", remoteId = "movie", type = ContentType.MOVIE)
        val otherEdition = original.copy(id = "other-edition", remoteId = "other-edition", providerId = 2L)

        val groups = groupSearchResults(listOf(original, remake, movie, otherEdition))

        assertEquals(3, groups.size)
        assertEquals(listOf(original, otherEdition), groups.first().editions)
        assertEquals(listOf(remake), groups[1].editions)
        assertEquals(listOf(movie), groups[2].editions)
    }

    @Test
    fun separateEpisodesWithGenericTitlesNeverBecomeVersions() {
        val first = series("episode-one", "Episode 1").copy(type = ContentType.EPISODE)
        val second = first.copy(id = "episode-two", remoteId = "episode-two")
        assertEquals(listOf(first.id, second.id), groupSearchResults(listOf(first, second)).map { it.primary.id })
    }

    @Test
    fun liveChannelEditionsStillShareAnExactTitleGroup() {
        val first = series("live-one", "World News").copy(type = ContentType.LIVE)
        val second = first.copy(id = "live-two", providerId = 2L, remoteId = "live-two")
        assertEquals(listOf(first, second), groupSearchResults(listOf(first, second)).single().editions)
    }

    @Test
    fun unseenCatalogWitnessDoesNotTurnAnOutsidePartialWorkIntoASearchEdition() {
        val strong = series("7:series:strong", "Bad Sisters", providerId = 7).copy(
            year = 2022, metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"),
        )
        val partial = series("8:series:partial", "Bad Sisters", providerId = 8).copy(
            year = 2022, metadata = mapOf("tmdb_id" to "124008"),
        )
        val conflict = strong.copy(name = "Malas hermanas",
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001")).exactMediaWorkIdentity()
        val bound = strong.withContext(setOf(strong.exactMediaWorkIdentity(), conflict))
        val groups = groupSearchResults(listOf(bound, partial))
        assertEquals(listOf(strong.id, partial.id), groups.map { it.primary.id })
        assertTrue(groups.all { it.editions.size == 1 })
        assertEquals(listOf(strong.id, partial.id), groups.flatMap { it.editions }.map { it.id })
    }

    @Test
    fun localIndexedSearchAuthoritySurvivesAQueryThatOmitsTheConflictingTranslatedRoot() {
        val first = series("7:series:a", "Bad Sisters", providerId = 7).copy(year = 2022)
        val second = series("8:series:b", "Bad Sisters", providerId = 8).copy(year = 2022)
        val groups = groupSearchResults(listOf(
            first.withExactWorkRootIds(setOf(first.id)), second.withExactWorkRootIds(setOf(second.id)),
        ))
        assertEquals(listOf(first.id, second.id), groups.map { it.primary.id })
        assertTrue(groups.all { it.editions.size == 1 })
    }

    @Test
    fun conflictFreeServerEvidenceRetainsIntentionalCrossProviderSearchVersions() {
        val strong = series("7:series:strong", "Bad Sisters", providerId = 7).copy(
            year = 2022, metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"),
        )
        val partial = series("8:series:partial", "Bad Sisters", providerId = 8).copy(
            year = 2022, metadata = mapOf("tmdb_id" to "124008"),
        )
        val bound = strong.withContext(setOf(strong.exactMediaWorkIdentity()))
        val group = groupSearchResults(listOf(bound, partial)).single()
        assertEquals(listOf(strong.id, partial.id), group.editions.map { it.id })
        assertEquals(partial.streamUrl, group.editions.last().streamUrl)
    }

    private fun MediaEntry.withContext(witnesses: Set<ExactMediaWorkIdentity>) = copy(
        metadata = metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
            10L, id, providerId, exactMediaWorkIdentity(), setOf(id), witnesses,
        ).metadataJson()),
    )

    @Test
    fun titleLanguageAndQualityTagsDoNotPromiseAudioTracksOrStreamQuality() {
        val tagged = series("tagged", "DE-4K - The Sopranos (1999)")

        assertTrue(reportedVersionFacts(tagged, qualityEvidence = null).isEmpty())
        assertEquals("Not reported", searchEditionQualityLabel(tagged))
        assertEquals("Not reported", searchEditionSubtitleLabel(tagged))
    }

    @Test
    fun subtitleHintsRemainQualifiedAndEpisodeObservationsDoNotApplyToWholeSeries() {
        val hinted = series("hinted", "AR-SUBS - The Sopranos (1999)")
        val observed = series("observed", "The Sopranos (1999)").copy(
            metadata = mapOf(
                "subtitle:selectable" to "VERIFIED",
                "subtitle:languages" to "en|ar",
                "subtitle:verification_scope" to "OBSERVED_EPISODE",
            ),
        )

        assertEquals("AR · Likely burned-in subtitles", searchEditionSubtitleLabel(hinted))
        assertEquals(
            "Selectable subtitles observed in an episode · EN/AR",
            searchEditionSubtitleLabel(observed),
        )
        // Audio is never listed: subtitle hints say nothing about audio tracks.
        assertEquals(listOf("Subtitles"), reportedVersionFacts(hinted, qualityEvidence = null).map(VersionFactUi::label))
        assertEquals(listOf("Subtitles"), reportedVersionFacts(observed, qualityEvidence = null).map(VersionFactUi::label))
    }

    @Test
    fun declaredSeriesQualityRetainsItsAggregateQualificationAndExactDimensions() {
        val entry = series("aggregate", "The Sopranos (1999)").copy(
            metadata = declaredMediaTechnicalMetadata(
                width = 3_840,
                height = 2_160,
                source = "XTREAM_SERIES_INFO",
                scope = MediaTechnicalScope.EPISODE_AGGREGATE,
            ),
        )

        assertTrue(searchEditionQualityLabel(entry).startsWith("Up to 4K UHD"))
        assertTrue(searchEditionQualityLabel(entry).contains("3840 × 2160"))
    }

    @Test
    fun previewQualityRemainsQualifiedAndDoesNotBorrowDeclaredFrameRate() {
        val entry = series("preview", "The Sopranos (1999)").copy(
            metadata = declaredMediaTechnicalMetadata(width = 3_840, height = 2_160, frameRateFPS = 60.0, source = "PROVIDER"),
            observedVideoWidth = 1_280,
            observedVideoHeight = 720,
            videoTrackObservedAt = System.currentTimeMillis(),
            videoTrackVerificationScope = MEDIA3_PREVIEW_SOURCE,
        )

        assertEquals("Preview: HD · 1280 × 720", searchEditionQualityLabel(entry))
    }

    private fun series(id: String, title: String, providerId: Long = 1L) = MediaEntry(
        id = id,
        providerId = providerId,
        remoteId = id,
        type = ContentType.SERIES,
        name = title,
    )
}
