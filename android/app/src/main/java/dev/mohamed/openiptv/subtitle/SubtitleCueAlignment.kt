package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** One timed interval [startMs, endMs) used for subtitle timeline alignment. */
data class SubtitleTimeSpan(
    val startMs: Long,
    val endMs: Long,
) {
    init {
        require(startMs >= 0L) { "A subtitle span cannot start before zero" }
        require(endMs > startMs) { "A subtitle span must have positive duration" }
    }
}

/**
 * Standard broadcast/film frame-rate ratios between an online subtitle's clock and the stream's
 * video clock (`rate = onlineMs / videoMs`). A small tie-break penalty prefers 1:1 unless a
 * different speed fits the dialogue rhythm clearly better.
 */
internal enum class SubtitleFpsConversion(
    val rate: Double,
    val label: String,
    val priorPenalty: Double,
) {
    SAME(1.0, "", 0.0),
    FILM_23976_TO_PAL_25(25.0 / (24_000.0 / 1_001.0), "23.976→25 fps", 0.015),
    PAL_25_TO_FILM_23976((24_000.0 / 1_001.0) / 25.0, "25→23.976 fps", 0.015),
    FILM_24_TO_PAL_25(25.0 / 24.0, "24→25 fps", 0.025),
    PAL_25_TO_FILM_24(24.0 / 25.0, "25→24 fps", 0.025),
    FILM_23976_TO_FILM_24(24.0 / (24_000.0 / 1_001.0), "23.976→24 fps", 0.028),
    FILM_24_TO_FILM_23976((24_000.0 / 1_001.0) / 24.0, "24→23.976 fps", 0.028),
}

/**
 * Linear map from the stream's video clock to an online subtitle's clock around [anchorVideoMs]:
 * `onlineMs(videoMs) = anchorOnlineMs + round((videoMs - anchorVideoMs) * rate)`.
 *
 * When [rate] is 1.0, `anchorVideoMs - anchorOnlineMs` follows the same sign convention as
 * [subtitleSourcePositionMs] (positive shows subtitles later).
 */
data class SubtitleTimingAlignment(
    val anchorVideoMs: Long,
    val anchorOnlineMs: Long,
    val rate: Double = 1.0,
    val rateLabel: String = "",
    val confidence: Double = 0.0,
) {
    /** Effective shift at [videoMs]: positive displays subtitles later than their raw timestamps. */
    fun effectiveDelayMsAt(videoMs: Long): Long = videoMs - onlinePositionMs(videoMs, fineTuneMs = 0L)

    /** Online subtitle timeline position to query at [playbackPositionMs], with optional [fineTuneMs]. */
    fun onlinePositionMs(playbackPositionMs: Long, fineTuneMs: Long = 0L): Long {
        val adjustedVideoMs = subtitleSourcePositionMs(playbackPositionMs, fineTuneMs)
        if (adjustedVideoMs == Long.MIN_VALUE || adjustedVideoMs == Long.MAX_VALUE) return adjustedVideoMs
        val mapped = anchorOnlineMs.toDouble() + (adjustedVideoMs - anchorVideoMs).toDouble() * rate
        return when {
            !mapped.isFinite() -> playbackPositionMs
            mapped <= Long.MIN_VALUE.toDouble() -> Long.MIN_VALUE
            mapped >= Long.MAX_VALUE.toDouble() -> Long.MAX_VALUE
            else -> mapped.roundToLong()
        }
    }
}

internal sealed interface SubtitleCueAlignmentResult {
    data class Matched(
        val alignment: SubtitleTimingAlignment,
        val speechDice: Double,
        val zScore: Double,
    ) : SubtitleCueAlignmentResult

    data class InsufficientCues(
        val cueCount: Int,
        val requiredCues: Int,
    ) : SubtitleCueAlignmentResult

    data object NoMatch : SubtitleCueAlignmentResult
}

internal const val MIN_ALIGNMENT_CUES = 4
internal const val MIN_ALIGNMENT_SPAN_MS = 8_000L
private const val MAX_ALIGNMENT_CUE_MS = 20_000L
private const val MIN_ALIGNMENT_CUE_MS = 120L
private const val MAX_INDEXED_TIMELINE_MS = 6L * 3_600_000L
private const val COARSE_BIN_MS = 200L
private const val MEDIUM_BIN_MS = 50L
private const val FINE_STEP_MS = 20L
private const val ONSET_GAP_MS = 300L
private const val LOCAL_WINDOW_BEFORE_MS = 60_000L
private const val LOCAL_WINDOW_AFTER_MS = 90_000L
private const val LOCAL_EXPANDED_RADIUS_MS = 180_000L
private const val LOCAL_MIN_PREFERRED_CUES = 14
private const val LOCAL_MAX_CUES = 70
private const val LOCAL_MAX_SPAN_MS = 240_000L
private const val CLUSTER_BREAK_GAP_MS = 90_000L
private const val TRACKING_BEFORE_MS = 25_000L
private const val TRACKING_AFTER_MS = 35_000L
private const val GLOBAL_DISAMBIGUATION_MIN_SPAN_MS = 180_000L
private const val MIN_IN_BOUNDS_SPEECH_FRACTION = 0.60
private const val MIN_IN_BOUNDS_COARSE_BINS = 10
private const val SPEECH_WEIGHT = 0.72
private const val ONSET_WEIGHT = 0.28
private const val MIN_SPEECH_DICE = 0.45
private const val MIN_Z_SCORE = 3.2
private const val MIN_PEAK_MARGIN = 0.05
private const val DISTINCT_PEAK_SEPARATION_BINS = 10 // 2.0 s at 200 ms bins
private const val MAX_COARSE_PEAKS = 6
private const val REFINED_PEAKS_PER_RATE = 4

private val assTagRegex = Regex("\\{\\\\[^}]*\\}")
private val htmlTagRegex = Regex("<[^>]+>")
private val bracketedRegex = Regex("\\[[^\\]]*\\]|\\([^)]*\\)")
private val musicOnlyLineRegex = Regex("^\\s*[♪♫#]+.*|.*[♪♫#]+\\s*$")

/**
 * True for lines that carry no spoken dialogue (sound descriptions such as `[door slams]`, music
 * lyrics, or OpenSubtitles ads). Excluding them from the timing fingerprint improves cross-language
 * matching when one subtitle is SDH and the other is not.
 */
internal fun isNonSpeechSdhCue(text: CharSequence): Boolean {
    val raw = text.toString()
    val lower = raw.lowercase(Locale.ROOT)
    if ("opensubtitles" in lower || "osdb.link" in lower) return true
    val cleaned = raw
        .replace(assTagRegex, "")
        .replace(htmlTagRegex, "")
        .lines()
        .filterNot { line ->
            val trimmed = line.trim()
            trimmed.isEmpty() || musicOnlyLineRegex.matches(trimmed)
        }
        .joinToString("\n")
        .replace(bracketedRegex, "")
    return cleaned.none(Char::isLetterOrDigit)
}

/**
 * Bit-packed speech/onset timeline supporting O(1) range popcounts and word-wide bitwise overlap.
 */
internal class PackedBitSet private constructor(
    private val words: LongArray,
    val bitLength: Int,
    private val wordPrefixPopCount: IntArray,
) {
    val totalBitsSet: Int get() = wordPrefixPopCount[words.size]

    /** Number of set bits in [startBitInclusive, endBitExclusive), clamped to [0, bitLength). */
    fun countRange(startBitInclusive: Int, endBitExclusive: Int): Int {
        val start = startBitInclusive.coerceAtLeast(0)
        val end = endBitExclusive.coerceAtMost(bitLength)
        if (start >= end || words.isEmpty()) return 0
        val firstWord = start ushr 6
        val lastWord = (end - 1) ushr 6
        val firstMask = (-1L) shl (start and 63)
        val lastMask = (-1L) ushr (63 - ((end - 1) and 63))
        if (firstWord == lastWord) {
            return java.lang.Long.bitCount(words[firstWord] and firstMask and lastMask)
        }
        var total = java.lang.Long.bitCount(words[firstWord] and firstMask)
        total += wordPrefixPopCount[lastWord] - wordPrefixPopCount[firstWord + 1]
        total += java.lang.Long.bitCount(words[lastWord] and lastMask)
        return total
    }

    /**
     * Counts positions `k` in `0 until bitLength` where `this[k] == 1` and
     * `other[otherOffsetBit + k] == 1`. Supports negative and out-of-range offsets safely.
     */
    fun andPopCount(other: PackedBitSet, otherOffsetBit: Int): Int {
        if (words.isEmpty() || other.words.isEmpty()) return 0
        if (otherOffsetBit + bitLength <= 0 || otherOffsetBit >= other.bitLength) return 0
        val otherWords = other.words
        val otherWordCount = otherWords.size
        val baseWord = Math.floorDiv(otherOffsetBit, 64)
        val shift = Math.floorMod(otherOffsetBit, 64)
        val firstIndex = max(0, -baseWord - if (shift == 0) 0 else 1)
        val lastIndex = min(words.size - 1, otherWordCount - 1 - baseWord)
        if (firstIndex > lastIndex) return 0
        var total = 0
        if (shift == 0) {
            for (index in firstIndex..lastIndex) {
                val w = baseWord + index
                total += java.lang.Long.bitCount(words[index] and otherWords[w])
            }
        } else {
            val invShift = 64 - shift
            for (index in firstIndex..lastIndex) {
                val w = baseWord + index
                val lo = if (w in 0 until otherWordCount) otherWords[w] ushr shift else 0L
                val hi = if (w + 1 in 0 until otherWordCount) otherWords[w + 1] shl invShift else 0L
                total += java.lang.Long.bitCount(words[index] and (lo or hi))
            }
        }
        return total
    }

    companion object {
        fun fromBins(bitLength: Int, setBits: (setRange: (Int, Int) -> Unit) -> Unit): PackedBitSet {
            val safeLength = bitLength.coerceAtLeast(0)
            val wordCount = (safeLength + 63) ushr 6
            val words = LongArray(wordCount)
            if (safeLength > 0) {
                setBits { startInclusive, endExclusive ->
                    val from = startInclusive.coerceAtLeast(0)
                    val to = endExclusive.coerceAtMost(safeLength)
                    if (from >= to) return@setBits
                    val firstWord = from ushr 6
                    val lastWord = (to - 1) ushr 6
                    val firstMask = (-1L) shl (from and 63)
                    val lastMask = (-1L) ushr (63 - ((to - 1) and 63))
                    if (firstWord == lastWord) {
                        words[firstWord] = words[firstWord] or (firstMask and lastMask)
                    } else {
                        words[firstWord] = words[firstWord] or firstMask
                        for (w in firstWord + 1 until lastWord) words[w] = -1L
                        words[lastWord] = words[lastWord] or lastMask
                    }
                }
            }
            val prefix = IntArray(wordCount + 1)
            var sum = 0
            for (i in 0 until wordCount) {
                sum += java.lang.Long.bitCount(words[i])
                prefix[i + 1] = sum
            }
            return PackedBitSet(words, safeLength, prefix)
        }
    }
}

/** Precomputed multi-resolution timing fingerprint of one online subtitle file. */
internal class OnlineSubtitleTimingIndex private constructor(
    val mergedSpans: List<SubtitleTimeSpan>,
    val burstStartsMs: LongArray,
    val durationMs: Long,
    val coarseSpeech: PackedBitSet,
    val coarseOnsets: PackedBitSet,
    val mediumSpeech: PackedBitSet,
    val mediumOnsets: PackedBitSet,
) {
    val isEmpty: Boolean get() = mergedSpans.isEmpty()

    companion object {
        fun build(rawSpans: List<SubtitleTimeSpan>): OnlineSubtitleTimingIndex {
            val cleaned = cleanSpans(rawSpans)
            if (cleaned.isEmpty()) {
                val empty = PackedBitSet.fromBins(0) {}
                return OnlineSubtitleTimingIndex(emptyList(), LongArray(0), 0L, empty, empty, empty, empty)
            }
            val merged = mergeSpans(cleaned)
            val burstStarts = extractBurstStarts(cleaned)
            val durationMs = merged.last().endMs.coerceAtMost(MAX_INDEXED_TIMELINE_MS)
            val coarseLen = ((durationMs + COARSE_BIN_MS - 1L) / COARSE_BIN_MS).toInt().coerceAtLeast(1) + 2
            val mediumLen = ((durationMs + MEDIUM_BIN_MS - 1L) / MEDIUM_BIN_MS).toInt().coerceAtLeast(1) + 4
            val coarseSpeech = buildSpeechBitSet(merged, originMs = 0L, binMs = COARSE_BIN_MS, bitLength = coarseLen)
            val coarseOnsets = buildOnsetBitSet(burstStarts, originMs = 0L, binMs = COARSE_BIN_MS, radiusBins = 1, bitLength = coarseLen)
            val mediumSpeech = buildSpeechBitSet(merged, originMs = 0L, binMs = MEDIUM_BIN_MS, bitLength = mediumLen)
            val mediumOnsets = buildOnsetBitSet(burstStarts, originMs = 0L, binMs = MEDIUM_BIN_MS, radiusBins = 3, bitLength = mediumLen)
            return OnlineSubtitleTimingIndex(
                mergedSpans = merged,
                burstStartsMs = burstStarts,
                durationMs = durationMs,
                coarseSpeech = coarseSpeech,
                coarseOnsets = coarseOnsets,
                mediumSpeech = mediumSpeech,
                mediumOnsets = mediumOnsets,
            )
        }
    }
}

/**
 * Ranks the stream's embedded text tracks for timing alignment: tracks with more valid dialogue
 * cues around [playbackPositionMs] come first, avoiding forced sign tracks or sparse tracks.
 */
internal fun rankReferenceSubtitleTracks(
    tracks: List<CapturedSubtitleTrack>,
    cuesByTrack: (String) -> List<CapturedSubtitleCue>,
    playbackPositionMs: Long,
): List<CapturedSubtitleTrack> {
    data class RankedTrack(
        val track: CapturedSubtitleTrack,
        val localCount: Int,
        val totalCount: Int,
        val forcedLike: Boolean,
    )
    return tracks.asSequence()
        .filter { it.isText }
        .map { track ->
            val cues = cuesByTrack(track.id)
            var localCount = 0
            var totalCount = 0
            for (cue in cues) {
                val duration = cue.endMs - cue.startMs
                if (duration < MIN_ALIGNMENT_CUE_MS || duration > MAX_ALIGNMENT_CUE_MS) continue
                if (isNonSpeechSdhCue(cue.text)) continue
                totalCount++
                if (cue.endMs >= playbackPositionMs - LOCAL_WINDOW_BEFORE_MS &&
                    cue.startMs <= playbackPositionMs + LOCAL_WINDOW_AFTER_MS
                ) {
                    localCount++
                }
            }
            val labelLower = track.label.lowercase(Locale.ROOT)
            val forcedLike = "forced" in labelLower || "signs" in labelLower || "commentary" in labelLower
            RankedTrack(track, localCount, totalCount, forcedLike)
        }
        .sortedWith(
            compareByDescending<RankedTrack> { it.localCount }
                .thenByDescending { it.totalCount }
                .thenBy { it.forcedLike },
        )
        .map { it.track }
        .toList()
}

/** Extracts clean speech intervals from embedded captured cues, falling back to unfiltered if needed. */
internal fun capturedCuesToTimeSpans(cues: List<CapturedSubtitleCue>): List<SubtitleTimeSpan> {
    val all = ArrayList<SubtitleTimeSpan>(cues.size)
    val speech = ArrayList<SubtitleTimeSpan>(cues.size)
    for (cue in cues) {
        if (cue.startMs < 0L || cue.endMs <= cue.startMs) continue
        val duration = cue.endMs - cue.startMs
        if (duration < MIN_ALIGNMENT_CUE_MS || duration > MAX_ALIGNMENT_CUE_MS) continue
        val span = SubtitleTimeSpan(cue.startMs, cue.endMs)
        all += span
        if (!isNonSpeechSdhCue(cue.text)) speech += span
    }
    return if (speech.size >= MIN_ALIGNMENT_CUES && speech.size * 2 >= all.size) speech else all
}

/**
 * Aligns an online subtitle's timeline against the embedded subtitle cues captured from the stream.
 * Works purely from speech rhythm and cue onsets, so it aligns across different languages, handles
 * line splitting/merging, detects broadcast FPS drift (e.g. 23.976 ↔ 25 fps), and adapts to cuts.
 */
internal object SubtitleCueAligner {
    fun align(
        referenceCues: List<SubtitleTimeSpan>,
        online: OnlineSubtitleTimingIndex,
        playbackPositionMs: Long,
        maxSearchOffsetMs: Long = MAX_SUBTITLE_DELAY_MS,
    ): SubtitleCueAlignmentResult {
        if (online.isEmpty) return SubtitleCueAlignmentResult.NoMatch
        val cleaned = cleanSpans(referenceCues)
        if (cleaned.size < MIN_ALIGNMENT_CUES) {
            return SubtitleCueAlignmentResult.InsufficientCues(cleaned.size, MIN_ALIGNMENT_CUES)
        }
        val window = selectLocalWindow(cleaned, playbackPositionMs)
        if (window.size < MIN_ALIGNMENT_CUES) {
            return SubtitleCueAlignmentResult.InsufficientCues(window.size, MIN_ALIGNMENT_CUES)
        }
        val spanMs = window.last().endMs - window.first().startMs
        if (spanMs < MIN_ALIGNMENT_SPAN_MS) {
            return SubtitleCueAlignmentResult.InsufficientCues(window.size, MIN_ALIGNMENT_CUES)
        }

        val anchorVideoMs = playbackPositionMs.coerceIn(window.first().startMs, window.last().endMs)
        val hasGlobalSpan = (cleaned.last().endMs - cleaned.first().startMs) >= GLOBAL_DISAMBIGUATION_MIN_SPAN_MS &&
            cleaned.size >= 24
        val globalSpans = if (hasGlobalSpan) selectContiguousSpan(cleaned, playbackPositionMs, maxCount = 1_500) else emptyList()

        data class RateCandidate(
            val fps: SubtitleFpsConversion,
            val lagMs: Long,
            val localExactScore: Double,
            val localSpeechDice: Double,
            val globalSpeechDice: Double,
            val coarseBest: Double,
            val secondDistinctPeak: Double,
            val zScore: Double,
        )

        val candidates = ArrayList<RateCandidate>(SubtitleFpsConversion.entries.size)
        for (fps in SubtitleFpsConversion.entries) {
            val scaledWindow = scaleSpans(window, fps.rate)
            val coarse = searchCoarse(scaledWindow, online, maxSearchOffsetMs) ?: continue
            var bestLagMs = 0L
            var bestLocalScore = -1.0
            var bestLocalSpeechDice = 0.0
            val scaledMerged = mergeSpans(scaledWindow)
            val scaledBursts = extractBurstStarts(scaledWindow)

            val peakCount = min(REFINED_PEAKS_PER_RATE, coarse.peaks.size)
            for (i in 0 until peakCount) {
                val coarseLagMs = coarse.peaks[i].lagBin * COARSE_BIN_MS
                val mediumLagMs = refineMedium(scaledMerged, scaledBursts, online, coarseLagMs)
                val fine = refineFineExact(scaledMerged, scaledBursts, online, mediumLagMs)
                if (fine.combined > bestLocalScore) {
                    bestLocalScore = fine.combined
                    bestLocalSpeechDice = fine.speechDice
                    bestLagMs = fine.lagMs
                }
            }
            if (bestLocalScore < 0.0) continue

            val globalDice = if (hasGlobalSpan) {
                val scaledGlobal = scaleSpans(globalSpans, fps.rate)
                evaluateExactScore(
                    referenceSpans = mergeSpans(scaledGlobal),
                    referenceBursts = extractBurstStarts(scaledGlobal),
                    online = online,
                    lagMs = bestLagMs,
                ).speechDice
            } else {
                0.0
            }

            candidates += RateCandidate(
                fps = fps,
                lagMs = bestLagMs,
                localExactScore = bestLocalScore,
                localSpeechDice = bestLocalSpeechDice,
                globalSpeechDice = globalDice,
                coarseBest = coarse.peaks.first().score,
                secondDistinctPeak = coarse.secondDistinctPeak,
                zScore = coarse.zScore,
            )
        }

        if (candidates.isEmpty()) return SubtitleCueAlignmentResult.NoMatch

        // Only fold global-span Dice into rate choice when at least one rate fits the full span
        // cleanly (a mid-episode commercial cut naturally lowers every rate's global Dice).
        val useGlobal = hasGlobalSpan && candidates.any { it.globalSpeechDice >= 0.55 }
        val winner = candidates.maxBy { candidate ->
            val base = if (useGlobal) {
                0.50 * candidate.localExactScore + 0.50 * candidate.globalSpeechDice
            } else {
                candidate.localExactScore
            }
            base - candidate.fps.priorPenalty
        }

        val margin = winner.coarseBest - winner.secondDistinctPeak
        val confident = winner.localSpeechDice >= MIN_SPEECH_DICE &&
            winner.zScore >= MIN_Z_SCORE &&
            (margin >= MIN_PEAK_MARGIN || (winner.localSpeechDice >= 0.68 && winner.zScore >= 5.0))
        if (!confident) return SubtitleCueAlignmentResult.NoMatch

        val anchorOnlineMs = (anchorVideoMs.toDouble() * winner.fps.rate).roundToLong() + winner.lagMs
        val alignment = SubtitleTimingAlignment(
            anchorVideoMs = anchorVideoMs,
            anchorOnlineMs = anchorOnlineMs.coerceAtLeast(0L),
            rate = winner.fps.rate,
            rateLabel = winner.fps.label,
            confidence = winner.localSpeechDice,
        )
        return SubtitleCueAlignmentResult.Matched(
            alignment = alignment,
            speechDice = winner.localSpeechDice,
            zScore = winner.zScore,
        )
    }

    /**
     * Re-evaluates an existing [current] alignment as new cues arrive or after a seek. Keeps the
     * current alignment stable when it still fits the dialogue around [playbackPositionMs], and
     * updates only for genuine drift, a mid-episode cut, or a clearer long-span FPS lock.
     */
    fun reconcile(
        current: SubtitleTimingAlignment,
        referenceCues: List<SubtitleTimeSpan>,
        online: OnlineSubtitleTimingIndex,
        playbackPositionMs: Long,
        afterSeek: Boolean = false,
        maxSearchOffsetMs: Long = MAX_SUBTITLE_DELAY_MS,
    ): SubtitleTimingAlignment {
        val cleaned = cleanSpans(referenceCues)
        if (cleaned.size < MIN_ALIGNMENT_CUES || online.isEmpty) return current

        val nearWindow = cleaned.filter {
            it.endMs >= playbackPositionMs - TRACKING_BEFORE_MS &&
                it.startMs <= playbackPositionMs + TRACKING_AFTER_MS
        }
        val evalWindow = if (nearWindow.size >= MIN_ALIGNMENT_CUES) nearWindow else selectLocalWindow(cleaned, playbackPositionMs)
        if (evalWindow.size < MIN_ALIGNMENT_CUES) return current

        val currentScore = evaluateAlignment(current, evalWindow, online)
        val hasGlobalSpan = (cleaned.last().endMs - cleaned.first().startMs) >= GLOBAL_DISAMBIGUATION_MIN_SPAN_MS &&
            cleaned.size >= 24

        // Stable lock: no need to re-search if current alignment still scores strongly locally,
        // no seek happened, and we aren't eligible for a first long-span FPS upgrade from rate=1.0.
        if (!afterSeek && currentScore.speechDice >= 0.56 && (!hasGlobalSpan || current.rate != 1.0)) {
            return current
        }

        val fresh = align(cleaned, online, playbackPositionMs, maxSearchOffsetMs) as? SubtitleCueAlignmentResult.Matched
            ?: return current
        val freshEval = evaluateAlignment(fresh.alignment, evalWindow, online)
        val effectiveShiftDeltaMs = abs(
            fresh.alignment.effectiveDelayMsAt(playbackPositionMs) - current.effectiveDelayMsAt(playbackPositionMs),
        )
        val rateChanged = abs(fresh.alignment.rate - current.rate) > 1e-4

        val shouldReplace = when {
            // A seek or commercial cut broke the old alignment; snap to the new local match.
            currentScore.speechDice < 0.42 && freshEval.speechDice >= 0.52 -> true
            // Decisive local improvement (e.g., mid-episode cut).
            freshEval.combined - currentScore.combined >= 0.12 && effectiveShiftDeltaMs >= 200L -> true
            // Long-span FPS upgrade (e.g., 1.0 → 23.976→25 fps once several minutes were watched).
            rateChanged && hasGlobalSpan && run {
                val globalSpan = selectContiguousSpan(cleaned, playbackPositionMs, maxCount = 1_500)
                evaluateAlignment(fresh.alignment, globalSpan, online).speechDice >=
                    evaluateAlignment(current, globalSpan, online).speechDice + 0.08
            } -> true
            // Noticeable local drift refinement at the same rate.
            !rateChanged && effectiveShiftDeltaMs >= 220L && freshEval.combined - currentScore.combined >= 0.06 -> true
            else -> false
        }
        return if (shouldReplace) fresh.alignment else current
    }

    internal fun evaluateAlignment(
        alignment: SubtitleTimingAlignment,
        referenceCues: List<SubtitleTimeSpan>,
        online: OnlineSubtitleTimingIndex,
    ): ExactMatchScore {
        if (referenceCues.isEmpty() || online.isEmpty) return ExactMatchScore(0L, 0.0, 0.0)
        val mapped = ArrayList<SubtitleTimeSpan>(referenceCues.size)
        for (cue in referenceCues) {
            val start = alignment.onlinePositionMs(cue.startMs, fineTuneMs = 0L)
            val end = alignment.onlinePositionMs(cue.endMs, fineTuneMs = 0L)
            if (end > start && end > 0L) {
                mapped += SubtitleTimeSpan(start.coerceAtLeast(0L), end)
            }
        }
        if (mapped.isEmpty()) return ExactMatchScore(0L, 0.0, 0.0)
        return evaluateExactScore(mergeSpans(mapped), extractBurstStarts(mapped), online, lagMs = 0L)
    }

    private data class CoarsePeak(val lagBin: Int, val score: Double)
    private data class CoarseSearchResult(
        val peaks: List<CoarsePeak>,
        val secondDistinctPeak: Double,
        val zScore: Double,
    )

    internal data class ExactMatchScore(
        val lagMs: Long,
        val speechDice: Double,
        val combined: Double,
    )

    private fun searchCoarse(
        scaledWindow: List<SubtitleTimeSpan>,
        online: OnlineSubtitleTimingIndex,
        maxSearchOffsetMs: Long,
    ): CoarseSearchResult? {
        val merged = mergeSpans(scaledWindow)
        if (merged.isEmpty()) return null
        val bursts = extractBurstStarts(scaledWindow)
        val refOriginBin = (merged.first().startMs / COARSE_BIN_MS).toInt()
        val refOriginMs = refOriginBin * COARSE_BIN_MS
        val refEndBin = ((merged.last().endMs + COARSE_BIN_MS - 1L) / COARSE_BIN_MS).toInt()
        val windowBins = (refEndBin - refOriginBin + 2).coerceAtLeast(1)

        val refSpeech = buildSpeechBitSet(merged, refOriginMs, COARSE_BIN_MS, windowBins)
        val refOnsets = buildOnsetBitSet(bursts, refOriginMs, COARSE_BIN_MS, radiusBins = 1, bitLength = windowBins)
        val totalRefSpeech = refSpeech.totalBitsSet
        if (totalRefSpeech < MIN_IN_BOUNDS_COARSE_BINS) return null

        val maxLagBins = (maxSearchOffsetMs.coerceAtLeast(COARSE_BIN_MS) / COARSE_BIN_MS).toInt()
        val onlineBins = online.coarseSpeech.bitLength
        // Keep lag within the requested offset window and overlapping the online file.
        val minLag = max(-maxLagBins, -refOriginBin - windowBins)
        val maxLag = min(maxLagBins, onlineBins - refOriginBin)
        if (minLag > maxLag) return null

        val minRequiredInBounds = max(MIN_IN_BOUNDS_COARSE_BINS, (totalRefSpeech * MIN_IN_BOUNDS_SPEECH_FRACTION).toInt())
        val topPeaks = ArrayList<CoarsePeak>(MAX_COARSE_PEAKS + 1)
        var evaluated = 0
        var sum = 0.0
        var sumSq = 0.0

        for (lag in minLag..maxLag) {
            val onlineStart = refOriginBin + lag
            val onlineEnd = onlineStart + windowBins
            val inBoundsRefSpeech = if (onlineStart >= 0 && onlineEnd <= onlineBins) {
                totalRefSpeech
            } else {
                val clipStart = max(0, -onlineStart)
                val clipEnd = min(windowBins, onlineBins - onlineStart)
                refSpeech.countRange(clipStart, clipEnd)
            }
            if (inBoundsRefSpeech < minRequiredInBounds) continue

            val onlineSpeechCount = online.coarseSpeech.countRange(onlineStart, onlineEnd)
            val speechDenom = inBoundsRefSpeech + onlineSpeechCount
            if (speechDenom <= 0) continue
            val speechInter = refSpeech.andPopCount(online.coarseSpeech, onlineStart)
            val speechDice = (2.0 * speechInter) / speechDenom

            val inBoundsRefOnsets = if (onlineStart >= 0 && onlineEnd <= onlineBins) {
                refOnsets.totalBitsSet
            } else {
                val clipStart = max(0, -onlineStart)
                val clipEnd = min(windowBins, onlineBins - onlineStart)
                refOnsets.countRange(clipStart, clipEnd)
            }
            val onlineOnsetCount = online.coarseOnsets.countRange(onlineStart, onlineEnd)
            val onsetDenom = inBoundsRefOnsets + onlineOnsetCount
            val onsetDice = if (onsetDenom > 0) {
                (2.0 * refOnsets.andPopCount(online.coarseOnsets, onlineStart)) / onsetDenom
            } else {
                speechDice
            }

            val score = SPEECH_WEIGHT * speechDice + ONSET_WEIGHT * onsetDice
            evaluated++
            sum += score
            sumSq += score * score

            insertDistinctPeak(topPeaks, lag, score)
        }

        if (evaluated < 10 || topPeaks.isEmpty()) return null
        val mean = sum / evaluated
        val variance = (sumSq / evaluated - mean * mean).coerceAtLeast(0.0)
        val stdDev = sqrt(variance).coerceAtLeast(0.02)
        val best = topPeaks.first()
        val second = topPeaks.getOrNull(1)?.score ?: mean
        val zScore = (best.score - mean) / stdDev
        return CoarseSearchResult(topPeaks, second, zScore)
    }

    private fun insertDistinctPeak(peaks: MutableList<CoarsePeak>, lagBin: Int, score: Double) {
        if (peaks.size == MAX_COARSE_PEAKS && score <= peaks.last().score) return
        // If any peak within the separation radius already beats this lag, ignore it; otherwise
        // drop all lower nearby shoulders so every stored peak stays strictly separated.
        for (existing in peaks) {
            if (abs(existing.lagBin - lagBin) < DISTINCT_PEAK_SEPARATION_BINS && existing.score >= score) {
                return
            }
        }
        peaks.removeAll { abs(it.lagBin - lagBin) < DISTINCT_PEAK_SEPARATION_BINS }
        peaks += CoarsePeak(lagBin, score)
        peaks.sortByDescending { it.score }
        if (peaks.size > MAX_COARSE_PEAKS) peaks.removeAt(peaks.lastIndex)
    }

    private fun refineMedium(
        scaledMerged: List<SubtitleTimeSpan>,
        scaledBursts: LongArray,
        online: OnlineSubtitleTimingIndex,
        coarseLagMs: Long,
    ): Long {
        val refOriginBin = (scaledMerged.first().startMs / MEDIUM_BIN_MS).toInt()
        val refOriginMs = refOriginBin * MEDIUM_BIN_MS
        val refEndBin = ((scaledMerged.last().endMs + MEDIUM_BIN_MS - 1L) / MEDIUM_BIN_MS).toInt()
        val windowBins = (refEndBin - refOriginBin + 4).coerceAtLeast(1)

        val refSpeech = buildSpeechBitSet(scaledMerged, refOriginMs, MEDIUM_BIN_MS, windowBins)
        val refOnsets = buildOnsetBitSet(scaledBursts, refOriginMs, MEDIUM_BIN_MS, radiusBins = 3, bitLength = windowBins)
        val totalRefSpeech = refSpeech.totalBitsSet
        if (totalRefSpeech <= 0) return coarseLagMs

        val centerLagBin = (coarseLagMs / MEDIUM_BIN_MS).toInt()
        val radiusBins = 12 // ±600 ms
        val onlineBins = online.mediumSpeech.bitLength
        var bestLag = centerLagBin
        var bestScore = -1.0

        for (lag in (centerLagBin - radiusBins)..(centerLagBin + radiusBins)) {
            val onlineStart = refOriginBin + lag
            val onlineEnd = onlineStart + windowBins
            val inBoundsRefSpeech = if (onlineStart >= 0 && onlineEnd <= onlineBins) {
                totalRefSpeech
            } else {
                refSpeech.countRange(max(0, -onlineStart), min(windowBins, onlineBins - onlineStart))
            }
            if (inBoundsRefSpeech <= 0) continue
            val onlineSpeechCount = online.mediumSpeech.countRange(onlineStart, onlineEnd)
            val speechDenom = inBoundsRefSpeech + onlineSpeechCount
            if (speechDenom <= 0) continue
            val speechDice = (2.0 * refSpeech.andPopCount(online.mediumSpeech, onlineStart)) / speechDenom

            val inBoundsRefOnsets = if (onlineStart >= 0 && onlineEnd <= onlineBins) {
                refOnsets.totalBitsSet
            } else {
                refOnsets.countRange(max(0, -onlineStart), min(windowBins, onlineBins - onlineStart))
            }
            val onlineOnsetCount = online.mediumOnsets.countRange(onlineStart, onlineEnd)
            val onsetDenom = inBoundsRefOnsets + onlineOnsetCount
            val onsetDice = if (onsetDenom > 0) {
                (2.0 * refOnsets.andPopCount(online.mediumOnsets, onlineStart)) / onsetDenom
            } else {
                speechDice
            }

            val score = SPEECH_WEIGHT * speechDice + ONSET_WEIGHT * onsetDice
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        return bestLag * MEDIUM_BIN_MS
    }

    private fun refineFineExact(
        scaledMerged: List<SubtitleTimeSpan>,
        scaledBursts: LongArray,
        online: OnlineSubtitleTimingIndex,
        centerLagMs: Long,
    ): ExactMatchScore {
        var best = evaluateExactScore(scaledMerged, scaledBursts, online, centerLagMs)
        var delta = -160L
        while (delta <= 160L) {
            if (delta != 0L) {
                val candidate = evaluateExactScore(scaledMerged, scaledBursts, online, centerLagMs + delta)
                if (candidate.combined > best.combined) best = candidate
            }
            delta += FINE_STEP_MS
        }
        return best
    }

    private fun evaluateExactScore(
        referenceSpans: List<SubtitleTimeSpan>,
        referenceBursts: LongArray,
        online: OnlineSubtitleTimingIndex,
        lagMs: Long,
    ): ExactMatchScore {
        if (referenceSpans.isEmpty() || online.mergedSpans.isEmpty()) {
            return ExactMatchScore(lagMs, 0.0, 0.0)
        }
        val onlineSpans = online.mergedSpans
        val windowStart = (referenceSpans.first().startMs + lagMs).coerceAtLeast(0L)
        val windowEnd = (referenceSpans.last().endMs + lagMs).coerceAtMost(online.durationMs)
        if (windowEnd <= windowStart) return ExactMatchScore(lagMs, 0.0, 0.0)

        var refTotalMs = 0L
        for (span in referenceSpans) {
            val s = max(span.startMs + lagMs, windowStart)
            val e = min(span.endMs + lagMs, windowEnd)
            if (e > s) refTotalMs += (e - s)
        }
        if (refTotalMs <= 0L) return ExactMatchScore(lagMs, 0.0, 0.0)

        var onlineIndex = firstSpanEndingAfter(onlineSpans, windowStart)
        var onlineWindowMs = 0L
        var scanIndex = onlineIndex
        while (scanIndex < onlineSpans.size && onlineSpans[scanIndex].startMs < windowEnd) {
            val s = max(onlineSpans[scanIndex].startMs, windowStart)
            val e = min(onlineSpans[scanIndex].endMs, windowEnd)
            if (e > s) onlineWindowMs += (e - s)
            scanIndex++
        }
        val denom = refTotalMs + onlineWindowMs
        if (denom <= 0L) return ExactMatchScore(lagMs, 0.0, 0.0)

        var overlapMs = 0L
        var refIndex = 0
        while (refIndex < referenceSpans.size && onlineIndex < onlineSpans.size) {
            val rStart = referenceSpans[refIndex].startMs + lagMs
            val rEnd = referenceSpans[refIndex].endMs + lagMs
            if (rEnd <= windowStart) {
                refIndex++
                continue
            }
            if (rStart >= windowEnd) break
            val o = onlineSpans[onlineIndex]
            if (o.startMs >= windowEnd) break
            val interStart = max(max(rStart, o.startMs), windowStart)
            val interEnd = min(min(rEnd, o.endMs), windowEnd)
            if (interEnd > interStart) overlapMs += (interEnd - interStart)
            if (rEnd <= o.endMs) refIndex++ else onlineIndex++
        }
        val speechDice = (2.0 * overlapMs) / denom

        val onsetScore = if (referenceBursts.isNotEmpty() && online.burstStartsMs.isNotEmpty()) {
            var onsetSum = 0.0
            var onsetCount = 0
            for (burst in referenceBursts) {
                val target = burst + lagMs
                if (target !in windowStart..windowEnd) continue
                onsetCount++
                val nearest = nearestDistanceMs(online.burstStartsMs, target)
                if (nearest < 600L) onsetSum += (1.0 - nearest / 600.0)
            }
            if (onsetCount > 0) onsetSum / onsetCount else speechDice
        } else {
            speechDice
        }

        return ExactMatchScore(
            lagMs = lagMs,
            speechDice = speechDice,
            combined = SPEECH_WEIGHT * speechDice + ONSET_WEIGHT * onsetScore,
        )
    }
}

private fun cleanSpans(spans: List<SubtitleTimeSpan>): List<SubtitleTimeSpan> = spans.asSequence()
    .filter { span ->
        val duration = span.endMs - span.startMs
        span.startMs >= 0L && span.startMs < MAX_INDEXED_TIMELINE_MS &&
            duration >= MIN_ALIGNMENT_CUE_MS && duration <= MAX_ALIGNMENT_CUE_MS
    }
    .map { span ->
        val end = span.endMs.coerceAtMost(MAX_INDEXED_TIMELINE_MS)
        if (end == span.endMs) span else SubtitleTimeSpan(span.startMs, end)
    }
    .filter { it.endMs > it.startMs }
    .sortedWith(compareBy<SubtitleTimeSpan>({ it.startMs }, { it.endMs }))
    .toList()

private fun mergeSpans(sorted: List<SubtitleTimeSpan>): List<SubtitleTimeSpan> {
    if (sorted.size <= 1) return sorted
    val merged = ArrayList<SubtitleTimeSpan>(sorted.size)
    var currentStart = sorted[0].startMs
    var currentEnd = sorted[0].endMs
    for (i in 1 until sorted.size) {
        val next = sorted[i]
        if (next.startMs <= currentEnd) {
            if (next.endMs > currentEnd) currentEnd = next.endMs
        } else {
            merged += SubtitleTimeSpan(currentStart, currentEnd)
            currentStart = next.startMs
            currentEnd = next.endMs
        }
    }
    merged += SubtitleTimeSpan(currentStart, currentEnd)
    return merged
}

private fun extractBurstStarts(sorted: List<SubtitleTimeSpan>): LongArray {
    if (sorted.isEmpty()) return LongArray(0)
    val starts = LongArray(sorted.size)
    var count = 0
    var previousEnd = Long.MIN_VALUE
    for (span in sorted) {
        if (count == 0 || span.startMs - previousEnd >= ONSET_GAP_MS) {
            starts[count++] = span.startMs
        }
        if (span.endMs > previousEnd) previousEnd = span.endMs
    }
    return if (count == starts.size) starts else starts.copyOf(count)
}

private fun scaleSpans(spans: List<SubtitleTimeSpan>, rate: Double): List<SubtitleTimeSpan> {
    if (rate == 1.0) return spans
    return spans.mapNotNull { span ->
        val s = (span.startMs * rate).roundToLong().coerceAtLeast(0L)
        val e = (span.endMs * rate).roundToLong().coerceAtLeast(s + 1L)
        if (e <= MAX_INDEXED_TIMELINE_MS) SubtitleTimeSpan(s, e) else null
    }
}

private fun selectLocalWindow(cleaned: List<SubtitleTimeSpan>, playbackPositionMs: Long): List<SubtitleTimeSpan> {
    val primary = cleaned.filter {
        it.endMs >= playbackPositionMs - LOCAL_WINDOW_BEFORE_MS &&
            it.startMs <= playbackPositionMs + LOCAL_WINDOW_AFTER_MS
    }
    val chosen = when {
        primary.size >= LOCAL_MIN_PREFERRED_CUES -> primary
        else -> {
            // Pick the contiguous cluster closest to playbackPositionMs (don't bridge huge seek gaps).
            val nearestIndex = nearestSpanIndex(cleaned, playbackPositionMs)
            var left = nearestIndex
            var right = nearestIndex
            while (left > 0 && cleaned[left].startMs - cleaned[left - 1].endMs <= CLUSTER_BREAK_GAP_MS &&
                cleaned[right].endMs - cleaned[left - 1].startMs <= LOCAL_MAX_SPAN_MS &&
                playbackPositionMs - cleaned[left - 1].startMs <= LOCAL_EXPANDED_RADIUS_MS
            ) {
                left--
            }
            while (right + 1 < cleaned.size && cleaned[right + 1].startMs - cleaned[right].endMs <= CLUSTER_BREAK_GAP_MS &&
                cleaned[right + 1].endMs - cleaned[left].startMs <= LOCAL_MAX_SPAN_MS &&
                cleaned[right + 1].startMs - playbackPositionMs <= LOCAL_EXPANDED_RADIUS_MS
            ) {
                right++
            }
            cleaned.subList(left, right + 1)
        }
    }
    if (chosen.size <= LOCAL_MAX_CUES) return chosen
    // Keep the cues closest to playbackPositionMs while staying contiguous.
    val center = nearestSpanIndex(chosen, playbackPositionMs)
    val start = (center - LOCAL_MAX_CUES / 2).coerceIn(0, chosen.size - LOCAL_MAX_CUES)
    return chosen.subList(start, start + LOCAL_MAX_CUES)
}

private fun selectContiguousSpan(spans: List<SubtitleTimeSpan>, playbackPositionMs: Long, maxCount: Int): List<SubtitleTimeSpan> {
    if (spans.size <= maxCount) return spans
    val center = nearestSpanIndex(spans, playbackPositionMs)
    val start = (center - maxCount / 2).coerceIn(0, spans.size - maxCount)
    return spans.subList(start, start + maxCount)
}

private fun nearestSpanIndex(sorted: List<SubtitleTimeSpan>, positionMs: Long): Int {
    var low = 0
    var high = sorted.lastIndex
    while (low < high) {
        val mid = (low + high).ushr(1)
        if (sorted[mid].endMs < positionMs) low = mid + 1 else high = mid
    }
    if (low > 0) {
        val prevDist = abs(positionMs - sorted[low - 1].endMs)
        val currDist = abs(sorted[low].startMs - positionMs)
        if (prevDist < currDist) return low - 1
    }
    return low
}

private fun firstSpanEndingAfter(sorted: List<SubtitleTimeSpan>, positionMs: Long): Int {
    var low = 0
    var high = sorted.size
    while (low < high) {
        val mid = (low + high).ushr(1)
        if (sorted[mid].endMs <= positionMs) low = mid + 1 else high = mid
    }
    return low
}

private fun nearestDistanceMs(sorted: LongArray, targetMs: Long): Long {
    var low = 0
    var high = sorted.size - 1
    while (low <= high) {
        val mid = (low + high).ushr(1)
        val value = sorted[mid]
        if (value == targetMs) return 0L
        if (value < targetMs) low = mid + 1 else high = mid - 1
    }
    var best = Long.MAX_VALUE
    if (low < sorted.size) best = min(best, abs(sorted[low] - targetMs))
    if (high >= 0) best = min(best, abs(sorted[high] - targetMs))
    return best
}

private fun buildSpeechBitSet(
    merged: List<SubtitleTimeSpan>,
    originMs: Long,
    binMs: Long,
    bitLength: Int,
): PackedBitSet = PackedBitSet.fromBins(bitLength) { setRange ->
    for (span in merged) {
        val startBin = ((span.startMs - originMs) / binMs).toInt()
        val endBin = (((span.endMs - originMs) + binMs - 1L) / binMs).toInt().coerceAtLeast(startBin + 1)
        setRange(startBin, endBin)
    }
}

private fun buildOnsetBitSet(
    burstStartsMs: LongArray,
    originMs: Long,
    binMs: Long,
    radiusBins: Int,
    bitLength: Int,
): PackedBitSet = PackedBitSet.fromBins(bitLength) { setRange ->
    for (startMs in burstStartsMs) {
        val bin = ((startMs - originMs) / binMs).toInt()
        setRange(bin - radiusBins, bin + radiusBins + 1)
    }
}
