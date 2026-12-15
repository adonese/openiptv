@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.media3.common.MimeTypes
import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import dev.mohamed.openiptv.playback.EmbeddedSubtitleCues
import dev.mohamed.openiptv.subtitle.StuckSubtitleLine
import dev.mohamed.openiptv.subtitle.SubtitleCheckLine
import dev.mohamed.openiptv.subtitle.SubtitleFileCheck
import dev.mohamed.openiptv.subtitle.SubtitleFileChecker
import dev.mohamed.openiptv.subtitle.SubtitleFileIssue
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the Subtitles dialog says about a subtitle's timing: a short title, then what it means. */
internal data class SubtitleFileNotice(val title: String, val detail: String)

/**
 * The notice for this check, or null when the subtitle looks fine. [builtIn] is a track inside
 * the video rather than a downloaded file; [onlineSearch] says whether Online search is offered.
 */
internal fun SubtitleFileCheck.notice(builtIn: Boolean, onlineSearch: Boolean): SubtitleFileNotice? {
    val issue = issue ?: return null
    val soFar = if (complete) "" else "So far, "
    val first = firstOverlapMs?.let { ", first at ${subtitleClock(it)}" }.orEmpty()
    val share = "${subtitleCount(overlappingLines)} of ${subtitleCount(lineCount)} lines"
    val stuck = stuckLine
    val (title, finding) = when (issue) {
        SubtitleFileIssue.REPEATED_LINES ->
            "Lines show twice" to "$soFar${subtitleCount(repeatedOverlaps)} lines appear twice at the same time$first."
        SubtitleFileIssue.TWO_LANGUAGES ->
            "Two languages at once" to
                "$soFar$share show over a line in another language$first. It looks like a dual-language file."
        SubtitleFileIssue.OVERLAPPING_LINES ->
            "Overlapping lines" to "$soFar$share show over a different line$first. It may mix two versions."
        SubtitleFileIssue.STUCK_LINE -> "A line stays on screen" to stuckLineSentence(checkNotNull(stuck), "The")
    }
    val also = if (issue != SubtitleFileIssue.STUCK_LINE && stuck != null) {
        " Also, ${stuckLineSentence(stuck, "the")}"
    } else ""
    val remedy = when {
        builtIn && onlineSearch -> "Another track or an online subtitle may not have this."
        builtIn -> "Another track may not have this."
        onlineSearch -> "Another release in Online search may not have this."
        else -> "Another release may not have this."
    }
    return SubtitleFileNotice(title, "$finding$also $remedy")
}

private fun stuckLineSentence(line: StuckSubtitleLine, article: String): String =
    "$article line at ${subtitleClock(line.startMs)} stays for ${subtitleSpan(line.durationMs)}, " +
        "covering ${subtitleCount(line.coveredLines)} other lines; its end time looks wrong."

/** "2:31" or "1:02:31" on the subtitle's own timeline. */
internal fun subtitleClock(milliseconds: Long): String {
    val total = milliseconds.coerceAtLeast(0L) / 1_000L
    val hours = total / 3_600L
    val minutes = total % 3_600L / 60L
    val seconds = total % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

/** "45 s", "58 min" or "1 h 4 min". */
internal fun subtitleSpan(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0L) / 1_000L
    return when {
        seconds < 60L -> "$seconds s"
        seconds < 3_600L -> "${seconds / 60L} min"
        seconds % 3_600L / 60L == 0L -> "${seconds / 3_600L} h"
        else -> "${seconds / 3_600L} h ${seconds % 3_600L / 60L} min"
    }
}

private fun subtitleCount(value: Int): String = String.format(Locale.US, "%,d", value)

/** One informational row under the subtitle it describes; [showDetail] false keeps only the title. */
@Composable
internal fun SubtitleFileNoticeRow(
    notice: SubtitleFileNotice,
    modifier: Modifier = Modifier,
    showDetail: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag(PlayerTestTags.SubtitleFileNotice),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            Icons.Rounded.Info,
            contentDescription = null,
            tint = colors.primary,
            modifier = Modifier.padding(top = 1.dp).size(18.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(notice.title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
            if (showDetail) {
                Text(notice.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

/**
 * The applied download's check. The first dialog to show a file works it out off the main thread;
 * later ones read the kept answer at once.
 */
@Composable
internal fun rememberAppliedSubtitleCheck(state: OnlineSubtitleUiState?): SubtitleFileCheck? {
    // A live translation's file is rebuilt from a built-in track as it plays; that track is checked instead.
    val parsed = state?.takeIf { it.active && it.liveTranslation == null }?.parsedSubtitle
    val check by produceState(parsed?.checkedFile, parsed) {
        value = parsed?.checkedFile
        if (parsed != null && value == null) value = withContext(Dispatchers.Default) { parsed.checkFile() }
    }
    return check
}

/**
 * Built-in text tracks whose lines carry their own end time, so two can be on screen at once.
 * MP4 text (tx3g) cannot overlap: each line replaces the last. SSA/ASS stacks lines that meet,
 * so its overlaps are normal; only the lines' words and times are captured, not its layout.
 */
internal val CapturedSubtitleTrack.checkableForOverlaps: Boolean
    get() = codecs.trim().lowercase(Locale.ROOT) in OVERLAP_CHECKED_SUBTITLE_TYPES

private val OVERLAP_CHECKED_SUBTITLE_TYPES = setOf(MimeTypes.APPLICATION_SUBRIP, MimeTypes.TEXT_VTT)

/**
 * Checks the lines read so far of each built-in track in [capturedTrackIds] (dialog option key
 * to captured track id), off the main thread, once per dialog.
 */
@Composable
internal fun rememberBuiltInSubtitleChecks(capturedTrackIds: Map<String, String>): Map<String, SubtitleFileCheck> {
    val checks by produceState(emptyMap<String, SubtitleFileCheck>(), capturedTrackIds) {
        value = emptyMap()
        if (capturedTrackIds.isEmpty()) return@produceState
        value = withContext(Dispatchers.Default) {
            val byTrack = HashMap<String, SubtitleFileCheck>()
            capturedTrackIds.mapValues { (_, trackId) ->
                byTrack.getOrPut(trackId) { checkBuiltInSubtitle(EmbeddedSubtitleCues.cues(trackId)) }
            }
        }
    }
    return checks
}

/** A built-in track's lines read so far, which the player reads 15–50 s ahead of the picture. */
internal fun checkBuiltInSubtitle(cues: List<CapturedSubtitleCue>): SubtitleFileCheck = SubtitleFileChecker.check(
    cues.map { SubtitleCheckLine(it.startMs, it.endMs, it.text, it.placement) },
    complete = false,
)
