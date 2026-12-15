package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContinuationOfferPresentationTest {
    @Test
    fun phoneAndBothTvRailsKeepThePlayedOfferAcrossRepeatedRefreshAndInputOrder() {
        val played = item("z-4k", 4).withOrigin(PlaybackOriginEvidence.LOCAL)
        val projected = item("a-hd", 8).withOrigin(PlaybackOriginEvidence.REMOTE)
        listOf(listOf(projected, played), listOf(played, projected)).forEach { input ->
            val first = visible(input)
            assertEquals(listOf(played.media.id), first.map { it.media.id })
            assertEquals(played.media.streamUrl, first.single().media.streamUrl)
            assertEquals(played.media.durationMs, first.single().media.durationMs)
            assertEquals(first, visible(first))
            assertRails(first, listOf(played.media.id))
        }
    }

    @Test
    fun aNewerCloudEditionWinsWithoutAQualityPreference() {
        val older4k = item("z-4k", 4).withOrigin(PlaybackOriginEvidence.LOCAL)
        val latestHd = item("a-hd", 8, time = 2_000, event = "new").withOrigin(PlaybackOriginEvidence.REMOTE)
        val chosen = visible(listOf(older4k, latestHd))
        assertEquals(listOf(latestHd.media.id), chosen.map { it.media.id })
        assertRails(chosen, listOf(latestHd.media.id))
    }

    @Test
    fun anExplicitProviderFilterCanChooseItsAvailableAlias() {
        val played = item("z-4k", 4).withOrigin(PlaybackOriginEvidence.LOCAL)
        val projected = item("a-hd", 8).copy(sourceOrigin = played.sourceOrigin)
        val chosen = sections(listOf(played, projected)).visibleContinuationSections(8L).single().items
        assertEquals(listOf(projected.media.id), chosen.map { it.media.id })
        assertRails(chosen, listOf(projected.media.id))
    }

    @Test
    fun knownIdsYearsAndPartialBridgesStayDistinctInPhoneAndTv() {
        val first = item("a", 1, ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val partial = item("b", 2, ids = mapOf("tmdb_id" to "4607"))
        val conflict = item("c", 3, ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
        val remake = item("d", 4, year = 2018, ids = first.parentSeries!!.metadata)
        val anotherId = item("e", 5, ids = mapOf("tmdb_id" to "999"))
        val input = listOf(first, partial, conflict, remake, anotherId)
        val chosen = visible(input)
        assertEquals(input.map { it.media.id }.toSet(), chosen.map { it.media.id }.toSet())
        assertRails(chosen, chosen.map { it.media.id })
    }

    @Test
    fun accountNamespacesAndMeaningfulTitlePunctuationSurviveUiClaims() {
        val first = item("a", 1, title = "A-B")
        val punctuation = item("b", 2, title = "A B")
        val otherAccount = first.copy(id = "other-account", personalizationNamespace = "account:other")
        val chosen = visible(listOf(first, punctuation, otherAccount))
        assertEquals(3, chosen.size)
        assertEquals(3, tvPersonalizedRailEntries(sections(chosen)).size)
        assertEquals(3, tvPrimaryPersonalizedShelves(sections(chosen)).single().entries.size)
    }

    @Test
    fun nextKeepsItsCompletedSourceOrderingWithoutInventingTargetProgress() {
        val completed = item("z-4k", 4, time = 5_000, event = "complete").withOrigin(PlaybackOriginEvidence.LOCAL)
        val next = completed.copy(
            id = "next:z-4k", continuationType = FeedContinuationType.NEXT,
            media = completed.media.copy(id = "4:episode:next", lastPlayedAt = null), progress = null,
        )
        val projectedNext = item("a-hd", 8).copy(
            continuationType = FeedContinuationType.NEXT, progress = null, sourceOrigin = completed.sourceOrigin,
        )
        val older = item("older", 9, title = "Another show", time = 4_000, event = "old")
        val chosen = visible(listOf(older, projectedNext, next))
        assertEquals(listOf(next.media.id, older.media.id), chosen.map { it.media.id })
        assertNull(chosen.first().progress)
        assertNull(chosen.first().media.lastPlayedAt)
        assertRails(chosen, listOf(next.media.id, older.media.id))
    }

    @Test
    fun unseenServerWitnessKeepsDistinctWatchedRootsInPhoneAndEveryTvPass() {
        val strong = item("strong", 4, ids = mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
            .withOrigin(PlaybackOriginEvidence.LOCAL)
        val partial = item("partial", 8, time = 2_000, event = "new",
            ids = mapOf("tmdb_id" to "124008")).withOrigin(PlaybackOriginEvidence.REMOTE)
        val root = strong.parentSeries!!
        val conflict = root.copy(name = "Malas hermanas",
            metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001")).exactMediaWorkIdentity()
        val annotated = strong.copy(parentSeries = root.withContext(
            setOf(root.exactMediaWorkIdentity(), conflict),
        ))
        listOf(listOf(annotated, partial), listOf(partial, annotated)).forEach { input ->
            val first = visible(input)
            assertEquals(listOf(partial.media.id, strong.media.id), first.map { it.media.id })
            assertEquals(first, visible(first))
            assertRails(first, first.map { it.media.id })
            assertEquals(first, tvPersonalizedRailEntries(sections(first)).map { it.item })
        }
    }

    @Test
    fun latestNullProofCardsInheritAuthorityThroughVisibleAndTvSelectionWithoutBorrowingUrls() {
        val oldA = item("a", 4).copy(exactWorkRootIds = setOf("4:series:a"))
        val oldB = item("b", 8).copy(exactWorkRootIds = setOf("8:series:b"))
        val latestA = item("a", 4, time = 3_000, event = "new-a")
            .let { it.copy(media = it.media.copy(streamUrl = "https://offer-presentation.invalid/latest-a")) }
        val latestB = item("b", 8, time = 4_000, event = "new-b")
            .let { it.copy(media = it.media.copy(streamUrl = "https://offer-presentation.invalid/latest-b")) }
        val first = visible(listOf(oldA, latestA, oldB, latestB))
        assertEquals(listOf(latestB.media.id, latestA.media.id), first.map { it.media.id })
        assertEquals(listOf(latestB.media.streamUrl, latestA.media.streamUrl), first.map { it.media.streamUrl })
        assertEquals(listOf(setOf("8:series:b"), setOf("4:series:a")), first.map { it.exactWorkRootIds })
        assertEquals(first, visible(first))
        assertRails(first, first.map { it.media.id })
    }

    @Test
    fun filteringAProviderDoesNotEraseFullCatalogDenialsBeforeTvSelection() {
        val first = item("a", 8).copy(exactWorkRootIds = setOf("8:series:a"))
        val second = item("b", 8, time = 2_000, event = "new").copy(exactWorkRootIds = setOf("8:series:b"))
        val outside = item("outside", 4)
        val filtered = sections(listOf(first, outside, second))
            .visibleContinuationSections(8L).single().items
        assertEquals(listOf(second.media.id, first.media.id), filtered.map { it.media.id })
        assertRails(filtered, filtered.map { it.media.id })
        assertEquals(filtered, visible(filtered))
    }

    private fun MediaEntry.withContext(witnesses: Set<ExactMediaWorkIdentity>) = copy(
        metadata = metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(
            10L, id, providerId, exactMediaWorkIdentity(), setOf(id), witnesses,
        ).metadataJson()),
    )

    private fun assertRails(items: List<FeedItem>, expected: List<String>) {
        assertEquals(expected, tvPersonalizedRailEntries(sections(items)).map { it.item.media.id })
        assertEquals(expected, tvPrimaryPersonalizedShelves(sections(items)).single().entries.map { it.item.media.id })
    }

    private fun visible(items: List<FeedItem>) =
        sections(items).visibleContinuationSections(providerId = null).single().items

    private fun sections(items: List<FeedItem>) =
        listOf(FeedSection(CONTINUE_WATCHING_SECTION_ID, "Continue watching", items))

    private fun FeedItem.withOrigin(evidence: PlaybackOriginEvidence): FeedItem =
        copy(sourceOrigin = PlaybackSourceOrigin(
            mediaId = media.id, parentSeriesMediaId = parentSeries!!.id, providerId = media.providerId,
            eventId = progress!!.eventId, playedAt = progress.playedAt, evidence = evidence,
        ))

    private fun item(
        tag: String,
        provider: Long,
        title: String = "Bad Sisters",
        time: Long = 1_000,
        event: String = "shared-event",
        year: Int = 2022,
        ids: Map<String, String> = emptyMap(),
    ): FeedItem {
        val root = MediaEntry("$provider:series:$tag", provider, tag, ContentType.SERIES,
            name = title, year = year, metadata = ids)
        val episode = root.copy(
            id = "$provider:episode:$tag", type = ContentType.EPISODE,
            streamUrl = "https://offer-presentation.invalid/$tag", durationMs = provider * 10_000L,
            lastPlayedAt = time,
        )
        return FeedItem(
            id = "continuation:$tag", continuationType = FeedContinuationType.CONTINUE,
            media = episode, parentSeries = root,
            progress = WatchProgress(episode.id, 4_000, 90_000, false, time, event),
            personalizationNamespace = "account:fixture",
        )
    }
}
