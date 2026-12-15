package dev.mohamed.openiptv.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleFileCheckTest {
    private val top = subtitlePlacement(SUBTITLE_THIRD_START, SUBTITLE_THIRD_MIDDLE)

    private fun line(startMs: Long, endMs: Long, text: String, placement: Int = SUBTITLE_PLACEMENT_DEFAULT) =
        SubtitleCheckLine(startMs, endMs, text, placement)

    /** One line every 4 s for [count] lines, on screen for 2.5 s. */
    private fun version(count: Int, offsetMs: Long = 0L, text: (Int) -> String) =
        List(count) { line(it * 4_000L + offsetMs, it * 4_000L + offsetMs + 2_500L, text(it)) }

    private fun check(lines: List<SubtitleCheckLine>, complete: Boolean = true) =
        SubtitleFileChecker.check(lines.sortedBy(SubtitleCheckLine::startMs), complete)

    @Test
    fun aWellTimedFileWithLooseEndsHasNoIssue() {
        val lines = version(600) { "Line $it" }.mapIndexed { index, original ->
            // Every tenth line runs 300 ms into the next: loose timing, not two lines at once.
            if (index % 10 == 0) line(original.startMs, original.startMs + 4_300L, original.text.toString()) else original
        }
        val result = check(lines)

        assertNull(result.issue)
        assertEquals(600, result.lineCount)
        assertEquals(0, result.overlaps)
        assertNull(result.firstOverlapMs)
    }

    @Test
    fun twoVersionsJoinedIntoOneFileOverlapThroughout() {
        val result = check(
            version(300) { "Where were you on night $it?" } +
                version(300, offsetMs = 300L) { "Where did you go on evening $it?" },
        )

        assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, result.issue)
        assertEquals(600, result.lineCount)
        assertEquals(600, result.overlappingLines)
        assertEquals(300, result.overlaps)
        assertEquals(0, result.repeatedOverlaps)
        assertEquals(300L, result.firstOverlapMs)
    }

    @Test
    fun linesJoinedWithACopyOfThemselvesShowTwice() {
        val result = check(
            version(250) { "- I told you.\n- No, you did not. ($it)" } +
                version(250, offsetMs = 40L) { "-I told you. -No, you DID not ($it)" },
        )

        assertEquals(SubtitleFileIssue.REPEATED_LINES, result.issue)
        assertEquals(250, result.repeatedOverlaps)
    }

    @Test
    fun englishOverArabicIsADualLanguageFile() {
        val result = check(
            version(200) { "We have to leave tonight, part $it." } +
                // As Media3 delivers it: Arabic wrapped in direction marks.
                version(200) { "‎‫يجب أن نغادر الليلة $it‬‎" },
        )

        assertEquals(SubtitleFileIssue.TWO_LANGUAGES, result.issue)
        assertEquals(200, result.twoScriptOverlaps)
        assertEquals(400, result.overlappingLines)
    }

    @Test
    fun aSignAtTheTopDuringDialogueIsNotAnOverlap() {
        val dialogue = version(300) { "Dialogue $it" }
        val signs = version(300, offsetMs = 200L) { "SIGN $it" }.map { line(it.startMs, it.endMs, it.text.toString(), top) }
        val result = check(dialogue + signs)

        assertNull(result.issue)
        assertEquals(0, result.overlaps)
    }

    @Test
    fun aFewOverlapsInALongFileAreNormal() {
        val lines = version(1_000) { "Line $it" }.toMutableList()
        // Two speakers at once, 20 times in a film: 40 lines, 4% of them.
        repeat(20) { lines += line(it * 200_000L + 500L, it * 200_000L + 2_000L, "Other speaker $it") }
        val result = check(lines)

        assertNull(result.issue)
        assertEquals(20, result.overlaps)
    }

    @Test
    fun aLineWithAWrongEndTimeIsReportedOnItsOwn() {
        val lines = version(200) { "Line $it" } +
            // 00:01:00,000 --> 00:41:00,000 where 00:01:03,000 was meant.
            line(60_000L, 2_460_000L, "Stuck line")
        val result = check(lines)

        assertEquals(SubtitleFileIssue.STUCK_LINE, result.issue)
        // Lines 15 (at 1:00, with it) to 199 come and go under it.
        assertEquals(StuckSubtitleLine(60_000L, 2_400_000L, coveredLines = 185), result.stuckLine)
        assertEquals(1, result.stuckLines)
        // The lines it covers are not counted as overlapping each other.
        assertEquals(0, result.overlappingLines)
    }

    @Test
    fun anOverlapIssueAlsoKeepsTheStuckLine() {
        val result = check(
            version(300) { "A $it" } + version(300, offsetMs = 300L) { "B $it" } + line(10_000L, 100_000L, "Stuck"),
        )

        assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, result.issue)
        assertEquals(10_000L, result.stuckLine?.startMs)
    }

    @Test
    fun aBuiltInTrackReadSoFarIsMarkedIncomplete() {
        val result = check(version(20) { "A $it" } + version(20, offsetMs = 300L) { "B $it" }, complete = false)

        assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, result.issue)
        assertFalse(result.complete)
    }

    @Test
    fun linesOutOfStartOrderAreSortedFirst() {
        val lines = (version(30) { "A $it" } + version(30, offsetMs = 300L) { "B $it" }).reversed()

        assertEquals(30, SubtitleFileChecker.check(lines).overlaps)
    }

    @Test
    fun webVttSlicesAreJoinedBackIntoTheirLines() {
        // A [0, 6 s) under B [2 s, 4 s), as Media3 delivers WebVTT: three back-to-back slices.
        val slices = listOf(
            line(0L, 2_000L, "A"),
            line(2_000L, 4_000L, "A"),
            line(2_000L, 4_000L, "B"),
            line(4_000L, 6_000L, "A"),
            // A gap, then the same words again: a new line, not a continuation.
            line(7_000L, 8_000L, "A"),
        )
        val joined = slices.joinedAcrossSlices()

        assertEquals(
            listOf(Triple(0L, 6_000L, "A"), Triple(2_000L, 4_000L, "B"), Triple(7_000L, 8_000L, "A")),
            joined.map { Triple(it.startMs, it.endMs, it.text.toString()) },
        )
    }

    @Test
    fun twoIdenticalWebVttLinesStayTwoLines() {
        val joined = listOf(
            line(0L, 2_000L, "Same"),
            line(0L, 2_000L, "Same"),
            line(2_000L, 3_000L, "Same"),
            line(2_000L, 3_000L, "Same"),
        ).joinedAcrossSlices()

        assertEquals(listOf(0L to 3_000L, 0L to 3_000L), joined.map { it.startMs to it.endMs })
    }

    @Test(timeout = 3_000L)
    fun aFileOfLinesAllOnScreenAtOnceStaysBounded() {
        // Every line ends with the film: the worst a file can be, at the parser's 50,000-line limit.
        val lines = List(50_000) { line(it * 100L, 6_000_000L, "Line $it") }
        val result = SubtitleFileChecker.check(lines)

        assertEquals(SubtitleFileIssue.STUCK_LINE, result.issue)
        assertEquals(0, result.overlappingLines)
    }

    @Test
    fun scriptsAreReadFromLetters() {
        assertEquals(SCRIPT_LATIN, dominantSubtitleScript("- Hello, world!"))
        assertEquals(SCRIPT_ARABIC, dominantSubtitleScript("‎‫- مرحباً بالعالم!‬‎"))
        assertEquals(SCRIPT_CYRILLIC, dominantSubtitleScript("Привет"))
        assertEquals(SCRIPT_NONE, dominantSubtitleScript("♪ ... ♪"))
        assertEquals("itoldyou", subtitleWordKey("- I told you..."))
    }
}
