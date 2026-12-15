@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueEncoder
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.subtitle.SUBTITLE_PLACEMENT_DEFAULT
import dev.mohamed.openiptv.subtitle.SUBTITLE_THIRD_MIDDLE
import dev.mohamed.openiptv.subtitle.SUBTITLE_THIRD_START
import dev.mohamed.openiptv.subtitle.subtitlePlacement
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The tap on a real track output with Media3's real cue codec, which needs Android's Parcel. */
@RunWith(AndroidJUnit4::class)
class EmbeddedSubtitleCueDecodeTest {
    private class RecordingOutput : TrackOutput {
        val bytes = ByteArrayOutputStream()
        var samples = 0
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int = length
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val chunk = ByteArray(length)
            data.readBytes(chunk, 0, length)
            bytes.write(chunk)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples++
        }
    }

    private class RecordingSink : SubtitleCueSink {
        val tracks = mutableListOf<CapturedSubtitleTrack>()
        val cues = mutableListOf<CapturedSubtitleCue>()
        override fun track(track: CapturedSubtitleTrack) { tracks += track }
        override fun cue(trackId: String, cue: CapturedSubtitleCue) { cues += cue }
    }

    private fun format(codecs: String) = Format.Builder()
        .setId("3").setLanguage("en").setLabel("English")
        .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(codecs)
        .build()

    @Test
    fun recordsTranscodedTextAndPassesEveryByteThrough() {
        val delegate = RecordingOutput()
        val sink = RecordingSink()
        val tap = CueTapTrackOutput(delegate, sink, fallbackId = "9")
        tap.format(format(MimeTypes.APPLICATION_SUBRIP))
        val sample = CueEncoder().encode(listOf(Cue.Builder().setText("-Marty.\n-Work with me.").build()), 1_251_000L)
        tap.sampleData(ParsableByteArray(sample), sample.size)
        tap.sampleMetadata(61_604_000L, 1, sample.size, 0, null)
        assertEquals(listOf(CapturedSubtitleTrack("3", "en", "English", MimeTypes.APPLICATION_SUBRIP)), sink.tracks)
        assertEquals(listOf(CapturedSubtitleCue(61_604L, 62_855L, "-Marty.\n-Work with me.")), sink.cues)
        assertArrayEquals(sample, delegate.bytes.toByteArray())
        assertEquals(1, delegate.samples)
    }

    @Test
    fun ignoresPictureTracks() {
        val sink = RecordingSink()
        val tap = CueTapTrackOutput(RecordingOutput(), sink, fallbackId = "4")
        tap.format(format("application/pgs"))
        val picture = CueEncoder().encode(
            listOf(Cue.Builder().setBitmap(android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)).build()),
            1_000_000L,
        )
        tap.sampleData(ParsableByteArray(picture), picture.size)
        tap.sampleMetadata(0L, 1, picture.size, 0, null)
        assertTrue(sink.tracks.isEmpty())
        assertTrue(sink.cues.isEmpty())
    }

    @Test
    fun recordsWhereEachLineIsDrawn() {
        val sink = RecordingSink()
        val tap = CueTapTrackOutput(RecordingOutput(), sink, fallbackId = "9")
        tap.format(format(MimeTypes.APPLICATION_SUBRIP))
        // A {\an8} sign as Media3's SRT parser builds it, then dialogue with no position of its own.
        val sign = Cue.Builder().setText("SIGN")
            .setLine(0.08f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setPosition(0.5f).setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            .build()
        val dialogue = Cue.Builder().setText("Dialogue").build()
        for ((index, cues) in listOf(listOf(sign), listOf(dialogue), listOf(sign, dialogue)).withIndex()) {
            val sample = CueEncoder().encode(cues, 1_000_000L)
            tap.sampleData(ParsableByteArray(sample), sample.size)
            tap.sampleMetadata(index * 2_000_000L, 1, sample.size, 0, null)
        }
        assertEquals(
            listOf(
                subtitlePlacement(SUBTITLE_THIRD_START, SUBTITLE_THIRD_MIDDLE),
                SUBTITLE_PLACEMENT_DEFAULT,
                // Lines in two places in one sample count as the default place.
                SUBTITLE_PLACEMENT_DEFAULT,
            ),
            sink.cues.map(CapturedSubtitleCue::placement),
        )
    }
}
