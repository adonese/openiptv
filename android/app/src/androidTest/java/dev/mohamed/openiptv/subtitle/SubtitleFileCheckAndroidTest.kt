package dev.mohamed.openiptv.subtitle

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The check over files as Media3 really parses them: SRT one group per line, WebVTT in slices. */
@RunWith(AndroidJUnit4::class)
class SubtitleFileCheckAndroidTest {
    private data class Line(val startMs: Long, val endMs: Long, val text: String)

    /** Twelve lines and a second version of each, 300 ms later, as a joined file has them. */
    private fun twoVersions(prefixB: String = "", textB: (Int) -> String = { "Version B line $it" }) =
        (0 until 12).flatMap { k ->
            val start = 1_000L + 2_400L * k
            listOf(Line(start, start + 2_000L, "Version A line $k"), Line(start + 300L, start + 2_100L, prefixB + textB(k)))
        }

    private fun timestamp(ms: Long, separator: Char) = String.format(
        Locale.ROOT, "%02d:%02d:%02d%c%03d", ms / 3_600_000L, ms / 60_000L % 60L, ms / 1_000L % 60L, separator, ms % 1_000L,
    )

    private fun srt(lines: List<Line>) = lines.withIndex().joinToString("\n") { (index, line) ->
        "${index + 1}\n${timestamp(line.startMs, ',')} --> ${timestamp(line.endMs, ',')}\n${line.text}\n"
    }

    private fun webVtt(lines: List<Line>) = "WEBVTT\n\n" + lines.joinToString("\n") { line ->
        "${timestamp(line.startMs, '.')} --> ${timestamp(line.endMs, '.')}\n${line.text}\n"
    }

    private fun parse(text: String, format: SubtitleFormat) = Media3SubtitleParser.parse(text.toByteArray(), format)

    @Test
    fun anSrtJoiningTwoVersionsIsFoundOnceAndKept() {
        val parsed = parse(srt(twoVersions()), SubtitleFormat.SRT)
        assertNull(parsed.checkedFile)

        val check = parsed.checkFile()

        assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, check.issue)
        assertEquals(24, check.lineCount)
        assertEquals(24, check.overlappingLines)
        assertEquals(1_300L, check.firstOverlapMs)
        assertSame(check, parsed.checkedFile)
        assertSame(check, parsed.checkFile())
    }

    @Test
    fun srtLinesPlacedAtTheTopAreNotOverLinesAtTheBottom() {
        val check = parse(srt(twoVersions(prefixB = "{\\an8}")), SubtitleFormat.SRT).checkFile()

        assertNull(check.issue)
        assertEquals(0, check.overlaps)
    }

    @Test
    fun anSrtWithEnglishOverArabicIsADualLanguageFile() {
        val check = parse(srt(twoVersions { "السطر رقم $it" }), SubtitleFormat.SRT).checkFile()

        assertEquals(SubtitleFileIssue.TWO_LANGUAGES, check.issue)
    }

    @Test
    fun webVttSlicesAreCheckedAsTheFilesOwnLines() {
        val parsed = parse(webVtt(twoVersions()), SubtitleFormat.WEBVTT)
        // Media3 delivers more slices than the file has lines; the check counts the lines.
        assertTrue(parsed.cueGroups.size > 24)

        val check = parsed.checkFile()

        assertEquals(SubtitleFileIssue.OVERLAPPING_LINES, check.issue)
        assertEquals(24, check.lineCount)
        assertEquals(24, check.overlappingLines)
        assertEquals(1_300L, check.firstOverlapMs)
    }

    @Test
    fun aWebVttLineWithAWrongEndTimeIsOneStuckLine() {
        val lines = listOf(Line(500L, 120_500L, "Stuck")) +
            List(10) { Line(1_000L + 2_000L * it, 2_500L + 2_000L * it, "Line $it") }

        val check = parse(webVtt(lines), SubtitleFormat.WEBVTT).checkFile()

        assertEquals(SubtitleFileIssue.STUCK_LINE, check.issue)
        assertEquals(11, check.lineCount)
        assertEquals(StuckSubtitleLine(500L, 120_000L, coveredLines = 10), check.stuckLine)
    }
}
