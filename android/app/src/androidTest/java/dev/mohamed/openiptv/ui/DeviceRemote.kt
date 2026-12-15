package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.input.key.key
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertTrue

internal class DeviceRemote private constructor(private val device: UiDevice) {
    fun useLandscape(compose: ComposeTestRule) {
        device.setOrientationLeft()
        device.waitForIdle()
        compose.waitForIdle()
    }

    fun restoreNaturalOrientation(compose: ComposeTestRule) {
        device.setOrientationNatural()
        device.waitForIdle()
        compose.waitForIdle()
    }

    fun pressKey(keyCode: Int, compose: ComposeTestRule) {
        assertTrue("Device did not accept key code $keyCode", device.pressKeyCode(keyCode))
        device.waitForIdle()
        compose.waitForIdle()
    }

    companion object {
        fun create(): DeviceRemote =
            DeviceRemote(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()))
    }
}

/**
 * Sends a complete remote key press through Compose's input dispatcher.
 *
 * Gradle Managed Devices run instrumentation through UTP, where UiDevice can report a D-pad
 * key as accepted before the app window is ready to receive it. Targeting the known focused node
 * keeps navigation journeys deterministic while still exercising the production native-key path.
 */
internal fun SemanticsNodeInteraction.pressRemoteKey(
    keyCode: Int,
    compose: ComposeTestRule,
) {
    // Keep both events in the same input scope. DOWN may scroll a lazy row out of the
    // semantics tree; fetching that row again for UP incorrectly fails a valid remote press.
    performKeyInput {
        pressKey(nativeKeyEvent(keyCode, NativeKeyEvent.ACTION_DOWN).key)
    }
    compose.waitForIdle()
}

/** Dispatches Android Back through the resumed test Activity's production dispatcher. */
internal fun ComposeTestRule.dispatchAndroidBack() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.runOnMainSync {
        val activity = ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ComponentActivity>()
            .single()
        activity.onBackPressedDispatcher.onBackPressed()
    }
    waitForIdle()
}

internal fun ComposeTestRule.waitUntilFocused(
    testTag: String,
    timeoutMillis: Long = 5_000L,
) = waitUntilFocused(hasTestTag(testTag), timeoutMillis)

internal fun ComposeTestRule.waitUntilFocused(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 5_000L,
) {
    waitUntil(timeoutMillis = timeoutMillis) {
        onAllNodes(matcher).fetchSemanticsNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Focused) == true
        }
    }
}
