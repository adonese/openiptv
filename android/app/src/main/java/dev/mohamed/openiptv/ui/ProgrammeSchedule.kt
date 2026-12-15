package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.archiveCovers
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** How a programme in a channel's schedule can be watched at a given moment. */
internal enum class ProgrammeAvailability {
    /** On air now: OK plays the channel live. */
    Live,

    /** Over, and the channel's catch-up archive holds it: OK replays it from its start. */
    CatchUp,

    /** Over, and outside (or absent from) the archive: it can no longer be watched. */
    Missed,

    /** Still to come: it can be recorded. */
    Upcoming,
}

internal fun MediaEntry.programmeAvailability(program: Program, now: Long): ProgrammeAvailability = when {
    program.startAt > now -> ProgrammeAvailability.Upcoming
    program.isNow(now) -> ProgrammeAvailability.Live
    archiveCovers(program, now) -> ProgrammeAvailability.CatchUp
    else -> ProgrammeAvailability.Missed
}

/** The longest catch-up archive the schedules offer to browse back into. */
internal const val CATCHUP_MAX_DAYS = 7

internal const val DAY_MS = 86_400_000L

/** How far back this channel's archive reaches at [now]; null when it has no archive. */
internal fun MediaEntry.archiveHorizonAt(now: Long): Long? =
    if (isLive && hasCatchup && catchupDays > 0) now - catchupDays.coerceAtMost(CATCHUP_MAX_DAYS) * DAY_MS else null

/** Local midnight at the start of the day holding [at]. */
internal fun scheduleDayStart(at: Long, zone: TimeZone = TimeZone.getDefault()): Long =
    Calendar.getInstance(zone).apply {
        timeInMillis = at
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

/** Local midnights from the day holding [fromAt] to the day holding [toAt], both included. */
internal fun scheduleDays(fromAt: Long, toAt: Long, zone: TimeZone = TimeZone.getDefault()): List<Long> {
    if (toAt < fromAt) return emptyList()
    val last = scheduleDayStart(toAt, zone)
    val calendar = Calendar.getInstance(zone).apply { timeInMillis = scheduleDayStart(fromAt, zone) }
    return buildList {
        // Calendar steps keep daylight-saving days at their real length.
        while (calendar.timeInMillis <= last) {
            add(calendar.timeInMillis)
            calendar.add(Calendar.DAY_OF_MONTH, 1)
        }
    }
}

/** "Today", "Yesterday" and "Tomorrow" near [now]; otherwise a short date such as "Sat 21 Nov". */
internal fun scheduleDayLabel(
    at: Long,
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val days = Math.round((scheduleDayStart(at, zone) - scheduleDayStart(now, zone)) / DAY_MS.toDouble())
    return when (days) {
        0L -> "Today"
        -1L -> "Yesterday"
        1L -> "Tomorrow"
        else -> SimpleDateFormat("EEE d MMM", locale).apply { timeZone = zone }.format(Date(at))
    }
}
