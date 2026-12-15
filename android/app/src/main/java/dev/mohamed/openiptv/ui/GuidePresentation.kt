package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.LiveChannels
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.network.HttpException
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Calendar
import java.util.TimeZone

/** Channels the guide reads at most; the catalog pages them 500 at a time. */
internal const val GUIDE_CHANNEL_LIMIT = 1_000

/** Leading channels whose now/next one bulk read shows while their own schedules load. */
internal const val GUIDE_NOW_NEXT_PREVIEW_LIMIT = 400

/**
 * The guide lists the Live TV collection the viewer browses (one country at a time, as Live TV
 * does) and, where the catalog can tell, only the channels that have programmes.
 */
internal fun guideChannelFilter(
    providerId: Long?,
    collection: LibraryCategoryPrefix?,
    guideOnly: Boolean,
): LibraryFilter = LibraryFilter(providerId = providerId, categoryPrefix = collection?.value, guideOnly = guideOnly)

/** The catalog cannot filter by guide right now (no current guide); list every channel instead. */
internal fun Throwable.guideFilterUnavailable(): Boolean = this is HttpException && statusCode in setOf(400, 503)

/**
 * The country the guide lists is the one Live TV shows: its loaded choice (null for All
 * countries) when Live TV has loaded, otherwise the choice saved for next time.
 */
internal fun guideCollection(liveLibrary: LibraryState?, saved: LibraryCategoryPrefix?): LibraryCategoryPrefix? =
    if (liveLibrary != null && liveLibrary.type == dev.mohamed.openiptv.domain.ContentType.LIVE &&
        liveLibrary.loadedRequest != null
    ) {
        liveLibrary.categoryPrefix
    } else {
        saved
    }

/**
 * One row per channel. Copies of a channel (HD, RAW, HEVC or VIP feeds) share its name, once
 * quality labels are set aside as Live TV browse does, and its guide id; a regional or +1 variant
 * has another name or guide id and keeps its own row. The best copy with an archive leads the row
 * so past programmes can play; otherwise the copy browse would show.
 */
internal fun guideChannels(
    entries: List<MediaEntry>,
    collection: LibraryCategoryPrefix?,
    now: Long = System.currentTimeMillis(),
): List<MediaEntry> =
    LiveChannels.collapse(entries, now = now) { entry ->
        (collection?.value ?: "category:${entry.categoryRemoteId}") + "|guide:" + entry.epgChannelId
    }.map { group -> group.versions.firstOrNull { it.hasCatchup && it.catchupDays > 0 } ?: group.best }

/**
 * A row opens on the programme on air, or the first one still to come; a window that has
 * entirely passed opens at its start.
 */
internal fun guideAnchorIndex(programs: List<Program>, now: Long): Int =
    programs.indexOfFirst { it.endAt > now }.coerceAtLeast(0)

/**
 * Shows now/next from one bulk read in rows whose own schedules have not loaded. A loaded
 * schedule is never replaced, and programmes outside the window are left out.
 */
internal fun GuideState.applyNowNextPreview(
    request: GuideLoadRequest,
    currentProviderId: Long?,
    previews: Map<String, List<Program>>,
): GuideState? {
    if (currentProviderId != request.providerId || windowStartAt != request.windowStartAt ||
        windowHours != request.windowHours
    ) {
        return null
    }
    val windowEndAt = windowStartAt + windowHours * 3_600_000L
    val channelIds = channels.mapTo(HashSet(), MediaEntry::id)
    val additions = previews.mapNotNull { (mediaId, preview) ->
        if (mediaId !in channelIds || mediaId in loadedProgramChannelIds || !programs[mediaId].isNullOrEmpty()) {
            return@mapNotNull null
        }
        preview.filter { it.endAt > windowStartAt && it.startAt < windowEndAt }
            .takeIf(List<Program>::isNotEmpty)
            ?.let { mediaId to it }
    }
    return if (additions.isEmpty()) null else copy(programs = programs + additions)
}

private const val HALF_HOUR_MS = 30L * 60_000L

private fun alignToHalfHour(at: Long): Long = Math.floorDiv(at, HALF_HOUR_MS) * HALF_HOUR_MS

/** Days of listings the guide holds after now. */
internal const val GUIDE_DAYS_AHEAD = 4

/** Days after today the day picker offers; the last of them still ends inside the window. */
internal const val GUIDE_PICKER_DAYS_AHEAD = 3

/**
 * The guide holds a week of archive and four days ahead at once, so moving through time (Earlier,
 * Later, a day, Left and Right across midnight) never reloads a row.
 */
internal const val GUIDE_WINDOW_HOURS = (CATCHUP_MAX_DAYS + GUIDE_DAYS_AHEAD) * 24

/**
 * Where the guide's window starts: a week before the current half hour. It moves only when the
 * half hour does, so reopening the guide reloads its rows no more often than that.
 */
internal fun guideWindowStart(now: Long): Long = maxOf(0L, alignToHalfHour(now) - CATCHUP_MAX_DAYS * DAY_MS)

/** The time the TV rows start at and the time Up and Down keep to. */
internal data class GuideView(val startAt: Long, val anchorAt: Long)

/** The view kept inside the window, with its anchor in what the rows show. */
internal fun GuideView.within(spanMs: Long, windowStartAt: Long, windowEndAt: Long): GuideView {
    val start = startAt.coerceIn(windowStartAt, maxOf(windowStartAt, windowEndAt - spanMs))
    return GuideView(start, anchorAt.coerceIn(start, start + maxOf(0L, spanMs - 1)))
}

/** One page of Earlier or Later: what the rows show, rounded down to the half hour. */
internal fun guidePageMs(spanMs: Long): Long = maxOf(HALF_HOUR_MS, spanMs / HALF_HOUR_MS * HALF_HOUR_MS)

/**
 * Earlier ([step] -1) or Later (+1): the rows move by a page from the half hour they start at. The
 * anchor keeps its place in view, so Down lands where it would have before the move.
 */
internal fun guidePagedView(
    view: GuideView,
    spanMs: Long,
    step: Int,
    windowStartAt: Long,
    windowEndAt: Long,
): GuideView {
    val startAt = alignToHalfHour(view.startAt) + step * guidePageMs(spanMs)
    return GuideView(startAt, startAt + (view.anchorAt - view.startAt)).within(spanMs, windowStartAt, windowEndAt)
}

/**
 * A day from the picker keeps the clock time the viewer is looking at ([anchorAt]) on that day,
 * and the rows open half an hour before it so what was on just before shows too.
 */
internal fun guideDayView(anchorAt: Long, dayStart: Long, zone: TimeZone = TimeZone.getDefault()): GuideView {
    val clock = Calendar.getInstance(zone).apply { timeInMillis = anchorAt }
    // Calendar fields keep the clock time across a daylight-saving change between the two days.
    val at = Calendar.getInstance(zone).apply {
        timeInMillis = dayStart
        set(Calendar.HOUR_OF_DAY, clock.get(Calendar.HOUR_OF_DAY))
        set(Calendar.MINUTE, clock.get(Calendar.MINUTE))
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    return GuideView(startAt = alignToHalfHour(at - HALF_HOUR_MS), anchorAt = at)
}

/**
 * The days the picker offers: from the oldest day a listed channel's archive reaches (at most a
 * week; yesterday when no channel has one) to three days ahead.
 */
internal fun guidePickerDays(
    channels: List<MediaEntry>,
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
): List<Long> {
    val oldest = minOf(channels.mapNotNull { it.archiveHorizonAt(now) }.minOrNull() ?: now, now - DAY_MS)
    return scheduleDays(oldest, now + GUIDE_PICKER_DAYS_AHEAD * DAY_MS, zone)
}

/** The half hours the time bar marks across what the rows show. */
internal fun guideTimeTicks(originAt: Long, spanMs: Long): List<Long> {
    var tick = alignToHalfHour(originAt)
    if (tick < originAt) tick += HALF_HOUR_MS
    return buildList {
        while (tick < originAt + spanMs) {
            add(tick)
            tick += HALF_HOUR_MS
        }
    }
}

/**
 * A row as the time line draws it. Listings sometimes overlap ("Allez l'Union 8:25–9:15" under
 * "Ligue 1 9:00"); each programme is then drawn only up to the next one's start, so cells never
 * cover each other. These copies are for drawing and moving focus only: OK, the details panel and
 * catch-up act on the programme's own times. Index i is always the row's programme i.
 */
internal fun guideShownPrograms(programs: List<Program>): List<Program> {
    var clipped = false
    val shown = programs.mapIndexed { index, program ->
        val nextStart = programs.getOrNull(index + 1)?.startAt
        if (nextStart != null && nextStart > program.startAt && nextStart < program.endAt) {
            clipped = true
            program.copy(endAt = nextStart)
        } else {
            program
        }
    }
    return if (clipped) shown else programs
}

/** "45 min", "1 h", "1 h 30 min": a programme's length in the details panel. */
internal fun guideDurationLabel(durationMs: Long): String {
    val minutes = ((durationMs + 30_000L) / 60_000L).coerceAtLeast(1L)
    if (minutes < 60L) return "$minutes min"
    val hours = minutes / 60L
    val rest = minutes % 60L
    return if (rest == 0L) "$hours h" else "$hours h $rest min"
}

/** A programme still to come: "Starts in 25 min" or "Starts in 2 h" soon, its day and time later. */
internal fun guideStartsLabel(
    startAt: Long,
    now: Long,
    dayLabel: (Long) -> String,
    timeLabel: (Long) -> String,
): String {
    val minutes = ((startAt - now + 59_999L) / 60_000L).coerceAtLeast(1L)
    return when {
        minutes < 60L -> "Starts in $minutes min"
        minutes < 6 * 60L -> {
            val hours = minutes / 60L
            val rest = minutes % 60L
            if (rest == 0L) "Starts in $hours h" else "Starts in $hours h $rest min"
        }
        else -> "${dayLabel(startAt)} ${timeLabel(startAt)}"
    }
}

/** The details panel's chip: what can be done with the programme now. */
internal fun guideAvailabilityLabel(
    availability: ProgrammeAvailability,
    program: Program,
    now: Long,
    dayLabel: (Long) -> String,
    timeLabel: (Long) -> String,
): String = when (availability) {
    ProgrammeAvailability.Live -> "LIVE · ${liveProgramRemainingLabel(program.endAt - now)}"
    ProgrammeAvailability.CatchUp -> "CATCH-UP"
    ProgrammeAvailability.Missed -> "Not in archive"
    ProgrammeAvailability.Upcoming -> guideStartsLabel(program.startAt, now, dayLabel, timeLabel)
}

/** The quiet hint naming what OK does, matching [primaryGuideAction]. */
internal fun guideOkHint(availability: ProgrammeAvailability): String = when (availability) {
    ProgrammeAvailability.Live -> "OK: watch live"
    ProgrammeAvailability.CatchUp -> "OK: watch from the start"
    ProgrammeAvailability.Missed -> "OK: channel details"
    ProgrammeAvailability.Upcoming -> "OK: record"
}

/** Earlier, Later or a day: the rows move to [view] without reloading the week they hold. */
internal fun GuideState.showing(view: GuideView): GuideState =
    copy(viewStartAt = view.startAt, viewAnchorAt = view.anchorAt, viewMoves = viewMoves + 1)

/** Now: the rows follow the current time again. */
internal fun GuideState.showingNow(): GuideState = copy(viewStartAt = null, viewAnchorAt = null, viewMoves = viewMoves + 1)

/**
 * Where the rows are as a programme opens, so Back from the player finds them at the same time. The
 * rows on screen do not move for it.
 */
internal fun GuideState.keepingView(view: GuideView): GuideState =
    if (viewStartAt == view.startAt && viewAnchorAt == view.anchorAt) this
    else copy(viewStartAt = view.startAt, viewAnchorAt = view.anchorAt)

/** A guide opened afresh starts on what is on now, not where it was last left. */
internal fun GuideState.openedAfresh(): GuideState =
    if (viewStartAt == null && viewAnchorAt == null) this else copy(viewStartAt = null, viewAnchorAt = null)

/**
 * On TV every row starts at one shared time, so the column under focus is the same time on every
 * channel. The guide opens half an hour before the current half hour, so the now line sits clear of
 * the titles and what just ended (often replayable) is in view; a window that does not hold now
 * opens at its start.
 */
internal fun guideGridInitialOrigin(windowStartAt: Long, windowHours: Int, now: Long): Long {
    val windowEndAt = windowStartAt + windowHours * 3_600_000L
    return if (now in windowStartAt until windowEndAt) maxOf(windowStartAt, alignToHalfHour(now) - HALF_HOUR_MS) else windowStartAt
}

/**
 * The shared start after focus moves to [program]: unchanged while the programme is in view, back
 * to its half hour when it lies before the start, and forward to its half hour once it starts in
 * the last third of the view. It never leaves the guide window.
 */
internal fun guideGridOriginShowing(
    program: Program,
    origin: Long,
    spanMs: Long,
    windowStartAt: Long,
    windowEndAt: Long,
    keepInView: Long? = null,
): Long {
    // A programme mostly before the start shows as a sliver; bring back enough of it to read.
    val visibleMs = minOf(program.endAt, origin + spanMs) - maxOf(program.startAt, origin)
    val readableMs = minOf(program.endAt - program.startAt, GUIDE_READABLE_MS)
    var target = when {
        program.endAt <= origin -> alignToHalfHour(program.startAt)
        program.startAt >= origin + spanMs * 2 / 3 -> alignToHalfHour(program.startAt)
        visibleMs < readableMs -> alignToHalfHour(program.startAt)
        else -> origin
    }
    // Up and Down move only as far as keeps the anchor time in view.
    if (keepInView != null) target = target.coerceIn(keepInView - spanMs * 2 / 3, keepInView)
    val latest = maxOf(windowStartAt, windowEndAt - spanMs)
    return target.coerceIn(windowStartAt, latest)
}

/** Half an hour of a programme, or all of a shorter one, is enough to read its title and time. */
internal const val GUIDE_READABLE_MS = 30L * 60_000L

/**
 * Where a programme sits in a row, in milliseconds from the shared start. [index] is its place in
 * the list laid out, so a cell drawn from a [guideShownPrograms] copy finds the row's own programme.
 */
internal data class GuideGridPlacement(val program: Program, val offsetMs: Long, val durationMs: Long, val index: Int = -1)

/**
 * The programmes a row lays out around the shared start: those in view plus [marginMs] either
 * side, so Left and Right always have a neighbour to move to. The programme on air at the start
 * begins at the left edge, so its title stays in view.
 */
internal fun guideGridPlacements(
    programs: List<Program>,
    origin: Long,
    spanMs: Long,
    windowStartAt: Long,
    windowEndAt: Long,
    marginMs: Long = 3 * 3_600_000L,
): List<GuideGridPlacement> = programs.mapIndexedNotNull { index, program ->
    val start = maxOf(program.startAt, windowStartAt)
    val end = minOf(program.endAt, windowEndAt)
    if (end <= start || end <= origin - marginMs || start >= origin + spanMs + marginMs) return@mapIndexedNotNull null
    val shownStart = if (start < origin && end > origin) origin else start
    GuideGridPlacement(program, offsetMs = shownStart - origin, durationMs = end - shownStart, index = index)
}

/** Whether any of [programs] shows between [origin] and the end of what the rows show. */
internal fun guideRowShowsAny(programs: List<Program>, origin: Long, spanMs: Long): Boolean =
    programs.any { it.endAt > origin && it.startAt < origin + spanMs }

/**
 * A row's programmes in start order, one per start time. Rows key their programmes by start time,
 * so a refresh that brings the same schedule under other ids (the bulk preview, then the channel's
 * own listing) keeps the focused programme in place.
 */
internal fun guideRowPrograms(programs: List<Program>): List<Program> =
    // A listing that ends before it starts has no place on the time line.
    programs.filter { it.endAt > it.startAt }.sortedBy(Program::startAt).distinctBy(Program::startAt)

/**
 * Per-row results kept while a row's schedule is the same list, so one row loading never redoes
 * every other row. A week of listings per row makes that work worth keeping on a Fire TV Stick.
 */
internal class GuideRowMemo<T>(private val compute: (channelId: String, programs: List<Program>) -> T) {
    private val cache = HashMap<String, Pair<List<Program>, T>>()

    fun of(rows: Map<String, List<Program>>): Map<String, T> {
        cache.keys.retainAll(rows.keys)
        return rows.mapValues { (channelId, programs) ->
            val cached = cache[channelId]
            if (cached != null && cached.first === programs) {
                cached.second
            } else {
                compute(channelId, programs).also { cache[channelId] = programs to it }
            }
        }
    }
}

/** The programme on at [at], else the next one, else the last before it. */
internal fun guideProgramAt(programs: List<Program>, at: Long): Program? =
    programs.firstOrNull { at >= it.startAt && at < it.endAt }
        ?: programs.firstOrNull { it.startAt >= at }
        ?: programs.lastOrNull { it.endAt <= at }

/**
 * The time Up and Down keep to, like the Android TV and YouTube TV guides: now when the window
 * holds it, otherwise the window's start. Left and Right move it; Up and Down never do.
 */
internal fun guideGridInitialAnchor(windowStartAt: Long, windowHours: Int, now: Long): Long {
    val windowEndAt = windowStartAt + windowHours * 3_600_000L
    return if (now in windowStartAt until windowEndAt) now else windowStartAt
}

/** After Left or Right, the anchor is where the focused programme starts in view. */
internal fun guideGridAnchorAfterMove(program: Program, origin: Long): Long = maxOf(program.startAt, origin)

/** The programme a row offers focus arriving at a time, and the rows' start that shows it. */
internal data class GuideRowTarget(val program: Program, val originAt: Long)

/**
 * Where focus lands arriving in a row at [anchor] (Up, Down, Now, opening): the programme on then,
 * else the nearest, when it shows once the rows move only as far as keeps the anchor in view.
 * Null when the row lists nothing there, so focus takes the channel rather than a programme out
 * of sight. [shown] is the row as drawn ([guideShownPrograms]).
 */
internal fun guideRowProgramInView(
    shown: List<Program>,
    anchor: Long,
    origin: Long,
    spanMs: Long,
    windowStartAt: Long,
    windowEndAt: Long,
): GuideRowTarget? {
    val program = guideProgramAt(shown, anchor) ?: return null
    val target = guideGridOriginShowing(program, origin, spanMs, windowStartAt, windowEndAt, keepInView = anchor)
    return if (program.endAt > target && program.startAt < target + spanMs) GuideRowTarget(program, target) else null
}

/**
 * A guide opened on another country or provider never shows the previous list while the new one
 * loads; the same list keeps its rows, and its schedules show until they reload.
 */
internal fun GuideState.forCollection(collection: LibraryCategoryPrefix?, providerId: Long?): GuideState =
    if (!channelLoadCompleted || (collectionPrefix == collection && collectionProviderId == providerId)) {
        this
    } else {
        copy(
            channels = emptyList(),
            programs = emptyMap(),
            loadingProgramChannelIds = emptySet(),
            loadedProgramChannelIds = emptySet(),
            programLoadErrors = emptyMap(),
            channelLoadCompleted = false,
        )
    }

/** The details line describes only a channel and programme the guide still shows. */
internal fun guideFocusShown(
    focus: GuideFocus?,
    channels: List<MediaEntry>,
    rowPrograms: Map<String, List<Program>>,
): GuideFocus? {
    focus ?: return null
    if (channels.none { it.id == focus.channel.id }) return null
    val program = focus.program ?: return focus
    return focus.takeIf { rowPrograms[focus.channel.id].orEmpty().any { it.startAt == program.startAt } }
}

/** What a programme cell has room for at its width on the time line. */
internal data class GuideCardCells(val title: Boolean, val titleLines: Int, val time: Boolean, val icon: Boolean)

/**
 * A sliver shows nothing; a narrow cell one title line with an ellipsis, never a word broken in
 * two. The time shows only when its whole range fits ([timeWidth] is its measured width); the
 * details line names the focused programme's time anyway. The icon needs room beside it.
 */
internal fun guideCardCells(width: Dp, timeWidth: Dp): GuideCardCells {
    val content = width - GuideCardPadding * 2
    val time = timeWidth <= content
    return GuideCardCells(
        title = width >= 40.dp,
        titleLines = if (width >= 160.dp) 2 else 1,
        time = time,
        icon = time && content - timeWidth >= 25.dp,
    )
}

/** The padding inside a programme cell. */
internal val GuideCardPadding = 11.dp
