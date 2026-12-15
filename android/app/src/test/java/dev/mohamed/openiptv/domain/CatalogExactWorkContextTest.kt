package dev.mohamed.openiptv.domain

import org.junit.Assert.*
import org.junit.Test

class CatalogExactWorkContextTest {
    @Test fun unseenServerConflictRejectsAnOutsidePartialBridgeWithoutMaterializingTheWitness() {
        val a = root(1, "strong", mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
        val b = root(2, "partial", mapOf("tmdb_id" to "124008"))
        val conflict = a.copy(name = "Malas hermanas", metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001"))
        val bound = a.withContext(10, setOf(a.id), setOf(a.exactMediaWorkIdentity(), conflict.exactMediaWorkIdentity()))
        assertEquals(2, groupedExactMediaCandidates(listOf(bound, b)).size)
        assertTrue(exactMediaWorkVersions(bound, listOf(b)).isEmpty())
        assertEquals(listOf(a.id, b.id), groupedExactMediaCandidates(listOf(bound, b)).flatten().map { it.id })
    }

    @Test fun conflictFreeServerContextDoesNotForbidACompatibleDifferentLocalProvider() {
        val a = root(1, "strong", mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
        val b = root(2, "partial", mapOf("tmdb_id" to "124008"))
        val bound = a.withContext(10, setOf(a.id), setOf(a.exactMediaWorkIdentity()))
        assertEquals(1, groupedExactMediaCandidates(listOf(bound, b)).size)
        assertEquals(listOf(b.id), exactMediaWorkVersions(bound, listOf(b)).map { it.id })
    }

    @Test fun newerNullProofDuplicatesKeepRootAuthorityThroughRepeatedContinuationSelection() {
        val a = root(1, "a", mapOf("tmdb_id" to "124008"))
        val b = root(2, "b", mapOf("tmdb_id" to "124008"))
        fun item(root: MediaEntry, time: Long, authority: Set<String>?) = FeedItem(
            id = root.id + ":" + time, continuationType = FeedContinuationType.CONTINUE,
            media = root, progress = WatchProgress(root.id, 40_000, 100_000, false, time, "e-" + time),
            exactWorkRootIds = authority,
        )
        val selected = selectContinuationItems(listOf(item(a, 1, setOf(a.id)), item(b, 1, setOf(b.id)),
            item(a, 2, null), item(b, 3, null)))
        assertEquals(2, selected.size)
        assertEquals(listOf(3L, 2L), selected.map { it.progress!!.playedAt })
        assertEquals(selected, selectContinuationItems(selected))
        assertEquals(setOf(a.id, b.id), selected.map { it.media.id }.toSet())
    }

    @Test fun newerEpochOnlyIsNotAMatcherChangeButChangedWitnessesAre() {
        val a = root(1, "a", mapOf("tmdb_id" to "124008"))
        val first = a.withContext(10, setOf(a.id), setOf(a.exactMediaWorkIdentity()))
        assertEquals(first.exactMediaWorkMatchContext(),
            a.withContext(11, setOf(a.id), setOf(a.exactMediaWorkIdentity())).exactMediaWorkMatchContext())
        val conflict = a.copy(year = 2018).exactMediaWorkIdentity()
        assertNotEquals(first.exactMediaWorkMatchContext(),
            a.withContext(11, setOf(a.id), setOf(a.exactMediaWorkIdentity(), conflict)).exactMediaWorkMatchContext())
    }

    @Test fun aNewCompleteMatchingContextSupersedesTheOlderPeersConflictButUnrelatedEpochCannot() {
        val a = root(1, "a", mapOf("tmdb_id" to "124008", "imdb_id" to "tt15469618"))
        val b = root(1, "b", mapOf("tmdb_id" to "124008"))
        val conflict = a.copy(name = "Malas hermanas", metadata = mapOf("tmdb_id" to "124008", "imdb_id" to "tt0000001"))
        val old = b.withContext(10, setOf(b.id), setOf(a.exactMediaWorkIdentity(),
            b.exactMediaWorkIdentity(), conflict.exactMediaWorkIdentity()))
        val current = a.withContext(20, setOf(a.id, b.id), setOf(a.exactMediaWorkIdentity(), b.exactMediaWorkIdentity()))
        assertEquals(1, groupedExactMediaCandidates(listOf(current, old)).size)
        val unrelated = root(1, "unrelated", mapOf("tmdb_id" to "99999")).copy(name = "Different work")
        val newerUnrelated = unrelated.withContext(30, setOf(unrelated.id), setOf(unrelated.exactMediaWorkIdentity()))
        assertEquals(3, groupedExactMediaCandidates(listOf(a, old, newerUnrelated)).size)
    }

    @Test fun foreignRootBindingCannotSupplyDenialOrOverrideKnownIdentity() {
        val a = root(1, "a", mapOf("tmdb_id" to "124008"))
        val foreign = a.copy(id = "9:series:a", providerId = 9)
        val poisoned = a.copy(metadata = a.metadata + (CATALOG_EXACT_WORK_CONTEXT to
            CatalogExactWorkContext(10, foreign.id, foreign.providerId, a.exactMediaWorkIdentity(),
                setOf(foreign.id), setOf(a.exactMediaWorkIdentity())).metadataJson()))
        assertNull(poisoned.catalogExactWorkContext())
        val correction = a.copy(metadata = a.metadata + ("tmdb_id" to "999999"))
        assertNull(correction.copy(metadata = correction.metadata + (CATALOG_EXACT_WORK_CONTEXT to
            a.withContext(10, setOf(a.id), setOf(a.exactMediaWorkIdentity())).metadata.getValue(CATALOG_EXACT_WORK_CONTEXT)))
            .catalogExactWorkContext())
    }

    private fun root(provider: Long, remote: String, ids: Map<String, String>) = MediaEntry(
        id = stableMediaId(provider, ContentType.SERIES, remote), providerId = provider, remoteId = remote,
        type = ContentType.SERIES, categoryRemoteId = "", name = "Bad Sisters", streamUrl = "",
        year = 2022, metadata = ids,
    )

    private fun MediaEntry.withContext(revision: Long, roots: Set<String>, witnesses: Set<ExactMediaWorkIdentity>) = copy(
        metadata = metadata + (CATALOG_EXACT_WORK_CONTEXT to CatalogExactWorkContext(revision, id, providerId,
            exactMediaWorkIdentity(), roots, witnesses).metadataJson()),
    )
}
