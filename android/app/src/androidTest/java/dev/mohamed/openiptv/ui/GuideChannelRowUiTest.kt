package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuideChannelRowUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val channel = MediaEntry(
        id = "channel-1",
        providerId = 1,
        remoteId = "channel-1",
        type = ContentType.LIVE,
        name = "A channel with a long readable name",
    )
    private val program = Program(
        id = "program-1",
        providerId = 1,
        channelId = channel.id,
        title = "A programme with a long readable title",
        startAt = 0,
        endAt = 60_000,
    )

    @Test
    fun phoneGuideGivesProgrammesTheFullRowWidthAtLargeText() {
        render(AppDeviceClass.Phone, width = 320, fontScale = 2f)

        val row = compose.onNodeWithTag(GuideScreenTestTags.channelRow(channel.id)).fetchSemanticsNode().boundsInRoot
        val channelAction = compose.onNodeWithTag(GuideScreenTestTags.channelAction(channel.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val strip = compose.onNodeWithTag(GuideScreenTestTags.programStrip(channel.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithTag(GuideScreenTestTags.programCard(program.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        assertTrue("Programme strip should sit below the channel", channelAction.bottom <= strip.top)
        assertTrue("Programme strip should use the channel row's full width", strip.width >= row.width - 1f)
        assertTrue("The first programme must fit inside the strip", card.left >= strip.left && card.right <= strip.right)
        assertTrue("Large text needs a taller card", card.height > channelAction.height)
    }

    @Test
    fun wideGuideKeepsTheChannelBesideProgrammes() {
        render(AppDeviceClass.Wide, width = 700, fontScale = 1f)

        val channelAction = compose.onNodeWithTag(GuideScreenTestTags.channelAction(channel.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val strip = compose.onNodeWithTag(GuideScreenTestTags.programStrip(channel.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Wide guide should retain a side-by-side row", channelAction.right <= strip.left)
    }

    @Test
    fun televisionGuideKeepsProgrammeTimeBelowTwoTitleLinesAtDoubleTextScale() {
        render(AppDeviceClass.Television, width = 960, fontScale = 2f)

        val card = compose.onNodeWithTag(GuideScreenTestTags.programCard(program.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithText(program.title, useUnmergedTree = true)
            .assertIsDisplayed()
        val time = compose.onNodeWithText("${formatTime(program.startAt)}–${formatTime(program.endAt)}", useUnmergedTree = true)
            .assertIsDisplayed()
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        val timeBounds = time.fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val titleHeight = layout.getLineBottom(layout.lineCount - 1) - layout.getLineTop(0)

        assertEquals("Programme title must retain its two visible lines", 2, layout.lineCount)
        assertTrue("The two visible title lines must not be vertically clipped", titleBounds.height + 1f >= titleHeight)
        assertTrue("Programme time must follow the title without overlap", timeBounds.top >= titleBounds.bottom)
        assertTrue("Programme time must remain inside its card", timeBounds.bottom <= card.bottom)
        captureUiUxScreen("guide-large-text")
    }

    @Test
    fun televisionGuideKeepsChannelNameInsideItsCardAtDoubleTextScale() {
        render(AppDeviceClass.Television, width = 960, fontScale = 2f)

        val card = compose.onNodeWithTag(GuideScreenTestTags.channelAction(channel.id))
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val name = compose.onNodeWithText(channel.name, useUnmergedTree = true).assertIsDisplayed()
        val bounds = name.fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        name.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val nameHeight = layout.getLineBottom(layout.lineCount - 1) - layout.getLineTop(0)

        assertEquals("Channel name must retain its two visible lines", 2, layout.lineCount)
        assertTrue("The channel's two visible name lines must not be clipped", bounds.height + 1f >= nameHeight)
        assertTrue("The channel name must remain inside its card", bounds.top >= card.top && bounds.bottom <= card.bottom)
    }

    @Test
    fun failedSchedulesKeepChannelsVisibleWithOneRetry() {
        val second = channel.copy(id = "channel-2", remoteId = "channel-2", name = "Second channel")
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp)) {
                        GuideScreen(
                            state = GuideState(
                                channels = listOf(channel, second),
                                programLoadErrors = mapOf(channel.id to "Provider did not respond in time", second.id to "Provider did not respond in time"),
                            ),
                            viewModel = viewModel,
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(GuideScreenTestTags.channelAction(channel.id)).assertIsDisplayed()
        compose.onNodeWithTag(GuideScreenTestTags.channelAction(second.id)).assertIsDisplayed()
        compose.onAllNodesWithTag(RefreshStatusTestTags.Retry).assertCountEquals(1)
        compose.onAllNodesWithTag(GuideScreenTestTags.programRetry(channel.id)).assertCountEquals(0)
        compose.onAllNodesWithTag(GuideScreenTestTags.programRetry(second.id)).assertCountEquals(0)
    }

    private fun render(deviceClass: AppDeviceClass, width: Int, fontScale: Float) {
        val viewModel = AppViewModel(ApplicationProvider.getApplicationContext<OpenIptvApplication>())
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalAppDeviceClass provides deviceClass,
                    LocalDensity provides Density(density.density, fontScale),
                ) {
                    Box(Modifier.width(width.dp)) {
                        GuideChannelRow(
                            channel = channel,
                            programs = listOf(program),
                            programsLoaded = true,
                            programLoadError = null,
                            viewModel = viewModel,
                            now = 30_000,
                            onRetryPrograms = {},
                        )
                    }
                }
            }
        }
    }
}
