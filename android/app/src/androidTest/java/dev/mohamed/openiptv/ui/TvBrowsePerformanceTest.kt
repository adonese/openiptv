package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in, repeatable renderer benchmark. No account, network or provider data is required. */
@RunWith(AndroidJUnit4::class)
class TvBrowsePerformanceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun repeatedRemoteTraversal() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("browseBenchmark") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val artwork = File(context.cacheDir, "browse-benchmark.jpg")
        val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.rgb(25, 51, 73))
            drawCircle(480f, 100f, 80f, Paint().apply { color = Color.rgb(195, 204, 155) })
            drawText("OpenIPTV", 32f, 300f, Paint().apply { color = Color.WHITE; textSize = 56f })
        }
        artwork.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        val shelves = (0..7).map { row ->
            TvBrowseShelf(
                key = "benchmark-shelf-$row",
                title = "Collection ${row + 1}",
                items = (0..15).map { column ->
                    val id = "benchmark-$row-$column"
                    TvBrowseItem(
                        key = id,
                        entry = MediaEntry(
                            id = id, providerId = 1, remoteId = id, type = ContentType.MOVIE,
                            name = "Title ${row + 1} · ${column + 1}",
                            logoUrl = artwork.toURI().toString(),
                            backdropUrl = artwork.toURI().toString(),
                            plot = "A deterministic local artwork fixture for repeatable remote navigation.",
                        ),
                        displayTitle = "Title ${row + 1} · ${column + 1}",
                        metadata = "2026 · Adventure · 108 min", testTag = id,
                    )
                },
            )
        }
        val iteration = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    key(iteration.intValue) {
                        Box(Modifier.fillMaxSize()) {
                            TvBrowseRenderer(
                                routeKey = "benchmark", resetKey = "benchmark-${iteration.intValue}", shelves = shelves,
                                previewCoordinator = null, onItemClick = {},
                            )
                        }
                    }
                }
            }
        }
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }
        val directions = listOf(
            22, 22, 22, 22, 22, 22, 21, 21, 21, 20, 22, 22,
            22, 22, 20, 21, 21, 21, 21, 19, 22, 22, 22, 22, 19, 21, 21, 21, 21,
        )
        // A full untimed traversal warms Compose, font shaping, artwork and ART before sampling.
        repeat(4) { run ->
            compose.runOnIdle { iteration.intValue = run }
            compose.waitForIdle()
            compose.onNodeWithTag("benchmark-0-0")
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            SystemClock.sleep(1_000)
            shell("dumpsys gfxinfo ${context.packageName} reset")
            for (direction in directions) {
                instrumentation.sendKeyDownUpSync(direction)
                SystemClock.sleep(90)
            }
            // Also exercise settled metadata updates, rather than only rapid-focus cancellation.
            repeat(3) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                SystemClock.sleep(800)
            }
            compose.onAllNodes(isFocused()).assertCountEquals(1)
            if (run > 0) {
                val report = shell("dumpsys gfxinfo ${context.packageName} framestats")
                File(context.filesDir, "browse-frames-$run.txt").writeText(report)
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "\nBrowse run $run\n${report.substringBefore("HISTOGRAM:")}\n")
                })
            }
        }
    }
}
