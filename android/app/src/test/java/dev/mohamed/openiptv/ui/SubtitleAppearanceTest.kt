@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.graphics.Color
import androidx.media3.ui.CaptionStyleCompat
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleAppearanceTest {
    @Test
    fun cleanStyleUsesTransparentBackgroundAndWindowWithReadableShadow() {
        val style = checkNotNull(SubtitleStyle.CLEAN.captionStyle())

        assertEquals(Color.WHITE, style.foregroundColor)
        assertEquals(Color.TRANSPARENT, style.backgroundColor)
        assertEquals(Color.TRANSPARENT, style.windowColor)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, style.edgeType)
        assertEquals(Color.BLACK, style.edgeColor)
    }

    @Test
    fun deviceStyleDelegatesCaptionColorsToAndroid() {
        assertNull(SubtitleStyle.DEVICE.captionStyle())
    }

    @Test
    fun deviceDefaultDelegatesTextSizingToAndroid() {
        assertNull(SubtitleSize.SYSTEM.textSizeFraction(defaultFraction = 0.05f))
    }

    @Test
    fun explicitPresetsScaleMedia3DefaultWithoutPersistingUiFractions() {
        val defaultFraction = 0.05f

        assertEquals(0.04f, SubtitleSize.SMALL.textSizeFraction(defaultFraction)!!, 0.0001f)
        assertEquals(0.05f, SubtitleSize.STANDARD.textSizeFraction(defaultFraction)!!, 0.0001f)
        assertEquals(0.0625f, SubtitleSize.LARGE.textSizeFraction(defaultFraction)!!, 0.0001f)
        assertEquals(0.075f, SubtitleSize.EXTRA_LARGE.textSizeFraction(defaultFraction)!!, 0.0001f)
    }

    @Test
    fun explicitPresetsIncreaseMonotonically() {
        val fractions = listOf(
            SubtitleSize.SMALL,
            SubtitleSize.STANDARD,
            SubtitleSize.LARGE,
            SubtitleSize.EXTRA_LARGE,
        ).map { it.textSizeFraction(defaultFraction = 0.05f)!! }

        assertTrue(fractions.zipWithNext().all { (smaller, larger) -> smaller < larger })
    }

    @Test
    fun delayLabelsExplainDirection() {
        assertEquals("Synced · 0.00 s", formatSubtitleDelay(0L))
        assertEquals("+1.25 s · later", formatSubtitleDelay(1_250L))
        assertEquals("−0.50 s · earlier", formatSubtitleDelay(-500L))
    }

    @Test
    fun choosingAnEmbeddedTrackClearsExternalRuntimeSelectionWithoutLosingSearchContext() {
        val state = OnlineSubtitleUiState(
            mediaId = "episode:seven",
            query = "Example show",
            activeResultId = "external-result",
            delayMs = 750L,
            error = "old error",
        )

        val cleared = state.withoutActiveSubtitle()

        assertEquals("episode:seven", cleared.mediaId)
        assertEquals("Example show", cleared.query)
        assertNull(cleared.activeResultId)
        assertEquals(0L, cleared.delayMs)
        assertNull(cleared.error)
    }
}
