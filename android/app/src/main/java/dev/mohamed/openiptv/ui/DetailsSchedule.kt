package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import java.util.Calendar
import java.util.TimeZone

/** How far back a live channel's Details reads its guide when the archive is shorter or absent. */
internal const val DETAILS_SCHEDULE_LOOKBACK_MS = 2 * 3_600_000L

/** How far ahead a live channel's Details reads its guide. */
internal const val DETAILS_SCHEDULE_LOOKAHEAD_MS = 48 * 3_600_000L

/** The day chips run from the archive's first day, or today, to this many days after today. */
internal const val DETAILS_SCHEDULE_DAYS_AHEAD = 2

/** Where a live channel's Details guide read starts: as far back as its archive reaches. */
internal fun MediaEntry.detailsScheduleFromAt(now: Long): Long =
    minOf(archiveHorizonAt(now) ?: now, now - DETAILS_SCHEDULE_LOOKBACK_MS)

internal fun detailsScheduleToAt(now: Long): Long = now + DETAILS_SCHEDULE_LOOKAHEAD_MS

/**
 * One local day of a live channel's Details schedule. [rows] are the day's listings in air order;
 * for an archived day the guide has nothing for, they are [hourBlocks] of archive to replay.
 */
internal data class DetailsScheduleDay(
    val startAt: Long,
    val endAt: Long,
    val rows: List<Program>,
    val hourBlocks: Boolean = false,
)

/**
 * The channel's schedule by local day, from the archive's first day (today without one) to
 * [DETAILS_SCHEDULE_DAYS_AHEAD] days ahead. A programme across midnight is listed on both days,
 * so the one on air just after midnight still opens today's list.
 */
internal fun MediaEntry.detailsSchedule(
    programs: List<Program>,
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
    timeLabel: (Long) -> String = ::formatTime,
): List<DetailsScheduleDay> {
    val horizon = archiveHorizonAt(now)
    val lastDay = shiftScheduleDay(scheduleDayStart(now, zone), DETAILS_SCHEDULE_DAYS_AHEAD, zone)
    val ordered = programs.asSequence()
        .filter { it.endAt > it.startAt }
        .distinctBy(Program::id)
        .sortedWith(compareBy<Program> { it.startAt }.thenBy { it.endAt })
        .toList()
    return scheduleDays(horizon ?: now, lastDay, zone).map { dayStart ->
        val dayEnd = shiftScheduleDay(dayStart, 1, zone)
        val listed = ordered.filter { it.endAt > dayStart && it.startAt < dayEnd }
        if (listed.isNotEmpty() || horizon == null) {
            DetailsScheduleDay(dayStart, dayEnd, listed)
        } else {
            // The guide does not reach this far back yet; the archive still holds every hour.
            val blocks = archiveHourBlocks(maxOf(dayStart, horizon), minOf(dayEnd, now), zone, timeLabel)
            DetailsScheduleDay(dayStart, dayEnd, blocks, hourBlocks = blocks.isNotEmpty())
        }
    }
}

/**
 * Whole local hours from the first one starting at or after [fromAt] while they start before
 * [untilAt], the hour on air included. Each is a stand-in programme catch-up can replay: the
 * archive is addressed by start and end, so the id only has to be stable and distinct.
 */
internal fun MediaEntry.archiveHourBlocks(
    fromAt: Long,
    untilAt: Long,
    zone: TimeZone = TimeZone.getDefault(),
    timeLabel: (Long) -> String = ::formatTime,
): List<Program> {
    if (untilAt <= fromAt) return emptyList()
    val calendar = Calendar.getInstance(zone).apply {
        timeInMillis = fromAt
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis < fromAt) add(Calendar.HOUR_OF_DAY, 1)
    }
    val channelId = epgChannelId.ifBlank { remoteId }
    return buildList {
        while (calendar.timeInMillis < untilAt) {
            val startAt = calendar.timeInMillis
            calendar.add(Calendar.HOUR_OF_DAY, 1)
            val endAt = calendar.timeInMillis
            add(
                Program(
                    id = "$id:catchup-hour:$startAt",
                    providerId = providerId,
                    channelId = channelId,
                    title = "${timeLabel(startAt)} – ${timeLabel(endAt)}",
                    startAt = startAt,
                    endAt = endAt,
                    hasArchive = null,
                ),
            )
        }
    }
}

/** The day to show: the chosen one while it is still offered, otherwise today. */
internal fun List<DetailsScheduleDay>.displayedDay(selectedDayStart: Long?, now: Long): DetailsScheduleDay? =
    firstOrNull { it.startAt == selectedDayStart }
        ?: firstOrNull { now >= it.startAt && now < it.endAt }
        ?: lastOrNull()

/**
 * The day listing [programId], for Back from the player: [preferredDayStart] when it lists it
 * (a programme across midnight is on two days), otherwise the first day that does.
 */
internal fun List<DetailsScheduleDay>.dayListing(programId: String, preferredDayStart: Long?): DetailsScheduleDay? =
    firstOrNull { day -> day.startAt == preferredDayStart && day.rows.any { it.id == programId } }
        ?: firstOrNull { day -> day.rows.any { it.id == programId } }

/**
 * The row D-pad Down from the day chips lands on: today, the programme on air (or the next
 * one, or the latest when nothing follows); any other day, its first programme.
 */
internal fun DetailsScheduleDay.entryRowIndex(now: Long): Int? {
    if (rows.isEmpty()) return null
    if (now < startAt || now >= endAt) return 0
    return rows.indexOfFirst { it.isNow(now) }.takeIf { it >= 0 }
        ?: rows.indexOfFirst { it.startAt > now }.takeIf { it >= 0 }
        ?: rows.lastIndex
}

/** The schedule heading's second line; null for a channel without an archive. */
internal fun MediaEntry.detailsScheduleSubtitle(now: Long): String? {
    if (archiveHorizonAt(now) == null) return null
    val days = catchupDays.coerceAtMost(CATCHUP_MAX_DAYS)
    return if (days == 1) "Replay anything from the last 24 hours" else "Replay anything from the last $days days"
}

/** Why OK on a programme that can no longer be watched does nothing. */
internal fun MediaEntry.missedProgrammeMessage(now: Long): String =
    if (archiveHorizonAt(now) != null) "This programme can’t be replayed." else "This channel doesn’t offer catch-up."

/** "45m", "1h", "1h 30m": a schedule row's length under its start time. */
internal fun scheduleDurationLabel(durationMs: Long): String {
    val minutes = ((durationMs + 30_000L) / 60_000L).coerceAtLeast(1L)
    val hours = minutes / 60
    val rest = minutes % 60
    return when {
        hours == 0L -> "${rest}m"
        rest == 0L -> "${hours}h"
        else -> "${hours}h ${rest}m"
    }
}

/** Local midnight [days] after the day starting at [dayStart]; Calendar keeps daylight-saving days whole. */
private fun shiftScheduleDay(dayStart: Long, days: Int, zone: TimeZone): Long =
    Calendar.getInstance(zone).apply {
        timeInMillis = dayStart
        add(Calendar.DAY_OF_MONTH, days)
    }.timeInMillis
