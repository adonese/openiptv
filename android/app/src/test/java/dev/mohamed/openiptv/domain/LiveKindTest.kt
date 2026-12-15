package dev.mohamed.openiptv.domain

import org.junit.Assert.*
import org.junit.Test

class LiveKindTest {
    private fun live(name: String, kind: String? = null) = MediaEntry(name, 1L, name, ContentType.LIVE, name = name,
        metadata = kind?.let { mapOf(METADATA_LIVE_KIND to it) }.orEmpty())

    @Test fun theCatalogLabelWinsOverTheName() {
        assertEquals(LiveKind.LINEAR, live("UK: 24/7 NEWS", "linear").liveKind())
        assertEquals(LiveKind.UNKNOWN, live("RX: RELAX MOROCCO", "unknown").liveKind())
        assertEquals(LiveKind.EVENT, live("4K: TNT SPORTS (EVENT)", " EVENT ").liveKind())
    }

    @Test fun anUnlabelledChannelFallsBackToWhatItsNameSays() {
        assertEquals(LiveKind.LOOP, live("24/7: 30 ROCK").liveKind())
        assertEquals(LiveKind.LOOP, live("UK: 24/7 NETFLIX ACTION 1 4K").liveKind())
        assertEquals(LiveKind.LOOP, live("24/7: 30 ROCK", "a-kind-from-a-newer-catalog").liveKind())
        assertEquals(LiveKind.AMBIENT, live("RX: RELAX MOROCCO ᵁᴴᴰ 3840P").liveKind())
        assertNull("[NOT 24/7] marks a part-time channel", live("IT: TVL HD [NOT 24/7]").liveKind())
        assertNull(live("UK: BBC ONE LONDON 4K ◉").liveKind())
        assertNull(live("SPORT 24/72").liveKind())
        assertNull(MediaEntry("m", 1L, "m", ContentType.MOVIE, name = "24/7: Film").liveKind())
    }
}
