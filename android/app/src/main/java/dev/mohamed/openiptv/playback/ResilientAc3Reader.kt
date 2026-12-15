@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.TsPayloadReader

/**
 * Frames Dolby audio before passing its header to Media3's AC-3/E-AC-3/JOC parser.
 *
 * A sync word alone is not a frame: damaged TS payloads can contain 0B77 followed by
 * reserved sample rates or frame sizes. Never publish that invalid Format, and scan
 * the buffered bytes again so a good frame inside a rejected header is not lost.
 * Each track retains one 4 KiB compressed frame and a fixed 32 KiB timestamp map.
 * Even one-byte PES packets cannot grow a queue. No decoded audio is retained here.
 */
internal class ResilientAc3Reader(
    private val language: String? = null,
    private val roleFlags: Int = 0,
) : ElementaryStreamReader {
    private val buffer = ByteArray(MAX_FRAME_BYTES)
    // One timestamp slot per possible byte boundary avoids per-PES allocations and
    // preserves timing even when a damaged frame contains many new PES boundaries.
    private val timestamps = LongArray(MAX_FRAME_BYTES) { C.TIME_UNSET }
    private val frameBits = ParsableBitArray(buffer)
    private val frameData = ParsableByteArray(buffer)
    private var buffered = 0
    private var pendingPesTimeUs = C.TIME_UNSET
    private var pendingFrameTimeUs = C.TIME_UNSET
    private var nextTimeUs = C.TIME_UNSET
    private var format: Format? = null
    private lateinit var formatId: String
    private lateinit var output: TrackOutput

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        formatId = idGenerator.formatId
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_AUDIO)
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        if (pesTimeUs == C.TIME_UNSET) return
        // A PES may start halfway through a frame. Its timestamp belongs to the next
        // frame that starts in that PES, not the incomplete frame retained before it.
        pendingPesTimeUs = pesTimeUs
    }

    override fun consume(data: ParsableByteArray) {
        while (data.bytesLeft() > 0) {
            val count = minOf(data.bytesLeft(), buffer.size - buffered)
            check(count > 0)
            data.readBytes(buffer, buffered, count)
            timestamps.fill(C.TIME_UNSET, buffered, buffered + count)
            if (pendingPesTimeUs != C.TIME_UNSET) {
                timestamps[buffered] = pendingPesTimeUs
                pendingPesTimeUs = C.TIME_UNSET
            }
            buffered += count
            drainFrames()
        }
    }

    private fun drainFrames() {
        while (buffered >= 2) {
            var sync = 0
            while (sync + 1 < buffered &&
                !(buffer[sync] == 0x0b.toByte() && buffer[sync + 1] == 0x77.toByte())
            ) sync++
            if (sync > 0) discard(sync)
            if (buffered < HEADER_PREFIX_BYTES) return
            val size = validatedFrameSize()
            if (size < 0) {
                discard(1)
                continue
            }
            if (buffered < size) return
            // CRC-16/ANSI covers the full compressed frame after the sync word.
            // It rejects false syncs and truncated payloads before they reach a decoder.
            val info = if (hasValidChecksum(size)) parseFrameInfo(size) else null
            if (info == null) {
                discard(1)
                continue
            }
            if (timestamps[0] != C.TIME_UNSET) pendingFrameTimeUs = timestamps[0]
            timestamps[0] = C.TIME_UNSET
            if (pendingFrameTimeUs != C.TIME_UNSET) {
                nextTimeUs = pendingFrameTimeUs
                pendingFrameTimeUs = C.TIME_UNSET
            }
            if (nextTimeUs != C.TIME_UNSET) {
                publishFormat(info)
                frameData.reset(buffer, size)
                output.sampleData(frameData, size)
                output.sampleMetadata(nextTimeUs, C.BUFFER_FLAG_KEY_FRAME, size, 0, null)
                nextTimeUs += C.MICROS_PER_SECOND * info.sampleCount / info.sampleRate
            }
            discard(size)
        }
    }

    private fun validatedFrameSize(): Int {
        val bsid = (buffer[5].toInt() and 0xff) ushr 3
        if (bsid > 16) return -1
        val byte4 = buffer[4].toInt() and 0xff
        if (bsid <= 10) {
            if (byte4 ushr 6 == 3 || (byte4 and 0x3f) > 37) return -1
        } else {
            if ((buffer[2].toInt() and 0xff) ushr 6 == 3) return -1
            if (byte4 ushr 6 == 3 && ((byte4 ushr 4) and 3) == 3) return -1
        }
        return Ac3Util.parseAc3SyncframeSize(buffer).takeIf { it in 7..MAX_FRAME_BYTES } ?: -1
    }

    private fun parseFrameInfo(size: Int): Ac3Util.SyncFrameInfo? {
        val info = try {
            frameBits.reset(buffer, size)
            Ac3Util.parseAc3SyncframeInfo(frameBits)
        } catch (_: IndexOutOfBoundsException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: IllegalStateException) {
            return null
        }
        return info.takeIf {
            it.mimeType != null && it.sampleRate > 0 && it.channelCount > 0 &&
                it.frameSize == size && it.sampleCount > 0
        }
    }

    private fun publishFormat(info: Ac3Util.SyncFrameInfo) {
        val previous = format
        if (previous != null && previous.sampleMimeType == info.mimeType &&
            previous.channelCount == info.channelCount && previous.sampleRate == info.sampleRate
        ) return
        val builder = Format.Builder().setId(formatId)
            .setContainerMimeType(MimeTypes.VIDEO_MP2T)
            .setSampleMimeType(info.mimeType)
            .setChannelCount(info.channelCount).setSampleRate(info.sampleRate)
            .setLanguage(language).setRoleFlags(roleFlags).setPeakBitrate(info.bitrate)
        if (info.mimeType == MimeTypes.AUDIO_AC3) builder.setAverageBitrate(info.bitrate)
        format = builder.build().also(output::format)
    }

    private fun hasValidChecksum(size: Int): Boolean {
        var crc = 0
        for (index in 2 until size) {
            crc = ((crc shl 8) xor CRC_TABLE[((crc ushr 8) xor (buffer[index].toInt() and 0xff)) and 0xff]) and 0xffff
        }
        return crc == 0
    }

    private fun discard(count: Int) {
        for (index in 0 until count) {
            if (timestamps[index] != C.TIME_UNSET) pendingFrameTimeUs = timestamps[index]
        }
        buffered -= count
        buffer.copyInto(buffer, 0, count, count + buffered)
        timestamps.copyInto(timestamps, 0, count, count + buffered)
    }

    override fun seek() {
        buffered = 0
        pendingPesTimeUs = C.TIME_UNSET
        pendingFrameTimeUs = C.TIME_UNSET
        nextTimeUs = C.TIME_UNSET
    }

    override fun packetFinished(isEndOfInput: Boolean) = Unit

    private companion object {
        const val HEADER_PREFIX_BYTES = 6
        const val MAX_FRAME_BYTES = 4096
        // Shared 1 KiB table; polynomial x^16 + x^15 + x^2 + 1, initial remainder zero.
        val CRC_TABLE = IntArray(256) { value ->
            var crc = value shl 8
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x8005 else crc shl 1 }
            crc and 0xffff
        }
    }
}
