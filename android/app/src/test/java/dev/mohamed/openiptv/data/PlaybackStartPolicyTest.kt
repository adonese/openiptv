package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackStartPolicyTest {
    @Test
    fun resumableAssetsRewindEnoughToRestoreNarrativeContext() {
        assertEquals(35_000L, playbackStartPosition(entry(resumePositionMs = 45_000L), program = null))
    }

    @Test
    fun earlyResumeCandidatesRestartInsteadOfSeekingIntoTheOpeningSeconds() {
        assertEquals(0L, contextualResumePositionMs(9_999L))
        assertEquals(0L, contextualResumePositionMs(10_000L))
        assertEquals(1L, contextualResumePositionMs(10_001L))
        assertEquals(0L, contextualResumePositionMs(-1L))
    }

    @Test
    fun catchupProgramsNeverInheritTheChannelsResumePosition() {
        val program = Program(
            id = "programme-1",
            providerId = 1L,
            channelId = "channel-1",
            title = "Episode 1",
            startAt = 1_000L,
            endAt = 61_000L,
        )

        assertEquals(0L, playbackStartPosition(entry(resumePositionMs = 45_000L), program))
        assertEquals(false, playbackAllowsDurableProgress(program))
        assertEquals(true, playbackAllowsDurableProgress(program = null))
    }

    private fun entry(resumePositionMs: Long) = MediaEntry(
        id = "1:live:channel-1",
        providerId = 1L,
        remoteId = "channel-1",
        type = ContentType.LIVE,
        name = "Channel 1",
        resumePositionMs = resumePositionMs,
    )
}
