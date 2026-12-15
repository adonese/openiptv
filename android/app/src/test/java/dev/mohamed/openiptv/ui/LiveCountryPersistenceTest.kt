package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.decodeLiveCategoryPrefixes
import dev.mohamed.openiptv.data.encodeLiveCategoryPrefixes
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCountryPersistenceTest {
    // A signed-in catalog (5) whose canonical catalog is an older profile of the same server (3).
    private val aliases = mapOf(5L to 3L, 3L to 3L)

    @Test
    fun theCountryIsRestoredAfterARestartThatKnowsNoAliasesYet() {
        val chosen = AppSettings().withLiveCategoryPrefix(browsingProviderId = 5L, selection = LibraryCategoryPrefix(3L, "UK"))

        // Before every provider's credentials are read, a restart knows no aliases.
        assertEquals(LibraryCategoryPrefix(5L, "UK"), chosen.savedLiveCategoryPrefix(5L, emptyMap()))
        assertEquals(LibraryCategoryPrefix(3L, "UK"), chosen.savedLiveCategoryPrefix(5L, aliases))
        assertEquals(LibraryCategoryPrefix(3L, "UK"), chosen.savedLiveCategoryPrefix(null, emptyMap()))
        // Another provider keeps its own choice.
        assertNull(chosen.savedLiveCategoryPrefix(9L, aliases))
        val second = chosen.withLiveCategoryPrefix(browsingProviderId = 9L, selection = LibraryCategoryPrefix(9L, "AR"))
        assertEquals("AR", second.savedLiveCategoryPrefix(9L, aliases)?.value)
        assertEquals("UK", second.savedLiveCategoryPrefix(5L, aliases)?.value)
    }

    @Test
    fun allCountriesChosenByTheViewerIsRemembered() {
        val chosen = AppSettings().withLiveCategoryPrefix(5L, LibraryCategoryPrefix(3L, "UK"))
        val cleared = chosen.withLiveCategoryPrefix(5L, null, previous = LibraryCategoryPrefix(3L, "UK"))

        assertNull(cleared.savedLiveCategoryPrefix(5L, aliases))
        assertNull(cleared.savedLiveCategoryPrefix(null, aliases))
    }

    @Test
    fun anOlderInstallationKeepsItsSingleSavedChoice() {
        val legacy = AppSettings(liveCategoryPrefix = "UK", liveCategoryPrefixProviderId = 3L)

        assertEquals(LibraryCategoryPrefix(3L, "UK"), legacy.savedLiveCategoryPrefix(5L, aliases))
        assertEquals(LibraryCategoryPrefix(3L, "UK"), legacy.savedLiveCategoryPrefix(3L, emptyMap()))
        assertNull(legacy.savedLiveCategoryPrefix(9L, aliases))
    }

    @Test
    fun aRestoredChoiceMatchesTheProvidersCategoriesEitherWay() {
        val uk = Category(providerId = 5L, remoteId = "uk-general", name = "UK| GENERAL", type = ContentType.LIVE, prefix = "UK")

        assertTrue(uk.matchesCategoryPrefix(LibraryCategoryPrefix(5L, "UK"), aliases))
        assertTrue(uk.matchesCategoryPrefix(LibraryCategoryPrefix(3L, "UK"), aliases))
        assertTrue(uk.matchesCategoryPrefix(LibraryCategoryPrefix(5L, "UK"), emptyMap()))
    }

    @Test
    fun choicesSurviveTheirStoredForm() {
        val prefixes = mapOf(3L to "UK", 5L to "UK", 9L to "AR | VIP", 11L to "")

        assertEquals(prefixes - 11L, decodeLiveCategoryPrefixes(encodeLiveCategoryPrefixes(prefixes)))
        assertTrue(decodeLiveCategoryPrefixes(setOf("x\tUK", "7", "8\t")).isEmpty())
    }
}
