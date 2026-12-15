@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.subtitle

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** A group of Media3-styled cues active in the half-open interval [startTimeMs, endTimeMs). */
data class Media3SubtitleCueGroup(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val cues: List<Cue>,
) {
    init {
        require(startTimeMs >= 0L) { "A subtitle cue cannot start before zero" }
        require(endTimeMs > startTimeMs) { "A subtitle cue must have a positive duration" }
        require(cues.isNotEmpty()) { "A subtitle cue group cannot be empty" }
    }
}

/**
 * Parsed subtitle data whose [activeCuesAt] result can be passed straight to
 * `SubtitleView.setCues`.
 */
class ParsedMedia3Subtitle internal constructor(
    val format: SubtitleFormat,
    cueGroups: List<Media3SubtitleCueGroup>,
) {
    val cueGroups: List<Media3SubtitleCueGroup> = cueGroups.toList()

    private val timeline = SubtitleCueTimelineIndex(
        startTimesMs = LongArray(this.cueGroups.size) { this.cueGroups[it].startTimeMs },
        endTimesMs = LongArray(this.cueGroups.size) { this.cueGroups[it].endTimeMs },
    )

    /**
     * Returns every styled cue active at [playbackPositionMs], each line once and with lines that
     * would cover each other stacked. A positive [delayMs] displays subtitles later; a negative
     * value displays them earlier. When [alignment] is present, [playbackPositionMs] is mapped
     * through the synced stream timeline first, with [delayMs] acting as an optional fine-tune on top.
     */
    fun activeCuesAt(
        playbackPositionMs: Long,
        delayMs: Long = 0L,
        alignment: SubtitleTimingAlignment? = null,
    ): List<Cue> {
        val indices = timeline.activeGroupIndicesAt(playbackPositionMs, delayMs, alignment)
        if (indices.isEmpty()) return emptyList()
        return buildList {
            indices.forEach { index -> addAll(cueGroups[index].cues) }
        }.withoutOverlappingLines()
    }

    @Volatile private var fileCheck: SubtitleFileCheck? = null
    @Volatile private var timingIndex: OnlineSubtitleTimingIndex? = null

    /** Precomputed timing fingerprint of this file for aligning against embedded stream cues. */
    internal fun timingIndex(): OnlineSubtitleTimingIndex = timingIndex ?: run {
        val lines = ArrayList<SubtitleCheckLine>(cueGroups.size)
        cueGroups.forEach { group ->
            group.cues.forEach { cue ->
                val text = cue.text ?: return@forEach
                lines += SubtitleCheckLine(group.startTimeMs, group.endTimeMs, text, cue.subtitlePlacement())
            }
        }
        val joined = if (format == SubtitleFormat.WEBVTT) lines.joinedAcrossSlices() else lines
        val allSpans = ArrayList<SubtitleTimeSpan>(joined.size)
        val speechSpans = ArrayList<SubtitleTimeSpan>(joined.size)
        for (line in joined) {
            if (line.startMs < 0L || line.endMs <= line.startMs) continue
            val span = SubtitleTimeSpan(line.startMs, line.endMs)
            allSpans += span
            if (!isNonSpeechSdhCue(line.text)) speechSpans += span
        }
        val chosen = if (speechSpans.size >= MIN_ALIGNMENT_CUES && speechSpans.size * 2 >= allSpans.size) {
            speechSpans
        } else {
            allSpans
        }
        OnlineSubtitleTimingIndex.build(chosen)
    }.also { timingIndex = it }

    /** [checkFile]'s answer once it has run. It never does the work, so the main thread may ask. */
    val checkedFile: SubtitleFileCheck? get() = fileCheck

    /**
     * Looks for lines this file shows over each other. Playback never calls it: the Subtitles
     * dialog runs it off the main thread the first time it shows this file, and it is kept here.
     */
    fun checkFile(): SubtitleFileCheck = fileCheck ?: run {
        val lines = ArrayList<SubtitleCheckLine>(cueGroups.size)
        cueGroups.forEach { group ->
            group.cues.forEach { cue ->
                val text = cue.text ?: return@forEach
                lines += SubtitleCheckLine(group.startTimeMs, group.endTimeMs, text, cue.subtitlePlacement())
            }
        }
        // SRT arrives one group per line; WebVTT as time slices holding every line then on screen.
        SubtitleFileChecker.check(if (format == SubtitleFormat.WEBVTT) lines.joinedAcrossSlices() else lines)
    }.also { fileCheck = it }
}

/**
 * The part of the screen Media3's SubtitlePainter draws this line in. A line without a position
 * of its own (most SRT) goes to the bottom centre, so two of them at once are drawn over each other.
 */
internal fun Cue.subtitlePlacement(): Int {
    val vertical = when {
        line == Cue.DIMEN_UNSET -> SUBTITLE_THIRD_END
        // Line numbers count from the top when positive and from the bottom when negative.
        lineType == Cue.LINE_TYPE_NUMBER -> if (line < 0f) SUBTITLE_THIRD_END else SUBTITLE_THIRD_START
        else -> subtitleScreenThird(line)
    }
    val horizontal = if (position == Cue.DIMEN_UNSET) SUBTITLE_THIRD_MIDDLE else subtitleScreenThird(position)
    return subtitlePlacement(vertical, horizontal)
}

/** Converts normalized SRT and WebVTT files to Media3's fully styled cue representation. */
object Media3SubtitleParser {
    /** Matches the normalized subtitle payload limit enforced by the download/cache layer. */
    const val MAX_INPUT_BYTES: Int = 4 * 1024 * 1024

    private const val MAX_OUTPUT_CUE_GROUPS: Int = 50_000

    private val parserFactory = DefaultSubtitleParserFactory()

    /** Parses the normalized UTF-8 text carried by a downloaded subtitle artifact. */
    fun parse(artifact: SubtitleDownloadArtifact): ParsedMedia3Subtitle {
        if (artifact.text.length > MAX_INPUT_BYTES) inputTooLarge()
        return parse(artifact.text.toByteArray(Charsets.UTF_8), artifact.format)
    }

    /** Reads and parses a normalized local subtitle file without ever reading past the size limit. */
    fun parse(file: File, format: SubtitleFormat): ParsedMedia3Subtitle {
        if (!file.isFile) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "The selected subtitle file is no longer available",
            )
        }
        if (file.length() > MAX_INPUT_BYTES) inputTooLarge()
        val bytes = try {
            file.inputStream().use { readBounded(it, MAX_INPUT_BYTES) }
        } catch (error: SubtitleProviderException) {
            throw error
        } catch (error: FileNotFoundException) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "The selected subtitle file is no longer available",
            )
        } catch (error: IOException) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.STORAGE,
                "Unable to read the selected subtitle file",
            )
        }
        return parse(bytes, format)
    }

    /** Parses an already-normalized subtitle payload. */
    fun parse(bytes: ByteArray, format: SubtitleFormat): ParsedMedia3Subtitle {
        if (bytes.size > MAX_INPUT_BYTES) inputTooLarge()
        val media3Format = Format.Builder()
            .setSampleMimeType(mimeTypeFor(format))
            .build()
        if (!parserFactory.supportsFormat(media3Format)) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.UNSUPPORTED_FORMAT,
                "OpenIPTV cannot render this subtitle format",
            )
        }

        val parsedGroups = ArrayList<Media3SubtitleCueGroup>()
        try {
            parserFactory.create(media3Format).parse(
                bytes,
                0,
                bytes.size,
                SubtitleParser.OutputOptions.allCues(),
                Consumer { cuesWithTiming ->
                    cuesWithTiming.toCueGroupOrNull()?.let { group ->
                        if (parsedGroups.size >= MAX_OUTPUT_CUE_GROUPS) {
                            throw SubtitleProviderException(
                                SubtitleProviderErrorCode.INVALID_RESPONSE,
                                "The subtitle contains too many timed cue groups",
                            )
                        }
                        parsedGroups += group
                    }
                },
            )
        } catch (error: SubtitleProviderException) {
            throw error
        } catch (error: RuntimeException) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.INVALID_RESPONSE,
                "The downloaded subtitle could not be parsed",
            )
        }

        if (parsedGroups.isEmpty()) {
            throw SubtitleProviderException(
                SubtitleProviderErrorCode.INVALID_RESPONSE,
                "The downloaded subtitle does not contain any playable cues",
            )
        }
        return ParsedMedia3Subtitle(
            format = format,
            // Kotlin's stable sort retains Media3/source ordering for cues with the same start.
            cueGroups = parsedGroups.sortedBy(Media3SubtitleCueGroup::startTimeMs),
        )
    }

    /** MIME type understood by Media3's [DefaultSubtitleParserFactory] for [format]. */
    fun mimeTypeFor(format: SubtitleFormat): String = when (format) {
        SubtitleFormat.SRT -> MimeTypes.APPLICATION_SUBRIP
        SubtitleFormat.WEBVTT -> MimeTypes.TEXT_VTT
    }

    private fun CuesWithTiming.toCueGroupOrNull(): Media3SubtitleCueGroup? {
        if (startTimeUs < 0L || durationUs <= 0L || cues.isEmpty()) return null
        val startTimeMs = startTimeUs / 1_000L
        val endTimeMs = endTimeUs / 1_000L
        if (endTimeMs <= startTimeMs) return null
        return Media3SubtitleCueGroup(
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
            cues = cues.map(Cue::withSubtitleTextDirection),
        )
    }

    private fun inputTooLarge(): Nothing = throw SubtitleProviderException(
        SubtitleProviderErrorCode.DOWNLOAD_TOO_LARGE,
        "The normalized subtitle is larger than OpenIPTV's safety limit",
    )
}

/** Pure timeline index kept independent of Android/Media3 runtime behavior for local unit tests. */
internal class SubtitleCueTimelineIndex(
    private val startTimesMs: LongArray,
    private val endTimesMs: LongArray,
) {
    private val maximumEndThroughIndexMs = LongArray(endTimesMs.size)

    init {
        require(startTimesMs.size == endTimesMs.size)
        var maximumEnd = Long.MIN_VALUE
        startTimesMs.indices.forEach { index ->
            require(startTimesMs[index] >= 0L && endTimesMs[index] > startTimesMs[index])
            if (index > 0) require(startTimesMs[index] >= startTimesMs[index - 1])
            maximumEnd = maxOf(maximumEnd, endTimesMs[index])
            maximumEndThroughIndexMs[index] = maximumEnd
        }
    }

    fun activeGroupIndicesAt(
        playbackPositionMs: Long,
        delayMs: Long,
        alignment: SubtitleTimingAlignment? = null,
    ): IntArray {
        if (startTimesMs.isEmpty()) return EMPTY_INDICES
        val sourcePositionMs = alignment?.onlinePositionMs(playbackPositionMs, delayMs)
            ?: subtitleSourcePositionMs(playbackPositionMs, delayMs)
        var index = lastStartAtOrBefore(sourcePositionMs)
        if (index < 0 || maximumEndThroughIndexMs[index] <= sourcePositionMs) return EMPTY_INDICES

        // Most frames contain one or two groups, even near the end of a long film. Grow by
        // actual overlaps instead of allocating space for every cue that has already started
        // on each 50 ms poll. The prefix end bound still finds older, long-running overlaps.
        var descendingMatches = IntArray(minOf(4, index + 1))
        var matchCount = 0
        while (index >= 0 && maximumEndThroughIndexMs[index] > sourcePositionMs) {
            if (endTimesMs[index] > sourcePositionMs) {
                if (matchCount == descendingMatches.size) {
                    descendingMatches = descendingMatches.copyOf(descendingMatches.size * 2)
                }
                descendingMatches[matchCount++] = index
            }
            index--
        }
        val matches = if (matchCount == descendingMatches.size) descendingMatches else descendingMatches.copyOf(matchCount)
        matches.reverse()
        return matches
    }

    private fun lastStartAtOrBefore(positionMs: Long): Int {
        var low = 0
        var high = startTimesMs.lastIndex
        var result = -1
        while (low <= high) {
            val middle = (low + high).ushr(1)
            if (startTimesMs[middle] <= positionMs) {
                result = middle
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        return result
    }

    private companion object {
        val EMPTY_INDICES = IntArray(0)
    }
}

internal fun subtitleSourcePositionMs(playbackPositionMs: Long, delayMs: Long): Long {
    val normalizedDelay = normalizeSubtitleDelayMs(delayMs)
    return when {
        normalizedDelay > 0L && playbackPositionMs < Long.MIN_VALUE + normalizedDelay -> Long.MIN_VALUE
        normalizedDelay < 0L && playbackPositionMs > Long.MAX_VALUE + normalizedDelay -> Long.MAX_VALUE
        else -> playbackPositionMs - normalizedDelay
    }
}
