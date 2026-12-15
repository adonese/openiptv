package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import dev.mohamed.openiptv.subtitle.StuckSubtitleLine
import dev.mohamed.openiptv.subtitle.SubtitleFileCheck
import dev.mohamed.openiptv.subtitle.SubtitleFileIssue
import dev.mohamed.openiptv.subtitle.SUBTITLE_PLACEMENT_DEFAULT
import dev.mohamed.openiptv.subtitle.SUBTITLE_THIRD_MIDDLE
import dev.mohamed.openiptv.subtitle.SUBTITLE_THIRD_START
import dev.mohamed.openiptv.subtitle.subtitlePlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleFileNoticeTest {
    private fun check(
        issue: SubtitleFileIssue?,
        lineCount: Int = 1_630,
        overlappingLines: Int = 214,
        repeatedOverlaps: Int = 0,
        stuckLine: StuckSubtitleLine? = null,
        complete: Boolean = true,
    ) = SubtitleFileCheck(
        issue = issue,
        lineCount = lineCount,
        overlappingLines = overlappingLines,
        overlaps = overlappingLines / 2,
        repeatedOverlaps = repeatedOverlaps,
        twoScriptOverlaps = 0,
        firstOverlapMs = 151_400L,
        stuckLine = stuckLine,
        stuckLines = if (stuckLine == null) 0 else 1,
        complete = complete,
    )

    @Test
    fun aFileThatLooksFineSaysNothing() {
        assertNull(check(issue = null).notice(builtIn = false, onlineSearch = true))
    }

    @Test
    fun aDownloadedFileWithOverlapsNamesTheShareAndWhereItStarts() {
        assertEquals(
            SubtitleFileNotice(
                "Overlapping lines",
                "214 of 1,630 lines show over a different line, first at 2:31. It may mix two versions. " +
                    "Another release in Online search may not have this.",
            ),
            check(SubtitleFileIssue.OVERLAPPING_LINES).notice(builtIn = false, onlineSearch = true),
        )
    }

    @Test
    fun aBuiltInTrackSpeaksOfWhatHasBeenReadSoFar() {
        assertEquals(
            SubtitleFileNotice(
                "Overlapping lines",
                "So far, 214 of 630 lines show over a different line, first at 2:31. It may mix two versions. " +
                    "Another track or an online subtitle may not have this.",
            ),
            check(SubtitleFileIssue.OVERLAPPING_LINES, lineCount = 630, complete = false)
                .notice(builtIn = true, onlineSearch = true),
        )
        assertEquals(
            "Another track may not have this.",
            check(SubtitleFileIssue.OVERLAPPING_LINES).notice(builtIn = true, onlineSearch = false)
                ?.detail?.substringAfter("versions. "),
        )
    }

    @Test
    fun repeatedAndDualLanguageFilesSayWhatTheyLookLike() {
        assertEquals(
            "312 lines appear twice at the same time, first at 2:31. Another release in Online search may not have this.",
            check(SubtitleFileIssue.REPEATED_LINES, repeatedOverlaps = 312).notice(builtIn = false, onlineSearch = true)?.detail,
        )
        val dual = check(SubtitleFileIssue.TWO_LANGUAGES, lineCount = 2_960, overlappingLines = 2_950)
            .notice(builtIn = false, onlineSearch = false)
        assertEquals("Two languages at once", dual?.title)
        assertEquals(
            "2,950 of 2,960 lines show over a line in another language, first at 2:31. It looks like a dual-language file. " +
                "Another release may not have this.",
            dual?.detail,
        )
    }

    @Test
    fun aStuckLineSaysWhenAndForHowLong() {
        val stuck = StuckSubtitleLine(startMs = 724_000L, durationMs = 3_480_000L, coveredLines = 412)
        assertEquals(
            SubtitleFileNotice(
                "A line stays on screen",
                "The line at 12:04 stays for 58 min, covering 412 other lines; its end time looks wrong. " +
                    "Another release in Online search may not have this.",
            ),
            check(SubtitleFileIssue.STUCK_LINE, stuckLine = stuck).notice(builtIn = false, onlineSearch = true),
        )
        assertEquals(
            "214 of 1,630 lines show over a different line, first at 2:31. It may mix two versions. " +
                "Also, the line at 12:04 stays for 58 min, covering 412 other lines; its end time looks wrong. " +
                "Another release in Online search may not have this.",
            check(SubtitleFileIssue.OVERLAPPING_LINES, stuckLine = stuck).notice(builtIn = false, onlineSearch = true)?.detail,
        )
    }

    @Test
    fun timesReadLikeThePlayerClock() {
        assertEquals("0:00", subtitleClock(-5L))
        assertEquals("2:31", subtitleClock(151_999L))
        assertEquals("1:02:31", subtitleClock(3_751_000L))
        assertEquals("45 s", subtitleSpan(45_500L))
        assertEquals("58 min", subtitleSpan(3_480_000L))
        assertEquals("1 h", subtitleSpan(3_600_000L))
        assertEquals("1 h 4 min", subtitleSpan(3_840_000L))
    }

    @Test
    fun aBuiltInTrackKeepsItsSignsApartFromItsDialogue() {
        val top = subtitlePlacement(SUBTITLE_THIRD_START, SUBTITLE_THIRD_MIDDLE)
        val dialogue = List(40) { CapturedSubtitleCue(it * 4_000L, it * 4_000L + 2_500L, "Dialogue $it") }
        val signs = List(40) { CapturedSubtitleCue(it * 4_000L + 300L, it * 4_000L + 2_800L, "SIGN $it", top) }
        val sameRow = List(40) { CapturedSubtitleCue(it * 4_000L + 300L, it * 4_000L + 2_800L, "Other $it") }

        assertNull(checkBuiltInSubtitle((dialogue + signs).sortedBy { it.startMs }).issue)
        val overlapping = checkBuiltInSubtitle((dialogue + sameRow).sortedBy { it.startMs })
        assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, overlapping.issue)
        assertFalse(overlapping.complete)
        assertEquals(SUBTITLE_PLACEMENT_DEFAULT, sameRow.first().placement)
    }
}
