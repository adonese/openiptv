package dev.mohamed.openiptv.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import android.view.KeyEvent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContentFocusUiTest {
    @get:Rule
    val compose = createComposeRule()
    private val remote = DeviceRemote.create()

    @Test
    fun passiveEmptyPaneReceivesContentFocusRequest() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ContentFocusEmptyState("No recordings", "Schedule a programme from the guide.")
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ContentFocusTestTags.PassivePane).assertIsFocused()
    }

    @Test
    fun passiveLoadingPaneReceivesContentFocusRequest() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ContentFocusLoadingPane("Loading details")
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ContentFocusTestTags.PassivePane).assertIsFocused()
    }

    @Test
    fun emptyStateActionReceivesContentFocusRequest() {
        val signal = mutableIntStateOf(0)
        var retries = 0
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ContentFocusEmptyState("Guide failed", "Unable to load guide data.") { focusModifier ->
                        FilledTonalButton(
                            onClick = { retries++ },
                            modifier = focusModifier.testTag(GuideScreenTestTags.Retry),
                        ) {
                            Text("Retry")
                        }
                    }
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(GuideScreenTestTags.Retry).assertIsFocused()
        compose.onNodeWithTag(GuideScreenTestTags.Retry).performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun detailsPrimaryActionReceivesContentFocusRequest() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    DetailsContent(
                        entry = MediaEntry(
                            id = "movie:focus",
                            providerId = 1,
                            remoteId = "focus",
                            type = ContentType.MOVIE,
                            name = "Focus Movie",
                        ),
                        programs = emptyList(),
                        series = null,
                        onPlay = {},
                        onToggleFavorite = {},
                        onRecordNow = {},
                        onOpenMultiView = {},
                        onPlayEpisode = {},
                        onPlayProgram = {},
                        onRecordProgram = {},
                        onOpenDetails = {},
                    )
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(DetailsTestTags.PlayAction).assertIsFocused()
    }

    @Test
    fun providerEditTypeSelectorReceivesContentFocusRequest() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ProviderEditorForm(
                        state = ProviderEditorState(
                            profile = ProviderProfile(id = 7L, name = "Demo", type = ProviderType.XTREAM),
                        ),
                        onSaveProvider = { _, _ -> },
                        onCancel = {},
                    )
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.XTREAM)).assertIsFocused()
    }

    @Test
    fun providerNewQuickSetupPasteReceivesContentFocusRequestWhenClipboardHasProviderUrl() {
        setClipboardText("https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass")
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = {},
                    )
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertIsFocused()
    }

    @Test
    fun providerNewManualFirstFieldReceivesContentFocusRequestAfterTypeSwitch() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(ProviderEditorTestTags.ManualSetupAction).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.M3U)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("M3U URL or local content URI")).assertIsFocused()
    }

    @Test
    fun providerNewManualSaveReceivesContentFocusRequestWhenReady() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(ProviderEditorTestTags.ManualSetupAction).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.M3U)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.field("M3U URL or local content URI")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performTextReplacement("https://provider.example.test/live.m3u")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDone).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.M3U)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun providersScreenFocusesAddProviderWhenEmpty() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ProvidersContent(
                        providers = emptyList(),
                        onAddProvider = {},
                        onSyncProvider = {},
                        onEditProvider = {},
                        onDeleteProvider = {},
                    )
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ProvidersScreenTestTags.AddProvider).assertIsFocused()
    }

    @Test
    fun providersScreenFocusesFirstProviderWhenListExists() {
        val signal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    ProvidersContent(
                        providers = listOf(
                            ProviderProfile(
                                id = 9L,
                                name = "Living room provider",
                                type = ProviderType.XTREAM,
                                serverUrl = "https://provider.example.test",
                            ),
                        ),
                        onAddProvider = {},
                        onSyncProvider = {},
                        onEditProvider = {},
                        onDeleteProvider = {},
                    )
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderCardTestTags.TypeChip).assertIsFocused()
    }

    @Test
    fun settingsFocusesFirstSettingOnContentFocusRequest() {
        val signal = mutableIntStateOf(0)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val viewModel = AppViewModel(app)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    SettingsScreen(
                        state = AppUiState(settings = AppSettings()),
                        viewModel = viewModel,
                    )
                }
            }
        }

        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()

        // TV Settings opens on the section rail with the first section shown beside it.
        compose.onNodeWithTag(SettingsTestTags.section("Playback")).assertIsFocused()
        compose.onNodeWithTag(SettingsTestTags.enumRow("Buffer profile")).assertExists()
        // TV is always dark, so it offers no theme switch.
        compose.onNodeWithTag(SettingsTestTags.section("Appearance")).assertDoesNotExist()
        compose.onNodeWithTag(SettingsTestTags.DarkTheme).assertDoesNotExist()
    }

    @Test
    fun tvSettingsRailShowsOneSectionAndReturnsToIt() {
        val signal = mutableIntStateOf(0)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val viewModel = AppViewModel(app)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                ) {
                    KeepScreenOnForTest()
                    SettingsScreen(state = AppUiState(settings = AppSettings()), viewModel = viewModel)
                }
            }
        }
        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()
        compose.onNodeWithTag(SettingsTestTags.section("Playback")).assertIsFocused()

        // Subtitles holds every subtitle setting, with the OpenSubtitles account after them.
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(SettingsTestTags.section("Subtitles")).assertIsFocused().assertIsSelected()
        compose.onNodeWithTag(SettingsTestTags.enumRow("Subtitle size")).assertExists()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderStatus).assertExists()
        compose.onNodeWithTag(SettingsTestTags.enumRow("Buffer profile")).assertDoesNotExist()

        repeat(2) { remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose) }
        compose.onNodeWithTag(SettingsTestTags.section("Guide")).assertIsFocused().assertIsSelected()
        compose.onNodeWithTag(SettingsTestTags.EpgOffsetSlider).assertExists()
        compose.onNodeWithTag(SettingsTestTags.enumRow("Subtitle size")).assertDoesNotExist()

        // Sports, after Guide, is where big match alerts are turned off.
        remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
        compose.onNodeWithTag(SettingsTestTags.section("Sports")).assertIsFocused().assertIsSelected()
        compose.onNodeWithText("Big match alerts").assertExists()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(SettingsTestTags.section("Guide")).assertIsFocused().assertIsSelected()

        // Startup holds plain option buttons, so Right/Left only move focus.
        remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose)
        compose.onNodeWithTag(SettingsTestTags.section("Startup")).assertIsFocused().assertIsSelected()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        compose.onNodeWithTag(SettingsTestTags.section("Startup")).assertIsNotFocused().assertIsSelected()
        remote.pressKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag(SettingsTestTags.section("Startup")).assertIsFocused()
    }

    @Test
    fun tvSettingsRailScrollsEverySectionIntoViewWithLargeText() {
        val signal = mutableIntStateOf(0)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as OpenIptvApplication
        val viewModel = AppViewModel(app)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                val density = LocalDensity.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides signal.intValue,
                    LocalDensity provides Density(density.density, fontScale = 1.75f),
                ) {
                    KeepScreenOnForTest()
                    // Space remaining below the navigation bar on a 540 dp TV screen.
                    Box(Modifier.height(480.dp)) {
                        SettingsScreen(state = AppUiState(settings = AppSettings()), viewModel = viewModel)
                    }
                }
            }
        }
        compose.runOnIdle { signal.intValue++ }
        compose.waitForIdle()
        TvSettingsSections.forEachIndexed { index, section ->
            if (index > 0) remote.pressKey(KeyEvent.KEYCODE_DPAD_DOWN, compose)
            compose.onNodeWithTag(SettingsTestTags.section(section)).assertIsFocused().assertIsDisplayed()
        }
        // Up must also reveal the beginning after the rail has scrolled to its last section.
        repeat(TvSettingsSections.lastIndex) { remote.pressKey(KeyEvent.KEYCODE_DPAD_UP, compose) }
        compose.onNodeWithTag(SettingsTestTags.section(TvSettingsSections.first())).assertIsFocused().assertIsDisplayed()
    }

    private fun setClipboardText(value: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OpenIPTV test", value))
    }
}
