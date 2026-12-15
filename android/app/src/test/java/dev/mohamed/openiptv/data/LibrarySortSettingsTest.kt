package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.SortMode
import org.junit.Assert.assertEquals
import org.junit.Test

class LibrarySortSettingsTest {
    @Test fun eachLibraryOpensWithTheSortLastChosenThere() {
        val settings = AppSettings(librarySorts = mapOf(ContentType.MOVIE to SortMode.RATING))
        assertEquals(SortMode.RATING, settings.librarySort(ContentType.MOVIE))
        assertEquals(SortMode.PROVIDER_ORDER, settings.librarySort(ContentType.LIVE))
        assertEquals(SortMode.NAME_ASC, settings.copy(defaultSort = SortMode.NAME_ASC).librarySort(ContentType.SERIES))
    }

    @Test fun savedSortsRoundTripAndUnknownNamesAreDropped() {
        val sorts = mapOf(ContentType.MOVIE to SortMode.NEWEST, ContentType.SERIES to SortMode.NAME_DESC)
        assertEquals(sorts, decodeLibrarySorts(encodeLibrarySorts(sorts)))
        assertEquals(
            mapOf(ContentType.LIVE to SortMode.NAME_ASC),
            decodeLibrarySorts(setOf("LIVE=NAME_ASC", "PODCAST=NAME_ASC", "MOVIE=SHUFFLE", "garbage")),
        )
    }
}
