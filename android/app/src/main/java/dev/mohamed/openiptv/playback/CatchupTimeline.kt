package dev.mohamed.openiptv.playback

import dev.mohamed.openiptv.domain.CatchupContext

/*
 * Catch-up plays one programme from a channel's archive, and the player shows that programme's
 * own timeline: 0 is its start and the end is its guide length. The stream's own duration is never
 * shown. A provider timeshift stream is a transport stream whose clock may wrap, so Media3 can derive
 * a duration of a day or more from it and seek by bytes against that; such a stream is moved by
 * opening the archive again at the target minute instead (the timeshift URL addresses minutes).
 */

/** The archive addresses whole minutes. */
internal const val CATCHUP_MINUTE_MS = 60_000L

/** The archive trails the broadcast; a seek of a programme still on air stops this far behind it. */
internal const val CATCHUP_LIVE_EDGE_MARGIN_MS = 60_000L

/** Remote presses and scrubs settle for this long before the archive is opened again. */
internal const val CATCHUP_REOPEN_SETTLE_MS = 700L

/** How far the stream's reported duration may stray from the expected one and still be trusted. */
internal const val CATCHUP_PLAUSIBLE_DURATION_TOLERANCE = 0.4

/** The programme's length by the guide. */
internal fun CatchupContext.programDurationMs(): Long = (program.endAt - program.startAt).coerceAtLeast(0L)

/** Where the current stream begins on the programme's timeline. */
internal fun CatchupContext.streamOffsetMs(): Long =
    (streamStartAt - program.startAt).coerceIn(0L, programDurationMs())

/** The programme position shown for a position of the current stream. */
internal fun CatchupContext.programPositionMs(streamPositionMs: Long): Long =
    (streamOffsetMs() + streamPositionMs.coerceAtLeast(0L)).coerceIn(0L, programDurationMs())

/** The stream position holding a programme position; negative when it lies before the stream's start. */
internal fun CatchupContext.streamPositionMs(programPositionMs: Long): Long = programPositionMs - streamOffsetMs()

/** How much of the programme has aired by [now]: all of it once it has ended. */
internal fun CatchupContext.airedMs(now: Long): Long = (now - program.startAt).coerceIn(0L, programDurationMs())

/** The furthest a seek may go at [now]: the programme's end, or near the live edge while it is on air. */
internal fun CatchupContext.seekableEndMs(now: Long): Long =
    if (program.endAt <= now) {
        programDurationMs()
    } else {
        (airedMs(now) - CATCHUP_LIVE_EDGE_MARGIN_MS).coerceAtLeast(0L)
    }

/**
 * Whether the stream's own duration fits the programme it was asked for: within
 * [CATCHUP_PLAUSIBLE_DURATION_TOLERANCE] of the time from [CatchupContext.streamStartAt] to the
 * programme's end. Unknown (0 or less) never fits; neither does a wrapped clock's 26 hours.
 */
internal fun CatchupContext.streamDurationPlausible(reportedDurationMs: Long): Boolean {
    val expectedMs = program.endAt - streamStartAt
    if (expectedMs <= 0L || reportedDurationMs <= 0L) return false
    val slackMs = (expectedMs * CATCHUP_PLAUSIBLE_DURATION_TOLERANCE).toLong()
    return reportedDurationMs in (expectedMs - slackMs)..(expectedMs + slackMs)
}

/** Whether a seek can stay inside the current stream: it is seekable and its duration can be trusted. */
internal fun CatchupContext.seeksNatively(reportedDurationMs: Long, seekable: Boolean): Boolean =
    seekable && streamDurationPlausible(reportedDurationMs)

/**
 * Where the archive opens again for a seek to [targetMs] on the programme's timeline: the minute
 * holding it, as the timeshift URL addresses minutes. A forward seek from [fromMs] whose minute
 * would not move forward takes the next minute instead, so a press of +10 s never lands earlier.
 * Never before the programme's start, never in its last minute, and, while it is on air, never
 * closer than [CATCHUP_LIVE_EDGE_MARGIN_MS] to the broadcast.
 */
internal fun CatchupContext.reopenStartAt(targetMs: Long, now: Long, fromMs: Long? = null): Long {
    val first = program.startAt
    val last = maxOf(
        first,
        floorToMinute(minOf(program.endAt - CATCHUP_MINUTE_MS, now - CATCHUP_LIVE_EDGE_MARGIN_MS)),
    )
    val wanted = first + targetMs.coerceAtLeast(0L)
    var minute = floorToMinute(wanted)
    val from = fromMs?.let { first + it.coerceAtLeast(0L) }
    if (from != null && wanted > from && minute <= from) minute += CATCHUP_MINUTE_MS
    return minute.coerceIn(first, last)
}

internal fun floorToMinute(epochMs: Long): Long = Math.floorDiv(epochMs, CATCHUP_MINUTE_MS) * CATCHUP_MINUTE_MS
