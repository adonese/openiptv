package dev.mohamed.openiptv.domain

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogExactWorkContextCacheTest {
    @Test fun repeatedRowsReuseTheSameProofWithoutDecodingAgain() {
        val decodes = AtomicInteger()
        val cache = cache(decodes)
        val raw = proof().metadataJson()
        val first = requireNotNull(cache.parse(raw))
        repeat(250) { assertSame(first, cache.parse(raw)) }
        assertEquals(1, decodes.get())
    }

    @Test fun changedProofsKeepTheirOwnRevisionIdentityAndDenials() {
        val cache = cache(AtomicInteger())
        val allowed = proof(roots = setOf("1:series:a", "1:series:b"))
        val conflict = allowed.work.copy(externalIds = mapOf("tmdb" to "999"))
        val denied = allowed.copy(revision = 11, rootIds = setOf(allowed.rootId),
            witnesses = allowed.witnesses + conflict)
        val first = requireNotNull(cache.parse(allowed.metadataJson()))
        val second = requireNotNull(cache.parse(denied.metadataJson()))
        assertTrue(catalogExactWorkPairAllowed(first.rootId, 1, first, "1:series:b", 1, null))
        assertFalse(catalogExactWorkPairAllowed(second.rootId, 1, second, "1:series:b", 1, null))
        assertEquals(11L, second.revision)
        assertEquals(setOf(allowed.work, conflict), second.witnesses)
        assertEquals(allowed, first)
        // Even a correction with the same revision must not hit a root-id-only cache.
        val correction = denied.copy(work = conflict, witnesses = setOf(conflict))
        assertEquals(conflict, cache.parse(correction.metadataJson())!!.work)

        val media = MediaEntry(allowed.rootId, 1, "a", ContentType.SERIES,
            name = "Bad Sisters", year = 2022, metadata = mapOf("tmdb_id" to "124008"))
        val foreign = proof(provider = 9)
        assertNotNull(parseCatalogExactWorkContext(foreign.metadataJson()))
        assertNull(media.copy(metadata = media.metadata +
            (CATALOG_EXACT_WORK_CONTEXT to foreign.metadataJson())).catalogExactWorkContext())
        assertNotNull(parseCatalogExactWorkContext(correction.metadataJson()))
        assertNull(media.copy(metadata = media.metadata +
            (CATALOG_EXACT_WORK_CONTEXT to correction.metadataJson())).catalogExactWorkContext())
        assertEquals(allowed, cache.parse(allowed.metadataJson()))
    }

    @Test fun entryLimitEvictsLeastRecentlyUsedProofAndInvalidPayloadsDoNotOccupyIt() {
        val decodes = AtomicInteger()
        val cache = cache(decodes, maxEntries = 2)
        val a = proof(remote = "a").metadataJson()
        val b = proof(remote = "b").metadataJson()
        val c = proof(remote = "c").metadataJson()
        cache.parse(a)
        cache.parse(b)
        cache.parse(a)
        cache.parse(c)
        cache.parse(a)
        assertEquals(3, decodes.get())
        cache.parse(b)
        assertEquals(4, decodes.get())
        val invalid = JSONObject(b).put("provider_id", 9).toString()
        repeat(2) { assertNull(cache.parse(invalid)) }
        assertNotNull(cache.parse(b))
        assertEquals(6, decodes.get())
    }

    @Test fun characterBudgetEvictsProofsAndDoesNotRetainOversizedPayloads() {
        val a = proof(remote = "a").metadataJson()
        val b = proof(remote = "b").metadataJson()
        val decodes = AtomicInteger()
        val cache = cache(decodes, maxRawCharacters = a.length + b.length - 1)
        cache.parse(a)
        cache.parse(b)
        cache.parse(a)
        assertEquals(3, decodes.get())
        val oversized = " ".repeat(a.length + b.length) + a
        repeat(2) { assertEquals(proof(), cache.parse(oversized)) }
        cache.parse(a)
        assertEquals(5, decodes.get())
    }

    @Test fun concurrentDecodingDoesNotHoldTheMonitorAndPublishedProofsAreImmutable() {
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        val cache = CatalogExactWorkContextCache(decode = { raw ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            parseCatalogExactWorkContext(raw)
        })
        val executor = Executors.newFixedThreadPool(4)
        val raw = proof().metadataJson()
        try {
            val pending = List(4) { executor.submit<CatalogExactWorkContext> { requireNotNull(cache.parse(raw)) } }
            assertTrue("Independent decoding must not serialize under the cache monitor", entered.await(5, TimeUnit.SECONDS))
            release.countDown()
            val values = pending.map { it.get(5, TimeUnit.SECONDS) }
            values.forEach { assertSame(values.first(), it) }
            val shared = values.first()
            assertThrows(UnsupportedOperationException::class.java) {
                (shared.rootIds as MutableSet<String>).add("1:series:unproven")
            }
            assertThrows(UnsupportedOperationException::class.java) {
                (shared.witnesses as MutableSet<ExactMediaWorkIdentity>).clear()
            }
            assertThrows(UnsupportedOperationException::class.java) {
                (shared.work.externalIds as MutableMap<String, String>)["tmdb"] = "999"
            }
            assertEquals(proof(), cache.parse(raw))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun cache(decodes: AtomicInteger, maxEntries: Int = 64, maxRawCharacters: Int = 256 * 1024) =
        CatalogExactWorkContextCache(maxEntries, maxRawCharacters) { raw ->
            decodes.incrementAndGet()
            parseCatalogExactWorkContext(raw)
        }

    private fun proof(provider: Long = 1, remote: String = "a", roots: Set<String>? = null): CatalogExactWorkContext {
        val root = "$provider:series:$remote"
        val work = ExactMediaWorkIdentity(ContentType.SERIES, "bad sisters", 2022, mapOf("tmdb" to "124008"))
        return CatalogExactWorkContext(10, root, provider, work, roots ?: setOf(root), setOf(work))
    }
}
