package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.METADATA_LIVE_OFF_AIR_AT
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.declaredMediaTechnicalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTuneBannerTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val time: (Long) -> String = { at -> "t+${(at - now) / minute}" }

    @Test
    fun bannerNamesTheChannelAndItsNowAndNext() {
        val entry = channel("bein1", "AR: beIN SPORTS 1 HD", number = 101)
        val programs = listOf(
            program("now", "Premier League", start = now - 20 * minute, end = now + 40 * minute),
            program("later", "Studio", start = now + 70 * minute, end = now + 90 * minute),
            program("next", "Match Day", start = now + 40 * minute, end = now + 70 * minute),
        )

        val content = liveTuneBannerContent(entry, programs, now, time)

        assertEquals("101", content.channelNumber)
        assertTrue(content.live)
        assertEquals("Premier League", content.programTitle)
        assertEquals(1f / 3f, content.programProgress!!, 0.001f)
        assertEquals("40 min left", content.remainingLabel)
        assertEquals("Next t+40 · Match Day", content.nextLabel)
        assertNull("Only 4K and above earn a badge", content.qualityLabel)
    }

    @Test
    fun aChannelWithoutGuideDataShowsOnlyItsNameNumberAndLive() {
        val content = liveTuneBannerContent(channel("news", "AR: Al Jazeera", number = null), emptyList(), now, time)

        assertNull(content.channelNumber)
        assertTrue(content.channelName.isNotBlank())
        assertTrue(content.live)
        assertNull(content.programTitle)
        assertNull(content.programProgress)
        assertNull(content.remainingLabel)
        assertNull(content.nextLabel)
    }

    @Test
    fun untitledOrPastProgrammesLeaveNoEmptyLines() {
        val programs = listOf(
            program("blank", " ", start = now - minute, end = now + minute),
            program("past", "Earlier", start = now - 90 * minute, end = now - 30 * minute),
        )

        val content = liveTuneBannerContent(channel("c", "AR: Channel"), programs, now, time)

        assertNull(content.programTitle)
        assertNull(content.remainingLabel)
        assertNull(content.nextLabel)
    }

    @Test
    fun nothingOnBetweenProgrammesStillNamesWhatIsNext() {
        val content = liveTuneBannerContent(
            channel("c", "AR: Channel"),
            listOf(program("next", "Evening News", start = now + 15 * minute, end = now + 45 * minute)),
            now,
            time,
        )

        assertNull(content.programTitle)
        assertEquals("Next t+15 · Evening News", content.nextLabel)
    }

    @Test
    fun aChannelKnownOffAirShowsNoLivePillOrProgramme() {
        val offAir = channel("event", "AR: Event 4K").copy(metadata = mapOf(METADATA_LIVE_OFF_AIR_AT to now.toString()))
        val content = liveTuneBannerContent(
            offAir,
            listOf(program("now", "Final", start = now - minute, end = now + minute)),
            now,
            time,
        )

        assertFalse(content.live)
        assertNull(content.programTitle)
        assertNull(content.qualityLabel)
    }

    @Test
    fun fourKChannelsCarryTheirBadge() {
        val uhd = channel("uhd", "AR: Sports UHD")
            .copy(metadata = declaredMediaTechnicalMetadata(width = 3840, height = 2160, source = "PROVIDER"))
        val hd = channel("hd", "AR: Sports")
            .copy(metadata = declaredMediaTechnicalMetadata(width = 1920, height = 1080, source = "PROVIDER"))

        assertEquals("4K", liveTuneBannerContent(uhd, emptyList(), now, time).qualityLabel)
        assertNull(liveTuneBannerContent(hd, emptyList(), now, time).qualityLabel)
    }

    @Test
    fun remainingTimeReadsInMinutesThenHours() {
        assertEquals("1 min left", liveProgramRemainingLabel(10_000L))
        assertEquals("40 min left", liveProgramRemainingLabel(40 * minute))
        assertEquals("1h 0m left", liveProgramRemainingLabel(60 * minute))
        assertEquals("1h 20m left", liveProgramRemainingLabel(80 * minute - 30_000L))
    }

    @Test
    fun theRemoteHintShowsOnlyOnTheFirstTunes() {
        assertTrue(liveTuneHintVisible(0))
        assertTrue(liveTuneHintVisible(LIVE_TUNE_HINT_TUNES - 1))
        assertFalse(liveTuneHintVisible(LIVE_TUNE_HINT_TUNES))
    }

    @Test
    fun theBannerReusesProgrammesAnyScreenLoaded() {
        val programs = listOf(program("now", "News", start = now - minute, end = now + minute))
        val fetched = listOf(program("fetched", "Fetched", start = now - minute, end = now + minute))

        assertEquals(programs, AppUiState(library = LibraryState(programs = mapOf("1:live:c" to programs))).liveProgramsFor("1:live:c"))
        assertEquals(programs, AppUiState(homePrograms = mapOf("1:live:c" to programs)).liveProgramsFor("1:live:c"))
        assertEquals(
            fetched,
            AppUiState(livePlayerPrograms = mapOf("1:live:c" to fetched), homePrograms = mapOf("1:live:c" to programs))
                .liveProgramsFor("1:live:c"),
        )
        assertEquals(emptyList<Program>(), AppUiState(homePrograms = mapOf("1:live:c" to emptyList())).liveProgramsFor("1:live:c"))
    }

    @Test
    fun thePlayersGuideCacheKeepsTheLatestChannels() {
        var cache = emptyMap<String, List<Program>>()
        (1..5).forEach { cache = cache.withLivePlayerPrograms("c$it", emptyList(), limit = 3) }
        assertEquals(listOf("c3", "c4", "c5"), cache.keys.toList())
        cache = cache.withLivePlayerPrograms("c3", emptyList(), limit = 3)
        assertEquals(listOf("c4", "c5", "c3"), cache.keys.toList())
    }

    private fun channel(remoteId: String, name: String, number: Int? = null) = MediaEntry(
        id = "1:live:$remoteId",
        providerId = 1L,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = name,
        channelNumber = number,
    )

    private fun program(id: String, title: String, start: Long, end: Long) =
        Program(id = id, providerId = 1L, channelId = "c", title = title, startAt = start, endAt = end)
}
