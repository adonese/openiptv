package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleCueAlignmentTest {
    @Test
    fun packedBitSetRangeCountAndOverlapMatchBruteForce() {
        val random = Random(2026)
        val aLen = 195
        val bLen = 410
        val aBool = BooleanArray(aLen) { random.nextDouble() < 0.35 }
        val bBool = BooleanArray(bLen) { random.nextDouble() < 0.30 }

        val aBits = PackedBitSet.fromBins(aLen) { setRange ->
            for (i in aBool.indices) if (aBool[i]) setRange(i, i + 1)
        }
        val bBits = PackedBitSet.fromBins(bLen) { setRange ->
            for (i in bBool.indices) if (bBool[i]) setRange(i, i + 1)
        }

        // Verify O(1) range popcount across boundaries, empty ranges, and clamping.
        for (start in listOf(-10, 0, 1, 63, 64, 65, 127, 128, 190, 200)) {
            for (end in listOf(-5, 0, 1, 63, 64, 65, 128, 195, 220)) {
                var expected = 0
                for (i in maxOf(0, start) until minOf(aLen, end)) {
                    if (aBool[i]) expected++
                }
                assertEquals("range [$start, $end)", expected, aBits.countRange(start, end))
            }
        }

        // Verify bitwise AND popcount across negative, aligned, unaligned, and tail offsets.
        for (offset in -220..430) {
            var expected = 0
            for (k in 0 until aLen) {
                val j = offset + k
                if (j in 0 until bLen && aBool[k] && bBool[j]) expected++
            }
            assertEquals("offset=$offset", expected, aBits.andPopCount(bBits, offset))
        }
    }

    @Test
    fun sdhFilterDropsNonSpeechAndKeepsSpokenDialogue() {
        assertTrue(isNonSpeechSdhCue("[door slams]"))
        assertTrue(isNonSpeechSdhCue("<i>[ominous music playing]</i>\n(sighs)"))
        assertTrue(isNonSpeechSdhCue("♪ Somewhere over the rainbow ♪"))
        assertTrue(isNonSpeechSdhCue("Support us and become VIP member\nwww.OpenSubtitles.org"))

        assertFalse(isNonSpeechSdhCue("[MAN]: Where were you last night?"))
        assertFalse(isNonSpeechSdhCue("(whispering) Get down!"))
        assertFalse(isNonSpeechSdhCue("-Hello.\n-Hi there."))
        assertFalse(isNonSpeechSdhCue("{\\an8}THREE YEARS LATER"))
    }

    @Test
    fun alignmentMapsPlaybackTimeWithRateAndFineTune() {
        val alignment = SubtitleTimingAlignment(
            anchorVideoMs = 100_000L,
            anchorOnlineMs = 94_000L, // +6.0 s later at anchor
            rate = SubtitleFpsConversion.FILM_23976_TO_PAL_25.rate,
            rateLabel = SubtitleFpsConversion.FILM_23976_TO_PAL_25.label,
        )
        assertEquals(6_000L, alignment.effectiveDelayMsAt(100_000L))
        assertEquals(94_000L, alignment.onlinePositionMs(100_000L, fineTuneMs = 0L))
        // Positive fineTuneMs displays subtitles later, so queries slightly earlier on the online track.
        val fineTuned = alignment.onlinePositionMs(100_500L, fineTuneMs = 500L)
        assertEquals(94_000L, fineTuned)

        // Verify timeline index applies alignment transparently.
        val timeline = SubtitleCueTimelineIndex(
            startTimesMs = longArrayOf(94_000L, 100_000L),
            endTimesMs = longArrayOf(96_000L, 102_000L),
        )
        assertArrayEquals(intArrayOf(0), timeline.activeGroupIndicesAt(100_500L, delayMs = 0L, alignment = alignment))
        assertArrayEquals(intArrayOf(), timeline.activeGroupIndicesAt(99_500L, delayMs = 0L, alignment = alignment))
    }

    @Test
    fun alignsConstantOffsetAcrossDifferentLanguagesWithMergesSplitsAndSdhNoise() {
        val base = generateEpisodeDialogue(seed = 101, durationMs = 35 * 60_000L)
        val trueDelayMs = 11_400L // online SRT is 11.4 s too early -> needs +11.4 s delay
        val online = buildOnlineVersion(base, rate = 1.0, videoDelayMs = trueDelayMs, seed = 202, addSdhNoise = true)
        val index = OnlineSubtitleTimingIndex.build(online)

        // Simulate 50 s lookahead captured at t = 1:30 (only ~15-20 embedded cues available).
        val playbackPos = 90_000L
        val buffered = base.filter { it.startMs in 45_000L..140_000L }

        val result = SubtitleCueAligner.align(buffered, index, playbackPositionMs = playbackPos)
        assertTrue("Expected Matched, got $result", result is SubtitleCueAlignmentResult.Matched)
        val matched = result as SubtitleCueAlignmentResult.Matched
        assertEquals(1.0, matched.alignment.rate, 1e-6)
        val measuredDelay = matched.alignment.effectiveDelayMsAt(playbackPos)
        assertTrue(
            "Expected delay near $trueDelayMs ms, got $measuredDelay ms",
            abs(measuredDelay - trueDelayMs) <= 220L,
        )
    }

    @Test
    fun alignsLargeNegativeOffsetWithoutManualSearch() {
        val base = generateEpisodeDialogue(seed = 303, durationMs = 45 * 60_000L)
        val trueDelayMs = -47_600L // video has no recap; online SRT has 47.6 s extra recap at start
        val online = buildOnlineVersion(base, rate = 1.0, videoDelayMs = trueDelayMs, seed = 404, addSdhNoise = false)
        val index = OnlineSubtitleTimingIndex.build(online)

        val playbackPos = 120_000L
        val buffered = base.filter { it.startMs in 60_000L..180_000L }

        val result = SubtitleCueAligner.align(buffered, index, playbackPositionMs = playbackPos)
        assertTrue("Expected Matched, got $result", result is SubtitleCueAlignmentResult.Matched)
        val matched = result as SubtitleCueAlignmentResult.Matched
        val measuredDelay = matched.alignment.effectiveDelayMsAt(playbackPos)
        assertTrue(
            "Expected delay near $trueDelayMs ms, got $measuredDelay ms",
            abs(measuredDelay - trueDelayMs) <= 220L,
        )
    }

    @Test
    fun detectsPal25VsFilm23976FpsDriftEvenWhenResumingMidEpisode() {
        val base = generateEpisodeDialogue(seed = 505, durationMs = 45 * 60_000L)
        val rate = SubtitleFpsConversion.FILM_23976_TO_PAL_25.rate // 25 / 23.976 = 1.042708
        val introOffsetMs = 6_400L // video starts 6.4 s later (BBC bumper)
        val online = buildOnlineVersion(base, rate = rate, videoDelayMs = introOffsetMs, seed = 606, addSdhNoise = true)
        val index = OnlineSubtitleTimingIndex.build(online)

        // Resume cold at minute 25: raw timestamp difference is ~58 s and drifting 2.5 s/min!
        val resumePos = 25 * 60_000L
        val buffered = base.filter { it.startMs in (resumePos - 30_000L)..(resumePos + 55_000L) }

        val result = SubtitleCueAligner.align(buffered, index, playbackPositionMs = resumePos)
        assertTrue("Expected Matched, got $result", result is SubtitleCueAlignmentResult.Matched)
        val matched = result as SubtitleCueAlignmentResult.Matched
        assertEquals(rate, matched.alignment.rate, 0.002)

        // Check accuracy right at minute 25 AND projected 10 minutes later at minute 35!
        for (checkPos in listOf(resumePos, 35 * 60_000L)) {
            val expectedOnline = ((checkPos - introOffsetMs) * rate).roundToLong()
            val actualOnline = matched.alignment.onlinePositionMs(checkPos)
            assertTrue(
                "At ${checkPos / 60_000}m expected online $expectedOnline ms, got $actualOnline ms (diff=${actualOnline - expectedOnline})",
                abs(actualOnline - expectedOnline) <= 450L,
            )
        }
    }

    @Test
    fun detectsReverseFilm23976VsPal25FpsDrift() {
        val base = generateEpisodeDialogue(seed = 707, durationMs = 40 * 60_000L)
        val rate = SubtitleFpsConversion.PAL_25_TO_FILM_23976.rate
        val online = buildOnlineVersion(base, rate = rate, videoDelayMs = -3_200L, seed = 808, addSdhNoise = false)
        val index = OnlineSubtitleTimingIndex.build(online)

        // Watch first 5 minutes so global span disambiguates cleanly.
        val playbackPos = 5 * 60_000L
        val buffered = base.filter { it.startMs <= playbackPos + 40_000L }

        val result = SubtitleCueAligner.align(buffered, index, playbackPositionMs = playbackPos)
        assertTrue("Expected Matched, got $result", result is SubtitleCueAlignmentResult.Matched)
        val matched = result as SubtitleCueAlignmentResult.Matched
        assertEquals(rate, matched.alignment.rate, 0.002)
    }

    @Test
    fun reconcileTracksMidEpisodeCommercialCutAndBackwardSeek() {
        val base = generateEpisodeDialogue(seed = 909, durationMs = 30 * 60_000L)
        val cutAtVideoMs = 15 * 60_000L
        val act1DelayMs = 4_000L
        val act2DelayMs = 10_500L // +6.5 s commercial fade cut at minute 15

        // Build online SRT with Act 1 shifted by act1DelayMs and Act 2 shifted by act2DelayMs.
        val online = base.mapNotNull { span ->
            val delay = if (span.startMs < cutAtVideoMs) act1DelayMs else act2DelayMs
            val s = span.startMs - delay
            val e = span.endMs - delay
            if (s >= 0L && e > s) SubtitleTimeSpan(s, e) else null
        }
        val index = OnlineSubtitleTimingIndex.build(online)

        // Lock in Act 1 at minute 4.
        val act1Pos = 4 * 60_000L
        val act1Cues = base.filter { it.startMs <= act1Pos + 45_000L }
        val initial = SubtitleCueAligner.align(act1Cues, index, act1Pos) as SubtitleCueAlignmentResult.Matched
        assertTrue(abs(initial.alignment.effectiveDelayMsAt(act1Pos) - act1DelayMs) <= 200L)

        // Stay in Act 1 at minute 8: alignment should stay stable.
        val act1LaterPos = 8 * 60_000L
        val act1LaterCues = base.filter { it.startMs <= act1LaterPos + 45_000L }
        val stable = SubtitleCueAligner.reconcile(initial.alignment, act1LaterCues, index, act1LaterPos)
        assertTrue(abs(stable.effectiveDelayMsAt(act1LaterPos) - act1DelayMs) <= 250L)

        // Cross into Act 2 at minute 17: reconcile detects the cut and snaps to act2DelayMs.
        val act2Pos = 17 * 60_000L
        val act2Cues = base.filter { it.startMs <= act2Pos + 45_000L }
        val afterCut = SubtitleCueAligner.reconcile(stable, act2Cues, index, act2Pos)
        assertTrue(
            "Expected cut alignment near $act2DelayMs ms, got ${afterCut.effectiveDelayMsAt(act2Pos)} ms",
            abs(afterCut.effectiveDelayMsAt(act2Pos) - act2DelayMs) <= 250L,
        )

        // Seek back to Act 1 at minute 5: reconcile snaps right back to act1DelayMs.
        val seekBackPos = 5 * 60_000L
        val afterSeekBack = SubtitleCueAligner.reconcile(afterCut, act2Cues, index, seekBackPos, afterSeek = true)
        assertTrue(
            "Expected seek-back alignment near $act1DelayMs ms, got ${afterSeekBack.effectiveDelayMsAt(seekBackPos)} ms",
            abs(afterSeekBack.effectiveDelayMsAt(seekBackPos) - act1DelayMs) <= 250L,
        )
    }

    @Test
    fun rejectsUnrelatedEpisodeInsteadOfApplyingBogusShift() {
        val episode1 = generateEpisodeDialogue(seed = 1111, durationMs = 35 * 60_000L)
        val episode2 = generateEpisodeDialogue(seed = 2222, durationMs = 35 * 60_000L)
        val index = OnlineSubtitleTimingIndex.build(episode2)

        val buffered = episode1.filter { it.startMs in 60_000L..180_000L }
        val result = SubtitleCueAligner.align(buffered, index, playbackPositionMs = 120_000L)
        assertEquals(SubtitleCueAlignmentResult.NoMatch, result)
    }

    @Test
    fun reportsInsufficientCuesWhenTooLittleDialogueWasCaptured() {
        val episode = generateEpisodeDialogue(seed = 1212, durationMs = 20 * 60_000L)
        val index = OnlineSubtitleTimingIndex.build(episode)
        val result = SubtitleCueAligner.align(episode.take(2), index, playbackPositionMs = 10_000L)
        assertTrue(result is SubtitleCueAlignmentResult.InsufficientCues)
        assertEquals(2, (result as SubtitleCueAlignmentResult.InsufficientCues).cueCount)
    }

    @Test
    fun ranksFullDialogueTrackAboveForcedAndBitmapTracks() {
        val forced = CapturedSubtitleTrack("1", "da", "Danish (Forced)", "application/x-subrip")
        val bitmap = CapturedSubtitleTrack("2", "da", "Danish", "application/pgs")
        val full = CapturedSubtitleTrack("3", "da", "Danish", "application/x-subrip")
        val cuesByTrack = mapOf(
            "1" to listOf(CapturedSubtitleCue(10_000L, 12_000L, "CHAPTER ONE")),
            "2" to emptyList(),
            "3" to (0 until 12).map { i -> CapturedSubtitleCue(10_000L + i * 4_000L, 12_500L + i * 4_000L, "Hej $i") },
        )
        val ranked = rankReferenceSubtitleTracks(listOf(forced, bitmap, full), { cuesByTrack[it].orEmpty() }, 30_000L)
        assertEquals(listOf(full, forced), ranked)
    }

    /** Generates a realistic TV episode dialogue timeline with bursts of talk and silent pauses. */
    private fun generateEpisodeDialogue(seed: Long, durationMs: Long): List<SubtitleTimeSpan> {
        val random = Random(seed)
        val spans = ArrayList<SubtitleTimeSpan>()
        var t = 15_000L
        while (t < durationMs - 10_000L) {
            val linesInBurst = random.nextInt(2, 8)
            repeat(linesInBurst) {
                val dur = random.nextLong(1_100L, 3_600L)
                if (t + dur < durationMs) {
                    spans += SubtitleTimeSpan(t, t + dur)
                }
                t += dur + random.nextLong(150L, 1_400L)
            }
            t += random.nextLong(3_000L, 18_000L)
        }
        return spans
    }

    /**
     * Simulates a separate-language online release of [base]: applies FPS [rate] and [videoDelayMs],
     * adds per-cue boundary jitter, randomly merges/splits ~20% of cues, and optionally injects
     * unrelated SDH-like timing noise.
     */
    private fun buildOnlineVersion(
        base: List<SubtitleTimeSpan>,
        rate: Double,
        videoDelayMs: Long,
        seed: Long,
        addSdhNoise: Boolean,
    ): List<SubtitleTimeSpan> {
        val random = Random(seed)
        val out = ArrayList<SubtitleTimeSpan>(base.size)
        var i = 0
        while (i < base.size) {
            val cue = base[i]
            val roll = random.nextDouble()
            if (roll < 0.10 && i + 1 < base.size && base[i + 1].startMs - cue.endMs < 1_000L) {
                val s = ((cue.startMs - videoDelayMs) * rate).roundToLong() + random.nextLong(-180L, 181L)
                val e = ((base[i + 1].endMs - videoDelayMs) * rate).roundToLong() + random.nextLong(-180L, 181L)
                if (s >= 0L && e > s + 200L) out += SubtitleTimeSpan(s, e)
                i += 2
                continue
            }
            if (roll in 0.10..0.20 && cue.endMs - cue.startMs >= 2_400L) {
                val mid = (cue.startMs + cue.endMs) / 2L
                val s1 = ((cue.startMs - videoDelayMs) * rate).roundToLong() + random.nextLong(-150L, 151L)
                val e1 = ((mid - 80L - videoDelayMs) * rate).roundToLong()
                val s2 = ((mid + 80L - videoDelayMs) * rate).roundToLong()
                val e2 = ((cue.endMs - videoDelayMs) * rate).roundToLong() + random.nextLong(-150L, 151L)
                if (s1 >= 0L && e1 > s1 + 200L) out += SubtitleTimeSpan(s1, e1)
                if (s2 >= 0L && e2 > s2 + 200L) out += SubtitleTimeSpan(s2, e2)
                i++
                continue
            }
            val s = ((cue.startMs - videoDelayMs) * rate).roundToLong() + random.nextLong(-200L, 201L)
            val e = ((cue.endMs - videoDelayMs) * rate).roundToLong() + random.nextLong(-200L, 201L)
            if (s >= 0L && e > s + 200L) out += SubtitleTimeSpan(s, e)
            i++
        }
        if (addSdhNoise && out.size > 10) {
            var t = 20_000L
            while (t < out.last().endMs - 20_000L) {
                if (random.nextDouble() < 0.25) {
                    out += SubtitleTimeSpan(t, t + 1_400L)
                }
                t += 45_000L
            }
        }
        return out.sortedBy { it.startMs }
    }
}
