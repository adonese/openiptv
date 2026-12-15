package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeKeyframeStartTest {
    @Test
    fun aResumeStartsOnTheKeyframeBeforeItsSavedPosition() {
        assertEquals(1_196_000_000L, resumeKeyframeStartUs(positionUs = 1_200_000_000L, keyframeUs = 1_196_000_000L))
        // Already on a keyframe.
        assertEquals(1_200_000_000L, resumeKeyframeStartUs(1_200_000_000L, 1_200_000_000L))
        // Exactly the longest rewind a resume may show again.
        assertEquals(1_190_000_000L, resumeKeyframeStartUs(1_200_000_000L, 1_190_000_000L))
    }

    @Test
    fun farOrImplausibleKeyframesKeepTheExactPosition() {
        // Sparse index: showing 25 s again would be worse than the decode wait.
        assertEquals(1_200_000_000L, resumeKeyframeStartUs(1_200_000_000L, 1_175_000_000L))
        // An unseekable stream reports 0; the position stays as asked.
        assertEquals(1_200_000_000L, resumeKeyframeStartUs(1_200_000_000L, 0L))
        // A "previous" keyframe after the position is not one.
        assertEquals(1_200_000_000L, resumeKeyframeStartUs(1_200_000_000L, 1_201_000_000L))
        // Early in the first scene: starting at 0 would not be a seek, so keep the exact position.
        assertEquals(3_000_000L, resumeKeyframeStartUs(3_000_000L, 0L))
        // A play from the beginning is never moved.
        assertEquals(0L, resumeKeyframeStartUs(0L, 0L))
    }
}
