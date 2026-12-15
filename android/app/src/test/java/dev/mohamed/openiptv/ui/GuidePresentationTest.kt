package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.network.HttpException
import java.io.IOException
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.compose.ui.unit.dp

class GuidePresentationTest {
    private val hour = 3_600_000L
    private val now = 1_793_913_300_000L // 2026-11-05 21:15 UTC

    @Test
    fun rowsOpenOnTheProgrammeOnAirOrTheNextOneToCome() {
        val programmes = listOf(
            program("news", now - 3 * hour, now - hour),
            program("news", now - hour, now + hour),
            program("news", now + hour, now + 2 * hour),
        )

        assertEquals(1, guideAnchorIndex(programmes, now))
        // Between programmes the next one leads.
        assertEquals(1, guideAnchorIndex(programmes.filterIndexed { index, _ -> index != 1 }, now))
        // A window that has passed opens at its start; one still to come at its first programme.
        assertEquals(0, guideAnchorIndex(programmes, now + 3 * hour))
        assertEquals(0, guideAnchorIndex(programmes, now - 4 * hour))
        assertEquals(0, guideAnchorIndex(emptyList(), now))
    }

    @Test
    fun theGuideHoldsAWeekBackAndFourDaysAheadAndMovesOnlyWithTheHalfHour() {
        val openedAtLaunch = GuideState(windowStartAt = now - 6 * hour, windowHours = 24)

        val reopened = openedAtLaunch.anchoredToNow(now)
        // A week before the current half hour (21:00), so the whole archive is in the window.
        assertEquals(now - 15 * 60_000L - 7 * DAY_MS, reopened.windowStartAt)
        assertEquals(guideWindowStart(now), reopened.windowStartAt)
        assertEquals(11 * 24, reopened.windowHours)
        assertTrue(reopened.windowStartAt + reopened.windowHours * hour >= now + 4 * DAY_MS - 30 * 60_000L)
        // Within the half hour nothing changes, so the rows do not reload.
        assertSame(reopened, reopened.anchoredToNow(now + 10 * 60_000L))

        // The viewer's view is a time of its own: the window moving at 21:30 keeps it.
        val viewing = reopened.showing(GuideView(now - DAY_MS, now - DAY_MS + 15 * 60_000L))
        val moved = viewing.anchoredToNow(now + 20 * 60_000L)
        assertEquals(reopened.windowStartAt + 30 * 60_000L, moved.windowStartAt)
        assertEquals(viewing.viewStartAt, moved.viewStartAt)
        assertEquals(viewing.viewAnchorAt, moved.viewAnchorAt)
        assertEquals(viewing.viewMoves, moved.viewMoves)
    }

    @Test
    fun earlierNowLaterAndADayAreExplicitViewsThatNeverReload() {
        val guide = GuideState(windowStartAt = guideWindowStart(now))
        val start = now - 15 * 60_000L

        val moved = guide.showing(GuideView(start - 2 * hour, now - 2 * hour))
        assertEquals(start - 2 * hour, moved.viewStartAt)
        assertEquals(now - 2 * hour, moved.viewAnchorAt)
        assertEquals(1, moved.viewMoves)
        assertEquals("Moving through time keeps the window", guide.windowStartAt, moved.windowStartAt)
        // The same view twice still moves the rows back to it.
        assertEquals(2, moved.showing(GuideView(start - 2 * hour, now - 2 * hour)).viewMoves)

        // Opening a programme keeps where the rows are without moving them.
        assertSame(moved, moved.keepingView(GuideView(start - 2 * hour, now - 2 * hour)))
        val kept = moved.keepingView(GuideView(start - hour, now - hour))
        assertEquals(start - hour, kept.viewStartAt)
        assertEquals(1, kept.viewMoves)

        val backToNow = kept.showingNow()
        assertNull(backToNow.viewStartAt)
        assertNull(backToNow.viewAnchorAt)
        assertEquals(2, backToNow.viewMoves)

        // A guide opened afresh starts on now; one already there is left alone.
        assertNull(kept.openedAfresh().viewStartAt)
        assertSame(backToNow, backToNow.openedAfresh())
    }

    @Test
    fun earlierAndLaterMoveOnePageAndKeepTheAnchorsPlace() {
        val windowStart = guideWindowStart(now)
        val windowEnd = windowStart + GUIDE_WINDOW_HOURS * hour
        val span = 121 * 60_000L // 728 dp of rows at 6 dp a minute
        val origin = now - 15 * 60_000L // 21:00

        assertEquals(2 * hour, guidePageMs(span))
        assertEquals(30 * 60_000L, guidePageMs(10 * 60_000L))
        assertEquals(GuideView(origin - 2 * hour, now - 2 * hour), guidePagedView(GuideView(origin, now), span, -1, windowStart, windowEnd))
        assertEquals(GuideView(origin + 2 * hour, now + 2 * hour), guidePagedView(GuideView(origin, now), span, 1, windowStart, windowEnd))
        // Never before the archive's start or past the last listings.
        assertEquals(
            GuideView(windowStart, windowStart),
            guidePagedView(GuideView(windowStart + 30 * 60_000L, windowStart + 45 * 60_000L), span, -1, windowStart, windowEnd),
        )
        assertEquals(windowEnd - span, guidePagedView(GuideView(windowEnd - span, windowEnd - 60_000L), span, 1, windowStart, windowEnd).startAt)
    }

    @Test
    fun aDayFromThePickerKeepsTheClockTimeWithHalfAnHourBeforeIt() {
        val london = TimeZone.getTimeZone("Europe/London")
        val saturdayEvening = 1_792_872_900_000L // Sat 24 Oct 2026 21:15 BST
        val monday = 1_792_972_800_000L // Mon 26 Oct 2026 00:00 GMT, after the clocks went back

        val view = guideDayView(saturdayEvening, monday, london)

        assertEquals(1_793_049_300_000L, view.anchorAt) // 21:15 GMT, the same clock time
        assertEquals(1_793_046_600_000L, view.startAt) // 20:30
        // A day reaching before the window opens at its start, with the anchor in view.
        val windowStart = view.startAt + hour
        assertEquals(GuideView(windowStart, windowStart), view.within(2 * hour, windowStart, windowStart + DAY_MS))
    }

    @Test
    fun thePickerOffersTheOldestArchiveDayToThreeDaysAhead() {
        val dubai = TimeZone.getTimeZone("Asia/Dubai")
        val morning = 1_795_410_000_000L // Mon 23 Nov 2026 09:00 in Dubai
        val today = 1_795_377_600_000L
        val week = live("1", "Week", catchupDays = 7)
        val threeDays = live("2", "Three", catchupDays = 3)
        val none = live("3", "None")

        assertEquals((-7..3).map { today + it * DAY_MS }, guidePickerDays(listOf(none, threeDays, week), morning, dubai))
        assertEquals((-3..3).map { today + it * DAY_MS }, guidePickerDays(listOf(threeDays), morning, dubai))
        // Without an archive, yesterday still shows what was missed.
        assertEquals((-1..3).map { today + it * DAY_MS }, guidePickerDays(listOf(none), morning, dubai))
        // An archive longer than a week is offered for a week.
        assertEquals(today - 7 * DAY_MS, guidePickerDays(listOf(live("4", "Long", catchupDays = 14)), morning, dubai).first())
    }

    @Test
    fun theTimeBarMarksEachHalfHourInView() {
        val nine = now - 15 * 60_000L
        val span = 121 * 60_000L

        assertEquals((0..4).map { nine + it * 30 * 60_000L }, guideTimeTicks(nine, span))
        assertEquals((1..4).map { nine + it * 30 * 60_000L }, guideTimeTicks(nine + 10 * 60_000L, span))
        assertTrue(guideTimeTicks(nine + 1, 20 * 60_000L).isEmpty())
    }

    @Test
    fun overlappingListingsAreDrawnSideBySideWithTheirOwnTimesKept() {
        val at = { hours: Int, minutes: Int -> now + hours * hour + minutes * 60_000L }
        val union = program("eleven", at(8, 25), at(9, 15))
        val ligue = program("eleven", at(8, 50), at(9, 0))
        val laatste = program("eleven", at(9, 0), at(10, 0))
        val unionAgain = program("eleven", at(9, 15), at(10, 0))
        val row = listOf(union, ligue, laatste, unionAgain)

        val shown = guideShownPrograms(row)

        assertEquals(row.map(Program::startAt), shown.map(Program::startAt))
        assertEquals(listOf(at(8, 50), at(9, 0), at(9, 15), at(10, 0)), shown.map(Program::endAt))
        // Only the drawing changes: the row's own programmes keep their times.
        assertEquals(at(9, 15), union.endAt)
        val placements = guideGridPlacements(shown, at(8, 0), 3 * hour, now, now + DAY_MS)
        placements.zipWithNext().forEach { (before, after) ->
            assertTrue("Cells never overlap", before.offsetMs + before.durationMs <= after.offsetMs)
        }
        assertEquals(listOf(0, 1, 2, 3), placements.map(GuideGridPlacement::index))
        // A row without overlaps is drawn as it is.
        val plain = listOf(union.copy(endAt = at(8, 50)), ligue)
        assertSame(plain, guideShownPrograms(plain))
        // A listing that ends before it starts has no place in the row.
        assertEquals(listOf(ligue), guideRowPrograms(listOf(ligue, program("eleven", at(11, 0), at(11, 0)))))
    }

    @Test
    fun focusArrivingInARowLandsOnlyOnAProgrammeInView() {
        val windowStart = guideWindowStart(now)
        val windowEnd = windowStart + GUIDE_WINDOW_HOURS * hour
        val origin = now - 15 * 60_000L
        val span = 2 * hour
        val onAir = program("bbc", now - hour, now + hour)
        val tomorrow = program("bbc", now + DAY_MS, now + DAY_MS + hour)

        assertEquals(GuideRowTarget(onAir, origin), guideRowProgramInView(listOf(onAir, tomorrow), now, origin, span, windowStart, windowEnd))
        // Listed only tomorrow: the channel takes focus instead.
        assertNull(guideRowProgramInView(listOf(tomorrow), now, origin, span, windowStart, windowEnd))
        assertNull(guideRowProgramInView(emptyList(), now, origin, span, windowStart, windowEnd))
        assertTrue(guideRowShowsAny(listOf(onAir), origin, span))
        assertFalse(guideRowShowsAny(listOf(tomorrow), origin, span))
    }

    @Test
    fun theDetailsPanelSaysHowAProgrammeCanBeWatched() {
        val dayLabel = { _: Long -> "Tomorrow" }
        val timeLabel = { _: Long -> "21:00" }
        val onAir = program("bbc", now - hour, now + 32 * 60_000L)

        assertEquals("LIVE · 32 min left", guideAvailabilityLabel(ProgrammeAvailability.Live, onAir, now, dayLabel, timeLabel))
        assertEquals("CATCH-UP", guideAvailabilityLabel(ProgrammeAvailability.CatchUp, onAir, now, dayLabel, timeLabel))
        assertEquals("Not in archive", guideAvailabilityLabel(ProgrammeAvailability.Missed, onAir, now, dayLabel, timeLabel))
        assertEquals("Starts in 25 min", guideStartsLabel(now + 25 * 60_000L, now, dayLabel, timeLabel))
        assertEquals("Starts in 2 h", guideStartsLabel(now + 2 * hour, now, dayLabel, timeLabel))
        assertEquals("Starts in 2 h 15 min", guideStartsLabel(now + 135 * 60_000L, now, dayLabel, timeLabel))
        assertEquals("Tomorrow 21:00", guideStartsLabel(now + DAY_MS, now, dayLabel, timeLabel))
        assertEquals("45 min", guideDurationLabel(45 * 60_000L))
        assertEquals("1 h", guideDurationLabel(hour))
        assertEquals("1 h 30 min", guideDurationLabel(90 * 60_000L))
        assertEquals("OK: watch from the start", guideOkHint(ProgrammeAvailability.CatchUp))
        assertEquals("OK: record", guideOkHint(ProgrammeAvailability.Upcoming))
    }

    @Test
    fun aRowLoadingRedoesOnlyItsOwnSchedule() {
        var computed = 0
        val memo = GuideRowMemo { _, programs ->
            computed++
            guideRowPrograms(programs)
        }
        val news = listOf(program("news", now, now + hour))
        val sport = listOf(program("sport", now, now + hour))

        val first = memo.of(mapOf("news" to news, "sport" to sport))
        val second = memo.of(mapOf("news" to news, "sport" to sport + program("sport", now + hour, now + 2 * hour)))

        assertEquals(3, computed)
        assertSame(first["news"], second["news"])
        assertEquals(2, second["sport"]?.size)
    }

    @Test
    fun theGuideListsTheLiveTvCountryAndOnlyChannelsWithAGuide() {
        val country = LibraryCategoryPrefix(providerId = 7L, value = "UK")

        val filter = guideChannelFilter(providerId = 7L, collection = country, guideOnly = true)
        assertEquals(7L, filter.providerId)
        assertEquals("UK", filter.categoryPrefix)
        assertTrue(filter.guideOnly)

        val everything = guideChannelFilter(providerId = null, collection = null, guideOnly = false)
        assertNull(everything.categoryPrefix)
        assertFalse(everything.guideOnly)
    }

    @Test
    fun withoutACurrentCatalogGuideTheGuideListsEveryChannel() {
        assertTrue(HttpException(503, "no current guide", "guide_unavailable").guideFilterUnavailable())
        assertTrue(HttpException(400, "guide=true requires type=live", "invalid_request").guideFilterUnavailable())
        assertFalse(HttpException(500, "boom").guideFilterUnavailable())
        assertFalse(HttpException(401, "unauthorized").guideFilterUnavailable())
        assertFalse(IOException("offline").guideFilterUnavailable())
    }

    @Test
    fun theGuideListsTheCountryLiveTvShows() {
        val uk = LibraryCategoryPrefix(providerId = 1L, value = "UK")
        val saved = LibraryCategoryPrefix(providerId = 1L, value = "AR")
        val loaded = LibraryState(type = ContentType.LIVE, categoryPrefix = uk, loadedRequest = loadedLiveRequest())

        assertEquals(uk, guideCollection(loaded, saved))
        // All countries in Live TV is all countries in the guide, whatever was saved before.
        assertNull(guideCollection(loaded.copy(categoryPrefix = null), saved))
        // Before Live TV loads, the saved choice it will open on.
        assertEquals(saved, guideCollection(LibraryState(type = ContentType.LIVE, categoryPrefix = uk), saved))
        assertEquals(saved, guideCollection(null, saved))
        assertEquals(saved, guideCollection(loaded.copy(type = ContentType.MOVIE), saved))
    }

    @Test
    fun regionalAndTimeshiftedVariantsKeepTheirOwnRows() {
        val itv = live("162104", "UK: ITV 1 HD ◉", guideId = "ITV1.uk", catchupDays = 3)
        val itvRaw = live("162105", "UK: ITV 1 RAW", guideId = "ITV1.uk")
        val itvPlusOne = live("283547", "UK: ITV 1 +1 ◉", guideId = "ITV1.uk", catchupDays = 3)
        val bbcOxford = live("497001", "UK: BBC ONE HD ◉", guideId = "BBCOneOxford.uk", catchupDays = 3)
        val bbcOne = live("162096", "UK: BBC ONE FHD", guideId = "BBCOne.uk")

        val rows = guideChannels(listOf(itv, itvRaw, itvPlusOne, bbcOxford, bbcOne), LibraryCategoryPrefix(1L, "UK"), now)

        assertEquals(listOf(itv.id, itvPlusOne.id, bbcOxford.id, bbcOne.id), rows.map(MediaEntry::id))
    }

    @Test
    fun tvRowsShareOneStartTimeThatFollowsFocus() {
        val windowStart = now - hour - 15 * 60_000L // 20:00
        val windowEnd = windowStart + 24 * hour
        val span = 2 * hour
        // Opens half an hour before the current half hour; a window moved away opens at its start.
        assertEquals(now - 45 * 60_000L, guideGridInitialOrigin(windowStart, 24, now))
        assertEquals(windowStart, guideGridInitialOrigin(windowStart, 24, windowStart + 10 * 60_000L))
        assertEquals(windowStart + 6 * hour, guideGridInitialOrigin(windowStart + 6 * hour, 24, now))
        val origin = now - 15 * 60_000L // 21:00
        val onAir = program("itv", origin - 15 * 60_000L, origin + 70 * 60_000L)
        val inView = program("itv", origin + 70 * 60_000L, origin + 80 * 60_000L)
        val lastThird = program("itv", origin + 85 * 60_000L, origin + 3 * hour)
        val earlier = program("itv", origin - hour, origin - 15 * 60_000L)

        assertEquals(origin, guideGridOriginShowing(onAir, origin, span, windowStart, windowEnd))
        assertEquals(origin, guideGridOriginShowing(inView, origin, span, windowStart, windowEnd))
        assertEquals(origin + hour, guideGridOriginShowing(lastThird, origin, span, windowStart, windowEnd))
        assertEquals(origin - hour, guideGridOriginShowing(earlier, origin, span, windowStart, windowEnd))
        // Never before the window or past its last view.
        assertEquals(windowStart, guideGridOriginShowing(program("x", windowStart - hour, windowStart - 1), origin, span, windowStart, windowEnd))
        assertEquals(windowEnd - span, guideGridOriginShowing(program("x", windowEnd - 30 * 60_000L, windowEnd), origin, span, windowStart, windowEnd))
    }

    @Test
    fun rowsLayOutProgrammesWhereTheirTimeIs() {
        val windowStart = now - 2 * hour
        val windowEnd = now + 22 * hour
        val origin = now
        val onAir = program("itv", now - 30 * 60_000L, now + 30 * 60_000L)
        val next = program("itv", now + 30 * 60_000L, now + hour)
        val ended = program("itv", now - 2 * hour, now - 30 * 60_000L)
        val farAway = program("itv", now + 10 * hour, now + 11 * hour)

        val placements = guideGridPlacements(listOf(ended, onAir, next, farAway), origin, 2 * hour, windowStart, windowEnd)

        assertEquals(listOf(ended, onAir, next), placements.map(GuideGridPlacement::program))
        // The programme on air starts at the left edge, so its title shows.
        assertEquals(0L, placements[1].offsetMs)
        assertEquals(30 * 60_000L, placements[1].durationMs)
        assertEquals(30 * 60_000L, placements[2].offsetMs)
        assertEquals(-2 * hour, placements[0].offsetMs)
    }

    @Test
    fun upAndDownKeepToOneAnchorTimeInsteadOfDriftingLater() {
        // The emulator pass: from about 3 AM, Down went 1:00 → 2:00 → 1:25 → 2:35 → 3:00.
        val at = { hours: Int, minutes: Int -> now + hours * hour + minutes * 60_000L }
        val rows = listOf(
            listOf(program("bbc1", at(0, 0), at(5, 0))),
            listOf(program("bbcnews", at(1, 0), at(1, 30)), program("bbcnews", at(1, 30), at(3, 0)), program("bbcnews", at(3, 0), at(3, 30))),
            listOf(program("bbc2", at(0, 25), at(2, 25)), program("bbc2", at(2, 25), at(4, 0))),
            listOf(program("bbc4", at(1, 35), at(2, 35)), program("bbc4", at(2, 35), at(3, 35))),
            listOf(program("itv", at(0, 0), at(2, 0)), program("itv", at(2, 0), at(4, 0))),
        )
        val anchor = at(2, 50)

        val path = rows.map { guideProgramAt(it, anchor) }

        assertTrue(path.all { it != null && anchor >= it.startAt && anchor < it.endAt })
        // Without a programme on at the anchor, the next one, else the last before it.
        assertEquals(rows[1][2], guideProgramAt(rows[1].take(1) + rows[1].drop(2), anchor))
        assertEquals(rows[3][0], guideProgramAt(rows[3].take(1), anchor))
        assertNull(guideProgramAt(emptyList(), anchor))
        // Left and Right set it where the focused programme starts in view; it starts at now.
        assertEquals(at(2, 25), guideGridAnchorAfterMove(rows[2][1], origin = at(2, 0)))
        assertEquals(at(2, 0), guideGridAnchorAfterMove(rows[2][0], origin = at(2, 0)))
        assertEquals(now, guideGridInitialAnchor(now - hour, 24, now))
        assertEquals(now + 6 * hour, guideGridInitialAnchor(now + 6 * hour, 24, now))
    }

    @Test
    fun rowsKeyProgrammesByStartSoARefreshUnderOtherIdsKeepsFocus() {
        val bulk = program("itv", now - hour, now + hour)
        val listing = bulk.copy(id = "1:program:162104:listing-77")
        val next = program("itv", now + hour, now + 2 * hour)

        assertEquals(listOf(bulk, next), guideRowPrograms(listOf(next, bulk, listing)))
    }

    @Test
    fun reopeningOnAnotherCountryNeverShowsThePreviousList() {
        val uk = LibraryCategoryPrefix(1L, "UK")
        val shown = GuideState(
            channels = listOf(live("483974", "4K: V SPORT UHD")),
            programs = mapOf("1:live:483974" to listOf(program("vsport", now - hour, now + hour))),
            loadedProgramChannelIds = setOf("1:live:483974"),
            channelLoadCompleted = true,
            collectionPrefix = null,
            collectionProviderId = 1L,
        )

        val opened = shown.forCollection(uk, providerId = 1L)
        assertTrue(opened.channels.isEmpty() && opened.programs.isEmpty() && !opened.channelLoadCompleted)
        assertSame(shown, shown.forCollection(null, providerId = 1L))
        assertTrue(shown.forCollection(null, providerId = 2L).channels.isEmpty())
        val neverLoaded = GuideState()
        assertSame(neverLoaded, neverLoaded.forCollection(uk, providerId = 1L))
    }

    @Test
    fun aRefreshOfTheSameListKeepsSchedulesUntilEachRowReloads() {
        val news = live("1", "News")
        val request = GuideLoadRequest(providerId = 1L, windowStartAt = now - hour, windowHours = 24)
        val schedule = listOf(program("news", now - hour, now + hour))
        val shown = GuideState(
            channels = listOf(news),
            programs = mapOf(news.id to schedule),
            loadedProgramChannelIds = setOf(news.id),
            windowStartAt = request.windowStartAt,
            windowHours = request.windowHours,
            channelLoadCompleted = true,
        )

        val reloaded = requireNotNull(shown.applyLoadResult(request, 1L, listOf(news), emptyMap()))
        val kept = requireNotNull(reloaded.applyNowNextPreview(request, 1L, shown.programs))

        assertEquals(schedule, kept.programs[news.id])
        assertFalse("The row still reloads its own schedule", news.id in kept.loadedProgramChannelIds)
    }

    @Test
    fun theDetailsLineDescribesOnlyWhatTheGuideStillShows() {
        val itv = live("162104", "UK: ITV 1 HD")
        val vsport = live("483974", "4K: V SPORT UHD")
        val onAir = program("itv", now - hour, now + hour)
        val rows = mapOf(itv.id to listOf(onAir))

        assertEquals(GuideFocus(itv, onAir), guideFocusShown(GuideFocus(itv, onAir), listOf(itv), rows))
        assertEquals(GuideFocus(itv, null), guideFocusShown(GuideFocus(itv, null), listOf(itv), rows))
        assertNull(guideFocusShown(GuideFocus(vsport, program("vsport", now, now + hour)), listOf(itv), rows))
        assertNull(guideFocusShown(GuideFocus(itv, program("itv", now + hour, now + 2 * hour)), listOf(itv), rows))
        assertNull(guideFocusShown(null, listOf(itv), rows))
    }

    @Test
    fun narrowCellsKeepWholeWordsAndShowTheTimeOnlyWhenItFits() {
        val range = 120.dp // "12:50 AM–1:15 AM" measured
        assertFalse(guideCardCells(20.dp, range).title)
        val narrow = guideCardCells(84.dp, range) // "Business Today", 15 minutes
        assertTrue(narrow.title)
        assertEquals(1, narrow.titleLines)
        assertFalse(narrow.time)
        // Half an hour: "8:35 AM–9:00 AM" does not fit and is dropped ("8:35 AM…"); "08:35–09:00" fits.
        assertFalse(guideCardCells(144.dp, 130.dp).time)
        val half = guideCardCells(144.dp, 76.dp)
        assertEquals(1, half.titleLines)
        assertTrue(half.time && half.icon)
        // The icon only takes room the time leaves.
        val tight = guideCardCells(144.dp, 110.dp)
        assertTrue(tight.time)
        assertFalse(tight.icon)
        val hour = guideCardCells(354.dp, range)
        assertEquals(2, hour.titleLines)
        assertTrue(hour.time && hour.icon)
        assertTrue(guideCardCells(range + GuideCardPadding * 2, range).time)
    }

    @Test
    fun leftOntoAProgrammeMostlyBeforeTheStartBringsItBack() {
        // The emulator pass: the rows started at 8:30 and Left went to Mortimer & Whitehouse 8:00–8:35.
        val origin = now + 30 * 60_000L
        val windowStart = now - 2 * hour
        val windowEnd = windowStart + 24 * hour
        val span = 2 * hour
        val mostlyBefore = program("bbc2", now, now + 35 * 60_000L)

        assertEquals(now - 15 * 60_000L, guideGridOriginShowing(mostlyBefore, origin, span, windowStart, windowEnd))
        // Most of it in view: the rows stay.
        val mostlyIn = program("bbc2", now + 20 * 60_000L, now + 2 * hour)
        assertEquals(origin, guideGridOriginShowing(mostlyIn, origin, span, windowStart, windowEnd))
        // Up and Down move back only as far as keeps the anchor in view.
        val longAgo = program("bbc1", now - 3 * hour, origin + 5 * 60_000L)
        val anchor = origin + 10 * 60_000L
        assertEquals(anchor - span * 2 / 3, guideGridOriginShowing(longAgo, origin, span, windowStart, windowEnd, keepInView = anchor))
    }

    @Test
    fun copiesOfAChannelShareOneRowLedByACopyWithAnArchive() {
        val hd = live("101", "UK: SKY NEWS HD", category = "news")
        val fhd = live("102", "UK: SKY NEWS FHD", category = "news")
        val archive = live("103", "UK: SKY NEWS ◉", category = "news", catchupDays = 7)
        val bbc = live("104", "UK: BBC NEWS", category = "news")

        val rows = guideChannels(listOf(hd, fhd, archive, bbc), LibraryCategoryPrefix(1L, "UK"), now)

        assertEquals(listOf(archive.id, bbc.id), rows.map(MediaEntry::id))
        // Without a chosen country only copies in one category merge.
        val elsewhere = live("201", "AR: SKY NEWS HD", category = "arabic")
        assertEquals(
            listOf(hd.id, elsewhere.id),
            guideChannels(listOf(hd, elsewhere), collection = null, now = now).map(MediaEntry::id),
        )
    }

    @Test
    fun bulkNowNextFillsOnlyRowsWithoutTheirOwnSchedule() {
        val loaded = live("1", "Loaded")
        val waiting = live("2", "Waiting")
        val request = GuideLoadRequest(providerId = 1L, windowStartAt = now - hour, windowHours = 24)
        val ownSchedule = listOf(program("loaded", now - hour, now + hour))
        val state = GuideState(
            channels = listOf(loaded, waiting),
            programs = mapOf(loaded.id to ownSchedule),
            loadedProgramChannelIds = setOf(loaded.id),
            windowStartAt = request.windowStartAt,
            windowHours = request.windowHours,
        )
        val nowNext = listOf(program("waiting", now - 30 * 60_000L, now + hour), program("waiting", now + hour, now + 2 * hour))
        val previews = mapOf(
            loaded.id to listOf(program("loaded", now, now + hour)),
            waiting.id to nowNext + program("waiting", now + 30 * hour, now + 31 * hour),
            "1:live:unknown" to nowNext,
        )

        val updated = requireNotNull(state.applyNowNextPreview(request, currentProviderId = 1L, previews = previews))

        assertEquals(ownSchedule, updated.programs[loaded.id])
        assertEquals(nowNext, updated.programs[waiting.id])
        assertFalse("A preview is not the row's schedule", waiting.id in updated.loadedProgramChannelIds)
        assertFalse("1:live:unknown" in updated.programs)
        assertNull(state.applyNowNextPreview(request.copy(windowStartAt = now + 5 * hour), 1L, previews))
        assertNull(state.applyNowNextPreview(request, currentProviderId = 2L, previews = previews))
    }

    private fun loadedLiveRequest() = LibraryLoadRequest(ContentType.LIVE, 1L, dev.mohamed.openiptv.domain.LibraryFilter(providerId = 1L))

    private fun live(
        remoteId: String,
        name: String,
        category: String = "news",
        catchupDays: Int = 0,
        guideId: String = "",
    ) = MediaEntry(
        id = "1:live:$remoteId",
        providerId = 1L,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = name,
        epgChannelId = guideId,
        categoryRemoteId = category,
        hasCatchup = catchupDays > 0,
        catchupDays = catchupDays,
    )

    private fun program(channelId: String, startAt: Long, endAt: Long) = Program(
        id = "1:$channelId:$startAt",
        providerId = 1L,
        channelId = channelId,
        title = "Programme",
        startAt = startAt,
        endAt = endAt,
    )
}
