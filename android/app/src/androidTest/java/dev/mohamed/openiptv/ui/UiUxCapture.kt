package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Check rendered glyph bounds; an unbounded scroll row can report an infinite paragraph width. */
internal fun TextLayoutResult.assertCompleteTextFits(expected: String) {
    assertEquals("The complete label must be laid out", expected.length, getLineEnd(lineCount - 1))
    for (line in 0 until lineCount) {
        assertFalse("The label must not be ellipsized", isLineEllipsized(line))
        assertTrue("The label's glyphs must fit its measured width",
            getLineLeft(line) >= -1f && getLineRight(line) <= size.width + 1f)
        assertTrue("The label's lines must fit its measured height",
            getLineTop(line) >= -1f && getLineBottom(line) <= size.height + 1f)
    }
}

/** Optional synthetic-screen evidence; no redraw timeout or disabled functional assertions. */
internal fun captureUiUxScreen(name: String) {
    if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.waitForIdle(250, 5_000)
    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    try {
        File(instrumentation.targetContext.filesDir, "ux-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    } finally {
        bitmap.recycle()
    }
}

/** Optional native focus/window evidence alongside the synthetic screen captures. */
internal fun captureUiUxInputRouting(name: String) {
    if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
        .dumpWindowHierarchy(File(instrumentation.targetContext.filesDir, "ux-$name-native.xml"))
    for ((suffix, command) in listOf("input" to "dumpsys input",
        "window" to "dumpsys window windows", "ime" to "dumpsys input_method")) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            File(instrumentation.targetContext.filesDir, "ux-$name-$suffix.txt")
                .writeBytes(stream.readBytes())
        }
    }
}
