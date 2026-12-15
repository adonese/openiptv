package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedSubtitleCueTapTest {
    private class RecordingSink : SubtitleCueSink {
        val tracks = mutableListOf<CapturedSubtitleTrack>()
        val cues = mutableListOf<Pair<String, CapturedSubtitleCue>>()
        override fun track(track: CapturedSubtitleTrack) { tracks += track }
        override fun cue(trackId: String, cue: CapturedSubtitleCue) { cues += trackId to cue }
    }

    /**
     * Stands in for Media3's cue codec, which needs Android's Parcel: a sample is "durationMs|text",
     * with "-" for no duration (MP4 text) and an empty text for a sample that clears the screen.
     */
    private val fakeDecode: (Long, ByteArray, Int, Int) -> DecodedCueSample? = { timeUs, bytes, offset, length ->
        val (duration, text) = String(bytes, offset, length, Charsets.UTF_8).split('|', limit = 2)
        DecodedCueSample(timeUs / 1000, duration.toLongOrNull()?.let { timeUs / 1000 + it }, text)
    }

    private fun CueSampleAssembler.cue(timeMs: Long, sample: String) {
        write(sample)
        sample(timeMs * 1000, sample.toByteArray(Charsets.UTF_8).size, 0)
    }

    @Test
    fun linesWithoutAnEndLastUntilTheNextSample() {
        // MP4 (tx3g) text: no durations; an empty sample clears the screen.
        val sink = RecordingSink()
        val assembler = CueSampleAssembler("2", sink, fakeDecode)
        assembler.cue(1_000L, "-|Where were you last night?")
        assembler.cue(2_500L, "-|")
        assembler.cue(3_000L, "-|-I told you.\n-No, you did not.")
        assembler.cue(4_800L, "-|[door slams]")
        assembler.cue(30_000L, "-|Much later.")
        assembler.closeOpen(trackEndMs = 31_500L)
        assertEquals(
            listOf(
                "2" to CapturedSubtitleCue(1_000L, 2_500L, "Where were you last night?"),
                "2" to CapturedSubtitleCue(3_000L, 4_800L, "-I told you.\n-No, you did not."),
                // Nothing replaced it for 25 s: it is capped rather than left on screen.
                "2" to CapturedSubtitleCue(4_800L, 4_800L + MAX_OPEN_CUE_MS, "[door slams]"),
                "2" to CapturedSubtitleCue(30_000L, 31_500L, "Much later."),
            ),
            sink.cues,
        )
    }

    @Test
    fun aSeekDropsTheOpenLineAndAJumpBackNeverInventsAnEnd() {
        val sink = RecordingSink()
        val assembler = CueSampleAssembler("2", sink, fakeDecode)
        assembler.cue(10_000L, "-|Before the seek.")
        assembler.dropOpen()
        assembler.cue(50_000L, "-|After the seek.")
        assembler.cue(40_000L, "-|Read again after jumping back.")
        assembler.closeOpen(trackEndMs = null)
        assertEquals(
            listOf("2" to CapturedSubtitleCue(40_000L, 40_000L + LAST_OPEN_CUE_MS, "Read again after jumping back.")),
            sink.cues,
        )
    }

    private fun CueSampleAssembler.write(text: String, chunks: Int = 1) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val size = (bytes.size + chunks - 1) / chunks
        var start = 0
        while (start < bytes.size) {
            val end = minOf(bytes.size, start + size)
            // Callers pass a shared array with a position, as ParsableByteArray does.
            val padded = ByteArray(4) + bytes.copyOfRange(start, end)
            append(padded, 4, end - start)
            start = end
        }
    }

    @Test
    fun reassemblesChunkedAndOverlappingSamples() {
        val sink = RecordingSink()
        val assembler = CueSampleAssembler("3", sink, fakeDecode)
        val opening = "1500|Here's what I don't get."
        assembler.write(opening, chunks = 3)
        assembler.sample(47_506_000L, opening.toByteArray().size, 0)
        // A second sample whose first bytes arrive before the first one's metadata.
        val first = "1000|-Marty.\n-Work with me."
        val second = "800|[door slams]"
        assembler.write(first + second.take(3))
        assembler.sample(61_604_000L, first.toByteArray().size, 3)
        assembler.write(second.drop(3))
        assembler.sample(62_000_000L, second.toByteArray().size, 0)
        assertEquals(
            listOf(
                "3" to CapturedSubtitleCue(47_506L, 49_006L, "Here's what I don't get."),
                "3" to CapturedSubtitleCue(61_604L, 62_604L, "-Marty.\n-Work with me."),
                "3" to CapturedSubtitleCue(62_000L, 62_800L, "[door slams]"),
            ),
            sink.cues,
        )
    }

    @Test
    fun aBadSampleNeverReachesPlayback() {
        val sink = RecordingSink()
        val assembler = CueSampleAssembler("3", sink) { _, _, _, _ -> error("corrupt") }
        assembler.write("garbage")
        assembler.sample(0L, 7, 0)
        // Metadata naming more bytes than arrived is skipped, not thrown.
        assembler.sample(0L, 50, 0)
        assertTrue(sink.cues.isEmpty())
    }

    @Test
    fun storeKeepsOnePlaybackAndMatchesThePlayersTrack() {
        EmbeddedSubtitleCues.reset(41L)
        EmbeddedSubtitleCues.recordTrack(41L, CapturedSubtitleTrack("3", "en", "English", "application/x-subrip"))
        EmbeddedSubtitleCues.record(41L, "3", CapturedSubtitleCue(2_000L, 3_000L, "Second"))
        EmbeddedSubtitleCues.record(41L, "3", CapturedSubtitleCue(1_000L, 1_500L, "First"))
        EmbeddedSubtitleCues.record(41L, "3", CapturedSubtitleCue(1_000L, 1_500L, "First"))
        EmbeddedSubtitleCues.record(40L, "3", CapturedSubtitleCue(5_000L, 6_000L, "Last playback"))
        assertEquals(listOf("First", "Second"), EmbeddedSubtitleCues.cues("3").map { it.text })
        assertEquals("3", capturedSubtitleTrackFor("0:3", "", "")?.id)
        assertEquals("3", capturedSubtitleTrackFor("", "EN", "english")?.id)
        assertNull(capturedSubtitleTrackFor("7", "fr", ""))
        EmbeddedSubtitleCues.reset(42L)
        assertTrue(EmbeddedSubtitleCues.cues("3").isEmpty())
    }

    @Test
    fun recognizesTextTracksAndNormalizesLines() {
        assertEquals("-Hi.\n-Hello.", normalizedSubtitleCueText(" -Hi.  \r\n\r\n-Hello.\t\n"))
        assertTrue(CapturedSubtitleTrack("3", "en", "", "text/x-ssa").isText)
        assertTrue(CapturedSubtitleTrack("4", "en", "", "application/x-subrip").isText)
        assertTrue(!CapturedSubtitleTrack("5", "en", "", "application/pgs").isText)
        assertTrue(!CapturedSubtitleTrack("6", "en", "", "application/vobsub").isText)
    }
}
