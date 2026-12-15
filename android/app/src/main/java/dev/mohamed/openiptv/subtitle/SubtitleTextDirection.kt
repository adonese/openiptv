@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.subtitle

import android.text.SpannableStringBuilder
import android.text.TextDirectionHeuristics
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput

/** Protect each RTL line from Media3 1.10's LTR wrapping in SubtitlePainter/BidiUtils. */
internal fun Cue.withSubtitleTextDirection(): Cue {
    val source = text ?: return this // Bitmap subtitles have no text to reorder.
    var adjusted: SpannableStringBuilder? = null
    var lineEnd = source.length
    // Insert from the end so source offsets stay valid, including spans crossing line breaks.
    for (lineStart in source.length downTo 0) {
        if (lineStart != 0 && source[lineStart - 1] != '\n' && source[lineStart - 1] != '\r') continue
        if (lineEnd > lineStart && TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(source, lineStart, lineEnd - lineStart)) {
            val result = adjusted ?: SpannableStringBuilder(source).also { adjusted = it }
            // The same LRM + RLE / PDF + LRM boundaries used by BidiFormatter in LTR context.
            // Keep the original character order, punctuation, and styling inside the embedding.
            // The leading LRM also makes this operation idempotent.
            result.insert(lineEnd, "\u202C\u200E")
            result.insert(lineStart, "\u200E\u202B")
        }
        lineEnd = lineStart - 1
    }
    return adjusted?.let { buildUpon().setText(it).build() } ?: this
}

/**
 * Embedded tracks take the same path as downloaded SRT/WebVTT cues: each line once, lines that
 * would cover each other stacked, and RTL lines protected.
 */
internal class DirectionalSubtitleOutput(private val output: TextOutput) : TextOutput {
    @Suppress("DEPRECATION")
    override fun onCues(cueGroup: CueGroup) {
        val adjusted = CueGroup(
            cueGroup.cues.withoutOverlappingLines().map(Cue::withSubtitleTextDirection),
            cueGroup.presentationTimeUs,
        )
        // TextRenderer invokes both overloads. Handle the group once and preserve both callbacks.
        output.onCues(adjusted.cues)
        output.onCues(adjusted)
    }
}
