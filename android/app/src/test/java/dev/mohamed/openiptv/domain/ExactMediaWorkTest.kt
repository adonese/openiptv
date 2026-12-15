package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExactMediaWorkTest {
    @Test
    fun providerAndQualityTagsAreOffersOfOneSeriesButGenreDoesNotMatch() {
        val lost = entry("one", "EN-HD - Lost (2004)")
        val alternative = entry("two", "4K-EN - Lost (2004)", provider = 9)
        val unrelated = entry("other", "The Leftovers (2014)").copy(genre = lost.genre)
        assertEquals(listOf(alternative), exactMediaWorkVersions(lost, listOf(lost, alternative, unrelated)))
    }

    @Test
    fun externalIdMatchSurvivesTranslatedTitlesButConflictsAndKnownYearsReject() {
        val original = entry("one", "Lost", ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val translated = entry("two", "Perdidos", ids = mapOf("tmdb_id" to "04607", "imdb_id" to "TT0411008"))
        val conflict = translated.copy(id = "conflict", metadata = translated.metadata + ("imdb_id" to "tt9999999"))
        val remake = translated.copy(id = "remake", year = 2026)
        assertEquals(listOf(translated), exactMediaWorkVersions(original, listOf(translated, conflict, remake)))
    }

    @Test
    fun unidentifiedTitleCannotBridgeRemakesOrConflictingExternalIds() {
        val old = entry("old", "Lost", 2004)
        val remake = entry("remake", "Lost", 2026)
        val unknown = entry("unknown", "Lost", null)
        assertTrue(exactMediaWorkVersions(unknown, listOf(old, remake)).isEmpty())
        assertFalse(exactMediaWorkVersions(old, listOf(unknown, remake)).contains(unknown))
        val a = old.copy(metadata = mapOf("tmdb_id" to "1"))
        val b = old.copy(id = "b", metadata = mapOf("tmdb_id" to "2"))
        assertTrue(exactMediaWorkVersions(old, listOf(a.copy(id = "a"), b)).isEmpty())
        assertEquals(3, groupedExactMediaCandidates(listOf(old, a.copy(id = "a"), b)).size)
    }

    @Test
    fun aStrongIdResolvesUnknownYearWithoutTransitiveBridge() {
        val known = entry("known", "Lost", 2004, mapOf("tvdb_id" to "73739"))
        val matching = entry("match", "Lost", null, mapOf("tvdb_id" to "73739"))
        val remake = entry("remake", "Lost", 2026)
        assertEquals(listOf(matching), exactMediaWorkVersions(known, listOf(matching, remake)))
        assertEquals(listOf(listOf(known, matching), listOf(remake)), groupedExactMediaCandidates(listOf(known, matching, remake)))
    }

    @Test
    fun aPartialExternalIdentityCannotBridgeAConflictingNamespaceEvenAcrossTranslations() {
        listOf(false, true).forEach { translated ->
            val first = entry("a", "Lost", ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
            val partial = entry("b", if (translated) "Perdidos" else "Lost", ids = mapOf("tmdb_id" to "4607"))
            val conflict = entry("c", if (translated) "Verloren" else "Lost",
                ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt1234567"))
            assertTrue(exactMediaWorkVersions(partial, listOf(first, conflict)).isEmpty())
            assertTrue(exactMediaWorkVersions(first, listOf(partial, conflict)).isEmpty())
            assertEquals(3, groupedExactMediaCandidates(listOf(first, partial, conflict)).size)
        }
    }

    @Test
    fun authoritativeServerPresentationWorksAtLowConfidenceAndOverridesAStaleListingYear() {
        val presentation = mapOf(
            MEDIA_PRESENTATION_CANONICAL_TITLE to "Lost",
            MEDIA_PRESENTATION_DISPLAY_TITLE to "Lost",
            MEDIA_PRESENTATION_YEAR to "2004",
            MEDIA_PRESENTATION_CONFIDENCE to "0.72",
        )
        val first = entry("one", "EN - Lost (2004) [720p]", year = 2026, ids = presentation)
        val other = entry("two", "Lost (2004) [1080p]", year = 1998, ids = presentation)
        assertEquals("lost", first.exactMediaWorkIdentity().title)
        assertEquals(2004, first.exactMediaWorkIdentity().year)
        assertEquals(listOf(other), exactMediaWorkVersions(first, listOf(other)))
    }

    @Test
    fun placeholderIdsCannotCreateGroupsAndEpisodesNeedTheirOwnIdentity() {
        val series = entry("series", "Lost", ids = mapOf("tmdb_id" to "0", "imdb_id" to "N/A"))
        assertTrue(series.exactMediaWorkIdentity().externalIds.isEmpty())
        val episode = series.copy(id = "episode", type = ContentType.EPISODE, name = "Episode 1")
        val other = episode.copy(id = "other")
        assertEquals(listOf(listOf(episode), listOf(other)), groupedExactMediaCandidates(listOf(episode, other)))
    }

    @Test
    fun temporalSourceSnapshotsAllowEnrichmentButRejectKnownContradictions() {
        val weak = entry("one", "Lost", year = null).exactMediaWorkIdentity()
        val known = entry("one", "Lost", ids = mapOf("tmdb_id" to "4607")).exactMediaWorkIdentity()
        assertTrue(compatibleExactMediaWorkSnapshot(weak, known))
        val translated = entry("one", "Perdidos", ids = mapOf("tmdb_id" to "4607")).exactMediaWorkIdentity()
        assertTrue(compatibleExactMediaWorkSnapshot(known, translated))
        assertFalse(compatibleExactMediaWorkSnapshot(known, known.copy(year = 2018)))
        assertFalse(compatibleExactMediaWorkSnapshot(known, known.copy(externalIds = mapOf("tmdb" to "70523"))))
        assertFalse(compatibleExactMediaWorkSnapshot(weak, weak.copy(title = "dark")))
    }

    @Test
    fun translatedPartialPeerCannotHideAConflictInItsOtherExternalNamespace() {
        val first = entry("a", "Lost", ids = mapOf("tmdb_id" to "4607", "imdb_id" to "tt0411008"))
        val partial = entry("b", "مفقود", ids = mapOf("tmdb_id" to "4607", "tvdb_id" to "73739"))
        val conflict = entry("c", "Perdus", ids = mapOf("tvdb_id" to "73739", "imdb_id" to "tt1234567"))
        val identities = listOf(first, partial, conflict).map { it.exactMediaWorkIdentity() }
        assertFalse("Peer namespaces expose the conflicting IMDb without a global scan",
            sameExactMediaWork(identities[0], identities[1], identities))
        assertTrue(exactMediaWorkVersions(first, listOf(partial, conflict)).isEmpty())
        assertTrue(exactMediaWorkVersions(partial, listOf(first, conflict)).isEmpty())
        assertEquals(3, groupedExactMediaCandidates(listOf(first, partial, conflict)).size)
    }

    private fun entry(
        id: String,
        name: String,
        year: Int? = 2004,
        ids: Map<String, String> = emptyMap(),
        provider: Long = 7,
    ) = MediaEntry(id, provider, id, ContentType.SERIES, name = name, year = year, metadata = ids, genre = "Drama")
}
