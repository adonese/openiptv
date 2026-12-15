package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import java.util.concurrent.atomic.AtomicLong
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuideProgrammeClockUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun idleProgrammeActionsUpdateAcrossStartAndEndWithoutMovingFocus() {
        val clock = AtomicLong(100L)
        val nowMillis = { clock.get() }
        val channel = MediaEntry(
            id = "guide-clock-channel", providerId = 1, remoteId = "guide-clock",
            type = ContentType.LIVE, name = "Guide Clock Channel",
        )
        val program = Program(
            id = "guide-clock-programme", providerId = 1, channelId = channel.id,
            title = "Time boundary programme", startAt = 200L, endAt = 300L,
        )
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val store = ViewModelStore().apply { put("guide-clock", viewModel) }
        compose.setContent {
            DisposableEffect(viewModel) { onDispose { store.clear() } }
            OpenIptvTheme(dynamic = false) {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp)) {
                        GuideChannelRow(
                            channel = channel, programs = listOf(program), programsLoaded = true,
                            programLoadError = null, viewModel = viewModel,
                            now = rememberProgrammeGuideNow(nowMillis, tickMillis = 100L),
                            onRetryPrograms = {},
                        )
                    }
                }
            }
        }
        val channelTag = GuideScreenTestTags.channelAction(channel.id)
        compose.onNodeWithTag(channelTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(channelTag)
        assertProgrammeAction(program.id, "Record")

        clock.set(250L)
        assertProgrammeAction(program.id, "Play live")
        compose.onNodeWithTag(channelTag).assertIsFocused()

        clock.set(400L)
        assertProgrammeAction(program.id, "View channel details")
        compose.onNodeWithTag(channelTag).assertIsFocused()
    }

    private fun assertProgrammeAction(programId: String, expected: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onNodeWithTag(GuideScreenTestTags.programCard(programId)).fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.StateDescription) == expected
        }
    }
}
