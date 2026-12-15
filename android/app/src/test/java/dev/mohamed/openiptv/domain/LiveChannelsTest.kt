package dev.mohamed.openiptv.domain

import org.junit.Assert.*
import org.junit.Test

class LiveChannelsTest {
    private fun channel(name: String, provider: Long = 1L) =
        MediaEntry(name, provider, name, ContentType.LIVE, name = name)

    private fun previewed(entry: MediaEntry, height: Int) = entry.copy(
        observedVideoWidth = height * 16 / 9,
        observedVideoHeight = height,
        videoTrackObservedAt = System.currentTimeMillis(),
        videoTrackVerificationScope = MEDIA3_PREVIEW_SOURCE,
    )

    @Test fun aPreviewMeasurementDoesNotSwapTheCardOnScreen() {
        val fhd = channel("AR: MBC 1 FHD")
        val hd = channel("AR: MBC 1 HD")
        assertEquals(fhd, LiveChannels.collapse(listOf(fhd, hd)) { "AR" }.single().best)
        // The preview finds the "FHD" copy is really 576p. Ranked afresh, the HD label would now
        // lead and replace the focused card, which moved focus and restarted the preview.
        val measured = previewed(fhd, 576)
        assertEquals(hd, LiveChannels.collapse(listOf(measured, hd)) { "AR" }.single().best)
        val kept = LiveChannels.collapse(listOf(measured, hd), onScreen = setOf(fhd.id)) { "AR" }.single()
        assertEquals(measured, kept.best)
        assertEquals(listOf(measured, hd), kept.versions)
    }

    @Test fun aBetterCopyArrivingLaterKeepsTheShownCardButTheViewersChoiceStillLeads() {
        val hd = channel("AR: MBC 1 HD")
        val uhd = channel("AR: MBC 1 4K")
        // A category fill or the next page brings a better-labelled copy of a channel on screen.
        assertEquals(hd, LiveChannels.collapse(listOf(hd, uhd), onScreen = setOf(hd.id)) { "AR" }.single().best)
        val favorite = uhd.copy(favorite = true)
        assertEquals(favorite, LiveChannels.collapse(listOf(hd, favorite), onScreen = setOf(hd.id)) { "AR" }.single().best)
        val watched = uhd.copy(lastPlayedAt = 1_000L)
        assertEquals(watched, LiveChannels.collapse(listOf(hd, watched), onScreen = setOf(hd.id)) { "AR" }.single().best)
    }

    @Test fun copiesOfOneChannelCollapseToTheBestLabelAndKeepEveryVersion() {
        val sd = channel("8K: beIN SP⚽RTS 1 SD")
        val lq = channel("8K: beIN SP⚽RTS 1 LQ")
        val hd = channel("F: beIN SP⚽RTS 1 ᴴᴰ")
        val raw = channel("8K: beIN SP⚽RTS 1 ᴿᴬᵂ")
        val two = channel("8K: beIN SP⚽RTS 2 ᴴᴰ ◉")
        val groups = LiveChannels.collapse(listOf(sd, lq, two, hd, raw)) { "AR" }
        assertEquals(listOf(raw, two), groups.map { it.best })
        assertEquals(setOf(sd, lq, hd, raw), groups.first().versions.toSet())
    }

    @Test fun frameRateLabelsAndPluralNamesDoNotSplitOneChannel() {
        val hd = channel("UK: TNT SPORTS 1 ᴴᴰ ◉")
        val raw = channel("VIP: TNT SPORTS 1 ᴿᴬᵂ ⁵⁰ FPS")
        assertEquals(1, LiveChannels.collapse(listOf(hd, raw)) { "UK" }.size)
        val events = channel("UK: SKY SPORTS MAIN EVENTS ᴴᴰ ◉")
        val event = channel("NOW: SKY SPORTS MAIN EVENT ᵁᴴᴰ ³⁸⁴⁰ᴾ")
        assertEquals(1, LiveChannels.collapse(listOf(events, event)) { "UK" }.size)
        assertEquals(2, LiveChannels.collapse(listOf(channel("UK: SKY SPORTS 1"), channel("UK: SKY SPORTS 2"))) { "UK" }.size)
    }

    @Test fun collectionsAndTimeShiftsStayApart() {
        val ar = channel("AR: MBC 1 4K ◉")
        val shifted = channel("AR: MBC 1 HD +6H")
        val usa = channel("AR: MBC 1 USA 4K")
        assertEquals(3, LiveChannels.collapse(listOf(ar, shifted, usa)) { "AR" }.size)
        val uk = channel("UK: BEIN SPORTS 1 HD")
        val au = channel("AU: BEIN SPORTS 1 HD")
        assertEquals(2, LiveChannels.collapse(listOf(uk, au)) { if (it == uk) "UK" else "AU" }.size)
    }

    @Test fun theViewersFavoriteCopyLeads() {
        val uhd = channel("AR: Al Jazeera 4K")
        val favorite = channel("AR: Al Jazeera HD").copy(favorite = true)
        assertEquals(favorite, LiveChannels.collapse(listOf(uhd, favorite)) { "AR" }.single().best)
    }

    @Test fun dividersEmptySlotsAndLowTierCategoriesAreRecognised() {
        listOf(
            "##### beIN SP⚽RTS SD #####", "- NO EVENT STREAMING - | 8K EXCLUSIVE |",
            "MAX EVENTO 03 | No event", "ENDED | THE GOLICS | Tue 03 Nov", "End | Kenya vs. India | FIFA",
        ).forEach { assertTrue(it, LiveChannels.isPlaceholder(it)) }
        assertFalse(LiveChannels.isPlaceholder("Live | Toronto - Day 6 | Rock League"))
        assertFalse(LiveChannels.isPlaceholder("AR: Al Jazeera 4K"))
        assertTrue(LiveChannels.isLowTierCategory("AR| NEWS LQ ▼ الاخبار"))
        assertTrue(LiveChannels.isLowTierCategory("AR| MBC +6H USA ⎋"))
        assertFalse(LiveChannels.isLowTierCategory("AR| NEWS 4K ▶ الاخبار"))
    }
}
