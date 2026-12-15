package dev.mohamed.openiptv.ui

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.ContentRating
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Screens of the film-end question for review; it captures only with `-e uxCapture true`. */
@RunWith(AndroidJUnit4::class)
class ThumbsRatingCaptureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun filmEndQuestionFromNotNowToASavedThumb() {
        val state = mutableStateOf(PlayerRatingState())
        compose.setContent {
            CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                OpenIptvTheme(dynamic = false) {
                    val primary = remember { FocusRequester() }
                    val choices = remember { List(PLAYER_RATING_FOCUS_TARGETS) { FocusRequester() } }
                    LaunchedEffect(Unit) { withFrameNanos { }; choices[PLAYER_RATING_DISMISS_INDEX].requestFocus() }
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(listOf(Color(0xFF1F3C47), Color(0xFF0B161B), Color(0xF0050810))),
                        ),
                        contentAlignment = Alignment.BottomStart,
                    ) {
                        Column(Modifier.padding(start = 48.dp, bottom = 36.dp)) {
                            PlayerRatingRow(state.value, true, choices, primary, {}, {}, { rating ->
                                state.value = state.value.copy(rating = rating)
                            }, {})
                        }
                    }
                }
            }
        }
        compose.waitUntilFocused("player-rating-dismiss")
        capture("film-end-not-now")
        compose.onNodeWithTag("player-rating-dismiss").pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag("player-rating-LOVED_IT").assertIsFocused()
        capture("film-end-love-focused")
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("player-rating-LOVED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.mainClock.advanceTimeBy(400L)
        capture("film-end-love-saved")
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("player-rating-LOVED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag("player-rating-LIKED_IT").pressRemoteKey(KeyEvent.KEYCODE_DPAD_LEFT, compose)
        compose.onNodeWithTag("player-rating-NOT_MY_THING").assertIsFocused()
        capture("film-end-rated-not-for-me-focused")
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("uxCapture") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(instrumentation.targetContext.filesDir, "thumbs-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }
}
