package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesDetailsCacheTest {
    private val details = SeriesDetails(MediaEntry("show", 1L, "show", ContentType.SERIES, name = "Show"), emptyMap())

    @Test
    fun completeSnapshotsRemainUsableRegardlessOfTheirAgeOrClockChanges() {
        assertFalse(CachedSeriesDetails(details, null).complete)
        assertTrue(CachedSeriesDetails(details, 1L).complete)
        assertTrue(CachedSeriesDetails(details, Long.MAX_VALUE).complete)
    }
}
