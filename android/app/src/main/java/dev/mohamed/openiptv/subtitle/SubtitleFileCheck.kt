package dev.mohamed.openiptv.subtitle

/**
 * One line as a subtitle shows it: its time on screen, its words, and the part of the screen it
 * is drawn in. Lines in different [placement]s (a sign at the top during dialogue at the
 * bottom) never cover each other.
 */
internal class SubtitleCheckLine(
    val startMs: Long,
    val endMs: Long,
    val text: CharSequence,
    val placement: Int = SUBTITLE_PLACEMENT_DEFAULT,
)

/** The one thing worth telling the viewer about a subtitle's own timing, most specific first. */
enum class SubtitleFileIssue {
    /** Most overlaps show the same words twice: the lines were joined with a copy of themselves. */
    REPEATED_LINES,

    /** Most overlaps pair lines in two writing systems, as a dual-language file does. */
    TWO_LANGUAGES,

    /** Lines show over other, different lines; often two versions joined into one subtitle. */
    OVERLAPPING_LINES,

    /** A line's end time is far too late, so it stays on screen over the lines after it. */
    STUCK_LINE,
}

/** A line on screen for [durationMs] from [startMs] while [coveredLines] others come and go under it. */
data class StuckSubtitleLine(val startMs: Long, val durationMs: Long, val coveredLines: Int)

/**
 * What a subtitle's timing puts on screen. Two lines overlap only when they share a place on
 * screen for at least [SUBTITLE_MIN_OVERLAP_MS]: a few hundred milliseconds of loose timing, or
 * a sign at the top during dialogue, are normal and never counted.
 */
data class SubtitleFileCheck(
    val issue: SubtitleFileIssue?,
    val lineCount: Int,
    /** Lines shown in the same place as another line at the same time. */
    val overlappingLines: Int,
    /** Pairs of lines on screen together. */
    val overlaps: Int,
    /** Overlaps whose two lines say the same words. */
    val repeatedOverlaps: Int,
    /** Overlaps whose two lines are written in different scripts (Latin and Arabic, say). */
    val twoScriptOverlaps: Int,
    /** Where the first overlap starts on the subtitle's own timeline. */
    val firstOverlapMs: Long?,
    /** The stuck line covering the most others; never also counted in [overlappingLines]. */
    val stuckLine: StuckSubtitleLine?,
    val stuckLines: Int,
    /** False when only part of the subtitle was seen: a built-in track the player is still reading. */
    val complete: Boolean,
)

/** Shorter shared time on screen is loose timing, not two lines at once. */
internal const val SUBTITLE_MIN_OVERLAP_MS = 500L

/** No real line stays this long; one that does while others come and go has a wrong end time. */
internal const val SUBTITLE_STUCK_LINE_MS = 30_000L

private const val STUCK_LINE_MIN_COVERED = 3

/** A file is flagged when at least this many lines, and [MIN_OVERLAPPING_PERCENT] of all, overlap. */
private const val MIN_OVERLAPPING_LINES = 10
private const val MIN_OVERLAPPING_PERCENT = 5

/** Lines on screen at once that the sweep follows; only a broken file comes near it. */
private const val MAX_ACTIVE_LINES = 32

/**
 * Finds lines shown over each other in one pass over lines in start order. Work is proportional
 * to the lines times the few on screen at once (bounded by [MAX_ACTIVE_LINES]); words are only
 * compared for lines that actually overlap. Playback never runs it: the Subtitles dialog does,
 * off the main thread.
 */
internal object SubtitleFileChecker {
    fun check(lines: List<SubtitleCheckLine>, complete: Boolean = true): SubtitleFileCheck {
        val ordered = if (lines.isInStartOrder()) lines else lines.sortedBy(SubtitleCheckLine::startMs)
        val sweep = OverlapSweep(ordered).also(OverlapSweep::run)
        val flagged = sweep.overlappingLines >= MIN_OVERLAPPING_LINES &&
            sweep.overlappingLines.toLong() * 100L >= ordered.size.toLong() * MIN_OVERLAPPING_PERCENT
        val issue = when {
            flagged && sweep.repeated * 2 >= sweep.overlaps -> SubtitleFileIssue.REPEATED_LINES
            flagged && sweep.twoScript * 2 >= sweep.overlaps -> SubtitleFileIssue.TWO_LANGUAGES
            flagged -> SubtitleFileIssue.OVERLAPPING_LINES
            sweep.stuck != null -> SubtitleFileIssue.STUCK_LINE
            else -> null
        }
        return SubtitleFileCheck(
            issue = issue,
            lineCount = ordered.size,
            overlappingLines = sweep.overlappingLines,
            overlaps = sweep.overlaps,
            repeatedOverlaps = sweep.repeated,
            twoScriptOverlaps = sweep.twoScript,
            firstOverlapMs = sweep.firstOverlapMs.takeIf { it >= 0L },
            stuckLine = sweep.stuck,
            stuckLines = sweep.stuckLines,
            complete = complete,
        )
    }

    private fun List<SubtitleCheckLine>.isInStartOrder(): Boolean {
        for (index in 1 until size) if (this[index].startMs < this[index - 1].startMs) return false
        return true
    }
}

/**
 * Rejoins lines that Media3 cut into time slices. WebVTT reaches the player as back-to-back
 * slices, each holding every line on screen during it, so one line that spans another's start
 * arrives as two pieces. A piece continues a line from the slice before when it has the same
 * words and place and that slice ended where this one starts. Input and output are in start order.
 */
internal fun List<SubtitleCheckLine>.joinedAcrossSlices(): List<SubtitleCheckLine> {
    val starts = LongArray(size)
    val ends = LongArray(size)
    val texts = arrayOfNulls<CharSequence>(size)
    val placements = IntArray(size)
    var count = 0
    // Lines of the slice before the current one, which a piece of the current slice may continue.
    var previous = IntArray(4)
    var previousCount = 0
    var previousEndMs = Long.MIN_VALUE
    var current = IntArray(4)
    var currentCount = 0
    var currentStartMs = Long.MIN_VALUE
    var currentEndMs = Long.MIN_VALUE
    // Marks previous-slice lines already continued, so two identical lines stay two lines.
    var continued = BooleanArray(4)
    for (piece in this) {
        if (piece.startMs != currentStartMs || piece.endMs != currentEndMs) {
            val swap = previous
            previous = current
            previousCount = currentCount
            previousEndMs = currentEndMs
            current = swap
            currentCount = 0
            currentStartMs = piece.startMs
            currentEndMs = piece.endMs
            if (continued.size < previousCount) continued = BooleanArray(previous.size)
            continued.fill(false, 0, previousCount)
        }
        var index = -1
        if (previousEndMs == piece.startMs) {
            for (slot in 0 until previousCount) {
                val candidate = previous[slot]
                if (!continued[slot] && placements[candidate] == piece.placement &&
                    texts[candidate]!!.contentEquals(piece.text)
                ) {
                    continued[slot] = true
                    index = candidate
                    break
                }
            }
        }
        if (index < 0) {
            index = count++
            starts[index] = piece.startMs
            texts[index] = piece.text
            placements[index] = piece.placement
        }
        ends[index] = piece.endMs
        if (currentCount == current.size) current = current.copyOf(current.size * 2)
        current[currentCount++] = index
    }
    return List(count) { SubtitleCheckLine(starts[it], ends[it], texts[it]!!, placements[it]) }
}

private class OverlapSweep(private val lines: List<SubtitleCheckLine>) {
    var overlappingLines = 0
    var overlaps = 0
    var repeated = 0
    var twoScript = 0
    var firstOverlapMs = -1L
    var stuck: StuckSubtitleLine? = null
    var stuckLines = 0

    private val overlapping = BooleanArray(lines.size)
    private var wordKeys: Array<String?>? = null
    private var scripts: ByteArray? = null

    fun run() {
        // Lines still on screen long enough to overlap a later one, and how many each has covered.
        val active = IntArray(MAX_ACTIVE_LINES)
        val covered = IntArray(MAX_ACTIVE_LINES)
        var activeCount = 0
        for (index in lines.indices) {
            val line = lines[index]
            val startMs = line.startMs
            var kept = 0
            for (slot in 0 until activeCount) {
                val other = active[slot]
                // Later lines start no earlier than this one, so a line ending this soon is done.
                if (lines[other].endMs - startMs >= SUBTITLE_MIN_OVERLAP_MS) {
                    active[kept] = other
                    covered[kept] = covered[slot]
                    kept++
                } else {
                    close(other, covered[slot])
                }
            }
            activeCount = kept
            if (line.endMs - startMs < SUBTITLE_MIN_OVERLAP_MS) continue
            // Every active line started at or before this one and ends at least the minimum after
            // its start, so each one in the same place overlaps it by at least the minimum.
            val long = line.endMs - startMs >= SUBTITLE_STUCK_LINE_MS
            var coveredByLine = 0
            for (slot in 0 until activeCount) {
                val other = active[slot]
                val otherLine = lines[other]
                if (otherLine.placement != line.placement) continue
                val otherLong = otherLine.endMs - otherLine.startMs >= SUBTITLE_STUCK_LINE_MS
                if (long || otherLong) {
                    // A stuck line explains these overlaps by itself; it is reported on its own.
                    if (otherLong) covered[slot]++
                    if (long) coveredByLine++
                    continue
                }
                countOverlap(other, index, startMs)
            }
            if (activeCount == MAX_ACTIVE_LINES) {
                // Only a broken file has this many lines up at once: drop the one ending soonest.
                var soonest = 0
                for (slot in 1 until activeCount) {
                    if (lines[active[slot]].endMs < lines[active[soonest]].endMs) soonest = slot
                }
                close(active[soonest], covered[soonest])
                activeCount--
                active[soonest] = active[activeCount]
                covered[soonest] = covered[activeCount]
            }
            active[activeCount] = index
            covered[activeCount] = coveredByLine
            activeCount++
        }
        for (slot in 0 until activeCount) close(active[slot], covered[slot])
    }

    private fun countOverlap(earlier: Int, later: Int, startMs: Long) {
        overlaps++
        if (!overlapping[earlier]) {
            overlapping[earlier] = true
            overlappingLines++
        }
        if (!overlapping[later]) {
            overlapping[later] = true
            overlappingLines++
        }
        if (firstOverlapMs < 0L) firstOverlapMs = startMs
        if (wordKey(earlier) == wordKey(later)) {
            repeated++
        } else {
            val first = script(earlier)
            val second = script(later)
            if (first != SCRIPT_NONE && second != SCRIPT_NONE && first != second) twoScript++
        }
    }

    private fun close(index: Int, coveredLines: Int) {
        val line = lines[index]
        val durationMs = line.endMs - line.startMs
        if (durationMs < SUBTITLE_STUCK_LINE_MS || coveredLines < STUCK_LINE_MIN_COVERED) return
        stuckLines++
        val worst = stuck
        if (worst == null || coveredLines > worst.coveredLines) {
            stuck = StuckSubtitleLine(line.startMs, durationMs, coveredLines)
        }
    }

    private fun wordKey(index: Int): String {
        val keys = wordKeys ?: arrayOfNulls<String>(lines.size).also { wordKeys = it }
        return keys[index] ?: subtitleWordKey(lines[index].text).also { keys[index] = it }
    }

    private fun script(index: Int): Int {
        val known = scripts ?: ByteArray(lines.size).also { scripts = it }
        // Stored plus one, so zero means not yet worked out.
        if (known[index] == 0.toByte()) known[index] = (dominantSubtitleScript(lines[index].text) + 1).toByte()
        return known[index] - 1
    }
}

/** The words alone, so styling, punctuation, dashes and direction marks never make two lines differ. */
internal fun subtitleWordKey(text: CharSequence): String {
    val key = StringBuilder(text.length)
    for (char in text) if (Character.isLetterOrDigit(char)) key.append(Character.toLowerCase(char))
    return key.toString()
}

internal const val SCRIPT_NONE = 0
internal const val SCRIPT_LATIN = 1
internal const val SCRIPT_GREEK = 2
internal const val SCRIPT_CYRILLIC = 3
internal const val SCRIPT_HEBREW = 4
internal const val SCRIPT_ARABIC = 5
internal const val SCRIPT_INDIC = 6
internal const val SCRIPT_THAI = 7
internal const val SCRIPT_HANGUL = 8
internal const val SCRIPT_CJK = 9
internal const val SCRIPT_OTHER = 10
private const val SCRIPT_COUNT = 11
private const val SCRIPT_SAMPLE_LETTERS = 48

/** The writing system most of a line's first letters use, or [SCRIPT_NONE] for a line without letters. */
internal fun dominantSubtitleScript(text: CharSequence): Int {
    val counts = IntArray(SCRIPT_COUNT)
    var letters = 0
    for (char in text) {
        if (!Character.isLetter(char)) continue
        counts[scriptOf(char.code)]++
        if (++letters == SCRIPT_SAMPLE_LETTERS) break
    }
    var best = SCRIPT_NONE
    for (script in 1 until SCRIPT_COUNT) if (counts[script] > counts[best]) best = script
    return best
}

// Fixed ranges rather than Character.UnicodeScript, which Android has only from API 24.
private fun scriptOf(code: Int): Int = when (code) {
    in 0x0041..0x024F, in 0x1E00..0x1EFF -> SCRIPT_LATIN
    in 0x0370..0x03FF, in 0x1F00..0x1FFF -> SCRIPT_GREEK
    in 0x0400..0x052F -> SCRIPT_CYRILLIC
    in 0x0590..0x05FF, in 0xFB1D..0xFB4F -> SCRIPT_HEBREW
    in 0x0600..0x06FF, in 0x0750..0x077F, in 0x08A0..0x08FF, in 0xFB50..0xFDFF, in 0xFE70..0xFEFF -> SCRIPT_ARABIC
    in 0x0900..0x0DFF -> SCRIPT_INDIC
    in 0x0E00..0x0E7F -> SCRIPT_THAI
    in 0x1100..0x11FF, in 0x3130..0x318F, in 0xAC00..0xD7AF -> SCRIPT_HANGUL
    in 0x3040..0x30FF, in 0x3400..0x4DBF, in 0x4E00..0x9FFF, in 0xF900..0xFAFF -> SCRIPT_CJK
    else -> SCRIPT_OTHER
}

/** Screen thirds, top to bottom and left to right. */
internal const val SUBTITLE_THIRD_START = 0
internal const val SUBTITLE_THIRD_MIDDLE = 1
internal const val SUBTITLE_THIRD_END = 2

/** A line's place on screen: which vertical and which horizontal third it is drawn in. */
internal fun subtitlePlacement(verticalThird: Int, horizontalThird: Int): Int = verticalThird * 3 + horizontalThird

/** Bottom centre, where a line with no position of its own is drawn. */
internal const val SUBTITLE_PLACEMENT_DEFAULT = SUBTITLE_THIRD_END * 3 + SUBTITLE_THIRD_MIDDLE

/** The third of the screen a fraction of its height or width (0 top or left, 1 bottom or right) falls in. */
internal fun subtitleScreenThird(fraction: Float): Int = when {
    fraction < 1f / 3f -> SUBTITLE_THIRD_START
    fraction <= 2f / 3f -> SUBTITLE_THIRD_MIDDLE
    else -> SUBTITLE_THIRD_END
}
