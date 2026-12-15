package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.LIVE_OFF_AIR_TTL_MS
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.isLiveOffAir
import dev.mohamed.openiptv.domain.isLiveOffAirRedirect
import dev.mohamed.openiptv.domain.liveOffAirAt
import dev.mohamed.openiptv.domain.withLiveOffAirAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveOffAirTest {
    private val channel = "http://provider.example/live/user/pass/1697287.ts"
    private val placeholder = "http://192.0.2.5/video/black.ts"
    private val entry = MediaEntry("1:live:1697287", 1, "1697287", ContentType.LIVE, name = "4K: BEIN 4K UHD (EVENT ONLY)")

    @Test
    fun aRedirectToTheProvidersFixedClipIsOffAir() {
        assertTrue(isLiveOffAirRedirect(channel, placeholder))
        assertTrue(isLiveOffAirOpen(channel, channel, 0L, 48_000_000L, placeholder))
    }

    @Test
    fun realLiveRedirectsAndUnboundedStreamsAreNotOffAir() {
        // The provider's live edge keeps the stream's /live/ path or its id.
        assertFalse(isLiveOffAirRedirect(channel, "http://edge.example/live/user/pass/1697287.ts?token=abc"))
        assertFalse(isLiveOffAirRedirect(channel, "http://edge.example/play/abc?stream=1697287"))
        assertFalse(isLiveOffAirRedirect(channel, channel))
        assertFalse(isLiveOffAirRedirect(channel, null))
        // A tokenised edge without the id is only the placeholder when it is a finite file.
        assertFalse(isLiveOffAirOpen(channel, channel, 0L, C.LENGTH_UNSET.toLong(), "http://cdn.example/s/9f8e.ts"))
        // HLS playlists are always finite files, so the rule does not apply to them.
        assertFalse(isLiveOffAirRedirect("http://provider.example/live/u/p/7.m3u8", "http://cdn.example/x/index.m3u8"))
    }

    @Test
    fun onlyTheChannelsFirstOpenIsJudged() {
        assertFalse(isLiveOffAirOpen(channel, placeholder, 0L, 1_000L, placeholder))
        assertFalse(isLiveOffAirOpen(channel, channel, 188L, 1_000L, placeholder))
        assertTrue(isLiveChannelOpen(channel, channel, 0L))
    }

    @Test
    fun theNewestObservationWinsOverTheCatalogMark() {
        val marks = LiveOffAirMarks()
        assertSame(entry, marks.overlay(entry))
        marks.record(entry.id, offAir = true, at = 1_000L)
        assertEquals(1_000L, marks.overlay(entry).liveOffAirAt())
        // The catalog saw it off air after this device did: keep the catalog's time.
        val catalog = entry.withLiveOffAirAt(5_000L)
        assertSame(catalog, marks.overlay(catalog))
        // This device then reached a real stream: the mark clears.
        marks.record(entry.id, offAir = false, at = 6_000L)
        assertNull(marks.overlay(catalog).liveOffAirAt())
        // A late, older report cannot undo a newer one.
        marks.record(entry.id, offAir = true, at = 2_000L)
        assertNull(marks.overlay(catalog).liveOffAirAt())
        // Movies are never marked.
        val movie = entry.copy(id = "movie", type = ContentType.MOVIE)
        marks.record(movie.id, offAir = true, at = 7_000L)
        assertSame(movie, marks.overlay(movie))
    }

    @Test
    fun aMarkDescribesAboutOneProgrammeSlot() {
        val now = 100_000_000L
        val marked = entry.withLiveOffAirAt(now - 60_000L)
        assertTrue(marked.isLiveOffAir(now))
        assertFalse(marked.isLiveOffAir(now - 60_000L + LIVE_OFF_AIR_TTL_MS))
        assertFalse(entry.isLiveOffAir(now))
        assertSame(marked, marked.withLiveOffAirAt(now - 60_000L))
        assertSame(entry, entry.withLiveOffAirAt(null))
    }

    @Test
    fun theFailureCarriesItsOwnPlaybackErrorCode() {
        assertEquals(LIVE_OFF_AIR_ERROR_CODE, LiveOffAirException().reason)
        assertTrue(LIVE_OFF_AIR_ERROR_CODE >= androidx.media3.common.PlaybackException.CUSTOM_ERROR_CODE_BASE)
    }

    @Test
    fun previewsSkipAChannelWithNothingOn() {
        val marked = entry.withLiveOffAirAt(System.currentTimeMillis())
        assertEquals(PreviewEligibility.Blocked(entry.id, PreviewBlockReason.OFF_AIR), discoveryPreviewEligibility(marked))
        assertTrue(discoveryPreviewEligibility(entry) is PreviewEligibility.Eligible)
    }

    @Test
    fun theRedirectCacheNeverRemembersThePlaceholder() {
        val cache = StreamRedirectCache()
        val key = StreamRedirectKey(channel)
        cache.remember(key, placeholder)
        assertNull(cache.target(key))
        cache.remember(key, "http://edge.example/live/user/pass/1697287.ts?token=abc")
        assertEquals("http://edge.example/live/user/pass/1697287.ts?token=abc", cache.target(key))
    }
}
