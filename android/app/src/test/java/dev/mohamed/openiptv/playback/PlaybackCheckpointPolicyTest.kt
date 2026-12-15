package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackCheckpointPolicyTest {
    @Test
    fun automaticResumePrerollCannotRegressTheSavedCheckpoint() {
        val floor = updatedResumeCheckpointFloorMs(
            currentFloorMs = 120_000L,
            observedPositionMs = 110_000L,
            explicitBackwardSeek = false,
        )

        assertEquals(120_000L, floor)
        assertEquals(120_000L, durableCheckpointPositionMs(110_000L, floor))
    }

    @Test
    fun pendingSeekTargetWinsWhenStopStillReportsTheOldPlayerPosition() {
        assertEquals(
            420_000L,
            checkpointObservedPositionMs(
                playerPositionMs = 120_000L,
                pendingExplicitSeekTargetMs = 420_000L,
            ),
        )
        assertEquals(
            120_000L,
            checkpointObservedPositionMs(
                playerPositionMs = 120_000L,
                pendingExplicitSeekTargetMs = null,
            ),
        )
    }

    @Test
    fun crossingThePriorCheckpointReleasesTheFloor() {
        assertEquals(
            0L,
            updatedResumeCheckpointFloorMs(120_000L, 120_001L, explicitBackwardSeek = false),
        )
    }

    @Test
    fun settledExplicitBackwardSeekCanIntentionallyLowerProgress() {
        val floor = updatedResumeCheckpointFloorMs(
            currentFloorMs = 120_000L,
            observedPositionMs = 60_000L,
            explicitBackwardSeek = true,
        )

        assertEquals(0L, floor)
        assertEquals(60_000L, durableCheckpointPositionMs(60_000L, floor))
    }

    @Test
    fun automaticResumePrerollSeekIsNotMistakenForUserIntent() {
        assertEquals(
            false,
            shouldReleaseResumeFloorForSeek(
                explicitSeekMatched = false,
                observedPositionMs = 110_000L,
                resumeCheckpointFloorMs = 120_000L,
            ),
        )
        assertEquals(
            true,
            shouldReleaseResumeFloorForSeek(
                explicitSeekMatched = true,
                observedPositionMs = 60_000L,
                resumeCheckpointFloorMs = 120_000L,
            ),
        )
    }
}
