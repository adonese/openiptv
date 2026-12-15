package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SegmentAutoSkipTest {
    private val recap = MediaSegment(MediaSegmentType.RECAP, 0L, 60_000L, source = "aniskip")
    private val intro = MediaSegment(MediaSegmentType.INTRO, 90_000L, 180_000L, source = "aniskip")
    private val outro = MediaSegment(MediaSegmentType.OUTRO, 1_300_000L, 1_390_000L, source = "aniskip")
    private val credits = MediaSegment(MediaSegmentType.CREDITS, 1_390_000L, 1_420_000L)

    @Test
    fun playingIntoAnIntroSkipsToItsEnd() {
        val skip = requireNotNull(segmentAutoSkipAt(listOf(intro), 89_700L, 90_200L, emptySet()))
        assertEquals(180_000L, skip.targetMs)
        assertEquals("Skipped intro", skip.note)
    }

    @Test
    fun anEpisodeThatOpensOnARecapSkipsItFromTheStart() {
        val skip = requireNotNull(segmentAutoSkipAt(listOf(recap), null, 400L, emptySet()))
        assertEquals(60_000L, skip.targetMs)
        assertEquals("Skipped recap", skip.note)
    }

    @Test
    fun backToBackRecapAndIntroArePassedInOneSeek() {
        val adjacentIntro = intro.copy(startMs = 60_000L)
        val skip = requireNotNull(segmentAutoSkipAt(listOf(adjacentIntro, recap), null, 300L, emptySet()))
        assertEquals(180_000L, skip.targetMs)
        assertEquals("Skipped recap and intro", skip.note)
        // Overlapping copies of one intro from two sources end at the later one.
        val overlap = MediaSegment(MediaSegmentType.INTRO, 92_000L, 181_500L, source = "skipdb")
        assertEquals(181_500L, segmentAutoSkipAt(listOf(intro, overlap), 89_800L, 90_300L, emptySet())?.targetMs)
    }

    @Test
    fun aSeekOrResumeIntoASegmentIsLeftAlone() {
        // A seek from before the intro to its middle.
        assertNull(segmentAutoSkipAt(listOf(intro), 30_000L, 120_000L, emptySet()))
        // A seek back from after it.
        assertNull(segmentAutoSkipAt(listOf(intro), 600_000L, 95_000L, emptySet()))
        // Already inside it: playing on is not entering it.
        assertNull(segmentAutoSkipAt(listOf(intro), 120_000L, 120_500L, emptySet()))
        // Resuming in the middle of it.
        assertNull(segmentAutoSkipAt(listOf(intro), null, 120_000L, emptySet()))
    }

    @Test
    fun eachSegmentIsSkippedOnceSoSeekingBackPlaysIt() {
        val skipped = setOf(intro.autoSkipKey())
        assertNull(segmentAutoSkipAt(listOf(intro), 89_700L, 90_200L, skipped))
    }

    @Test
    fun outrosCreditsAndAnAlmostFinishedSegmentAreNotSkipped() {
        assertNull(segmentAutoSkipAt(listOf(outro, credits), 1_299_700L, 1_300_200L, emptySet()))
        assertNull(segmentAutoSkipAt(listOf(outro, credits), 1_389_700L, 1_390_200L, emptySet()))
        val shortRecap = MediaSegment(MediaSegmentType.RECAP, 0L, 1_200L)
        assertNull(segmentAutoSkipAt(listOf(shortRecap), null, 500L, emptySet()))
        val broken = MediaSegment(MediaSegmentType.INTRO, 90_000L, 90_000L)
        assertNull(segmentAutoSkipAt(listOf(broken), 89_700L, 90_000L, emptySet()))
    }
}
