package dev.mohamed.openiptv.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderEditorUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun phoneDraftSurvivesSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = {},
                    )
                }
            }
        }
        val serverField = ProviderEditorTestTags.field("Server URL")
        compose.onNodeWithTag(serverField).performTextReplacement("https://draft.example")
        compose.onNodeWithText("Advanced options").performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Profile name (optional)"))
            .performTextReplacement("Living room draft")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithTag(serverField).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText,
                AnnotatedString("https://draft.example"),
            ),
        )
        compose.onNodeWithTag(ProviderEditorTestTags.field("Profile name (optional)"))
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.EditableText,
                    AnnotatedString("Living room draft"),
                ),
            )
    }

    @Test
    fun cleanCancelLeavesWithoutDiscardPrompt() {
        val cancelCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = { cancelCount.incrementAndGet() },
                    )
                }
            }
        }

        compose.onNodeWithTag(ProviderEditorTestTags.CancelAction).performScrollTo().performClick()

        compose.onAllNodesWithTag(ProviderEditorTestTags.DiscardDialog).assertCountEquals(0)
        compose.runOnIdle { assertEquals(1, cancelCount.get()) }
    }

    @Test
    fun dirtyCancelCanKeepEditingOrDiscard() {
        val cancelCount = AtomicInteger()
        val serverField = ProviderEditorTestTags.field("Server URL")
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = { cancelCount.incrementAndGet() },
                    )
                }
            }
        }
        compose.onNodeWithTag(serverField).performTextReplacement("https://draft.example")

        compose.onNodeWithTag(ProviderEditorTestTags.CancelAction).performScrollTo().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.DiscardDialog).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, cancelCount.get()) }

        compose.onNodeWithTag(ProviderEditorTestTags.KeepEditingAction).performClick()
        compose.onAllNodesWithTag(ProviderEditorTestTags.DiscardDialog).assertCountEquals(0)
        compose.onNodeWithTag(serverField).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText,
                AnnotatedString("https://draft.example"),
            ),
        )
        compose.runOnIdle { assertEquals(0, cancelCount.get()) }

        compose.onNodeWithTag(ProviderEditorTestTags.CancelAction).performScrollTo().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.DiscardAction).performClick()
        compose.runOnIdle { assertEquals(1, cancelCount.get()) }
    }

    @Test
    fun dirtyDraftAndDiscardPromptSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        val cancelCount = AtomicInteger()
        val serverField = ProviderEditorTestTags.field("Server URL")
        restoration.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    ProviderEditorForm(
                        state = ProviderEditorState(),
                        onSaveProvider = { _, _ -> },
                        onCancel = { cancelCount.incrementAndGet() },
                    )
                }
            }
        }
        compose.onNodeWithTag(serverField).performTextReplacement("https://restored-draft.example")
        compose.onNodeWithTag(ProviderEditorTestTags.CancelAction).performScrollTo().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.DiscardDialog).assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithTag(ProviderEditorTestTags.DiscardDialog).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.KeepEditingAction).performClick()
        compose.onNodeWithTag(serverField).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText,
                AnnotatedString("https://restored-draft.example"),
            ),
        )
        compose.runOnIdle { assertEquals(0, cancelCount.get()) }
    }

    @Test
    fun tvHardwareBackKeepsDraftByDefaultAndCanDiscard() {
        clearClipboard()
        val remote = DeviceRemote.create()
        val cancelCount = AtomicInteger()
        showTvProviderForm(onCancel = { cancelCount.incrementAndGet() })
        openTvManualSetup()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performTextReplacement("https://tv-draft.example")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputCancel).performClick()
        compose.waitForIdle()

        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onNodeWithTag(ProviderEditorTestTags.DiscardDialog).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.KeepEditingAction).assertIsFocused()
        compose.runOnIdle { assertEquals(0, cancelCount.get()) }

        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onAllNodesWithTag(ProviderEditorTestTags.DiscardDialog).assertCountEquals(0)
        compose.onNodeWithText("https://tv-draft.example").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, cancelCount.get()) }

        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)
        compose.onNodeWithTag(ProviderEditorTestTags.DiscardAction).performClick()
        compose.runOnIdle { assertEquals(1, cancelCount.get()) }
    }

    @Test
    fun tvNewProviderStartsWithQuickSetupAndManualSetupRevealsFields() {
        clearClipboard()
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.ManualSetupAction).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsDisplayed().assertIsNotEnabled()
        compose.onAllNodesWithText("Xtream Codes").assertCountEquals(0)
        compose.onAllNodesWithText("Server URL").assertCountEquals(0)
        compose.onAllNodesWithText("Username").assertCountEquals(0)
        compose.onAllNodesWithText("Password").assertCountEquals(0)

        openTvManualSetup()

        compose.onNodeWithText("Xtream Codes").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Server URL").assertIsDisplayed()
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.onNodeWithText("Password").assertIsDisplayed()
        compose.onNodeWithText("Advanced options").assertIsDisplayed()
        compose.onAllNodesWithText("Profile name (optional)").assertCountEquals(0)
        compose.onAllNodesWithText("Custom XMLTV URL (optional)").assertCountEquals(0)
        compose.onAllNodesWithText("User-Agent").assertCountEquals(0)

        compose.onNodeWithText("Advanced options").performClick()

        compose.onAllNodesWithText("Profile name (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("Custom XMLTV URL (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("User-Agent").assertCountEquals(1)
    }

    @Test
    fun tvM3uFormKeepsOptionalAuthBehindAdvancedOptions() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithText("M3U / M3U8").performClick()

        compose.onNodeWithTag(ProviderEditorTestTags.field("M3U URL or local content URI")).assertIsFocused()
        compose.onNodeWithText("M3U URL or local content URI").assertIsDisplayed()
        compose.onNodeWithText("File").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.FilePicker).assertIsDisplayed()
        compose.onNodeWithText("Advanced options").assertIsDisplayed()
        compose.onAllNodesWithText("XMLTV URL (optional)").assertCountEquals(0)
        compose.onAllNodesWithText("HTTP username (optional)").assertCountEquals(0)
        compose.onAllNodesWithText("HTTP password (optional)").assertCountEquals(0)

        compose.onNodeWithText("Advanced options").performClick()

        compose.onAllNodesWithText("XMLTV URL (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("HTTP username (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("HTTP password (optional)").assertCountEquals(1)
    }

    @Test
    fun tvStalkerMacFieldFormatsPlainInputAndRequiresCompleteMac() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.STALKER))
            .performScrollTo()
            .performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Portal URL")).assertIsFocused().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Portal URL")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("http://portal.example/stalker_portal/c/")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("MAG MAC address")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("001a79")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("001A79").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsNotEnabled()

        compose.onNodeWithTag(ProviderEditorTestTags.field("MAG MAC address")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("001a79abcdef")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("00:1A:79:AB:CD:EF").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused().assertIsEnabled()
    }

    @Test
    fun tvTextDialogSavesWithImeDone() {
        val passwordField = ProviderEditorTestTags.field("Password")
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(passwordField).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("demo-pass")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("Saved").assertIsDisplayed()
    }

    @Test
    fun tvRequiredFieldsAdvanceWithImeNext() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Server URL")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Next))
        compose.waitUntilFocused(ProviderEditorTestTags.TextInputField)
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assertIsFocused()
            .performTextReplacement("https://provider.example")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("https://provider.example").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Username")
        compose.waitUntilFocused(ProviderEditorTestTags.TextInputField)
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assertIsFocused()
            .performTextReplacement("demo-user")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Password")
        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputNext).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Done))
        compose.waitUntilFocused(ProviderEditorTestTags.TextInputField)
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assertIsFocused()
            .performTextReplacement("demo-pass")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("Saved").assertIsDisplayed()
    }

    @Test
    fun tvTextDialogNextButtonAdvancesRequiredFields() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Server URL")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://provider.example")
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext).performClick()
        compose.waitForIdle()

        compose.onNodeWithText("https://provider.example").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Username")
    }

    @Test
    fun tvTextDialogKeepsActionsAboveInputForKeyboardVisibility() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDialog).assertIsDisplayed()

        val nextTop = compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext)
            .fetchSemanticsNode()
            .boundsInRoot
            .top
        val fieldTop = compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .fetchSemanticsNode()
            .boundsInRoot
            .top

        assertTrue("TV text dialog actions should stay above the text input", nextTop < fieldTop)
    }

    @Test
    fun tvTextDialogDpadMovesBetweenInputAndPrimaryAction() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .assertIsFocused()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_UP))
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext).assertIsFocused()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext)
            .performKeyPress(nativeKey(NativeKeyEvent.KEYCODE_DPAD_DOWN))
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).assertIsFocused()
    }

    @Test
    fun tvTextDialogWithExistingValueKeepsCaretAtEnd() {
        showTvProviderForm(
            state = ProviderEditorState(
                profile = ProviderProfile(
                    id = 7L,
                    name = "Demo",
                    type = ProviderType.XTREAM,
                    serverUrl = "https://existing.example",
                ),
            ),
        )

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.TextSelectionRange,
                    TextRange("https://existing.example".length),
                ),
            )
    }

    @Test
    fun tvProviderTypeRowScrollsToFarOptionsOnNarrowWidths() {
        showTvProviderForm(widthDp = 280)
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.JELLYFIN))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Jellyfin server URL").assertIsDisplayed()
    }

    @Test
    fun tvExistingCatalogServerKeepsItsSelectedTypeVisibleOnNarrowWidths() {
        showTvProviderForm(
            state = ProviderEditorState(
                profile = ProviderProfile(
                    id = 7L,
                    name = "Home server",
                    type = ProviderType.CATALOG_SERVER,
                    serverUrl = "https://catalog.example",
                ),
            ),
            widthDp = 280,
        )

        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.CATALOG_SERVER))
            .assertIsDisplayed()
            .assertIsFocused()
        compose.onNodeWithText("OpenIPTV server URL").assertIsDisplayed()
    }

    @Test
    fun tvJellyfinTokenFlowAdvancesToUserIdAndFocusesSave() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.JELLYFIN))
            .performScrollTo()
            .performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Jellyfin server URL")).assertIsFocused().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://jellyfin.example")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("Username")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputCancel).performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Advanced options").performScrollTo().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.field("API token (optional)"))
            .performScrollTo()
            .performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("API token (optional)")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("jellyfin-token")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle).assertTextEquals("User ID (optional)")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("jellyfin-user-id")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused().assertIsEnabled()
    }

    @Test
    fun tvMultilineTextDialogKeepsActionsAndInputInsideSurface() {
        showTvProviderForm(widthDp = 520, heightDp = 560)
        openTvManualSetup()

        compose.onNodeWithText("Advanced options").performScrollTo().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Custom request headers"))
            .performScrollTo()
            .performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDialog).assertIsDisplayed()
        val dialogBounds = compose.onNodeWithTag(ProviderEditorTestTags.TextInputDialog)
            .fetchSemanticsNode()
            .boundsInRoot
        val titleBounds = compose.onNodeWithTag(ProviderEditorTestTags.TextInputTitle)
            .fetchSemanticsNode()
            .boundsInRoot
        val doneBounds = compose.onNodeWithTag(ProviderEditorTestTags.TextInputDone)
            .fetchSemanticsNode()
            .boundsInRoot
        val fieldBounds = compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .fetchSemanticsNode()
            .boundsInRoot

        assertTrue("TV text dialog title should stay inside the surface", titleBounds.top >= dialogBounds.top)
        assertTrue("TV text dialog done action should stay inside the surface", doneBounds.bottom <= dialogBounds.bottom)
        assertTrue("TV text dialog input should stay inside the surface", fieldBounds.bottom <= dialogBounds.bottom)
        assertTrue("TV text dialog actions should stay above multiline input", doneBounds.top < fieldBounds.top)
    }

    @Test
    fun tvRequiredFlowFocusesSaveAfterPasswordCompletesForm() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://provider.example")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("demo-user")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("demo-pass")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvM3uRequiredFlowFocusesSaveAfterPlaylistUrlCompletesForm() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithText("M3U / M3U8").performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.field("M3U URL or local content URI")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://lists.example.test/live/channels.m3u8")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvQuickSetupAutofillsXtreamProviderUrl() {
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvQuickSetupAutofillsJsonEscapedXtreamProviderUrl() {
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement(
                """{"url":"http:\/\/iptv.example.test\/get.php?username=demo\u0026password=secret\u0026type=m3u_plus\u0026output=ts","label":"Demo"}""",
            )
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("http://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvTextDialogPastesClipboardProviderUrl() {
        val providerUrl = "https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass"
        setClipboardText(providerUrl)
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputPaste).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).assertIsFocused()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).assertTextEquals(providerUrl)
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
    }

    @Test
    fun tvQuickSetupPasteActionAutofillsClipboardProviderUrl() {
        val providerUrl = "https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass"
        setClipboardText(providerUrl)
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.QuickSetupPasteAction)
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvQuickSetupPasteActionAutofillsMultiLineChatProviderUrl() {
        val providerBlob = """
            [22:40, 21/06/2026] Demo User: http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts
            [22:40, 21/06/2026] Demo User: secret
            [22:40, 21/06/2026] Demo User: http://iptv.example.test/
        """.trimIndent()
        setClipboardText(providerBlob)
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.QuickSetupPasteAction)
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("http://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvQuickSetupPasteActionSkipsNonProviderUrlsInChatBlob() {
        val providerBlob = """
            [22:39, 21/06/2026] Demo User: https://support.example.test/help
            [22:40, 21/06/2026] Demo User: http://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts
        """.trimIndent()
        setClipboardText(providerBlob)
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.QuickSetupPasteAction)
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("http://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvQuickSetupPasteActionIsHiddenForNonProviderClipboardText() {
        setClipboardText("https://support.example.test/help")
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.ManualSetupAction).assertIsDisplayed()
    }

    @Test
    fun tvInvalidQuickSetupRevealsManualSetup() {
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("not a provider url")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("Provider URL not recognized").assertIsDisplayed()
        compose.onNodeWithText("Xtream Codes").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Server URL").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.ManualSetupAction).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsNotEnabled()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://provider.example")
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputNext).performClick()
        compose.waitForIdle()

        compose.onAllNodesWithText("Provider URL not recognized").assertCountEquals(0)
    }

    @Test
    fun tvProviderEditorBoundsLongConnectionErrors() {
        val longError = "Connection failed: " + List(18) {
            "provider returned a verbose diagnostic URL with token redacted and retry advice"
        }.joinToString(" ")
        showTvProviderForm(
            state = ProviderEditorState(error = longError),
            widthDp = 520,
            heightDp = 560,
        )

        compose.onNodeWithTag(ProviderEditorTestTags.ErrorCard).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsDisplayed()

        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val errorHeight = compose.onNodeWithTag(ProviderEditorTestTags.ErrorCard)
            .fetchSemanticsNode()
            .boundsInRoot
            .height

        assertTrue("Provider editor error should stay bounded to about three text lines", errorHeight <= 132f * density)
    }

    @Test
    fun tvQuickSetupSwitchesToM3uPlaylistUrl() {
        showTvProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://lists.example.test/live/channels.m3u8")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("M3U URL or local content URI").assertIsDisplayed()
        compose.onNodeWithText("https://lists.example.test/live/channels.m3u8").assertIsDisplayed()
        compose.onAllNodesWithText("Server URL").assertCountEquals(0)
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvQuickSetupKeepsXtreamPlaylistUrlAsM3uWhenM3uModeIsSelected() {
        val playlistUrl = "https://iptv.example.test/get.php?username=demo&password=secret&type=m3u_plus&output=ts"
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithText("M3U / M3U8").performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement(playlistUrl)
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("M3U URL or local content URI").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.field("M3U URL or local content URI"))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.Text,
                    listOf(AnnotatedString("M3U URL or local content URI"), AnnotatedString(playlistUrl)),
                ),
            )
        compose.onAllNodesWithText("Server URL").assertCountEquals(0)
        compose.onAllNodesWithText("demo").assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun phoneQuickSetupSwitchesToM3uPlaylistUrl() {
        showPhoneProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
            .performTextReplacement("https://lists.example.test/live/channels.m3u8")
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("M3U URL or local content URI").assertIsDisplayed()
        compose.onNodeWithText("https://lists.example.test/live/channels.m3u8").assertIsDisplayed()
        compose.onAllNodesWithText("Server URL").assertCountEquals(0)
    }

    @Test
    fun phoneQuickSetupWaitsForImeBeforeAutofillingCredentials() {
        val partialUrl = "https://iptv.example.test/player_api.php?username=demo-user&password=s"
        val providerUrl = "$partialUrl" + "ecret"
        showPhoneProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
            .performTextReplacement(partialUrl)
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(partialUrl)))
        compose.onAllNodesWithText("demo-user").assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsNotEnabled()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
            .performTextReplacement(providerUrl)
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsEnabled()
    }

    @Test
    fun phoneStalkerMacFieldFormatsPlainInputBeforeSaving() {
        var savedProfile: ProviderProfile? = null
        showPhoneProviderForm(
            onSaveProvider = { profile, _ -> savedProfile = profile },
        )

        compose.onNodeWithTag(ProviderEditorTestTags.TypeSelector).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.STALKER)).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Portal URL"))
            .performScrollTo()
            .performTextReplacement("http://portal.example/stalker_portal/c/")
        compose.onNodeWithTag(ProviderEditorTestTags.field("MAG MAC address"))
            .performScrollTo()
            .performTextReplacement("001a79")
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("MAG MAC address"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("001A79")))
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsNotEnabled()

        compose.onNodeWithTag(ProviderEditorTestTags.field("MAG MAC address"))
            .performScrollTo()
            .performTextReplacement("001a79abcdef")
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("MAG MAC address"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("00:1A:79:AB:CD:EF")))
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(ProviderType.STALKER, savedProfile?.type)
        assertEquals("http://portal.example/stalker_portal/c/", savedProfile?.serverUrl)
        assertEquals("00:1A:79:AB:CD:EF", savedProfile?.macAddress)
    }

    @Test
    fun phoneJellyfinTokenAuthCanSaveWithoutUsernamePassword() {
        var savedProfile: ProviderProfile? = null
        var savedSecrets: ProviderSecrets? = null
        showPhoneProviderForm(
            onSaveProvider = { profile, secrets ->
                savedProfile = profile
                savedSecrets = secrets
            },
        )

        compose.onNodeWithTag(ProviderEditorTestTags.TypeSelector).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.JELLYFIN)).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Jellyfin server URL"))
            .performScrollTo()
            .performTextReplacement("https://jellyfin.example")
        compose.onNodeWithText("Advanced options").performScrollTo().performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.field("API token (optional)"))
            .performScrollTo()
            .performTextReplacement("jellyfin-token")
        compose.onNodeWithTag(ProviderEditorTestTags.field("User ID (optional)"))
            .performScrollTo()
            .performTextReplacement("jellyfin-user-id")
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(ProviderType.JELLYFIN, savedProfile?.type)
        assertEquals("https://jellyfin.example", savedProfile?.serverUrl)
        assertEquals("", savedSecrets?.username)
        assertEquals("", savedSecrets?.password)
        assertEquals("jellyfin-token", savedSecrets?.accessToken)
        assertEquals("jellyfin-user-id", savedSecrets?.userId)
    }

    @Test
    fun quickSetupM3uClearsPreviousDerivedXtreamXmltvBeforeSaving() {
        var savedProfile: ProviderProfile? = null
        showPhoneProviderForm(
            onSaveProvider = { profile, _ -> savedProfile = profile },
        )

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
            .performTextReplacement("https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass")
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL"))
            .performTextReplacement("https://lists.example.test/live/channels.m3u8")
        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).performImeAction()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performClick()
        compose.waitForIdle()

        assertEquals(ProviderType.M3U, savedProfile?.type)
        assertEquals("https://lists.example.test/live/channels.m3u8", savedProfile?.playlistUrl)
        assertEquals("", savedProfile?.epgUrl)
    }

    @Test
    fun phoneM3uSourceControlsStackOnNarrowScreens() {
        showPhoneProviderForm(widthDp = 280)

        compose.onNodeWithText("Xtream Codes").performClick()
        compose.onNodeWithText("M3U / M3U8").performClick()

        compose.onNodeWithTag(ProviderEditorTestTags.field("M3U URL or local content URI")).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.FilePicker).assertIsDisplayed()
        compose.onNodeWithText("Choose local playlist").assertIsDisplayed()
    }

    @Test
    fun switchingProviderTypeClearsStaleCredentialsFromNewType() {
        showPhoneProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL"))
            .performTextReplacement("https://provider.example")
        compose.onNodeWithTag(ProviderEditorTestTags.field("Username"))
            .performTextReplacement("demo-user")
        compose.onNodeWithTag(ProviderEditorTestTags.field("Password"))
            .performTextReplacement("demo-pass")

        compose.onNodeWithTag(ProviderEditorTestTags.TypeSelector).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.M3U)).performClick()
        compose.onNodeWithText("Advanced options").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("HTTP username (optional)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("HTTP password (optional)").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("demo-user").assertCountEquals(0)
        compose.onAllNodesWithText("Saved").assertCountEquals(0)
        compose.onAllNodesWithText("https://provider.example").assertCountEquals(0)
    }

    @Test
    fun phoneProviderEditorActionsStackOnNarrowScreens() {
        val cancelCount = AtomicInteger()
        showPhoneProviderForm(widthDp = 280, onCancel = { cancelCount.incrementAndGet() })

        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.CancelAction).performScrollTo().assertIsDisplayed().performClick()

        assertEquals(1, cancelCount.get())
    }

    @Test
    fun phoneEditingFailedProviderClearsLastSyncErrorOnSave() {
        var savedProfile: ProviderProfile? = null
        val original = ProviderProfile(
            id = 7L,
            name = "Failed provider",
            type = ProviderType.XTREAM,
            serverUrl = "https://iptv.example.test",
            lastSyncAt = 1_000L,
            lastSyncError = "Old credentials failed",
        )
        showPhoneProviderForm(
            state = ProviderEditorState(
                profile = original,
                secrets = ProviderSecrets(username = "demo-user", password = "demo-pass"),
            ),
            onSaveProvider = { profile, _ -> savedProfile = profile },
        )

        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(null, savedProfile?.lastSyncError)
        assertEquals(1_000L, savedProfile?.lastSyncAt)
    }

    @Test
    fun phoneDisabledProviderUsesSaveOnlyCopy() {
        showPhoneProviderForm(
            state = ProviderEditorState(
                profile = ProviderProfile(
                    id = 7L,
                    name = "Disabled provider",
                    type = ProviderType.XTREAM,
                    serverUrl = "https://iptv.example.test",
                    enabled = false,
                ),
                secrets = ProviderSecrets(username = "demo-user", password = "demo-pass"),
            ),
        )

        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save provider").assertIsDisplayed()
        compose.onAllNodesWithText("Save and synchronize").assertCountEquals(0)
    }

    @Test
    fun phoneQuickSetupPasteActionAutofillsClipboardProviderUrl() {
        val providerUrl = "https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass"
        setClipboardText(providerUrl)
        showPhoneProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.QuickSetupPasteAction)
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.waitForIdle()

        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertCountEquals(0)
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsEnabled()
    }

    @Test
    fun phoneQuickSetupPasteActionTextFitsNarrowScreens() {
        val providerUrl = "https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass"
        setClipboardText(providerUrl)
        showPhoneProviderForm(widthDp = 280)

        val buttonBounds = compose.onNodeWithTag(ProviderEditorTestTags.QuickSetupPasteAction)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val textBounds = compose.onNodeWithText("Paste URL")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        assertTrue("Paste text should start inside the narrow phone button", textBounds.left >= buttonBounds.left)
        assertTrue("Paste text should end inside the narrow phone button", textBounds.right <= buttonBounds.right)
    }

    @Test
    fun phoneQuickSetupPasteActionIsHiddenForNonProviderClipboardText() {
        setClipboardText("https://support.example.test/help")
        showPhoneProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Auto-fill URL")).assertIsDisplayed()
        compose.onAllNodesWithTag(ProviderEditorTestTags.QuickSetupPasteAction).assertCountEquals(0)
    }

    @Test
    fun phoneXtreamFormHidesAdvancedFieldsByDefault() {
        showPhoneProviderForm()

        compose.onNodeWithText("Xtream Codes").assertIsDisplayed()
        compose.onNodeWithText("Server URL").assertIsDisplayed()
        compose.onNodeWithText("Username").assertIsDisplayed()
        compose.onNodeWithText("Password").assertIsDisplayed()
        compose.onNodeWithText("Advanced options").assertIsDisplayed()
        compose.onAllNodesWithText("Profile name (optional)").assertCountEquals(0)
        compose.onAllNodesWithText("Custom XMLTV URL (optional)").assertCountEquals(0)
        compose.onAllNodesWithText("User-Agent").assertCountEquals(0)

        compose.onNodeWithText("Advanced options").performClick()

        compose.onAllNodesWithText("Profile name (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("Custom XMLTV URL (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("User-Agent").assertCountEquals(1)
    }

    @Test
    fun phoneSimpleProviderFormPlacesSaveBeforeAdvancedOptions() {
        showPhoneProviderForm()

        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsDisplayed()
        compose.onNodeWithText("Advanced options").assertIsDisplayed()

        val saveTop = compose.onNodeWithTag(ProviderEditorTestTags.SaveAction)
            .fetchSemanticsNode()
            .boundsInRoot
            .top
        val advancedTop = compose.onNodeWithText("Advanced options")
            .fetchSemanticsNode()
            .boundsInRoot
            .top

        assertTrue("Save should appear before Advanced options on the collapsed phone form", saveTop < advancedTop)
    }

    @Test
    fun phoneRequiredFieldsAdvanceFocusWithImeNext() {
        showPhoneProviderForm()

        val serverField = ProviderEditorTestTags.field("Server URL")
        val usernameField = ProviderEditorTestTags.field("Username")
        val passwordField = ProviderEditorTestTags.field("Password")

        compose.onNodeWithTag(serverField)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Next))
            .performClick()
        compose.onNodeWithTag(serverField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithTag(usernameField)
            .assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Next))
            .performImeAction()
        compose.waitForIdle()

        compose.onNodeWithTag(passwordField)
            .assertIsFocused()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ImeAction, ImeAction.Done))
    }

    @Test
    fun phoneXtreamServerUrlWaitsForImeBeforeAutofillingCredentials() {
        val providerUrl = "https://iptv.example.test/player_api.php?username=demo-user&password=demo-pass"
        val serverField = ProviderEditorTestTags.field("Server URL")
        showPhoneProviderForm()

        compose.onNodeWithTag(serverField).performTextReplacement(providerUrl)
        compose.waitForIdle()

        compose.onNodeWithTag(serverField)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(providerUrl)))
        compose.onAllNodesWithText("demo-user").assertCountEquals(0)
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsNotEnabled()

        compose.onNodeWithTag(serverField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).performScrollTo().assertIsEnabled()
    }

    @Test
    fun phoneProviderDraftSurvivesSameProviderSyncRefresh() {
        val initialProfile = ProviderProfile(
            id = 7L,
            name = "Demo",
            type = ProviderType.XTREAM,
            serverUrl = "https://initial.example",
            lastSyncAt = 1_000L,
        )
        val providerState = mutableStateOf(ProviderEditorState(profile = initialProfile))
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    ProviderEditorForm(
                        state = providerState.value,
                        onSaveProvider = { _, _ -> },
                        onCancel = {},
                    )
                }
            }
        }

        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL"))
            .performTextReplacement("https://typed.example")
        compose.runOnIdle {
            providerState.value = providerState.value.copy(
                profile = initialProfile.copy(
                    serverUrl = "https://refreshed.example",
                    lastSyncAt = 2_000L,
                ),
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("https://typed.example").assertIsDisplayed()
        compose.onAllNodesWithText("https://refreshed.example").assertCountEquals(0)
    }

    @Test
    fun tvXtreamServerFieldAutofillsFromFullProviderUrl() {
        val serverField = ProviderEditorTestTags.field("Server URL")
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(serverField).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://iptv.example.test/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDone).performClick()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
    }

    @Test
    fun tvXtreamServerImeClosesWhenFullProviderUrlCompletesCredentials() {
        val serverField = ProviderEditorTestTags.field("Server URL")
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(serverField).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://iptv.example.test/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("https://iptv.example.test").assertIsDisplayed()
        compose.onNodeWithText("demo-user").assertIsDisplayed()
        compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.SaveAction).assertIsFocused()
    }

    @Test
    fun tvM3uFieldKeepsXtreamGetPhpUrlAndDerivesXmltv() {
        val playlistField = ProviderEditorTestTags.field("M3U URL or local content URI")
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithText("M3U / M3U8").performClick()
        compose.onNodeWithTag(playlistField).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .performClick()
            .performTextReplacement("https://iptv.example.test/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performImeAction()
        compose.waitForIdle()

        compose.onNodeWithText("https://iptv.example.test/get.php?username=demo-user&password=demo-pass&type=m3u_plus&output=ts").assertIsDisplayed()
        compose.onNodeWithText("Advanced options").performClick()
        compose.onNodeWithText("https://iptv.example.test/xmltv.php?username=demo-user&password=demo-pass").assertIsDisplayed()
        compose.onAllNodesWithText("HTTP username (optional)").assertCountEquals(1)
        compose.onAllNodesWithText("Saved").assertCountEquals(0)
    }

    @Test
    fun tvTextDialogCancelKeepsFieldValueUnchanged() {
        showTvProviderForm()
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Username")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).performTextReplacement("discarded-user")
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputCancel).performClick()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onAllNodesWithText("discarded-user").assertCountEquals(0)
        compose.onAllNodesWithText("Not set").assertCountEquals(2)
    }

    @Test
    fun tvTextDialogClearRemovesExistingValueWithoutClosingDialog() {
        showTvProviderForm(
            state = ProviderEditorState(
                profile = ProviderProfile(
                    id = 7L,
                    name = "Demo",
                    type = ProviderType.XTREAM,
                    serverUrl = "https://existing.example",
                ),
            ),
        )

        compose.onNodeWithText("https://existing.example").assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.field("Server URL")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputClear).assertIsDisplayed().performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDialog).assertIsDisplayed()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField).assertIsFocused()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputField)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDone).performClick()
        compose.waitForIdle()

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onAllNodesWithText("https://existing.example").assertCountEquals(0)
        compose.onNodeWithText("https://provider.example:443 or full get.php URL").assertIsDisplayed()
    }

    @Test
    fun tvTextDialogConsumesDeviceMenuKeyBeforeParentNavigation() {
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()
        showTvProviderForm(bubbledKeyCount)
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.field("Username")).performClick()
        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDialog).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_MENU, compose)

        compose.onNodeWithTag(ProviderEditorTestTags.TextInputDialog).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvProviderEditorContainsShortcutKeysOutsideTextDialog() {
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()
        showTvProviderForm(bubbledKeyCount)
        openTvManualSetup()

        compose.onNodeWithTag(ProviderEditorTestTags.typeOption(ProviderType.XTREAM)).performClick()
        compose.waitForIdle()

        listOf(
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
            NativeKeyEvent.KEYCODE_CHANNEL_DOWN,
            NativeKeyEvent.KEYCODE_MEDIA_NEXT,
            NativeKeyEvent.KEYCODE_MEDIA_STOP,
        ).forEach { keyCode ->
            remote.pressKey(keyCode, compose)
        }

        compose.onAllNodesWithTag(ProviderEditorTestTags.TextInputDialog).assertCountEquals(0)
        compose.onNodeWithText("Xtream Codes").assertIsDisplayed()
        compose.onNodeWithText("Server URL").assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
    }

    private fun showTvProviderForm(
        bubbledKeyCount: AtomicInteger? = null,
        state: ProviderEditorState = ProviderEditorState(),
        widthDp: Int? = null,
        heightDp: Int? = null,
        onCancel: () -> Unit = {},
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(
                        Modifier
                            .then(if (widthDp == null) Modifier else Modifier.width(widthDp.dp))
                            .then(if (heightDp == null) Modifier else Modifier.height(heightDp.dp))
                            .testTag(ProviderEditorRootTag)
                            .then(
                                if (bubbledKeyCount == null) {
                                    Modifier
                                } else {
                                    Modifier.onKeyEvent {
                                        if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                                            bubbledKeyCount.incrementAndGet()
                                        }
                                        false
                                    }
                                },
                            ),
                    ) {
                        KeepScreenOnForTest()
                        ProviderEditorForm(
                            state = state,
                            onSaveProvider = { _, _ -> },
                            onCancel = onCancel,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag(ProviderEditorRootTag).assertCountEquals(1)
    }

    private fun openTvManualSetup() {
        compose.onNodeWithTag(ProviderEditorTestTags.ManualSetupAction).assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    private fun nativeKey(keyCode: Int, action: Int = NativeKeyEvent.ACTION_DOWN): KeyEvent =
        KeyEvent(NativeKeyEvent(action, keyCode))

    private fun showPhoneProviderForm(
        widthDp: Int? = null,
        state: ProviderEditorState = ProviderEditorState(),
        onCancel: () -> Unit = {},
        onSaveProvider: (ProviderProfile, ProviderSecrets) -> Unit = { _, _ -> },
    ) {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Box(
                        Modifier
                            .then(if (widthDp == null) Modifier else Modifier.width(widthDp.dp))
                            .testTag(ProviderEditorRootTag),
                    ) {
                        KeepScreenOnForTest()
                        ProviderEditorForm(
                            state = state,
                            onSaveProvider = onSaveProvider,
                            onCancel = onCancel,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag(ProviderEditorRootTag).assertCountEquals(1)
    }

    private fun setClipboardText(value: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OpenIPTV test", value))
    }

    private fun clearClipboard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OpenIPTV test", ""))
    }

    private companion object {
        const val ProviderEditorRootTag = "provider-editor-test-root"
    }
}
