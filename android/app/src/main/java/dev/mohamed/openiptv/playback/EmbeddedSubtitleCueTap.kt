@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueDecoder
import dev.mohamed.openiptv.subtitle.SUBTITLE_PLACEMENT_DEFAULT
import dev.mohamed.openiptv.subtitle.subtitlePlacement
import java.util.Locale

/** One embedded subtitle track as its container declared it. [codecs] is the original subtitle MIME type. */
internal data class CapturedSubtitleTrack(
    val id: String,
    val language: String,
    val label: String,
    val codecs: String,
) {
    /** Text the model can translate; bitmap tracks (PGS, VobSub, DVB) are pictures. */
    val isText: Boolean get() = isTextSubtitleMimeType(codecs)
}

/**
 * One timed line read from an embedded track, ahead of the playhead. [placement] is where on
 * screen it is drawn (see subtitlePlacement), so a sign at the top is not taken for a line over
 * the dialogue at the bottom.
 */
data class CapturedSubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val placement: Int = SUBTITLE_PLACEMENT_DEFAULT,
)

/**
 * One decoded cue sample. [endMs] is null when the format keeps a line on screen until the next
 * sample replaces it, as MP4 text (tx3g, WebVTT in MP4) does; an empty [text] clears the screen.
 */
internal data class DecodedCueSample(
    val startMs: Long,
    val endMs: Long?,
    val text: String,
    val placement: Int = SUBTITLE_PLACEMENT_DEFAULT,
)

/** The longest a line without its own end stays on screen before the next sample ends it. */
internal const val MAX_OPEN_CUE_MS = 15_000L

/** How long the last open line of a stream lasts when nothing after it ends it. */
internal const val LAST_OPEN_CUE_MS = 4_000L

private val TEXT_SUBTITLE_MIME_TYPES = setOf(
    MimeTypes.APPLICATION_SUBRIP, MimeTypes.TEXT_SSA, MimeTypes.TEXT_VTT, MimeTypes.APPLICATION_TX3G,
    MimeTypes.APPLICATION_TTML, MimeTypes.APPLICATION_MP4VTT, "text/x-ass",
)

internal fun isTextSubtitleMimeType(mimeType: String): Boolean =
    mimeType.trim().lowercase(Locale.ROOT) in TEXT_SUBTITLE_MIME_TYPES

/** Collapses a cue to the text the catalog stores: no carriage returns, lines right-trimmed, no blank lines. */
internal fun normalizedSubtitleCueText(text: String): String = text.replace("\r", "")
    .lineSequence()
    .map { it.trimEnd() }
    .filter { it.isNotBlank() }
    .joinToString("\n")
    .trim()

/**
 * Every text line the main player's extractors read for the current playback, per embedded track.
 * Extraction runs ahead of the picture, so a line is here 15–50 s before it is shown, for every
 * text track whether selected or not. Only the playback's own reads feed it: the provider allows
 * one stream connection, so nothing ever opens a second read to find subtitles.
 */
internal object EmbeddedSubtitleCues {
    private const val MAX_CUES_PER_TRACK = 6_000
    private const val MAX_TRACKS = 32

    private class TrackCues(var track: CapturedSubtitleTrack) {
        val cues = LinkedHashMap<Triple<Long, Long, String>, CapturedSubtitleCue>()
    }

    private val lock = Any()
    private var generation = 0L
    private val tracks = LinkedHashMap<String, TrackCues>()
    @Volatile var version = 0L
        private set

    /** Starts a new playback; lines read for an earlier one are dropped and late ones ignored. */
    fun reset(newGeneration: Long) = synchronized(lock) {
        generation = newGeneration
        tracks.clear()
        version++
    }

    fun generation(): Long = synchronized(lock) { generation }

    fun recordTrack(forGeneration: Long, track: CapturedSubtitleTrack) = synchronized(lock) {
        if (forGeneration != generation) return
        val existing = tracks[track.id]
        if (existing != null) {
            existing.track = track
        } else if (tracks.size < MAX_TRACKS) {
            tracks[track.id] = TrackCues(track)
            version++
        }
    }

    fun record(forGeneration: Long, trackId: String, cue: CapturedSubtitleCue) = synchronized(lock) {
        if (forGeneration != generation) return
        val entry = tracks[trackId] ?: return
        if (entry.cues.size >= MAX_CUES_PER_TRACK) return
        val key = Triple(cue.startMs, cue.endMs, cue.text)
        if (entry.cues.putIfAbsent(key, cue) == null) version++
    }

    fun tracks(): List<CapturedSubtitleTrack> = synchronized(lock) { tracks.values.map { it.track } }

    /** The lines read so far for [trackId], in start order. */
    fun cues(trackId: String): List<CapturedSubtitleCue> {
        // Copy under the lock and sort outside it, so the extractor recording a line never waits on a sort.
        val copy = synchronized(lock) { tracks[trackId]?.cues?.values?.let(::ArrayList) } ?: return emptyList()
        copy.sortWith(CUE_START_ORDER)
        return copy
    }

    private val CUE_START_ORDER = compareBy<CapturedSubtitleCue>({ it.startMs }, { it.endMs })
}

/**
 * The captured track that is the player's [Format] for a text track: same id when the container
 * gave one, otherwise the same language and label.
 */
internal fun capturedSubtitleTrackFor(
    id: String,
    language: String,
    label: String,
    tracks: List<CapturedSubtitleTrack> = EmbeddedSubtitleCues.tracks(),
): CapturedSubtitleTrack? {
    if (id.isNotBlank()) {
        tracks.firstOrNull { it.id == id }?.let { return it }
        // The player may prefix a track group id ("0:3") to the container's own id.
        tracks.firstOrNull { it.id == id.substringAfterLast(':') }?.let { return it }
    }
    val sameIdentity = tracks.filter {
        it.language.equals(language, ignoreCase = true) && it.label.equals(label, ignoreCase = true)
    }
    return sameIdentity.singleOrNull()
}

/** Receives what one extractor's text tracks read. Implementations must never throw into playback. */
internal interface SubtitleCueSink {
    fun track(track: CapturedSubtitleTrack)
    fun cue(trackId: String, cue: CapturedSubtitleCue)
}

internal class EmbeddedSubtitleCueStoreSink(private val generation: Long) : SubtitleCueSink {
    override fun track(track: CapturedSubtitleTrack) = EmbeddedSubtitleCues.recordTrack(generation, track)
    override fun cue(trackId: String, cue: CapturedSubtitleCue) = EmbeddedSubtitleCues.record(generation, trackId, cue)
}

/** Passes every call through, giving the output a tap on its text tracks. */
internal class CueTapExtractor(
    private val delegate: Extractor,
    private val sink: SubtitleCueSink,
) : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.sniffFailureDetails
    private var output: CueTapExtractorOutput? = null

    override fun init(output: ExtractorOutput) {
        val tapped = CueTapExtractorOutput(output, sink)
        this.output = tapped
        delegate.init(tapped)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val result = delegate.read(input, seekPosition)
        if (result == Extractor.RESULT_END_OF_INPUT) output?.endOfInput()
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        // A line left open before the jump has no known end; the read after the seek finds it again.
        output?.seek()
        delegate.seek(position, timeUs)
    }
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

internal class CueTapExtractorOutput(
    private val delegate: ExtractorOutput,
    private val sink: SubtitleCueSink,
) : ExtractorOutput {
    private val textOutputs = HashMap<Int, CueTapTrackOutput>()

    fun seek() = textOutputs.values.forEach(CueTapTrackOutput::seek)

    fun endOfInput() = textOutputs.values.forEach(CueTapTrackOutput::endOfInput)

    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        if (type != C.TRACK_TYPE_TEXT) return output
        return textOutputs.getOrPut(id) { CueTapTrackOutput(output, sink, fallbackId = id.toString()) }
    }

    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

/**
 * Forwards everything unchanged and, for text transcoded during extraction (Media3 cue samples),
 * decodes each sample into a timed line for [sink].
 */
internal class CueTapTrackOutput(
    private val delegate: TrackOutput,
    private val sink: SubtitleCueSink,
    private val fallbackId: String,
    private val decode: (timeUs: Long, bytes: ByteArray, offset: Int, length: Int) -> DecodedCueSample? =
        Media3CueSampleDecoder()::decode,
) : TrackOutput {
    private var assembler: CueSampleAssembler? = null
    private var trackEndMs: Long? = null

    fun seek() {
        runCatching { assembler?.dropOpen() }
    }

    fun endOfInput() {
        runCatching { assembler?.closeOpen(trackEndMs) }
    }

    override fun format(format: Format) {
        assembler = null
        if (format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) {
            val track = CapturedSubtitleTrack(
                id = format.id?.takeIf(String::isNotBlank) ?: fallbackId,
                language = format.language.orEmpty(),
                label = format.label.orEmpty(),
                codecs = format.codecs.orEmpty(),
            )
            if (track.isText) {
                assembler = CueSampleAssembler(track.id, sink, decode)
                runCatching { sink.track(track) }
            }
        }
        delegate.format(format)
    }

    override fun durationUs(durationUs: Long) {
        trackEndMs = durationUs.takeIf { it != C.TIME_UNSET && it > 0L }?.div(1_000L)
        delegate.durationUs(durationUs)
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int =
        sampleData(input, length, allowEndOfInput, TrackOutput.SAMPLE_DATA_PART_MAIN)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        // Transcoded cues always arrive as byte arrays; anything else passes through untapped.
        assembler?.discard()
        return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
    }

    override fun sampleData(data: ParsableByteArray, length: Int) =
        sampleData(data, length, TrackOutput.SAMPLE_DATA_PART_MAIN)

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) assembler?.append(data.data, data.position, length)
        delegate.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        assembler?.sample(timeUs, size, offset)
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}

/**
 * Rebuilds samples from the bytes a track output receives: a sample is the [sample] size bytes
 * that end offset bytes before the last byte appended. Never throws into playback.
 */
internal class CueSampleAssembler(
    private val trackId: String,
    private val sink: SubtitleCueSink,
    private val decode: (timeUs: Long, bytes: ByteArray, offset: Int, length: Int) -> DecodedCueSample?,
) {
    private var buffer = ByteArray(0)
    private var length = 0
    /** A line whose end is the start of the next sample (MP4 text tracks). */
    private var open: DecodedCueSample? = null

    fun append(bytes: ByteArray, offset: Int, count: Int) {
        if (count <= 0) return
        ensureCapacity(length + count)
        System.arraycopy(bytes, offset, buffer, length, count)
        length += count
    }

    fun discard() {
        length = 0
    }

    fun sample(timeUs: Long, size: Int, offset: Int) {
        val end = length - offset
        val start = end - size
        if (start >= 0 && size > 0) {
            runCatching { decode(timeUs, buffer, start, size)?.let(::deliver) }
        }
        // Bytes after this sample belong to the next one.
        if (offset in 1..length) System.arraycopy(buffer, end, buffer, 0, offset)
        length = offset.coerceIn(0, length)
    }

    private fun deliver(sample: DecodedCueSample) {
        open?.let { previous ->
            // The next sample ends an open line; an earlier one means the reader jumped back.
            if (sample.startMs > previous.startMs) {
                emit(previous.startMs, minOf(sample.startMs, previous.startMs + MAX_OPEN_CUE_MS), previous.text, previous.placement)
            }
            open = null
        }
        if (sample.text.isEmpty()) return
        val end = sample.endMs
        if (end != null) emit(sample.startMs, end, sample.text, sample.placement) else open = sample
    }

    /** Ends the open line at the end of the stream: at the track's end when known, else shortly after. */
    fun closeOpen(trackEndMs: Long?) {
        val previous = open ?: return
        open = null
        val fallback = previous.startMs + LAST_OPEN_CUE_MS
        emit(
            previous.startMs,
            trackEndMs?.takeIf { it > previous.startMs }?.let { minOf(it, fallback) } ?: fallback,
            previous.text,
            previous.placement,
        )
    }

    fun dropOpen() {
        open = null
    }

    private fun emit(startMs: Long, endMs: Long, text: String, placement: Int) {
        runCatching { sink.cue(trackId, CapturedSubtitleCue(startMs, endMs.coerceAtLeast(startMs + 1L), text, placement)) }
    }

    private fun ensureCapacity(required: Int) {
        if (required <= buffer.size) return
        buffer = buffer.copyOf(maxOf(required, buffer.size * 2, 256))
    }
}

/** Decodes one Media3 cue sample (text transcoded during extraction) into a timed line; null for pictures. */
internal class Media3CueSampleDecoder {
    private val decoder = CueDecoder()

    fun decode(timeUs: Long, bytes: ByteArray, offset: Int, length: Int): DecodedCueSample? {
        val decoded = decoder.decode(timeUs, bytes, offset, length)
        if (decoded.startTimeUs == C.TIME_UNSET) return null
        // A sample of pictures only is not text: no line, and it does not end one.
        if (decoded.cues.isNotEmpty() && decoded.cues.all { it.text == null }) return null
        val text = normalizedSubtitleCueText(decoded.cues.mapNotNull { it.text?.toString() }.joinToString("\n"))
        val startMs = (decoded.startTimeUs / 1_000L).coerceAtLeast(0L)
        // MP4 text samples carry no duration: the line lasts until the next sample.
        val endMs = decoded.durationUs.takeIf { it != C.TIME_UNSET }
            ?.let { ((decoded.startTimeUs + it) / 1_000L).coerceAtLeast(startMs + 1L) }
        return DecodedCueSample(startMs, endMs, text, samplePlacement(decoded.cues))
    }

    /** Where the sample's lines are drawn; lines in different places together count as the default. */
    private fun samplePlacement(cues: List<Cue>): Int {
        var placement = -1
        for (cue in cues) {
            if (cue.text == null) continue
            val own = cue.subtitlePlacement()
            placement = if (placement == -1 || placement == own) own else SUBTITLE_PLACEMENT_DEFAULT
        }
        return if (placement == -1) SUBTITLE_PLACEMENT_DEFAULT else placement
    }
}
