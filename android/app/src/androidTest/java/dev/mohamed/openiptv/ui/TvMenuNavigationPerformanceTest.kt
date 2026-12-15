package dev.mohamed.openiptv.ui

import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in full-shell menu benchmark with a large local catalog and no network or playback. */
@RunWith(AndroidJUnit4::class)
class TvMenuNavigationPerformanceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun repeatedLargeCatalogMenuSwitches() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("menuBenchmark") == "true")
        // Instrumentation belongs on an emulator, including when a Fire TV is connected.
        assumeTrue(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        app.container.accountSession.initialize()
        val repository = app.container.repository
        val settings = repository.settings.settings.value
        var providerId: Long? = null
        try {
            val id = runBlocking(Dispatchers.IO) {
                repository.settings.update { it.copy(previewMode = PreviewMode.OFF) }
                val (id) = repository.saveProvider(
                    ProviderProfile(name = "Menu benchmark", type = ProviderType.M3U),
                    ProviderSecrets(), syncImmediately = false,
                )
                providerId = id
                val types = listOf(ContentType.LIVE, ContentType.MOVIE, ContentType.SERIES)
                repository.database.replaceCatalog(
                    providerId = id,
                    categories = types.flatMap { type ->
                        (0 until 50).map { row ->
                            Category(
                                providerId = id, remoteId = "${type.name}-$row", type = type,
                                name = "Collection $row", sortOrder = row,
                            )
                        }
                    },
                    media = types.flatMap { type ->
                        (0 until if (type == ContentType.LIVE) 1_000 else 5_000).map { index ->
                            MediaEntry(
                                id = "$id:${type.name}:$index", providerId = id,
                                remoteId = index.toString(), type = type,
                                name = "EN - Menu title $index (2026) FHD",
                                categoryRemoteId = "${type.name}-${index / 100}",
                            )
                        }
                    },
                )
                id
            }
            val viewModel = AppViewModel(app)
            compose.setContent {
                KeepScreenOnForTest()
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                OpenIptvApp(
                    viewModel = viewModel, inPictureInPicture = false,
                    enterPictureInPicture = {}, deviceClassOverride = AppDeviceClass.Television,
                )
            }
            compose.waitUntil(30_000) { viewModel.state.value.initialized }
            compose.runOnIdle { viewModel.selectProvider(id) }
            listOf(ContentType.LIVE, ContentType.MOVIE, ContentType.SERIES).forEach { type ->
                compose.runOnIdle { viewModel.navigateRoot(AppRoute.Library(type)) }
                compose.waitUntil(30_000) {
                    val state = viewModel.state.value.library
                    state.type == type && !state.loading &&
                        state.items.size == if (type == ContentType.LIVE) 1_000 else 5_000
                }
                compose.waitForIdle()
            }
            compose.onNodeWithTag(TelevisionNavigationTestTags.item("Home"))
                .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            compose.waitForIdle()
            fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            ).bufferedReader().use { it.readText() }
            val tabs = listOf("Live TV", "Sports", "Movies", "Series", "Movies", "Sports", "Live TV", "Home")
            // Warm all routes once, then retain three complete, identical journeys.
            repeat(4) { run ->
                val trace = File(app.filesDir, "menu-navigation-$run")
                if (run > 0 && arguments.getString("menuTrace") == "true") {
                    Debug.startMethodTracingSampling(trace.path, 16 * 1024 * 1024, 1_000)
                }
                try {
                    val durations = mutableListOf<Long>()
                    val contentDurations = mutableListOf<Long>()
                    shell("dumpsys gfxinfo ${app.packageName} reset")
                    tabs.forEachIndexed { index, label ->
                        val started = SystemClock.uptimeMillis()
                        instrumentation.sendKeyDownUpSync(
                            if (index < 4) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT,
                        )
                        compose.waitForIdle()
                        compose.onNodeWithTag(TelevisionNavigationTestTags.item(label)).assertIsFocused()
                        durations += SystemClock.uptimeMillis() - started
                        val type = when (label) {
                            "Live TV" -> ContentType.LIVE
                            "Movies" -> ContentType.MOVIE
                            "Series" -> ContentType.SERIES
                            else -> null
                        }
                        if (type != null) {
                            val tag = TvDiscoveryTestTags.card("$id:${type.name}:0")
                            compose.waitUntil(10_000) {
                                compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
                            }
                            compose.waitForIdle()
                        }
                        contentDurations += SystemClock.uptimeMillis() - started
                        SystemClock.sleep(250)
                    }
                    if (run > 0) {
                        val frames = shell("dumpsys gfxinfo ${app.packageName} framestats")
                        File(app.filesDir, "menu-frames-$run.txt").writeText(frames)
                        instrumentation.sendStatus(0, Bundle().apply {
                            putString("stream", "\nMenu run $run: $durations ms; content ready: $contentDurations ms\n${frames.substringBefore("HISTOGRAM:")}\n")
                        })
                    }
                } finally {
                    if (run > 0 && arguments.getString("menuTrace") == "true") Debug.stopMethodTracing()
                }
            }
        } finally {
            runBlocking(Dispatchers.IO) {
                try { providerId?.let { repository.deleteProvider(it) } }
                finally { repository.settings.update { settings } }
            }
        }
    }
}
