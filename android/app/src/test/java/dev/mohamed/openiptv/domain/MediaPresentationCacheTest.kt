package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPresentationCacheTest {
    @Test
    fun differentIdentityAndPlaybackStateReuseTheSamePresentation() {
        val calls = mutableListOf<List<String>>()
        val cache = cache(calls)
        val entry = media("one", "AR - Title (2025)")
        val first = cache.presentations(listOf(entry)).single()
        calls.clear()
        val refreshed = entry.copy(id = "another", providerId = 99, remoteId = "changed",
            type = ContentType.LIVE, favorite = true, userHidden = true, resumePositionMs = 30_000,
            durationMs = 100_000, genre = "Updated", rating = 9.0)

        val second = cache.presentations(listOf(refreshed)).single()

        assertSame(first, second)
        assertTrue(calls.isEmpty())
        assertEquals(refreshed.mediaPresentation(), second)
    }

    @Test
    fun nameYearAndMetadataChangesInvalidateIndependently() {
        val cache = MediaPresentationCache()
        val initial = media("one", "AR - Original (2025)")
        val a = cache.presentations(listOf(initial)).single()
        val renamed = initial.copy(name = "VIP: Updated HD")
        val b = cache.presentations(listOf(renamed)).single()
        val changedYear = renamed.copy(year = 2022)
        val c = cache.presentations(listOf(changedYear)).single()
        val changedMetadata = changedYear.copy(metadata = mapOf(
            "presentation:display_title" to "Backend (2021)", "subtitle:selectable" to "VERIFIED"))
        val d = cache.presentations(listOf(changedMetadata)).single()

        assertNotSame(a, b)
        assertNotSame(b, c)
        assertNotSame(c, d)
        assertEquals("Updated", b.displayTitle)
        assertEquals(2022, c.year)
        assertEquals("Backend", d.displayTitle)
        assertEquals(changedMetadata.mediaPresentation(), d)
    }

    @Test
    fun mutableMetadataCannotCorruptStoredKeysOrReturnStaleValues() {
        val cache = MediaPresentationCache()
        val metadata = mutableMapOf("presentation:display_title" to "First",
            "presentation:year" to "2020")
        val entry = media("one", "Raw").copy(metadata = metadata)
        val first = cache.presentations(listOf(entry)).single()
        metadata["presentation:display_title"] = "Second"
        metadata["presentation:year"] = "2021"
        val second = cache.presentations(listOf(entry)).single()
        metadata["presentation:display_title"] = "First"
        metadata["presentation:year"] = "2020"
        val restored = cache.presentations(listOf(entry)).single()

        assertEquals("First", first.displayTitle)
        assertEquals("Second", second.displayTitle)
        assertEquals(2021, second.year)
        assertSame(first, restored)
    }

    @Test
    fun oversizedBatchesKeepOrderAndDuplicatesEvenWhenLruEvictsEarlierRows() {
        val calls = mutableListOf<List<String>>()
        val cache = cache(calls, capacity = 2)
        val originals = List(11) { media("$it", "AR - Title $it (2025)") }
        val batch = originals + originals.reversed() + originals.take(3)
        val expected = batch.map { it.mediaPresentation() }

        val first = cache.presentations(batch)
        val refreshed = cache.presentations(batch)

        assertEquals(expected, first)
        assertEquals(expected, refreshed)
        assertSame(first.first(), first[21])
        assertTrue(calls.all { it.distinct() == it })
    }

    @Test
    fun leastRecentlyUsedEntryIsEvictedAndClearForcesRecomputation() {
        val calls = mutableListOf<List<String>>()
        val cache = cache(calls, capacity = 2)
        val a = media("a", "A")
        val b = media("b", "B")
        val c = media("c", "C")
        val firstA = cache.presentations(listOf(a, b)).first()
        assertSame(firstA, cache.presentations(listOf(a)).single())
        cache.presentations(listOf(c))
        calls.clear()
        assertSame(firstA, cache.presentations(listOf(a)).single())
        assertTrue(calls.isEmpty())
        cache.presentations(listOf(b))
        assertTrue(calls.flatten().contains("B"))
        cache.clear()
        calls.clear()
        cache.presentations(listOf(a))
        assertEquals(listOf("A"), calls.flatten())
    }

    @Test
    fun structuredAliasesAndSecondPassCleanupPreserveTheCompleteOracleOutput() {
        val entries = listOf(
            media("nested", "EN - HD - Title (2024) (2025)"),
            media("raw-backend", "AR - Title (2025)").copy(metadata = mapOf(
                "presentation:display_title" to "AR - Title (2025)", "display_title" to "Ignored alias",
                "presentation.canonical_title" to "US: Canonical (2024)")),
            media("alias", "Raw").copy(metadata = mapOf(
                "presentation:display_title" to " ", "presentation.display_title" to "EN - Alias",
                "canonical_title" to "AR - Canonical (2023)", "presentation:country" to "UAE",
                "presentation:subtitle_hint:burned_in" to "VERIFIED",
                "presentation:subtitle_hint:languages" to "en-US,FR")),
            media("empty", " ").copy(metadata = mapOf("display_title" to "\t")),
        )
        val calls = mutableListOf<List<String>>()
        val cache = cache(calls)
        assertEquals(entries.map { it.mediaPresentation() }, cache.presentations(entries))
        assertTrue("Raw and resolved titles must be batched, not one call per entry", calls.size <= 2)
        assertEquals(emptyList<MediaPresentation>(), cache.presentations(emptyList()))
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsIncompleteParserBatchInsteadOfMisaligningRows() {
        MediaPresentationCache(parseBatch = { emptyList() }).presentations(listOf(media("one", "Title")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsZeroCapacity() {
        MediaPresentationCache(maxEntries = 0)
    }

    private fun cache(calls: MutableList<List<String>>, capacity: Int = 6_000) =
        MediaPresentationCache(maxEntries = capacity, parseBatch = { names ->
            calls.add(names.toList())
            names.map(::parseProviderTitle)
        })

    private fun media(id: String, title: String) = MediaEntry(
        id = id, providerId = 1, remoteId = id, type = ContentType.SERIES, name = title)
}
