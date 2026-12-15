package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CatalogBundleTest {
    @Test
    fun playableMediaGuardKeepsNonEmptyCatalogs() {
        val media = MediaEntry(
            id = "1:live:news",
            providerId = 1L,
            remoteId = "news",
            type = ContentType.LIVE,
            name = "News",
        )
        val catalog = CatalogBundle(categories = emptyList(), media = listOf(media))

        assertSame(catalog, catalog.requirePlayableMedia("Jellyfin"))
    }

    @Test
    fun playableMediaGuardFailsEmptyCatalogsBeforeReplacement() {
        val error = runCatching {
            CatalogBundle(categories = emptyList(), media = emptyList()).requirePlayableMedia("Jellyfin")
        }.exceptionOrNull()

        require(error is IllegalArgumentException)
        assertEquals("Jellyfin returned no playable channels, movies, or series", error.message)
    }
}
