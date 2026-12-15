@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import androidx.media3.common.text.Cue
import androidx.media3.ui.SubtitleView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubtitleAppearanceAndroidTest {
    @Test
    fun explicitPresetsChangeRenderedSubtitleBounds() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val subtitleView = SubtitleView(ApplicationProvider.getApplicationContext()).apply {
                setCues(listOf(Cue.Builder().setText("Readable subtitle sample").build()))
                measure(
                    View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, WIDTH, HEIGHT)
            }

            subtitleView.applySubtitleAppearance(SubtitleSize.SMALL, SubtitleStyle.CLEAN)
            val smallBounds = subtitleView.renderedPixelBounds()
            subtitleView.applySubtitleAppearance(SubtitleSize.EXTRA_LARGE, SubtitleStyle.CLEAN)
            val extraLargeBounds = subtitleView.renderedPixelBounds()

            assertTrue("Small subtitles should render visible pixels", smallBounds.height() > 0)
            assertTrue(
                "Extra-large subtitles should be materially taller than small subtitles",
                extraLargeBounds.height() >= smallBounds.height() * 1.35f,
            )
        }
    }

    private fun SubtitleView.renderedPixelBounds(): Rect {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap))
        val bounds = Rect(WIDTH, HEIGHT, 0, 0)
        var foundPixel = false
        for (y in 0 until HEIGHT) {
            for (x in 0 until WIDTH) {
                if (bitmap.getPixel(x, y) ushr 24 == 0) continue
                foundPixel = true
                if (x < bounds.left) bounds.left = x
                if (x + 1 > bounds.right) bounds.right = x + 1
                if (y < bounds.top) bounds.top = y
                if (y + 1 > bounds.bottom) bounds.bottom = y + 1
            }
        }
        bitmap.recycle()
        return if (foundPixel) bounds else Rect()
    }

    private companion object {
        const val WIDTH = 1_280
        const val HEIGHT = 720
    }
}
