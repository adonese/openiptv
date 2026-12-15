package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuideJourneyFocusUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun backRestoresTheScrolledGuideChannel() {
        assertGuideReturn(programIndex = null)
    }

    @Test
    fun backRestoresALaterProgrammeInAScrolledGuideChannel() {
        assertGuideReturn(programIndex = 6)
    }

    @Test
    fun programmeFocusWaitsForItsScheduleToReloadAfterBack() {
        assertGuideReturn(programIndex = 6, reloadScheduleOnReturn = true)
    }

    @Test
    fun explicitNavigationEntryComposesTheFirstChannelAfterAScrolledReturn() {
        assertGuideReturn(programIndex = null, requestEntryAfterReturn = true)
    }

    @Test
    fun focusedProgrammeSurvivesItsScheduleBeingClearedAndReloaded() {
        assertGuideReturn(programIndex = 6, reloadScheduleWhileVisible = true)
    }

    private fun assertGuideReturn(
        programIndex: Int?,
        reloadScheduleOnReturn: Boolean = false,
        requestEntryAfterReturn: Boolean = false,
        reloadScheduleWhileVisible: Boolean = false,
    ) {
        val channels = (0 until 24).map { index ->
            MediaEntry(
                id = "guide-test-channel-$index", providerId = 1, remoteId = "guide-$index",
                type = ContentType.LIVE, name = "Guide Channel $index",
            )
        }
        val now = System.currentTimeMillis()
        val programmes = channels.associate { channel ->
            channel.id to (0 until 8).map { index ->
                Program(
                    id = "${channel.id}-programme-$index", providerId = 1, channelId = channel.id,
                    title = "Programme $index", startAt = now + index * 3_600_000L,
                    endAt = now + (index + 1) * 3_600_000L,
                )
            }
        }
        val guide = GuideState(
            channels = channels, programs = programmes, loadedProgramChannelIds = programmes.keys,
        )
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        val store = ViewModelStore().apply { put("guide-journey", viewModel) }
        val journeys = BrowseJourneyState()
        var renderedGuide by mutableStateOf(guide)
        var contentSignal by mutableIntStateOf(0)
        compose.setContent {
            DisposableEffect(viewModel) { onDispose { store.clear() } }
            OpenIptvTheme(dynamic = false) {
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
                val stateHolder = rememberSaveableStateHolder()
                var showingPlayer by remember { mutableStateOf(false) }
                val guideKey = AppRoute.Guide.savedJourneyKey()
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalBrowseJourneyState provides journeys,
                    LocalContentFocusSignal provides contentSignal,
                ) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(960.dp).height(540.dp)) {
                        if (showingPlayer) {
                            val playerFocus = remember { FocusRequester() }
                            LaunchedEffect(Unit) { playerFocus.requestFocus() }
                            BackHandler {
                                if (reloadScheduleOnReturn) {
                                    val channelId = channels[TARGET_CHANNEL_INDEX].id
                                    renderedGuide = guide.copy(
                                        programs = guide.programs - channelId,
                                        loadedProgramChannelIds = guide.loadedProgramChannelIds - channelId,
                                    )
                                }
                                guideKey?.let(journeys::requestFocusRestore)
                                showingPlayer = false
                            }
                            Box(Modifier.fillMaxSize().testTag(PLAYER_TAG).focusRequester(playerFocus).focusable()) {
                                Text("Playback fixture")
                            }
                        } else {
                            val content: @androidx.compose.runtime.Composable () -> Unit = {
                                // Replace the screen at Select, without requiring a real stream.
                                // Focus and saved-state ownership follow the production shell.
                                Box(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
                                    if (event.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_CENTER &&
                                        event.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP
                                    ) {
                                        showingPlayer = true
                                        true
                                    } else false
                                }) {
                                    CompositionLocalProvider(LocalBrowseJourneyRouteKey provides guideKey) {
                                        GuideScreen(renderedGuide, viewModel)
                                    }
                                }
                            }
                            if (guideKey == null) content()
                            else stateHolder.SaveableStateProvider(guideKey, content)
                        }
                    }
                }
            }
        }

        val channel = channels[TARGET_CHANNEL_INDEX]
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(GuideScreenTestTags.channelAction(channels.first().id))))
            .performScrollToIndex(TARGET_CHANNEL_INDEX)
        val channelTag = GuideScreenTestTags.channelAction(channel.id)
        compose.onNodeWithTag(channelTag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(channelTag)
        var targetTag = channelTag
        if (programIndex != null) {
            for (index in 0..programIndex) {
                compose.onNodeWithTag(targetTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_RIGHT, compose)
                targetTag = GuideScreenTestTags.programCard(programmes.getValue(channel.id)[index].id)
                compose.waitUntilFocused(targetTag)
            }
        }
        val initialBounds = compose.onNodeWithTag(targetTag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        if (reloadScheduleWhileVisible) {
            compose.runOnIdle {
                renderedGuide = guide.copy(
                    programs = guide.programs - channel.id,
                    loadedProgramChannelIds = guide.loadedProgramChannelIds - channel.id,
                )
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertNotNull("A focused programme must survive a temporary schedule clear", journeys.pendingFocusRestore("guide"))
                renderedGuide = guide
            }
            compose.waitUntilFocused(targetTag)
        }
        compose.onNodeWithTag(targetTag).pressRemoteKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(PLAYER_TAG).assertIsDisplayed()

        compose.dispatchAndroidBack()

        if (reloadScheduleOnReturn) {
            compose.onNodeWithTag(channelTag).assertIsDisplayed()
            compose.runOnIdle {
                assertNotNull("Back must retain the programme target while its schedule reloads", journeys.pendingFocusRestore("guide"))
                renderedGuide = guide
            }
        }

        compose.waitUntilFocused(targetTag)
        val restoredBounds = compose.onNodeWithTag(targetTag).assertIsDisplayed().assertIsFocused()
            .fetchSemanticsNode().boundsInRoot
        assertEquals("Back must preserve the selected channel's vertical position", initialBounds.top, restoredBounds.top, 2f)
        assertEquals("Back must preserve the selected programme's horizontal position", initialBounds.left, restoredBounds.left, 2f)
        if (requestEntryAfterReturn) {
            compose.runOnIdle { contentSignal++ }
            val firstChannelTag = GuideScreenTestTags.channelAction(channels.first().id)
            compose.waitUntilFocused(firstChannelTag)
            compose.onNodeWithTag(firstChannelTag).assertIsDisplayed().assertIsFocused()
        }
    }

    private companion object {
        const val TARGET_CHANNEL_INDEX = 11
        const val PLAYER_TAG = "guide-playback-fixture"
    }
}
