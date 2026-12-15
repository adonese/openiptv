@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.DataReader
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.TsPayloadReader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResilientAc3ReaderTest {
    private val baseline get() = InstrumentationRegistry.getArguments().getString("ac3Baseline") == "true"

    @Test fun validAc3AndEac3KeepEveryByteChannelAndTimestampAcrossArbitraryChunks() {
        for (codec in listOf("ac3", "eac3")) for (chunk in listOf(1, 2, 5, 127, 188, 4096, 65536)) {
            val bytes = asset("dolby-silence.$codec")
            val output = read(bytes, chunk)
            assertArrayEquals("$codec, chunks=$chunk", bytes, output.bytes.toByteArray())
            assertTrue(output.samples.size >= 8)
            assertEquals(if (codec == "ac3") MimeTypes.AUDIO_AC3 else MimeTypes.AUDIO_E_AC3, output.formats.single().sampleMimeType)
            assertEquals(6, output.formats.single().channelCount)
            assertEquals(48000, output.formats.single().sampleRate)
            assertEquals(List(output.samples.size) { 1_000_000L + it * 32_000L }, output.samples.map { it.first })
        }
    }

    @Test fun corruptAc3FrameSizeAndReservedSampleRateRecoverWithoutPublishingInvalidFormats() {
        val valid = asset("dolby-silence.ac3")
        for (header in listOf(
            byteArrayOf(0x0b, 0x77, 0, 0, 58, 0x40), // Captured failure: bitrate table index 29, length 19.
            byteArrayOf(0x0b, 0x77, 0, 0, 0xc0.toByte(), 0x40), // Captured null MIME/sample-rate failure.
            byteArrayOf(0x0b, 0x77, 0, 0, 0, 0xf8.toByte()), // Reserved bitstream ID.
        )) for (chunk in listOf(1, 7, 128, 4096)) {
            // The next real sync word is inside what the old reader treats as its 128-byte header.
            val output = read(header + valid, chunk)
            assertArrayEquals(valid, output.bytes.toByteArray())
            assertEquals(MimeTypes.AUDIO_AC3, output.formats.single().sampleMimeType)
            assertEquals(48000, output.formats.single().sampleRate)
        }
    }

    @Test fun invalidEac3StreamTypeSampleRateAndShortHeaderResynchronize() {
        val valid = asset("dolby-silence.eac3")
        for (header in listOf(
            byteArrayOf(0x0b, 0x77, 0xc0.toByte(), 3, 0x30, 0x80.toByte(), 0, 0),
            byteArrayOf(0x0b, 0x77, 0, 3, 0xf0.toByte(), 0x80.toByte(), 0, 0),
            byteArrayOf(0x0b, 0x77, 0, 3, 0x3f, 0x87.toByte(), 0xff.toByte(), 0xff.toByte()),
        )) {
            val output = read(header + valid, 3)
            assertArrayEquals(valid, output.bytes.toByteArray())
            assertEquals(MimeTypes.AUDIO_E_AC3, output.formats.single().sampleMimeType)
        }
    }

    @Test fun timestampInAPesThatContinuesAFrameAppliesToTheNextFrame() {
        val bytes = asset("dolby-silence.ac3")
        val size = Ac3Util.parseAc3SyncframeSize(bytes)
        val output = RecordingOutput()
        val reader = reader(output)
        reader.packetStarted(1_000_000L, 0)
        reader.consume(ParsableByteArray(bytes.copyOfRange(0, size / 2)))
        reader.packetStarted(2_000_000L, 0)
        reader.consume(ParsableByteArray(bytes.copyOfRange(size / 2, size * 2)))
        assertEquals(listOf(1_000_000L, 2_000_000L), output.audio().samples.map { it.first })
    }

    @Test fun missingPesTimestampRetainsAudioClockAndSeekDiscardsPartialFrames() {
        val bytes = asset("dolby-silence.ac3")
        val size = Ac3Util.parseAc3SyncframeSize(bytes)
        val output = RecordingOutput()
        val reader = reader(output)
        reader.packetStarted(1_000_000L, 0)
        reader.consume(ParsableByteArray(bytes.copyOfRange(0, size)))
        reader.packetStarted(C.TIME_UNSET, 0)
        reader.consume(ParsableByteArray(bytes.copyOfRange(size, size * 2)))
        reader.consume(ParsableByteArray(bytes.copyOfRange(0, 100)))
        reader.seek()
        reader.packetStarted(9_000_000L, 0)
        reader.consume(ParsableByteArray(bytes.copyOfRange(0, size)))
        assertEquals(listOf(1_000_000L, 1_032_000L, 9_000_000L), output.audio().samples.map { it.first })
    }

    @Test fun sustainedGarbageRemainsBoundedAndRecoversAtAFragmentedSyncWord() {
        val valid = asset("dolby-silence.ac3")
        val output = read(ByteArray(131_071) { 0x0b } + valid, 4096)
        assertArrayEquals(valid, output.bytes.toByteArray())
    }

    @Test fun corruptAndTruncatedFrameBodiesResynchronizeWithoutForwardingDamagedSamples() {
        for (codec in listOf("ac3", "eac3")) {
            val valid = asset("dolby-silence.$codec")
            val size = Ac3Util.parseAc3SyncframeSize(valid)
            val damaged = valid.copyOfRange(0, size).apply { this[size / 2] = (this[size / 2].toInt() xor 1).toByte() }
            for (prefix in listOf(damaged, valid.copyOfRange(0, size / 2))) {
                val output = read(prefix + valid, 127)
                assertArrayEquals(valid, output.bytes.toByteArray())
            }
        }
    }

    @Test fun oneBytePesPacketsKeepTimestampsAtTheFrameStartDuringSustainedInput() {
        val bytes = asset("dolby-silence.eac3")
        val size = Ac3Util.parseAc3SyncframeSize(bytes)
        val output = RecordingOutput()
        val reader = reader(output)
        repeat(8) { pass ->
            bytes.forEachIndexed { index, value ->
                reader.packetStarted(1_000_000L + pass * bytes.size + index, 0)
                reader.consume(ParsableByteArray(byteArrayOf(value)))
            }
        }
        assertEquals(List(64) { 1_000_000L + it * size }, output.audio().samples.map { it.first })
    }

    @Test fun progressiveTsUsesTheResilientReaderAndPreservesAudioAfterDamage() = extractTs(hls = false)
    @Test fun hlsTsUsesTheResilientReaderAndPreservesAudioAfterDamage() = extractTs(hls = true)

    @Test fun bufferStallClassificationSurvivesMediaControllerSerialization() {
        val error = PlaybackException("Unexpected runtime error",
            StuckPlayerException(StuckPlayerException.STUCK_BUFFERING_NOT_LOADING, 4_000),
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
        assertTrue(error.isRecoverableBufferStall())
        assertTrue(PlaybackException.fromBundle(error.toBundle()).isRecoverableBufferStall())
        for (type in listOf(StuckPlayerException.STUCK_SUPPRESSED, StuckPlayerException.STUCK_PLAYING_NOT_ENDING)) {
            val other = PlaybackException("Unexpected runtime error", StuckPlayerException(type, 4000), PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
            assertFalse(other.isRecoverableBufferStall())
            assertFalse(PlaybackException.fromBundle(other.toBundle()).isRecoverableBufferStall())
        }
        assertFalse(PlaybackException("Decoder failure", IllegalStateException("Sample MIME type is null."), PlaybackException.ERROR_CODE_DECODING_FAILED).isRecoverableBufferStall())
        assertFalse(PlaybackException("HTTP failure", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS).isRecoverableBufferStall())
    }

    private fun extractTs(hls: Boolean) {
        val bytes = asset("dolby-ac3.ts")
        val sync = (0..bytes.size - 6).first { i ->
            bytes[i] == 0x0b.toByte() && bytes[i + 1] == 0x77.toByte() &&
                ((bytes[i + 5].toInt() and 0xff) ushr 3) == 8 && i % 188 < 182
        }
        bytes[sync + 4] = ((bytes[sync + 4].toInt() and 0xc0) or 58).toByte()
        val input = input(bytes)
        val output = RecordingOutput()
        if (hls) {
            val factory = if (baseline) DefaultHlsExtractorFactory() else IptvHlsExtractorFactory()
            val extractor = factory.createExtractor(Uri.parse("https://example.test/segment.ts"), Format.Builder().build(), null, TimestampAdjuster(0), emptyMap(), input, PlayerId.UNSET)
            extractor.init(output)
            var reads = 0
            while (extractor.read(input)) check(++reads < 10_000)
        } else {
            val factory = if (baseline) DefaultExtractorsFactory() else IptvExtractorsFactory()
            val extractor = factory.createExtractors().first { it is androidx.media3.extractor.ts.TsExtractor }
            extractor.init(output)
            val position = PositionHolder()
            var reads = 0
            while (true) {
                val result = extractor.read(input, position)
                if (result == Extractor.RESULT_END_OF_INPUT) break
                assertEquals(Extractor.RESULT_CONTINUE, result)
                check(++reads < 10_000)
            }
        }
        val audio = output.audio()
        assertTrue("Dolby audio must continue after the corrupt frame", audio.samples.size >= 90)
        assertTrue(audio.formats.all { it.sampleMimeType == MimeTypes.AUDIO_AC3 && it.sampleRate == 48000 })
        assertTrue(audio.samples.last().first - audio.samples.first().first > 2_800_000L)
    }

    private fun read(bytes: ByteArray, chunk: Int): RecordingTrack {
        val output = RecordingOutput()
        val reader = reader(output)
        reader.packetStarted(1_000_000L, 0)
        var position = 0
        while (position < bytes.size) {
            val end = minOf(bytes.size, position + chunk)
            reader.consume(ParsableByteArray(bytes.copyOfRange(position, end)))
            position = end
        }
        reader.packetFinished(true)
        return output.audio()
    }

    private fun reader(output: RecordingOutput): ElementaryStreamReader =
        (if (baseline) Ac3Reader(MimeTypes.VIDEO_MP2T) else ResilientAc3Reader()).apply {
            createTracks(output, TsPayloadReader.TrackIdGenerator(257, 1))
        }

    private fun asset(name: String) = InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }

    private fun input(bytes: ByteArray): DefaultExtractorInput {
        val stream = ByteArrayInputStream(bytes)
        return DefaultExtractorInput(DataReader { target, offset, length -> stream.read(target, offset, length) }, 0, C.LENGTH_UNSET.toLong())
    }

    private class RecordingOutput : ExtractorOutput {
        val tracks = mutableMapOf<Int, Pair<Int, RecordingTrack>>()
        override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { type to RecordingTrack() }.second
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
        fun audio() = tracks.values.single { it.first == C.TRACK_TYPE_AUDIO }.second
    }

    private class RecordingTrack : TrackOutput {
        val formats = mutableListOf<Format>()
        val samples = mutableListOf<Pair<Long, Int>>()
        val bytes = ByteArrayOutputStream()
        override fun format(format: Format) { formats += format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            error("The TS readers supply parsed bytes")
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val copy = ByteArray(length)
            data.readBytes(copy, 0, length)
            bytes.write(copy)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples += timeUs to size
        }
    }
}
