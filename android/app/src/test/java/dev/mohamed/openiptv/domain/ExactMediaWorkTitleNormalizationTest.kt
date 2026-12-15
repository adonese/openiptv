package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExactMediaWorkTitleNormalizationTest {
    @Test
    fun directProviderBracketQualitiesExposeTheSameShowAndYear() {
        val source = entry("720", "EN - Lost (2004) [720p]")
        val alternative = entry("1080", "Lost (2004) [1080p]")
        val remake = entry("remake", "Lost (2018) [1080p]")

        assertEquals(listOf(alternative), exactMediaWorkVersions(source, listOf(source, alternative, remake)))
        assertEquals(2, groupedExactMediaCandidates(listOf(source, alternative, remake)).size)
        assertEquals("lost", source.exactMediaWorkIdentity().title)
        assertEquals(2004, source.exactMediaWorkIdentity().year)
        assertEquals("EN - Lost (2004) [720p]", source.name)
        assertEquals("Lost (2004) [720p]", source.mediaPresentation().displayTitle)
    }

    @Test
    fun onlyControlledTrailingQualityTokensAreRemoved() {
        listOf("8K", "4K", "UHD", "FHD", "HD", "HDR", "HDR10", "DV", "SD", "720p", "1080", "1080p", "2160p")
            .forEach { quality ->
                val candidate = entry(quality, "Lost (2004) [$quality]")
                assertEquals(quality, "lost", candidate.exactMediaWorkIdentity().title)
                assertEquals(quality, 2004, candidate.exactMediaWorkIdentity().year)
            }
        val repeated = entry("repeated", "Lost [2004] [1080p] (HDR)")
        assertEquals("lost", repeated.exactMediaWorkIdentity().title)
        assertEquals(2004, repeated.exactMediaWorkIdentity().year)
    }

    @Test
    fun unknownEditionWordsAndInTitleBracketsRemainPartOfIdentity() {
        val show = entry("show", "Lost", year = 2004)
        val titles = listOf(
            "Lost (2004) [Extended]", "Lost (2004) (Director's Cut)",
            "Lost (2004) [HD remastered]", "Lost (2004) [H264]",
            "Lost [720p] Adventures", "Lost (2004) [1080p)",
        )
        titles.forEachIndexed { index, title ->
            val candidate = entry("unknown-$index", title)
            assertTrue(title, exactMediaWorkVersions(show, listOf(candidate)).isEmpty())
        }
    }

    @Test
    fun explicitListingAndServerYearsRemainAuthoritative() {
        val direct = entry("direct", "Lost (2004) [720p]", year = 2018)
        assertEquals("lost", direct.exactMediaWorkIdentity().title)
        assertEquals(2018, direct.exactMediaWorkIdentity().year)
        val serverYear = direct.copy(metadata = mapOf(MEDIA_PRESENTATION_YEAR to "2020"))
        assertEquals(2020, serverYear.exactMediaWorkIdentity().year)
    }

    @Test
    fun authoritativeServerTitlesAndYearAreUsedAsSupplied() {
        val server = entry("server", "EN - Lost (2018) [720p]", year = 2018,
            metadata = mapOf(MEDIA_PRESENTATION_CANONICAL_TITLE to "Lost", MEDIA_PRESENTATION_YEAR to "2004"))
        val resolved = server.mediaPresentation()
        assertSame(resolved, server.exactWorkIdentityPresentation(resolved))
        assertEquals("lost", server.exactMediaWorkIdentity().title)
        assertEquals(2004, server.exactMediaWorkIdentity().year)
        val bracketed = server.copy(metadata = mapOf(
            "presentation.canonical_title" to "Official title [HD]",
            "presentation.year" to "2004",
        ))
        val bracketedResolved = bracketed.mediaPresentation()
        assertSame(bracketedResolved, bracketed.exactWorkIdentityPresentation(bracketedResolved))
        assertEquals("official title [hd]", bracketed.exactMediaWorkIdentity().title)
    }

    @Test
    fun removingDecorationsCannotEraseTheOnlyTitleOrInventAYear() {
        val allQuality = entry("quality", "[HD]")
        val resolved = allQuality.mediaPresentation()
        assertSame(resolved, allQuality.exactWorkIdentityPresentation(resolved))
        assertEquals("[hd]", allQuality.exactMediaWorkIdentity().title)
        val oldNumber = entry("number", "Lost (1234) [720p]")
        assertEquals("lost (1234)", oldNumber.exactMediaWorkIdentity().title)
        assertEquals(null, oldNumber.exactMediaWorkIdentity().year)
        val yearOnly = entry("year", "(2004) [720p]")
        assertEquals("(2004)", yearOnly.exactMediaWorkIdentity().title)
    }

    private fun entry(
        id: String,
        name: String,
        year: Int? = null,
        metadata: Map<String, String> = emptyMap(),
    ) = MediaEntry(id, 7L, id, ContentType.SERIES, name = name, year = year, metadata = metadata)
}
