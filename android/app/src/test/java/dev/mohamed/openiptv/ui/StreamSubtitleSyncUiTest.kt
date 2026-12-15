package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import dev.mohamed.openiptv.subtitle.ParsedMedia3Subtitle
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.SubtitleTimingAlignment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSubtitleSyncUiTest {
    private val english = SubtitleDownloadArtifact(
        resultId = "os:123", fileId = 123L, language = "en", label = "en · Small.Prophets.S01E01",
        format = SubtitleFormat.SRT, localFile = File("opensubtitles-123.srt"), text = "",
    )
    private val danish = CapturedSubtitleTrack("3", "da", "Danish", "application/x-subrip")
    private val swedish = CapturedSubtitleTrack("4", "sv", "Swedish", "application/x-subrip")
    private val bitmap = CapturedSubtitleTrack("5", "da", "Danish", "application/pgs")

    private fun activeOnline(
        sync: StreamSubtitleSyncUiState? = null,
        liveTranslation: LiveSubtitleTranslationUiState? = null,
    ) = OnlineSubtitleUiState(
        mediaId = "1:episode:42",
        activeResultId = english.resultId,
        activeArtifact = english,
        parsedSubtitle = ParsedMedia3Subtitle(SubtitleFormat.SRT, emptyList()),
        liveTranslation = liveTranslation,
        streamTimingSync = sync,
    )

    @Test
    fun offerAppearsOnlyForActiveOnlineSubtitlesWhenStreamHasTextTracks() {
        assertTrue(activeOnline().canSyncTimingToStream(listOf(danish)))
        assertFalse(activeOnline().canSyncTimingToStream(emptyList()))
        assertFalse(activeOnline().canSyncTimingToStream(listOf(bitmap)))
        assertFalse(OnlineSubtitleUiState(mediaId = "1:episode:42").canSyncTimingToStream(listOf(danish)))
        assertFalse(
            activeOnline(
                liveTranslation = LiveSubtitleTranslationUiState(SubtitleLanguage.ENGLISH, "3", "3|da|danish", "da"),
            ).canSyncTimingToStream(listOf(danish)),
        )
    }

    @Test
    fun syncStateBelongsOnlyToTheAppliedOnlineSubtitle() {
        val sync = StreamSubtitleSyncUiState(sourceResultId = english.resultId, status = StreamSubtitleSyncStatus.SYNCED)
        assertEquals(sync, activeOnline(sync = sync).currentStreamTimingSync())
        assertNull(activeOnline(sync = sync.copy(sourceResultId = "other")).currentStreamTimingSync())
    }

    @Test
    fun buttonAndMenuLabelsFollowEveryState() {
        assertEquals("Sync timing to Danish", streamTimingSyncButtonLabel(null, listOf(danish)))
        assertEquals("Sync timing to stream", streamTimingSyncButtonLabel(null, listOf(danish, swedish)))

        val syncing = StreamSubtitleSyncUiState(english.resultId, StreamSubtitleSyncStatus.SYNCING)
        assertEquals("Syncing timing…", streamTimingSyncButtonLabel(syncing, listOf(danish)))
        assertEquals("Syncing to stream…", subtitleTimingMenuSummary(0L, syncing))

        val waiting = StreamSubtitleSyncUiState(english.resultId, StreamSubtitleSyncStatus.WAITING_FOR_CUES)
        assertEquals("Waiting for stream dialogue…", streamTimingSyncButtonLabel(waiting, listOf(danish)))
        assertEquals(
            "Will lock automatically once dialogue plays · Press to cancel",
            streamTimingSyncDetailLabel(waiting),
        )

        val constantAlignment = SubtitleTimingAlignment(anchorVideoMs = 60_000L, anchorOnlineMs = 55_800L, rate = 1.0)
        val syncedConstant = StreamSubtitleSyncUiState(
            sourceResultId = english.resultId,
            status = StreamSubtitleSyncStatus.SYNCED,
            referenceTrackId = "3",
            referenceTrackLabel = "Danish",
            alignment = constantAlignment,
        )
        assertEquals("Synced to Danish · +4.2 s", streamTimingSyncButtonLabel(syncedConstant, listOf(danish), 60_000L))
        assertEquals("Following Danish timing · Press to turn off", streamTimingSyncDetailLabel(syncedConstant, 60_000L))
        assertEquals("Synced to Danish · +4.2 s", subtitleTimingMenuSummary(0L, syncedConstant, 60_000L))
        assertEquals("Synced to Danish · +4.5 s", subtitleTimingMenuSummary(300L, syncedConstant, 60_000L))

        val fpsAlignment = SubtitleTimingAlignment(
            anchorVideoMs = 600_000L,
            anchorOnlineMs = 620_000L,
            rate = 25.0 / (24_000.0 / 1_001.0),
            rateLabel = "23.976→25 fps",
        )
        val syncedFps = syncedConstant.copy(alignment = fpsAlignment)
        assertEquals("Synced to Danish · 23.976→25 fps", streamTimingSyncButtonLabel(syncedFps, listOf(danish), 600_000L))
        assertEquals(
            "−20.0 s · Following Danish timing · Press to turn off",
            streamTimingSyncDetailLabel(syncedFps, 600_000L),
        )
        assertEquals("Synced to Danish · 23.976→25 fps · +0.2 s", subtitleTimingMenuSummary(200L, syncedFps, 600_000L))

        val failed = StreamSubtitleSyncUiState(english.resultId, StreamSubtitleSyncStatus.FAILED, error = "No match")
        assertEquals("Try again: sync timing to Danish", streamTimingSyncButtonLabel(failed, listOf(danish)))
        assertEquals("Original timing", subtitleTimingMenuSummary(0L, failed))
    }

    @Test fun aPauseOrStallIsNotASeekButAJumpIs() {
        // Paused for 30 s: the position stood still and no playing time passed.
        assertFalse(streamSyncSeekDetected(positionMs = 600_000L, lastCheckedPositionMs = 600_000L, playedSinceCheckMs = 0L))
        // Played 8 s and the position moved 8 s.
        assertFalse(streamSyncSeekDetected(positionMs = 608_000L, lastCheckedPositionMs = 600_000L, playedSinceCheckMs = 8_000L))
        // Played 1 s but the position moved a minute: a seek forward, and back.
        assertTrue(streamSyncSeekDetected(positionMs = 661_000L, lastCheckedPositionMs = 600_000L, playedSinceCheckMs = 1_000L))
        assertTrue(streamSyncSeekDetected(positionMs = 540_000L, lastCheckedPositionMs = 600_000L, playedSinceCheckMs = 1_000L))
        // Nothing checked yet.
        assertFalse(streamSyncSeekDetected(positionMs = 900_000L, lastCheckedPositionMs = -1L, playedSinceCheckMs = 0L))
    }

    @Test fun theViewersOwnOffsetIsKeptAndOnlyChangesFromItFineTuneASyncedClock() {
        val syncing = StreamSubtitleSyncUiState(sourceResultId = "r", baseDelayMs = 2_000L)
        val synced = syncing.copy(status = StreamSubtitleSyncStatus.SYNCED, alignment = SubtitleTimingAlignment(1_000L, 0L))
        val none: StreamSubtitleSyncUiState? = null
        // Until the clock locks, and without a sync, the subtitle keeps the viewer's offset.
        assertEquals(2_000L, syncing.fineTuneDelayMs(2_000L))
        assertEquals(2_000L, none.fineTuneDelayMs(2_000L))
        // Locked: the kept offset is the zero point; a later nudge of +300 ms fine-tunes by 300 ms.
        assertEquals(0L, synced.fineTuneDelayMs(2_000L))
        assertEquals(300L, synced.fineTuneDelayMs(2_300L))
    }

    @Test fun aLockedPlainShiftIsRememberedAsTheOffsetButASpeedChangeIsNot() {
        // The online file runs 2 s ahead of the picture: shown 2 s later, plus a 300 ms fine-tune.
        val shift = SubtitleTimingAlignment(anchorVideoMs = 12_000L, anchorOnlineMs = 10_000L)
        assertEquals(2_300L, rememberedStreamSyncDelayMs(shift, playbackPositionMs = 600_000L, fineTuneMs = 300L))
        assertEquals(2_000L, rememberedStreamSyncDelayMs(shift, playbackPositionMs = 60_000L, fineTuneMs = 0L))
        val speed = shift.copy(rate = 25.0 / (24_000.0 / 1_001.0))
        assertNull(rememberedStreamSyncDelayMs(speed, playbackPositionMs = 600_000L, fineTuneMs = 0L))
        val tooFar = SubtitleTimingAlignment(anchorVideoMs = 700_000L, anchorOnlineMs = 0L)
        assertNull(rememberedStreamSyncDelayMs(tooFar, playbackPositionMs = 700_000L, fineTuneMs = 0L))
    }

    @Test fun onlyASubtitleWithoutSavedTimingThatTheViewerLeftOnSyncsByItself() {
        assertTrue(shouldAutoSyncStream(savedDelayMs = 0L, declinedByViewer = false))
        assertFalse("A saved offset already times it", shouldAutoSyncStream(savedDelayMs = 1_500L, declinedByViewer = false))
        assertFalse("The viewer turned it off", shouldAutoSyncStream(savedDelayMs = 0L, declinedByViewer = true))
    }

    @Test fun timingBroughtFromAnotherVersionIsCheckedAgainstTheStream() {
        assertTrue(shouldAutoSyncStream(savedDelayMs = 2_000L, declinedByViewer = false, timingFromOtherVersion = true))
        assertFalse(shouldAutoSyncStream(savedDelayMs = 2_000L, declinedByViewer = true, timingFromOtherVersion = true))
    }

    @Test fun timingFromAnotherVersionIsLabelledAsSuch() {
        assertEquals("+2.00 s · later · from another version", subtitleTimingLabel(2_000L, fromOtherVersion = true))
        assertEquals("+2.00 s · later", subtitleTimingLabel(2_000L, fromOtherVersion = false))
    }
}
