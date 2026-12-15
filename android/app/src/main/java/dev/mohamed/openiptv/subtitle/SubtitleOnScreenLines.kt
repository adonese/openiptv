@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.subtitle

import android.text.SpannableStringBuilder
import androidx.media3.common.text.Cue

/**
 * One line on screen right now, as the cleanup sees it: its words, the part of the screen it is
 * drawn in, and whether it sits at the default bottom position, where Media3 paints every such
 * line on top of the others.
 */
internal class OnScreenSubtitleLine(
    /** [subtitleWordKey] of the line, or its trimmed text when it has no letters or digits; null for a bitmap. */
    val key: String?,
    val placement: Int,
    val defaultLine: Boolean,
)

/**
 * Which of the lines on screen now to draw. Each entry lists the indices drawn as one block, in
 * the order given; the lines of a block are stacked one above the other.
 *
 * - A line with the same words as an earlier line in the same place is left out, so a subtitle
 *   joined with a copy of itself shows each line once.
 * - Different lines left at the default bottom position in the same place are stacked into one
 *   block instead of being painted over each other (two versions joined, or two languages).
 * - Lines with a position of their own, and bitmaps, are drawn as they are.
 */
internal fun subtitleLinesToDraw(lines: List<OnScreenSubtitleLine>): List<IntArray> {
    if (lines.size < 2) return List(lines.size) { intArrayOf(it) }
    val blocks = ArrayList<IntArray>(lines.size)
    // The block index stacking default-position lines for each place, created on first use.
    val stackByPlacement = HashMap<Int, Int>()
    val keptKeys = HashSet<String>()
    for (index in lines.indices) {
        val line = lines[index]
        val key = line.key
        if (key != null && key.isNotEmpty() && !keptKeys.add("${line.placement}:$key")) continue
        if (key == null || !line.defaultLine) {
            blocks += intArrayOf(index)
            continue
        }
        val stack = stackByPlacement[line.placement]
        if (stack == null) {
            stackByPlacement[line.placement] = blocks.size
            blocks += intArrayOf(index)
        } else {
            blocks[stack] = blocks[stack] + index
        }
    }
    return blocks
}

/**
 * The cues to hand to a SubtitleView: each line once, and lines that would be painted over each
 * other stacked into one cue. Returns this list itself when nothing needs to change, which is
 * every moment with a single line on screen.
 */
internal fun List<Cue>.withoutOverlappingLines(): List<Cue> {
    if (size < 2) return this
    val lines = map { cue ->
        val text = cue.text
        OnScreenSubtitleLine(
            key = text?.let { subtitleWordKey(it).ifEmpty { it.toString().trim() } },
            placement = cue.subtitlePlacement(),
            defaultLine = cue.line == Cue.DIMEN_UNSET,
        )
    }
    val blocks = subtitleLinesToDraw(lines)
    if (blocks.size == size) return this
    return blocks.map { block ->
        if (block.size == 1) return@map this[block[0]]
        val first = this[block[0]]
        val stacked = SpannableStringBuilder(first.text)
        for (position in 1 until block.size) stacked.append('\n').append(this[block[position]].text)
        first.buildUpon().setText(stacked).build()
    }
}
