package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType

/**
 * How far past an intro or recap's start the player may first see playback for it to count as
 * having played into it. The player looks every half second; a seek moves further than this.
 */
internal const val SEGMENT_AUTO_SKIP_ENTRY_WINDOW_MS = 3_000L

/** With less than this left of a segment, Auto-skip lets it play out. */
private const val SEGMENT_AUTO_SKIP_MIN_REMAINING_MS = 1_000L

/** How long the note saying what was skipped stays on screen. */
internal const val SEGMENT_AUTO_SKIP_NOTE_MS = 2_500L

/** One automatic skip: where it seeks to and the segments it passes. */
internal data class SegmentAutoSkip(val targetMs: Long, val segments: List<MediaSegment>) {
    /** "Skipped intro", "Skipped recap", or "Skipped recap and intro" for back-to-back ones. */
    val note: String
        get() = "Skipped " + segments.map { if (it.type == MediaSegmentType.RECAP) "recap" else "intro" }
            .distinct()
            .joinToString(" and ")
}

/** What Auto-skip remembers for one playback; not observable state. */
internal class SegmentAutoSkipMemory {
    /** The position the player saw last, or null before it saw one. */
    var previousPositionMs: Long? = null
    /** Segments already skipped once ([autoSkipKey]): seeking back into one plays it. */
    val skipped = mutableSetOf<String>()
}

internal fun MediaSegment.autoSkipKey(): String = "${type.name}:$startMs:$endMs"

/**
 * The intro or recap playback has just played into, or null. Only playing into one counts: the
 * first position seen in this playback, or a step forward of at most
 * [SEGMENT_AUTO_SKIP_ENTRY_WINDOW_MS] from before its start. A seek that lands inside one, a
 * resume inside one and a segment already skipped once ([skipped]) are left alone, so the viewer
 * is never fought. Back-to-back or overlapping intros and recaps are passed in one seek. Outros,
 * credits and previews are never skipped here.
 */
internal fun segmentAutoSkipAt(
    segments: List<MediaSegment>,
    previousPositionMs: Long?,
    positionMs: Long,
    skipped: Set<String>,
): SegmentAutoSkip? {
    val candidates = segments.filter { segment ->
        (segment.type == MediaSegmentType.INTRO || segment.type == MediaSegmentType.RECAP) &&
            segment.startMs >= 0L && segment.endMs > segment.startMs && segment.autoSkipKey() !in skipped
    }
    val entered = candidates.firstOrNull { segment ->
        positionMs >= segment.startMs && positionMs < segment.endMs - SEGMENT_AUTO_SKIP_MIN_REMAINING_MS && (
            if (previousPositionMs == null) {
                positionMs - segment.startMs <= SEGMENT_AUTO_SKIP_ENTRY_WINDOW_MS
            } else {
                previousPositionMs < segment.startMs && positionMs - previousPositionMs <= SEGMENT_AUTO_SKIP_ENTRY_WINDOW_MS
            }
        )
    } ?: return null
    val passed = mutableListOf(entered)
    var targetMs = entered.endMs
    while (true) {
        val next = candidates.firstOrNull { it !in passed && targetMs >= it.startMs && targetMs < it.endMs } ?: break
        passed += next
        targetMs = next.endMs
    }
    return SegmentAutoSkip(targetMs, passed)
}
