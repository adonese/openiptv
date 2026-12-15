@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.subtitle.SUBTITLE_THIRD_MIDDLE
import dev.mohamed.openiptv.subtitle.SUBTITLE_THIRD_START
import dev.mohamed.openiptv.subtitle.SubtitleFileIssue
import dev.mohamed.openiptv.subtitle.subtitlePlacement
import dev.mohamed.openiptv.ui.checkBuiltInSubtitle
import dev.mohamed.openiptv.ui.checkableForOverlaps
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The provider's series episodes are MP4 files whose built-in subtitles are tx3g (mov_text). Their
 * samples carry no duration: a line stays until the next sample replaces or clears it. The real
 * main player must still capture every line, with its timing, for live translation. The fixture is
 * a 20 s MP4 whose English mov_text track holds the six lines below (made with ffmpeg).
 */
@RunWith(AndroidJUnit4::class)
class EmbeddedSubtitleCaptureDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /**
     * Prepares the real main player on [asset] and hands its single text track's lines to
     * [inspect] once [lines] have been read; the player stays open until [inspect] returns.
     */
    private fun captureLines(asset: String, mimeType: String, lines: Int, inspect: (List<CapturedSubtitleCue>) -> Unit) {
        val file = File(instrumentation.targetContext.cacheDir, asset)
        instrumentation.context.assets.open(asset).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        EmbeddedSubtitleCues.reset(SystemClock.elapsedRealtimeNanos())
        val spec = PlaybackSpec(
            mediaId = "1:episode:$asset", title = "Fixture episode",
            uri = Uri.fromFile(file).toString(), mimeType = mimeType,
        )
        val player = AtomicReference<ExoPlayer>()
        instrumentation.runOnMainSync {
            val created = PlayerFactory.create(instrumentation.targetContext, BufferProfile.BALANCED)
            created.volume = 0f
            created.setMediaItem(spec.toMediaItem())
            created.prepare()
            player.set(created)
        }
        try {
            // The whole file fits in the buffer, so extraction reads every line without playing.
            val deadline = SystemClock.uptimeMillis() + 15_000L
            var cues = emptyList<CapturedSubtitleCue>()
            while (SystemClock.uptimeMillis() < deadline) {
                cues = EmbeddedSubtitleCues.tracks().singleOrNull()?.let { EmbeddedSubtitleCues.cues(it.id) }.orEmpty()
                if (cues.size >= lines) break
                Thread.sleep(100L)
            }
            inspect(cues)
        } finally {
            instrumentation.runOnMainSync { player.get().release() }
        }
    }

    @Test
    fun theMainPlayerCapturesEveryLineOfAnMp4TextTrack() =
        captureLines("subtitle-tx3g.mp4", MimeTypes.VIDEO_MP4, lines = 6) { cues ->
            val track = EmbeddedSubtitleCues.tracks().single()
            assertEquals(MimeTypes.APPLICATION_TX3G, track.codecs)
            assertTrue(track.isText)
            assertEquals("en", track.language)
            assertEquals(
                listOf(
                    CapturedSubtitleCue(1_000L, 2_500L, "Where were you last night?"),
                    CapturedSubtitleCue(3_000L, 4_800L, "-I told you.\n-No, you did not."),
                    CapturedSubtitleCue(6_000L, 7_200L, "[door slams]"),
                    CapturedSubtitleCue(9_500L, 11_000L, "We have to leave tonight."),
                    CapturedSubtitleCue(12_000L, 14_000L, "Pack only what you need."),
                ),
                cues.take(5),
            )
            // Nothing follows the last line, so it ends with the stream (or shortly after it starts).
            val last = cues.drop(5).single()
            assertEquals(16_000L to "Nobody can know.", last.startMs to last.text)
            assertTrue("last line end ${last.endMs}", last.endMs in 16_001L..20_000L)
            // Each MP4 line replaces the last, so its lines are never on screen together.
            assertFalse(track.checkableForOverlaps)
        }

    /**
     * An MKV's SubRip track keeps each line's own end, so two versions joined into one track show
     * over each other, as Media3 draws both at the bottom. The fixture's 24 lines are two versions
     * of 12, 300 ms apart, plus a {\an8} sign at the top that is not an overlap.
     */
    @Test
    fun theMainPlayerFindsTwoVersionsOverlappingInAnMkvTextTrack() =
        captureLines("subtitle-overlap.mkv", MimeTypes.VIDEO_MATROSKA, lines = 25) { cues ->
            val track = EmbeddedSubtitleCues.tracks().single()
            assertEquals(MimeTypes.APPLICATION_SUBRIP, track.codecs)
            assertTrue(track.checkableForOverlaps)
            assertEquals(25, cues.size)
            assertEquals(
                subtitlePlacement(SUBTITLE_THIRD_START, SUBTITLE_THIRD_MIDDLE),
                cues.single { it.text == "SIGN" }.placement,
            )

            val check = checkBuiltInSubtitle(cues)

            assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, check.issue)
            assertEquals(25, check.lineCount)
            assertEquals(24, check.overlappingLines)
            assertEquals(1_300L, check.firstOverlapMs)
            assertFalse(check.complete)
        }
}
