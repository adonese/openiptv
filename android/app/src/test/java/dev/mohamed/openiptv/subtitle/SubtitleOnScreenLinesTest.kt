package dev.mohamed.openiptv.subtitle

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleOnScreenLinesTest {
    private val top = subtitlePlacement(SUBTITLE_THIRD_START, SUBTITLE_THIRD_MIDDLE)

    private fun line(text: String?, placement: Int = SUBTITLE_PLACEMENT_DEFAULT, defaultLine: Boolean = true) =
        OnScreenSubtitleLine(
            key = text?.let { subtitleWordKey(it).ifEmpty { it.trim() } },
            placement = placement,
            defaultLine = defaultLine,
        )

    private fun draw(vararg lines: OnScreenSubtitleLine): List<List<Int>> =
        subtitleLinesToDraw(lines.toList()).map(IntArray::toList)

    @Test
    fun aSingleLineIsDrawnAsItIs() {
        assertEquals(listOf(listOf(0)), draw(line("Hello")))
        assertEquals(emptyList<List<Int>>(), draw())
    }

    @Test
    fun aLineJoinedWithACopyOfItselfShowsOnce() {
        // Same words; punctuation, dashes, case and direction marks never make two lines differ.
        assertEquals(listOf(listOf(0)), draw(line("Hello, Pam."), line("- HELLO PAM!")))
        assertEquals(listOf(listOf(0)), draw(line("‎‫مرحبا يا بام‬‎"), line("مرحبا يا بام!")))
    }

    @Test
    fun differentLinesAtTheBottomAreStackedInTheirOrder() {
        assertEquals(listOf(listOf(0, 1)), draw(line("Where is Michael?"), line("أين مايكل؟")))
        // A copy among them is still dropped; the other lines keep their order.
        assertEquals(
            listOf(listOf(0, 2)),
            draw(line("Where is Michael?"), line("Where is Michael?"), line("He's in his office.")),
        )
    }

    @Test
    fun linesInDifferentPlacesAreDrawnSeparately() {
        // A sign at the top during dialogue at the bottom is normal.
        assertEquals(listOf(listOf(0), listOf(1)), draw(line("DUNDER MIFFLIN", placement = top), line("Hello")))
        // The same words in two places are two lines, not a copy.
        assertEquals(listOf(listOf(0), listOf(1)), draw(line("Hello", placement = top), line("Hello")))
    }

    @Test
    fun linesWithAPositionOfTheirOwnAreNeverStacked() {
        assertEquals(
            listOf(listOf(0), listOf(1)),
            draw(line("Jim", defaultLine = false), line("Dwight", defaultLine = false)),
        )
        // But a positioned copy of a line already shown there is still dropped.
        assertEquals(listOf(listOf(0)), draw(line("Jim"), line("Jim", defaultLine = false)))
    }

    @Test
    fun bitmapsAreDrawnAsTheyAre() {
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), draw(line(null), line(null), line("Hello")))
    }

    @Test
    fun linesWithoutWordsAreComparedByTheirText() {
        assertEquals(listOf(listOf(0)), draw(line("♪ ♪"), line(" ♪ ♪ ")))
        assertEquals(listOf(listOf(0, 1)), draw(line("♪"), line("♪ ♪")))
    }
}
