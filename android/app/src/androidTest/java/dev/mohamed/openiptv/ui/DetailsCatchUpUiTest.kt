package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A live channel's catch-up section on TV: day chips, the programme on air, and archive hours. */
@RunWith(AndroidJUnit4::class)
class DetailsCatchUpUiTest {
    @get:Rule val compose = createComposeRule()

    private val hour = 3_600_000L

    @Test
    fun remoteReachesTheProgrammeOnAirAndReplaysAnHourOfAnUnlistedDay() {
        val now = System.currentTimeMillis()
        val today = scheduleDayStart(now)
        val yesterday = scheduleDayStart(today - 1)
        val channel = MediaEntry(
            "1:live:archive", 1L, "archive", ContentType.LIVE,
            name = "Archive One", hasCatchup = true, catchupDays = 7,
        )
        // Today is listed hour by hour; the guide does not reach yesterday yet.
        val programs = (0 until 30).map { index ->
            Program(
                id = "1:program:archive:$index",
                providerId = 1L,
                channelId = "archive",
                title = "Hour $index",
                startAt = today + index * hour,
                endAt = today + (index + 1) * hour,
            )
        }
        val onAir = programs.first { it.isNow(now) }
        val firstArchiveHour = channel.detailsSchedule(programs, now).single { it.startAt == yesterday }.rows.first()
        val played = mutableListOf<Program?>()
        show(channel, programs) { played += it }

        compose.onNodeWithText("Catch up").assertExists()
        compose.onNodeWithText("Replay anything from the last 7 days").assertExists()
        compose.waitUntilFocused(DetailsTestTags.PlayAction)
        // Down from the actions lands on today's chip, the day already shown.
        repeat(4) { if (!focused(DetailsTestTags.scheduleDay(today))) press(KeyEvent.KEYCODE_DPAD_DOWN) }
        compose.waitUntilFocused(DetailsTestTags.scheduleDay(today))
        compose.onNodeWithTag(DetailsTestTags.scheduleDay(today)).assertIsSelected()

        // Down again skips the earlier part of the day to the programme on air; OK plays live.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.scheduleProgramme(onAir.id))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals(listOf<Program?>(null), played) }

        // Up through the day returns to today's chip, not the chip nearest the first row.
        repeat(30) { if (!focused(DetailsTestTags.scheduleDay(today))) press(KeyEvent.KEYCODE_DPAD_UP) }
        compose.waitUntilFocused(DetailsTestTags.scheduleDay(today))

        // Left shows yesterday: no listings, so every archived hour is offered.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntilFocused(DetailsTestTags.scheduleDay(yesterday))
        compose.onNodeWithTag(DetailsTestTags.ScheduleHourBlocksNote).assertExists()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntilFocused(DetailsTestTags.scheduleProgramme(firstArchiveHour.id))
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            val replayed = played.last()
            assertEquals(yesterday, replayed?.startAt)
            assertEquals(firstArchiveHour.endAt, replayed?.endAt)
            assertEquals("archive", replayed?.channelId)
            assertNull(replayed?.hasArchive)
        }
    }

    private fun press(keyCode: Int) = compose.onRoot().pressRemoteKey(keyCode, compose)

    private fun focused(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        .any { it.config.getOrNull(SemanticsProperties.Focused) == true }

    private fun show(entry: MediaEntry, programs: List<Program>, onPlayProgram: (Program?) -> Unit) {
        compose.setContent {
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(
                    LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f),
                ) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(960.dp).height(540.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            DetailsContent(
                                entry = entry, programs = programs, series = null,
                                onPlay = {}, onToggleFavorite = {}, onRecordNow = {}, onOpenMultiView = {},
                                onPlayEpisode = {}, onPlayProgram = onPlayProgram, onRecordProgram = {},
                                onOpenDetails = {}, requestInitialActionFocus = true,
                            )
                        }
                    }
                }
            }
        }
    }
}
