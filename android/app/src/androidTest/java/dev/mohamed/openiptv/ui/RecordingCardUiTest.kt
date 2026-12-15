package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingStatus
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingCardUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun phoneRecordingCardRequiresConfirmationBeforeCancel() {
        val cancelClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(280.dp)) {
                        RecordingCard(
                            recording = recording(
                                status = RecordingStatus.SCHEDULED,
                                title = "Very long scheduled programme title that should not hide actions",
                            ),
                            onPlay = {},
                            onCancel = { cancelClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.Title).assertIsDisplayed()
        compose.onNodeWithTag(RecordingCardTestTags.Status).assertIsDisplayed()
        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDismiss).performClick()
        compose.onAllNodesWithTag(RecordingCardTestTags.CancelDialog).assertCountEquals(0)
        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).performClick()
        compose.onNodeWithTag(RecordingCardTestTags.CancelConfirm).performClick()

        assertEquals(1, cancelClicks.get())
    }

    @Test
    fun tvRecordingCancelDialogConsumesModalEscapingKeys() {
        val bubbledKeyCount = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.RECORDING),
                            onPlay = {},
                            onCancel = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).performClick()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDismiss).assertIsFocused()
        tvModalEscapingKeyCodes.forEach { keyCode ->
            compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).performKeyPress(nativeKeyEvent(keyCode))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvRecordingCancelDialogContainsDeviceRemoteActions() {
        val cancelClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.RECORDING),
                            onPlay = {},
                            onCancel = { cancelClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).performClick()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDismiss).assertIsFocused()
        tvModalDeviceRemoteKeyCodes.forEach { keyCode -> remote.pressKey(keyCode, compose) }

        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        assertEquals(0, cancelClicks.get())
        assertEquals(0, bubbledKeyCount.get())

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        compose.onAllNodesWithTag(RecordingCardTestTags.CancelDialog).assertCountEquals(0)
        assertEquals(0, cancelClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvRecordingCancelDialogContainsDeviceRemoteDpadKeys() {
        val cancelClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.RECORDING),
                            onPlay = {},
                            onCancel = { cancelClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).performClick()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        tvModalDirectionalDeviceRemoteKeyCodes.forEach { keyCode -> remote.pressKey(keyCode, compose) }

        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        assertEquals(0, cancelClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvRecordingCancelDialogDeviceBackDismissesWithoutCancelling() {
        val cancelClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.RECORDING),
                            onPlay = {},
                            onCancel = { cancelClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).performClick()
        compose.onNodeWithTag(RecordingCardTestTags.CancelDialog).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onAllNodesWithTag(RecordingCardTestTags.CancelDialog).assertCountEquals(0)
        assertEquals(0, cancelClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun completedRecordingPlayActionInvokesCallback() {
        val playClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(900.dp)) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.COMPLETED, bytesWritten = 125_000_000L),
                            onPlay = { playClicks.incrementAndGet() },
                            onCancel = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.PlayAction).assertIsDisplayed().performClick()

        assertEquals(1, playClicks.get())
    }

    @Test
    fun firstScheduledTvRecordingTargetsItsCancelActionForContentFocus() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uiModeType = context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK
        assumeTrue(
            uiModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK),
        )
        val focusSignal = mutableIntStateOf(0)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalContentFocusSignal provides focusSignal.intValue,
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(900.dp)) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.SCHEDULED),
                            onPlay = {},
                            onCancel = {},
                            initialFocusTarget = true,
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnUiThread { focusSignal.intValue++ }
        compose.waitForIdle()

        compose.onNodeWithTag(RecordingCardTestTags.CancelAction).assertIsFocused()
    }

    @Test
    fun partialRecordingRemainsPlayableAndCannotBeCancelled() {
        val playClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(900.dp)) {
                        RecordingCard(
                            recording = recording(status = RecordingStatus.PARTIAL, bytesWritten = 25_000_000L),
                            onPlay = { playClicks.incrementAndGet() },
                            onCancel = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(RecordingCardTestTags.PlayAction).assertIsDisplayed().performClick()
        compose.onAllNodesWithTag(RecordingCardTestTags.CancelAction).assertCountEquals(0)

        assertEquals(1, playClicks.get())
    }

    @Test
    fun recordingCardRedactsCredentialsInStoredErrors() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(360.dp)) {
                        RecordingCard(
                            recording = recording(
                                status = RecordingStatus.FAILED,
                                error = "Byte-range response for http://provider.example.test/live/demo/pass/42.ts?token=secret was 64 bytes, expected 128",
                            ),
                            onPlay = {},
                            onCancel = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText(
            "Byte-range response for http://provider.example.test/live/<redacted>/<redacted>/42.ts?token=<redacted> was 64 bytes, expected 128",
        ).assertIsDisplayed()
    }

    private fun recording(
        status: RecordingStatus,
        title: String = "Demo recording",
        bytesWritten: Long = 0,
        error: String = "A long diagnostic message should stay bounded inside the card",
    ) = Recording(
        id = 12L,
        mediaId = "1:live:recording",
        title = title,
        sourceUri = "https://provider.example.test/live.ts",
        destinationUri = "content://recordings/demo.ts",
        status = status,
        startAt = 1_800_000_000_000L,
        endAt = 1_800_003_600_000L,
        bytesWritten = bytesWritten,
        error = error,
    )
}
