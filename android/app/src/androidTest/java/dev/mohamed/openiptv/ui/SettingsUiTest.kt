package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.data.StartupScreenPreference
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.subtitle.SubtitleConfigurationStatus
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun settingRowExposesMergedSwitchSemanticsAndTogglesFromItsLabel() {
        var checked by mutableStateOf(false)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                ToggleSetting(
                    title = "Dark theme",
                    description = "Use dark colors",
                    checked = checked,
                    switchModifier = Modifier.testTag("semantic-setting"),
                    onChecked = { checked = it },
                )
            }
        }

        compose.onNodeWithTag("semantic-setting")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(hasText("Dark theme"))
            .assert(hasText("Use dark colors"))
            .assertIsOff()
            .performClick()
            .assertIsOn()
    }

    @Test
    fun televisionSwitchKeepsOneRemoteFocusTargetAndTogglesWithCenter() {
        val focusRequester = FocusRequester()
        var checked by mutableStateOf(false)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Column(Modifier.width(420.dp)) {
                        ToggleSetting(
                            title = "Dark theme",
                            description = "Use dark colors",
                            checked = checked,
                            switchModifier = Modifier.focusRequester(focusRequester).testTag("tv-toggle"),
                            onChecked = { checked = it },
                        )
                        Button(onClick = {}, modifier = Modifier.testTag("after-toggle")) { Text("Next setting") }
                    }
                }
            }
        }

        compose.runOnIdle { focusRequester.requestFocus() }
        compose.onNodeWithTag("tv-toggle").assertIsFocused().assertIsOff()
        compose.onNodeWithTag("tv-toggle").performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_CENTER))
        compose.onNodeWithTag("tv-toggle").performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_CENTER, NativeKeyEvent.ACTION_UP))
        compose.onNodeWithTag("tv-toggle").assertIsOn()
        compose.onNodeWithTag("tv-toggle").performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_DOWN))
        compose.onNodeWithTag("after-toggle").assertIsFocused()
    }

    @Test
    fun tvSliderUsesVerticalDpadForFocusNavigation() {
        val sliderFocusRequester = FocusRequester()
        var sliderValue by mutableStateOf(12f)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Column(Modifier.width(420.dp)) {
                        Button(onClick = {}, modifier = Modifier.testTag("slider-above")) { Text("Above") }
                        Slider(
                            value = sliderValue,
                            onValueChange = { sliderValue = it },
                            valueRange = 0f..24f,
                            modifier = Modifier
                                .focusRequester(sliderFocusRequester)
                                .tvSliderVerticalDpadNavigation()
                                .testTag("tv-slider"),
                        )
                        Button(onClick = {}, modifier = Modifier.testTag("slider-below")) { Text("Below") }
                    }
                }
            }
        }

        compose.runOnIdle { sliderFocusRequester.requestFocus() }
        compose.onNodeWithTag("tv-slider").assertIsFocused()
        compose.onNodeWithTag("tv-slider").performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_DOWN))
        compose.onNodeWithTag("slider-below").assertIsFocused()
        compose.runOnIdle { assertEquals(12f, sliderValue, 0f) }

        compose.runOnIdle { sliderFocusRequester.requestFocus() }
        compose.onNodeWithTag("tv-slider").assertIsFocused()
        compose.onNodeWithTag("tv-slider").performKeyPress(nativeKeyEvent(NativeKeyEvent.KEYCODE_DPAD_UP))
        compose.onNodeWithTag("slider-above").assertIsFocused()
        compose.runOnIdle { assertEquals(12f, sliderValue, 0f) }
    }

    @Test
    fun phonePinActionsRequireConfirmationBeforeRemovingPin() {
        val changeClicks = AtomicInteger()
        val removeClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Box(Modifier.width(280.dp)) {
                        ParentalPinActions(
                            hasParentalPin = true,
                            onSetOrChangePin = { changeClicks.incrementAndGet() },
                            onRemovePin = { removeClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.ChangePinAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.RemovePinCancel).performClick()
        compose.onAllNodesWithTag(SettingsTestTags.RemovePinDialog).assertCountEquals(0)
        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinConfirm).performClick()

        assertEquals(1, changeClicks.get())
        assertEquals(1, removeClicks.get())
    }

    @Test
    fun tvRemovePinDialogConsumesModalEscapingKeys() {
        val bubbledKeyCount = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(
                        Modifier
                            .width(600.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ParentalPinActions(
                            hasParentalPin = true,
                            onSetOrChangePin = {},
                            onRemovePin = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.RemovePinCancel).assertIsFocused()
        tvModalEscapingKeyCodes.forEach { keyCode ->
            compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).performKeyPress(nativeKeyEvent(keyCode))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvRemovePinDialogContainsDeviceRemoteActions() {
        val removeClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(
                        Modifier
                            .width(600.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ParentalPinActions(
                            hasParentalPin = true,
                            onSetOrChangePin = {},
                            onRemovePin = { removeClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.RemovePinCancel).assertIsFocused()
        tvModalDeviceRemoteKeyCodes.forEach { keyCode -> remote.pressKey(keyCode, compose) }

        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        assertEquals(0, removeClicks.get())
        assertEquals(0, bubbledKeyCount.get())

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        compose.onAllNodesWithTag(SettingsTestTags.RemovePinDialog).assertCountEquals(0)
        assertEquals(0, removeClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvRemovePinDialogContainsDeviceRemoteDpadKeys() {
        val removeClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(
                        Modifier
                            .width(600.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ParentalPinActions(
                            hasParentalPin = true,
                            onSetOrChangePin = {},
                            onRemovePin = { removeClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        tvModalDirectionalDeviceRemoteKeyCodes.forEach { keyCode -> remote.pressKey(keyCode, compose) }

        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        assertEquals(0, removeClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvRemovePinDialogDeviceBackDismissesWithoutRemovingPin() {
        val removeClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(
                        Modifier
                            .width(600.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ParentalPinActions(
                            hasParentalPin = true,
                            onSetOrChangePin = {},
                            onRemovePin = { removeClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.RemovePinAction).performClick()
        compose.onNodeWithTag(SettingsTestTags.RemovePinDialog).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onAllNodesWithTag(SettingsTestTags.RemovePinDialog).assertCountEquals(0)
        assertEquals(0, removeClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun removePinActionIsHiddenWhenNoPinExists() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                ParentalPinActions(
                    hasParentalPin = false,
                    onSetOrChangePin = {},
                    onRemovePin = {},
                )
            }
        }

        compose.onNodeWithTag(SettingsTestTags.ChangePinAction).assertIsDisplayed()
        compose.onAllNodesWithTag(SettingsTestTags.RemovePinAction).assertCountEquals(0)
    }

    @Test
    fun tvEnumSettingUsesInlineRemoteFriendlyChips() {
        var selected by mutableStateOf(BufferProfile.BALANCED)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    EnumSetting(
                        title = "Buffer profile",
                        current = selected.label,
                        values = BufferProfile.entries.map { it.label },
                        currentDescription = selected.description,
                        onSelect = { value -> selected = BufferProfile.entries.first { it.label == value } },
                    )
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.enumRow("Buffer profile")).assertIsDisplayed()
        compose.onNodeWithText("Default balance of startup speed and reliability.").assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.enumOption("Buffer profile", BufferProfile.STABLE.label))
            .assertIsDisplayed()
            .performClick()

        assertEquals(BufferProfile.STABLE, selected)
        compose.onNodeWithText("Starts slower and keeps more buffer for weak providers or Wi-Fi.").assertIsDisplayed()
        compose.onAllNodesWithText("Balanced").assertCountEquals(1)
    }

    @Test
    fun tvSubtitleSizeUsesInlineRemoteFriendlyChips() {
        var selected by mutableStateOf(SubtitleSize.SYSTEM)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    EnumSetting(
                        title = "Subtitle size",
                        current = selected.label,
                        values = SubtitleSize.entries.map(SubtitleSize::label),
                        currentDescription = "Sets subtitle text size in the built-in player.",
                        onSelect = { value -> selected = SubtitleSize.entries.first { it.label == value } },
                    )
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.enumRow("Subtitle size")).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.enumOption("Subtitle size", SubtitleSize.EXTRA_LARGE.label))
            .assertIsDisplayed()
            .performClick()

        assertEquals(SubtitleSize.EXTRA_LARGE, selected)
        compose.onNodeWithText("Sets subtitle text size in the built-in player.").assertIsDisplayed()
    }

    @Test
    fun tvPreferredSubtitleLanguageUsesInlineRemoteFriendlyChips() {
        var selected by mutableStateOf(SubtitleLanguage.ENGLISH)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    EnumSetting(
                        title = "Preferred subtitle language",
                        current = selected.label,
                        values = SubtitleLanguage.entries.map(SubtitleLanguage::label),
                        currentDescription = "Used for automatic embedded subtitles and online searches. A show-specific choice overrides it.",
                        onSelect = { value -> selected = SubtitleLanguage.entries.first { it.label == value } },
                    )
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.enumRow("Preferred subtitle language")).assertIsDisplayed()
        compose.onNodeWithTag(
            SettingsTestTags.enumOption("Preferred subtitle language", SubtitleLanguage.ARABIC.label),
        )
            .assertIsDisplayed()
            .performClick()

        assertEquals(SubtitleLanguage.ARABIC, selected)
    }

    @Test
    fun configuredSubtitleProviderShowsSecureStatusAndConfirmsRemoval() {
        val removeClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Column(Modifier.width(420.dp)) {
                        SubtitleProviderSettings(
                            configuration = SubtitleConfigurationStatus(
                                configured = true,
                                username = "subtitle-user",
                                accountConfigured = true,
                            ),
                            apiKey = "",
                            onApiKeyChange = {},
                            username = "subtitle-user",
                            onUsernameChange = {},
                            password = "",
                            onPasswordChange = {},
                            loading = false,
                            errorMessage = null,
                            onSave = {},
                            onRemove = { removeClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderStatus)
            .assert(hasText("Configured with an API key and account login"))
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderApiKey).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderPassword).assertIsDisplayed()
        compose.onNodeWithText("The API key and password are encrypted with Android Keystore and are never included in diagnostics.")
            .assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderSave).assertIsEnabled()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderRemove).performClick()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderRemoveDialog).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderRemoveCancel).performClick()
        compose.onAllNodesWithTag(SettingsTestTags.SubtitleProviderRemoveDialog).assertCountEquals(0)
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderRemove).performClick()
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderRemoveConfirm).performClick()

        assertEquals(1, removeClicks.get())
    }

    @Test
    fun subtitleProviderRequiresAnApiKeyAndSurfacesErrorAndLoadingStates() {
        val saveClicks = AtomicInteger()
        var apiKey by mutableStateOf("")
        var loading by mutableStateOf(false)
        var saving by mutableStateOf(false)

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Column(Modifier.width(420.dp)) {
                        SubtitleProviderSettings(
                            configuration = SubtitleConfigurationStatus(
                                configured = false,
                                username = "",
                                accountConfigured = false,
                            ),
                            apiKey = apiKey,
                            onApiKeyChange = { apiKey = it },
                            username = "",
                            onUsernameChange = {},
                            password = "",
                            onPasswordChange = {},
                            loading = loading,
                            errorMessage = "Unable to read the saved credentials",
                            onSave = { saveClicks.incrementAndGet() },
                            onRemove = {},
                            saving = saving,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderStatus).assert(hasText("Not configured"))
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderError)
            .assert(hasText("Unable to read the saved credentials"))
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderSave).assertIsNotEnabled()
        compose.onAllNodesWithTag(SettingsTestTags.SubtitleProviderRemove).assertCountEquals(0)

        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderApiKey).performTextInput("new-api-key")
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderSave).assertIsEnabled().performClick()
        assertEquals(1, saveClicks.get())

        compose.runOnIdle { loading = true }
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderLoading).assertIsDisplayed()
        // Reading or removing the credentials is not a save.
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderSave).assertIsNotEnabled().assert(hasText("Save credentials"))
        compose.runOnIdle { saving = true }
        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderSave).assertIsNotEnabled().assert(hasText("Saving…"))
    }

    @Test
    fun tvSubtitleProviderFieldsOpenTheRemoteFriendlyEditor() {
        var apiKey by mutableStateOf("")

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Column(Modifier.width(700.dp)) {
                        SubtitleProviderSettings(
                            configuration = SubtitleConfigurationStatus(
                                configured = false,
                                username = "",
                                accountConfigured = false,
                            ),
                            apiKey = apiKey,
                            onApiKeyChange = { apiKey = it },
                            username = "",
                            onUsernameChange = {},
                            password = "",
                            onPasswordChange = {},
                            loading = false,
                            errorMessage = null,
                            onSave = {},
                            onRemove = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.SubtitleProviderApiKey).performClick()
        compose.onNodeWithTag(TvTextInputTestTags.Dialog).assertIsDisplayed()
        compose.onNodeWithTag(TvTextInputTestTags.Title)
            .assert(hasText("OpenSubtitles API key"))
        compose.onNodeWithTag(TvTextInputTestTags.Cancel).performClick()
        compose.onAllNodesWithTag(TvTextInputTestTags.Dialog).assertCountEquals(0)
    }

    @Test
    fun tvStartupSettingUsesInlineRemoteFriendlyChips() {
        var selected by mutableStateOf(StartupScreenPreference.LAST_OPENED.label)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    EnumSetting(
                        title = "Start on",
                        current = selected,
                        values = StartupScreenPreference.entries.map { it.label },
                        onSelect = { selected = it },
                    )
                }
            }
        }

        compose.onNodeWithTag(SettingsTestTags.enumRow("Start on")).assertIsDisplayed()
        compose.onNodeWithTag(SettingsTestTags.enumOption("Start on", "Guide"))
            .assertIsDisplayed()
            .performClick()

        assertEquals("Guide", selected)
        compose.onAllNodesWithText("Last opened").assertCountEquals(1)
    }

    @Test
    fun phoneEnumSettingKeepsCompactDropdown() {
        var selected by mutableStateOf(BufferProfile.BALANCED)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    EnumSetting(
                        title = "Buffer profile",
                        current = selected.label,
                        values = BufferProfile.entries.map { it.label },
                        currentDescription = selected.description,
                        onSelect = { value -> selected = BufferProfile.entries.first { it.label == value } },
                    )
                }
            }
        }

        compose.onAllNodesWithTag(SettingsTestTags.enumRow("Buffer profile")).assertCountEquals(0)
        compose.onNodeWithText("Default balance of startup speed and reliability.").assertIsDisplayed()
        compose.onNodeWithText("Balanced").performClick()
        compose.onNodeWithText(BufferProfile.STABLE.label).performClick()

        assertEquals(BufferProfile.STABLE, selected)
    }
}
