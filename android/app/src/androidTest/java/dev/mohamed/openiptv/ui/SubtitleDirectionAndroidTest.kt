@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.subtitle.Media3SubtitleParser
import dev.mohamed.openiptv.subtitle.DirectionalSubtitleOutput
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.withSubtitleTextDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubtitleDirectionAndroidTest {
    @Test
    fun downloadedArabicDialogueKeepsDashAtRightAndSentencePunctuationAtLeft() {
        for (ending in listOf(".", "!", "...")) {
            val subtitle = """
                1
                00:00:01,000 --> 00:00:05,000
                <font color="#ff0000">-</font> مرحباً بالعالم<font color="#00ff00">$ending</font>
            """.trimIndent()
            val cues = Media3SubtitleParser.parse(subtitle.toByteArray(), SubtitleFormat.SRT).activeCuesAt(2_000)
            assertArabicPunctuation(cues)
        }
    }

    @Test
    fun downloadedWebVttPreservesArabicPunctuationAndCueTiming() {
        val source = "WEBVTT\n\n00:01.000 --> 00:05.000\n- مرحباً بالعالم!\n"
        val parsed = Media3SubtitleParser.parse(source.toByteArray(), SubtitleFormat.WEBVTT)
        val cue = parsed.activeCuesAt(2_000).single()
        assertArabicPunctuation(listOf(cue.buildUpon().setText(coloredDialogue(checkNotNull(cue.text))).build()))
        assertTrue(parsed.activeCuesAt(999).isEmpty())
        assertTrue(parsed.activeCuesAt(5_000).isEmpty())
    }

    @Test
    fun downloadedLinesShownTwiceAppearOnceAndDifferentLinesStack() {
        val source = """
            1
            00:00:01,000 --> 00:00:05,000
            مرحباً يا بام.

            2
            00:00:01,000 --> 00:00:05,000
            مرحباً يا بام

            3
            00:00:03,000 --> 00:00:06,000
            Hello, Pam.

        """.trimIndent()
        val parsed = Media3SubtitleParser.parse(source.toByteArray(), SubtitleFormat.SRT)
        val once = parsed.activeCuesAt(2_000).single()
        assertTrue(once.text.toString().contains("مرحباً يا بام."))
        val stacked = parsed.activeCuesAt(4_000).single().text.toString()
        assertEquals(2, stacked.lines().size)
        assertTrue(stacked.lines()[0].contains("مرحباً يا بام."))
        assertTrue(stacked.lines()[1].contains("Hello, Pam."))
        assertEquals("Hello, Pam.", parsed.activeCuesAt(5_500).single().text.toString())
    }

    @Test
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    fun embeddedCuesShownTwiceAppearOnce() {
        val groups = mutableListOf<CueGroup>()
        val output = DirectionalSubtitleOutput(object : TextOutput {
            override fun onCues(cues: List<Cue>) = Unit
            override fun onCues(cueGroup: CueGroup) {
                groups += cueGroup
            }
        })
        val line = Cue.Builder().setText("That's what she said.").build()
        output.onCues(CueGroup(listOf(line, Cue.Builder().setText("That's what she said").build()), 0L))
        assertEquals("That's what she said.", groups.single().cues.single().text.toString())
    }

    @Test
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    fun embeddedCuesPreserveTimingPlacementAndBothListenerCallbacks() {
        var legacyCalls = 0
        val groups = mutableListOf<CueGroup>()
        val output = DirectionalSubtitleOutput(object : TextOutput {
            override fun onCues(cues: List<Cue>) {
                legacyCalls++
                assertArabicPunctuation(cues)
            }

            override fun onCues(cueGroup: CueGroup) {
                groups += cueGroup
            }
        })
        val original = Cue.Builder()
            .setText(coloredDialogue("- مرحباً بالعالم!"))
            .setPosition(.5f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            .setLine(.8f, Cue.LINE_TYPE_FRACTION)
            .setTextAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
        val input = CueGroup(listOf(original), 123_000L)
        output.onCues(input.cues)
        output.onCues(input)
        assertEquals(1, legacyCalls)
        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals(input.presentationTimeUs, group.presentationTimeUs)
        val adjusted = group.cues.single()
        assertEquals(original, adjusted.buildUpon().setText(checkNotNull(original.text)).build())
        assertArabicPunctuation(group.cues)
    }

    @Test
    fun multilineDirectionPreservesSourceCharactersAndSpansAcrossLineBreaks() {
        val source = "- مرحباً بالعالم.\r\n- Hello world!\n- نعود إلى المنزل."
        val bold = StyleSpan(Typeface.BOLD)
        val styled = SpannableString(source).apply {
            setSpan(bold, 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val original = Cue.Builder().setText(styled).build()
        val adjusted = original.withSubtitleTextDirection()
        val text = adjusted.text as Spanned
        val visible = text.toString().filterNot { it == '\u200E' || it == '\u202B' || it == '\u202C' }
        assertEquals(source, visible)
        assertEquals(source, original.text.toString())
        assertEquals(1, text.getSpans(0, text.length, StyleSpan::class.java).size)
        assertTrue(text.getSpanStart(bold) <= text.indexOf('م'))
        assertTrue(text.getSpanEnd(bold) > text.lastIndexOf('.'))
        assertSame(adjusted, adjusted.withSubtitleTextDirection())
    }

    @Test
    fun englishAndBitmapSubtitlesRemainUnchanged() {
        val english = Cue.Builder().setText(coloredDialogue("- Hello world!")).build()
        assertSame(english, english.withSubtitleTextDirection())
        val (dash, words, punctuation) = renderedBounds(listOf(english))
        assertTrue(dash.right < words.left)
        assertTrue(punctuation.left > words.right)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            val cue = Cue.Builder().setBitmap(bitmap).build()
            assertSame(cue, cue.withSubtitleTextDirection())
        } finally {
            bitmap.recycle()
        }
    }

    private fun coloredDialogue(text: CharSequence): CharSequence = SpannableString(text).apply {
        val dash = indexOf('-')
        val punctuation = indexOfLast { it == '.' || it == '!' }
        setSpan(ForegroundColorSpan(Color.RED), dash, dash + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(Color.GREEN), punctuation, punctuation + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun assertArabicPunctuation(cues: List<Cue>) {
        val (dash, words, punctuation) = renderedBounds(cues)
        assertTrue("Dialogue dash must be right of Arabic words: $dash / $words", dash.left > words.right)
        assertTrue("Sentence punctuation must be left of Arabic words: $punctuation / $words", punctuation.right < words.left)
    }

    private fun renderedBounds(cues: List<Cue>): List<Rect> {
        val bounds = List(3) { Rect(WIDTH, HEIGHT, 0, 0) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = SubtitleView(ApplicationProvider.getApplicationContext()).apply {
                setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, null))
                setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, 48f)
                setCues(cues)
                measure(
                    View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, WIDTH, HEIGHT)
            }
            val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) < 180) continue
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)
                val index = when {
                    red > 180 && green < 60 && blue < 60 -> 0
                    red > 180 && green > 180 && blue > 180 -> 1
                    red < 60 && green > 180 && blue < 60 -> 2
                    else -> continue
                }
                bounds[index].union(x, y, x + 1, y + 1)
            }
            bitmap.recycle()
        }
        bounds.forEach { assertTrue("Expected visible glyphs in each color: $bounds", !it.isEmpty) }
        return bounds
    }

    private companion object {
        const val WIDTH = 1_280
        const val HEIGHT = 720
    }
}
