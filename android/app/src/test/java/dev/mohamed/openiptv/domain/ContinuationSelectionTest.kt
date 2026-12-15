package dev.mohamed.openiptv.domain

import org.junit.Assert.*
import org.junit.Test

class ContinuationSelectionTest {
    @Test fun sameCheckpointPreservesTheActuallyPlayedOfferRegardlessOfInputOrder() {
        val source = item("4k", provider = 4)
        val alias = item("hd", provider = 8)
        val proof = origin(source, PlaybackOriginEvidence.LOCAL)
        val local = source.copy(sourceOrigin = proof)
        val remote = alias.copy(sourceOrigin = origin(alias, PlaybackOriginEvidence.REMOTE))
        listOf(listOf(remote, local), listOf(local, remote)).forEach { input ->
            val chosen = selectContinuationItems(input).single()
            assertEquals(source.media.id, chosen.media.id)
            assertEquals(source.media.streamUrl, chosen.media.streamUrl)
            assertEquals(source.media.durationMs, chosen.media.durationMs)
        }
    }

    @Test fun aNewerRealRemoteEventWinsBeforeLocalOfferPreference() {
        val local = item("4k", 4).let { it.copy(sourceOrigin = origin(it, PlaybackOriginEvidence.LOCAL)) }
        val remote = item("hd", 8, time = 2_000L, event = "new-event")
            .let { it.copy(sourceOrigin = origin(it, PlaybackOriginEvidence.REMOTE)) }
        assertEquals(remote.media.id, selectContinuationItems(listOf(local, remote)).single().media.id)
        val laterTieEvent = remote.copy(progress = remote.progress!!.copy(playedAt = 1_000L, eventId = "z-event"),
            sourceOrigin = remote.sourceOrigin!!.copy(playedAt = 1_000L, eventId = "z-event"))
        assertEquals(remote.media.id, selectContinuationItems(listOf(local, laterTieEvent)).single().media.id)
    }

    @Test fun equalTimeNewEventCannotInheritOrRebaseAnOlderSourceProof() {
        val stale = item("4k", 4, event = "a-event")
        val oldProof = origin(stale, PlaybackOriginEvidence.LOCAL)
        val refreshed = stale.copy(
            progress = stale.progress!!.copy(eventId = "z-event", sourceOrigin = oldProof),
            sourceOrigin = oldProof,
        )
        val actual = item("hd", 8, event = "z-event")
            .let { it.copy(sourceOrigin = origin(it, PlaybackOriginEvidence.REMOTE)) }
        assertEquals(actual.media.id, selectContinuationItems(listOf(refreshed, actual)).single().media.id)
        val alone = selectContinuationItems(listOf(refreshed)).single()
        assertNull(alone.sourceOrigin)
        assertNull(alone.progress!!.sourceOrigin)
        assertEquals("z-event", alone.progress.eventId)
        assertEquals(listOf(alone), selectContinuationItems(listOf(alone)))
    }

    @Test fun latestWorkOriginAndOlderTargetCheckpointKeepTheirIndependentEvents() {
        val previous = item("4k", 4, time = 2_000L, event = "completed-e1")
        val next4k = item("4k-e2", 4, time = 1_000L, event = "partial-e2").copy(parentSeries = previous.parentSeries)
        val nextHd = item("hd-e2", 8, time = 1_000L, event = "partial-e2")
        val top = origin(previous, PlaybackOriginEvidence.REMOTE)
        val nested = origin(nextHd, PlaybackOriginEvidence.REMOTE)
        val local = next4k.copy(sourceOrigin = top, progress = next4k.progress!!.copy(sourceOrigin = nested))
        val remote = nextHd.copy(sourceOrigin = top, progress = nextHd.progress!!.copy(sourceOrigin = nested))
        val selected = selectContinuationItems(listOf(remote, local)).single()
        assertEquals(next4k.media.id, selected.media.id)
        assertEquals("completed-e1", selected.sourceOrigin!!.eventId)
        assertEquals("partial-e2", selected.progress!!.eventId)
        assertEquals(nested, selected.progress.sourceOrigin)
        assertEquals(listOf(selected), selectContinuationItems(listOf(selected)))

        // A still newer checkpoint on E2 uses its own nested proof despite an older top anchor.
        val newerHd = remote.copy(progress = remote.progress!!.copy(playedAt = 3_000L, eventId = "new-e2",
            sourceOrigin = nested.copy(playedAt = 3_000L, eventId = "new-e2")))
        assertEquals(nextHd.media.id, selectContinuationItems(listOf(local, newerHd)).single().media.id)
        assertEquals("new-e2", selectContinuationItems(listOf(newerHd)).single().sourceOrigin!!.eventId)
    }

    @Test fun coldImportedFirstAliasIsNotProofAgainstTheServersActualOffer() {
        val alias = item("hd", 8).let { it.copy(sourceOrigin = origin(it, PlaybackOriginEvidence.INFERRED)) }
        val actual = item("4k", 4)
        val proof = origin(actual, PlaybackOriginEvidence.REMOTE)
        listOf(listOf(alias, actual.copy(sourceOrigin = proof)), listOf(actual.copy(sourceOrigin = proof), alias)).forEach {
            assertEquals(actual.media.id, selectContinuationItems(it).single().media.id)
        }
        // Compatibility with an older server's chosen home card, without source_origin.
        assertEquals(actual.media.id, selectContinuationItems(listOf(alias, actual)).single().media.id)
    }

    @Test fun nextUsesCompletedActivityWithoutMarkingItsTargetWatched() {
        val completed = item("4k", 4, time = 5_000L, event = "completed")
        val next = completed.copy(
            id = "next:4k", continuationType = FeedContinuationType.NEXT,
            media = completed.media.copy(id = "4:episode:next", remoteId = "next", lastPlayedAt = null),
            progress = null, sourceOrigin = origin(completed, PlaybackOriginEvidence.LOCAL),
        )
        val older = item("other", 9, title = "Another show", time = 4_000L, event = "older")
        val projection = item("hd", 8, time = 5_000L, event = "completed").copy(
            continuationType = FeedContinuationType.NEXT, progress = null,
            sourceOrigin = origin(completed, PlaybackOriginEvidence.REMOTE),
        )
        val chosen = selectContinuationItems(listOf(older, projection, next))
        assertEquals(next.media.id, chosen.first().media.id)
        assertNull(chosen.first().progress)
        assertNull(chosen.first().media.lastPlayedAt)
        assertEquals(5_000L, chosen.first().sourceOrigin!!.playedAt)
        assertEquals(listOf(next.media.id), selectContinuationItems(chosen, 1).map { it.media.id })
    }

    @Test fun retiredPreviousEpisodeDoesNotChangeAvailableNextOfferButRetiredCurrentCannotResume() {
        val source = item("4k", 4)
        val alias = item("hd", 8)
        val unavailable = origin(source, PlaybackOriginEvidence.REMOTE).copy(available = false)
        val local = source.copy(sourceOrigin = origin(source, PlaybackOriginEvidence.LOCAL))
        assertEquals(alias.media.id, selectContinuationItems(listOf(local, alias.copy(sourceOrigin = unavailable))).single().media.id)
        val next = local.copy(media = local.media.copy(id = "4:episode:next"),
            continuationType = FeedContinuationType.NEXT, progress = null, sourceOrigin = unavailable)
        val projectedNext = alias.copy(continuationType = FeedContinuationType.NEXT, progress = null, sourceOrigin = unavailable)
        assertEquals(next.media.id, selectContinuationItems(listOf(projectedNext, next)).single().media.id)
    }

    @Test fun knownConflictsAndPartialIdBridgesRemainSeparateAcrossEveryOrder() {
        val first = item("a", 1, ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val partial = item("b", 2, ids = mapOf("tmdb_id" to "4607"))
        val conflict = item("c", 3, ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
        listOf(listOf(first, partial, conflict), listOf(conflict, partial, first)).forEach {
            assertEquals(3, selectContinuationItems(it).size)
        }
        val remake = first.copy(parentSeries = first.parentSeries!!.copy(id = "remake", year = 2018))
        assertEquals(2, selectContinuationItems(listOf(first, remake)).size)
        val conflicting = first.copy(parentSeries = first.parentSeries!!.copy(id = "different", metadata = mapOf("tmdb_id" to "999")))
        assertEquals(2, selectContinuationItems(listOf(first, conflicting)).size)
    }

    @Test fun namespacesTypesAndMeaningfulTitlePunctuationDoNotCollide() {
        val first = item("first", 1, title = "A-B")
        val punctuation = item("other", 2, title = "A B")
        val account = first.copy(id = "other-account", personalizationNamespace = "account:other")
        val movie = first.copy(id = "movie", parentSeries = null,
            media = first.parentSeries!!.copy(id = "movie", type = ContentType.MOVIE))
        assertEquals(4, selectContinuationItems(listOf(first, punctuation, account, movie)).size)
    }

    private fun item(
        tag: String,
        provider: Long,
        title: String = "Bad Sisters",
        time: Long = 1_000L,
        event: String = "shared-event",
        ids: Map<String, String> = emptyMap(),
    ): FeedItem {
        val root = MediaEntry(provider.toString() + ":series:" + tag, provider, tag, ContentType.SERIES,
            name = title, year = 2022, metadata = ids)
        val media = root.copy(id = provider.toString() + ":episode:" + tag,
            type = ContentType.EPISODE, streamUrl = "https://selection.invalid/" + tag,
            durationMs = provider * 10_000L, lastPlayedAt = time)
        return FeedItem("continuation:" + tag, FeedContinuationType.CONTINUE, media,
            parentSeries = root, progress = WatchProgress(media.id, 40_000L, 100_000L, false, time, event),
            personalizationNamespace = "account:fixture")
    }

    private fun origin(item: FeedItem, evidence: PlaybackOriginEvidence) = PlaybackSourceOrigin(
        item.media.id, item.parentSeries?.id, item.media.providerId,
        item.progress!!.eventId, item.progress.playedAt, evidence = evidence,
    )
}
