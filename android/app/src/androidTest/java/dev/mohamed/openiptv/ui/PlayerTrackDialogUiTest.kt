package dev.mohamed.openiptv.ui

import android.util.Log
import androidx.activity.compose.BackHandler
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import dev.mohamed.openiptv.playback.PlaybackCapabilities
import dev.mohamed.openiptv.playback.PlaybackTimelineKind
import dev.mohamed.openiptv.subtitle.Media3SubtitleParser
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleFileCheck
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Remote focus, focus styling and command semantics of the player's track dialogs. */
@RunWith(AndroidJUnit4::class)
class PlayerTrackDialogUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun audioDialogScrollsSelectedTrackBeyondFirstViewportIntoFocus() {
        showTrackDialog(trackCount = 30, selectedIndex = 24)

        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:24"))
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:24"))
            .assertIsDisplayed()
            .assertIsSelected()
    }

    @Test
    fun audioDialogKeepsDefaultRowInViewWhenSelectedTrackAlreadyFits() {
        showTrackDialog(trackCount = 6, selectedIndex = 3)

        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:3"))
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption).assertIsDisplayed()
    }

    @Test
    fun audioDialogKeepsAnEarlyRemoteMove() {
        assertEarlyRemoteMoveIsKept(subtitles = false)
    }

    @Test
    fun subtitleDialogKeepsAnEarlyRemoteMove() {
        assertEarlyRemoteMoveIsKept(subtitles = true)
    }

    @Test
    fun audioDialogCommandsAreButtonsAndTracksAreRadioChoices() {
        showTrackDialog(trackCount = 2, selectedIndex = 1)

        compose.onNodeWithTag(PlayerTestTags.TrackPickerClose).assert(isCommandButton())
        compose.onNodeWithTag(PlayerTestTags.TrackPickerDefaultOption).assert(isRadioChoice(selected = false))
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:0")).assert(isRadioChoice(selected = false))
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:1")).assert(isRadioChoice(selected = true))
    }

    @Test
    fun subtitleDialogCommandsAreButtonsAndSectionsAreTabs() {
        val source = "1\n00:00:01,000 --> 00:00:02,000\nHello"
        val online = OnlineSubtitleUiState(
            mediaId = "movie:1",
            query = "Example",
            activeResultId = "subtitle:42",
            activeArtifact = SubtitleDownloadArtifact(
                resultId = "subtitle:42",
                fileId = 42L,
                language = "en",
                label = "Example Release",
                format = SubtitleFormat.SRT,
                localFile = File("Example.Release.srt"),
                text = source,
                delayMs = 250L,
            ),
            parsedSubtitle = Media3SubtitleParser.parse(source.toByteArray(), SubtitleFormat.SRT),
            delayMs = 250L,
        )
        showTrackDialog(trackCount = 2, selectedIndex = null, subtitles = true, onlineSubtitles = online)

        compose.onNodeWithTag(PlayerTestTags.TrackPickerClose).assert(isCommandButton())
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Tracks")).assert(isTab(selected = true))
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Appearance")).assert(isTab(selected = false))
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Appearance")).performClick()
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Appearance")).assert(isTab(selected = true))
        compose.onNodeWithTag(PlayerTestTags.subtitleSection("Tracks")).assert(isTab(selected = false))
        // A tab is not a choice: it carries no check mark.
        assertEquals(0, selectedMarksIn(PlayerTestTags.subtitleSection("Appearance")))
        compose.onNodeWithText("Reset timing").assert(isCommandButton())
    }

    @Test
    fun subtitleDialogSaysWhenTheFileInUseShowsLinesOverEachOther() {
        // Two versions of twelve lines, the second 300 ms behind the first, in one SRT.
        val source = (0 until 12).joinToString("\n") { k ->
            val start = 1_000L + 2_400L * k
            "${2 * k + 1}\n${srtTime(start)} --> ${srtTime(start + 2_000L)}\nVersion A line $k\n\n" +
                "${2 * k + 2}\n${srtTime(start + 300L)} --> ${srtTime(start + 2_100L)}\nVersion B line $k\n"
        }
        val online = OnlineSubtitleUiState(
            mediaId = "episode:1",
            query = "Example",
            activeResultId = "subtitle:42",
            activeArtifact = SubtitleDownloadArtifact(
                resultId = "subtitle:42",
                fileId = 42L,
                language = "en",
                label = "Example Release",
                format = SubtitleFormat.SRT,
                localFile = File("Example.Release.srt"),
                text = source,
            ),
            parsedSubtitle = Media3SubtitleParser.parse(source.toByteArray(), SubtitleFormat.SRT),
        )
        showTrackDialog(trackCount = 1, selectedIndex = null, subtitles = true, onlineSubtitles = online)

        // The check runs off the main thread as the dialog opens.
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithTag(PlayerTestTags.SubtitleFileNotice).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(PlayerTestTags.SubtitleFileNotice).assertIsDisplayed()
        compose.onNodeWithText("Overlapping lines", substring = true).assertIsDisplayed()
        compose.onNodeWithText("24 of 24 lines show over a different line, first at 0:01", substring = true).assertIsDisplayed()
        // This dialog offers no Online search, so there is nowhere to send the viewer.
        compose.onAllNodesWithTag(PlayerTestTags.SubtitleFindAnother).assertCountEquals(0)
    }

    @Test
    fun subtitleDialogExplainsTheBuiltInTrackInUseAndNamesOthers() {
        val overlapping = checkBuiltInSubtitle(
            List(40) { CapturedSubtitleCue(it * 4_000L, it * 4_000L + 2_500L, "Line $it") } +
                List(40) { CapturedSubtitleCue(it * 4_000L + 300L, it * 4_000L + 2_800L, "Other line $it") },
        )
        showTrackDialog(
            trackCount = 2,
            selectedIndex = 0,
            subtitles = true,
            subtitleChecks = mapOf(0 to overlapping, 1 to overlapping),
        )

        compose.onAllNodesWithTag(PlayerTestTags.SubtitleFileNotice).assertCountEquals(2)
        compose.onNodeWithText("So far, 80 of 80 lines show over a different line", substring = true).assertIsDisplayed()
        // The track not in use only names its issue.
        compose.onAllNodesWithText("So far,", substring = true).assertCountEquals(1)
    }

    private fun srtTime(ms: Long) = String.format(
        java.util.Locale.ROOT, "%02d:%02d:%02d,%03d", ms / 3_600_000L, ms / 60_000L % 60L, ms / 1_000L % 60L, ms % 1_000L,
    )

    @Test
    fun playerRatingCommandsAreButtonsAndRatingsAreRadioChoices() {
        val state = mutableStateOf(PlayerRatingState(rating = ContentRating.LIKED_IT))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    val primary = remember { FocusRequester() }
                    val choices = remember { List(PLAYER_RATING_FOCUS_TARGETS) { FocusRequester() } }
                    PlayerRatingRow(state.value, true, choices, primary, {}, {}, {}, {})
                }
            }
        }

        compose.onNodeWithText("Done").assertIsDisplayed()
        compose.onNodeWithTag("player-rating-dismiss").assert(isCommandButton())
        compose.onNodeWithTag("player-rating-LIKED_IT").assert(isRadioChoice(selected = true))
        compose.onNodeWithTag("player-rating-LOVED_IT").assert(isRadioChoice(selected = false))
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assert(isRadioChoice(selected = false))

        compose.runOnIdle { state.value = PlayerRatingState() }
        compose.onNodeWithText("Not now").assertIsDisplayed()
        compose.onNodeWithTag("player-rating-dismiss").assert(isCommandButton())
        compose.onNodeWithTag("player-rating-LIKED_IT").assert(isRadioChoice(selected = false))
    }

    @Test
    fun focusedTrackUsesSharedTvOutlineInsteadOfPrimaryFill() {
        // The row component both track dialogs use, in the activity window: dialog-window captures
        // cannot be forced to redraw reliably on the ATD.
        var colors: ColorScheme? = null
        val focus = FocusRequester()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                colors = MaterialTheme.colorScheme
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    val inputModeManager = LocalInputModeManager.current
                    LaunchedEffect(Unit) {
                        inputModeManager.requestInputMode(InputMode.Keyboard)
                        focus.requestFocus()
                    }
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Column(Modifier.width(480.dp).padding(16.dp)) {
                            TrackPickerOptionButton(
                                label = "Track 1 · English",
                                selected = false,
                                enabled = true,
                                onClick = {},
                                modifier = Modifier.fillMaxWidth().focusRequester(focus)
                                    .testTag(PlayerTestTags.trackPickerOption("0:0")),
                            )
                            TrackPickerOptionButton(
                                label = "Track 2 · English",
                                selected = true,
                                enabled = true,
                                onClick = {},
                                modifier = Modifier.fillMaxWidth().testTag(PlayerTestTags.trackPickerOption("0:1")),
                            )
                        }
                    }
                }
            }
        }
        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:0"))

        val scheme = checkNotNull(colors)
        val pixels = compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:0")).captureToImage().toPixelMap()
        val middle = pixels.height / 2
        val outlineCenter = with(compose.density) { (TelevisionFocusBorderWidth / 2).roundToPx() }
        val interiorInset = with(compose.density) { TelevisionFocusBorderWidth.roundToPx() * 4 }
        val edge = pixels[outlineCenter, middle]
        val interior = pixels[pixels.width - interiorInset, middle]
        Log.i(TAG, "focused edge=$edge interior=$interior primary=${scheme.primary} onSurface=${scheme.onSurface}")
        assertFalse("A focused unselected track is still filled with the primary colour", interior.isCloseTo(scheme.primary))
        assertTrue("A focused track lacks the shared TV focus outline", edge.isCloseTo(scheme.onSurface))
        // Selection keeps a non-colour cue on the applied row only.
        assertEquals(1, selectedMarksIn(PlayerTestTags.trackPickerOption("0:1")))
        assertEquals(0, selectedMarksIn(PlayerTestTags.trackPickerOption("0:0")))
    }

    @Test
    fun openOptionsSurvivesChromeAutoHideAndBackClosesOnlyIt() {
        val remote = DeviceRemote.create()
        val controlsVisible = mutableStateOf(true)
        val hostBackCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    var optionsVisible by remember { mutableStateOf(false) }
                    BackHandler { hostBackCount.incrementAndGet() }
                    PlayerChromeAutoHideEffect(
                        controlsVisible = controlsVisible.value,
                        isPlaying = true,
                        inPictureInPicture = false,
                        accessibilityServicesEnabled = false,
                        chromeOverlayOpen = optionsVisible,
                        interactionSignal = 0,
                        onHide = { controlsVisible.value = false },
                    )
                    Box(Modifier.fillMaxSize()) {
                        KeepScreenOnForTest()
                        if (controlsVisible.value) {
                            PlayerControls(
                                spec = PlaybackSpec(
                                    mediaId = "live:1",
                                    title = "Live channel",
                                    uri = "https://example.invalid/live.m3u8",
                                    isLive = true,
                                ),
                                controller = null,
                                isPlaying = true,
                                playbackState = Player.STATE_READY,
                                position = 0,
                                duration = 0,
                                playbackCapabilities = PlaybackCapabilities(
                                    timelineKind = PlaybackTimelineKind.LIVE,
                                    canSeekWithinSession = false,
                                    supportsDurableProgress = false,
                                    correctedLiveCatalogHint = false,
                                ),
                                sleepDeadline = 0,
                                onToggle = {},
                                onGoLive = {},
                                onSeek = {},
                                previousChannelTitle = null,
                                onPreviousChannel = {},
                                onChannelDown = {},
                                onChannelUp = {},
                                onAudio = {},
                                onSubtitles = {},
                                onPip = {},
                                onExternal = {},
                                onFavorite = {},
                                onRecord = {},
                                onMultiView = {},
                                onSleep = {},
                                onClose = {},
                                audioTrackActionEnabled = false,
                                subtitleTrackActionEnabled = false,
                                onOptionsMenuVisibleChange = { optionsVisible = it },
                            )
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.OptionsMenu).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(PLAYER_CHROME_AUTO_HIDE_MS + 1_000L)
        compose.waitForIdle()
        compose.onNodeWithTag(PlayerTestTags.OptionsMenu).assertIsDisplayed()
        assertTrue("Chrome auto-hide dismissed an open Options panel", controlsVisible.value)

        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.onAllNodesWithTag(PlayerTestTags.OptionsMenu).assertCountEquals(0)
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).assertIsDisplayed()
        assertEquals("Back reached the layer below Options", 0, hostBackCount.get())

        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
        assertEquals(1, hostBackCount.get())

        // Without an overlay, playing chrome hides after the normal idle timeout again.
        compose.mainClock.advanceTimeBy(PLAYER_CHROME_AUTO_HIDE_MS + 1_000L)
        compose.waitForIdle()
        assertFalse(controlsVisible.value)
    }

    @Test
    fun captureAudioDialogWithFocusAwayFromSelection() {
        showTrackDialog(trackCount = 6, selectedIndex = 3)
        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:3"))
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:3"))
            .pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(PlayerTestTags.trackPickerOption("0:2")).assertIsFocused()
        captureNodeEvidence(PlayerTestTags.TrackPickerDialog, "audio-dialog")
    }

    @Test
    fun captureSubtitleDialogWithSelectedTrack() {
        showTrackDialog(trackCount = 3, selectedIndex = 1, subtitles = true)
        compose.waitUntilFocused(PlayerTestTags.trackPickerOption("0:1"))
        captureNodeEvidence(PlayerTestTags.TrackPickerDialog, "subtitle-dialog")
    }

    @Test
    fun captureOpenOptionsPanel() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.fillMaxSize()) {
                        KeepScreenOnForTest()
                        PlayerControls(
                            spec = PlaybackSpec(
                                mediaId = "live:1",
                                title = "Live channel",
                                uri = "https://example.invalid/live.m3u8",
                                isLive = true,
                            ),
                            controller = null,
                            isPlaying = true,
                            playbackState = Player.STATE_READY,
                            position = 0,
                            duration = 0,
                            playbackCapabilities = PlaybackCapabilities(
                                timelineKind = PlaybackTimelineKind.LIVE,
                                canSeekWithinSession = false,
                                supportsDurableProgress = false,
                                correctedLiveCatalogHint = false,
                            ),
                            sleepDeadline = 0,
                            onToggle = {},
                            onGoLive = {},
                            onSeek = {},
                            previousChannelTitle = null,
                            onPreviousChannel = {},
                            onChannelDown = {},
                            onChannelUp = {},
                            onAudio = {},
                            onSubtitles = {},
                            onPip = {},
                            onExternal = {},
                            onFavorite = {},
                            onRecord = {},
                            onMultiView = {},
                            onSleep = {},
                            onClose = {},
                            audioTrackActionEnabled = true,
                            subtitleTrackActionEnabled = true,
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(PlayerTestTags.OptionsAction).performClick()
        compose.onNodeWithTag(PlayerTestTags.OptionsMenu).assertIsDisplayed()
        captureNodeEvidence(PlayerTestTags.OptionsMenu, "options-panel")
    }

    private fun assertEarlyRemoteMoveIsKept(subtitles: Boolean) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        // Leave touch mode as a TV remote would, so the dialog window receives platform focus.
        DeviceRemote.create().pressKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
        // Hold the composition clock: dialog effects cannot place initial focus until time
        // advances, so the remote key below reliably arrives first.
        compose.mainClock.autoAdvance = false
        showTrackDialog(trackCount = 4, selectedIndex = 2, subtitles = subtitles)
        val initialTarget = PlayerTestTags.trackPickerOption("0:2")
        val platformFocused = runCatching { compose.waitUntil(timeoutMillis = 3_000) { focusedTag() != null } }.isSuccess
        val before = focusedTag()
        Log.i(TAG, "subtitles=$subtitles platformFocused=$platformFocused before=$before")
        // Material's dialog window focuses Close (audio) or the first tab (subtitles); press a key
        // that moves from there to a row other than the initial target.
        val key = when {
            before?.startsWith("subtitle-section-") == true -> NativeKeyEvent.KEYCODE_DPAD_RIGHT
            before == PlayerTestTags.TrackPickerClose -> NativeKeyEvent.KEYCODE_DPAD_UP
            else -> NativeKeyEvent.KEYCODE_DPAD_DOWN
        }
        assertTrue(device.pressKeyCode(key))
        device.waitForIdle()
        compose.waitForIdle()
        val moved = focusedTag()
        Log.i(TAG, "subtitles=$subtitles moved=$moved")
        assertNotNull("The early remote key did not place focus in the dialog", moved)
        assertNotEquals("The early remote key did not move focus", before, moved)
        assertNotEquals("The early move must differ from the initial target", initialTarget, moved)

        compose.mainClock.advanceTimeBy(1_500L)
        compose.waitForIdle()

        assertEquals("Initial focus overrode an earlier remote move", moved, focusedTag())
    }

    private fun showTrackDialog(
        trackCount: Int,
        selectedIndex: Int?,
        subtitles: Boolean = false,
        onlineSubtitles: OnlineSubtitleUiState? = null,
        subtitleChecks: Map<Int, SubtitleFileCheck> = emptyMap(),
        onColors: (ColorScheme) -> Unit = {},
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                onColors(MaterialTheme.colorScheme)
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    TrackPickerDialogContent(
                        title = if (subtitles) "Subtitles" else "Audio track",
                        defaultLabel = if (subtitles) "Off" else "Automatic",
                        options = List(trackCount) { index ->
                            TrackPickerUiOption(
                                key = "0:$index",
                                label = "Track ${index + 1} · English",
                                selected = index == selectedIndex,
                                enabled = true,
                                onClick = {},
                                subtitleCheck = subtitleChecks[index],
                            )
                        },
                        subtitleSize = SubtitleSize.SYSTEM.takeIf { subtitles },
                        onSubtitleSizeChange = { _: SubtitleSize -> }.takeIf { subtitles },
                        subtitleStyle = SubtitleStyle.CLEAN.takeIf { subtitles },
                        onSubtitleStyleChange = { _: SubtitleStyle -> }.takeIf { subtitles },
                        onlineSubtitles = onlineSubtitles,
                        onDefault = {},
                        onDismiss = {},
                    )
                }
            }
        }
    }

    private fun selectedMarksIn(rowTag: String): Int =
        compose.onAllNodes(
            hasTestTag(PlayerTestTags.TrackPickerSelectedMark) and hasAnyAncestor(hasTestTag(rowTag)),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().size

    /** Optional evidence: the node's own window surface (display screenshots are blank on the ATD). */
    private fun captureNodeEvidence(tag: String, name: String) {
        if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
        // Evidence only: a capture timeout on the emulator must not fail the functional test.
        runCatching {
            val bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            val directory = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
            java.io.File(directory, "ux-player-dialogs-$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }.onFailure { Log.w(TAG, "Evidence capture $name skipped", it) }
    }

    private fun focusedTag(): String? =
        compose.onAllNodes(isFocused()).fetchSemanticsNodes()
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.TestTag) }

    private fun isCommandButton(): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button) and
            SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)

    private fun isTab(selected: Boolean): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab) and
            SemanticsMatcher.expectValue(SemanticsProperties.Selected, selected)

    private fun isRadioChoice(selected: Boolean): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton) and
            SemanticsMatcher.expectValue(SemanticsProperties.Selected, selected)

    private fun Color.isCloseTo(other: Color, tolerance: Float = 0.08f): Boolean =
        abs(red - other.red) <= tolerance &&
            abs(green - other.green) <= tolerance &&
            abs(blue - other.blue) <= tolerance

    private companion object {
        const val TAG = "PlayerTrackDialogUiTest"
    }
}
