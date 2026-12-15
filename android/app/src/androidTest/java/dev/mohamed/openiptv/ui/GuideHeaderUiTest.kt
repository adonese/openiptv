package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuideHeaderUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun televisionTimeBarKeepsEveryControlOverTheChannelsAndOperable() {
        val actions = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val today = scheduleDayStart(now)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Box(Modifier.width(960.dp)) {
                        GuideTimeBar(
                            originAt = now - now % 1_800_000L,
                            spanMs = 2 * 3_600_000L,
                            now = now,
                            shownDay = today,
                            days = { listOf(today - DAY_MS, today) },
                            onEarlier = { actions += "earlier" },
                            onNow = { actions += "now" },
                            onLater = { actions += "later" },
                            onDay = { day -> actions += if (day == today - DAY_MS) "yesterday" else "day" },
                            onDown = { false },
                            entryRequester = remember { FocusRequester() },
                        )
                    }
                }
            }
        }

        val header = compose.onNodeWithTag(GuideScreenTestTags.Header).fetchSemanticsNode().boundsInRoot
        val ruler = compose.onNodeWithTag(GuideScreenTestTags.TimeRuler).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        listOf(GuideScreenTestTags.DayPicker, GuideScreenTestTags.Earlier, GuideScreenTestTags.Now, GuideScreenTestTags.Later).forEach { tag ->
            val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$tag must keep its full target", bounds.width > 0f && bounds.height > 0f)
            assertTrue("$tag must stay inside the time bar", bounds.top >= header.top && bounds.bottom <= header.bottom)
            assertTrue("$tag must sit over the channel column, before the half hours", bounds.right <= ruler.left)
        }
        listOf(GuideScreenTestTags.Earlier, GuideScreenTestTags.Now, GuideScreenTestTags.Later).forEach { tag ->
            compose.onNodeWithTag(tag).performClick()
        }
        compose.onNodeWithTag(GuideScreenTestTags.DayPicker).performClick()
        compose.onNodeWithTag(GuideScreenTestTags.day(today - DAY_MS)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("earlier", "now", "later", "yesterday"), actions) }
    }

    @Test
    fun phoneGuidePlacesControlsBelowTitleWithoutClipping() {
        assertPhoneTimeControls()
        val title = compose.onNodeWithTag(SectionTitleTestTags.Container).fetchSemanticsNode().boundsInRoot
        val now = compose.onNodeWithTag(GuideScreenTestTags.Now).fetchSemanticsNode().boundsInRoot
        assertTrue("Phone controls should sit below the title", now.top >= title.bottom)
    }

    private fun assertPhoneTimeControls() {
        val actions = mutableListOf<String>()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Box(Modifier.width(320.dp)) {
                        GuideHeader(
                            viewAt = 0,
                            onEarlier = { actions += "earlier" },
                            onNow = { actions += "now" },
                            onLater = { actions += "later" },
                        )
                    }
                }
            }
        }

        val header = compose.onNodeWithTag(GuideScreenTestTags.Header).fetchSemanticsNode().boundsInRoot
        listOf(GuideScreenTestTags.Earlier, GuideScreenTestTags.Now, GuideScreenTestTags.Later).forEach { tag ->
            val control = compose.onNodeWithTag(tag).assertIsDisplayed()
            val bounds = control.fetchSemanticsNode().boundsInRoot
            assertTrue("$tag must keep its full touch target", bounds.width > 0f && bounds.height > 0f)
            assertTrue("$tag must stay inside the guide header", bounds.left >= header.left && bounds.right <= header.right)
            control.performClick()
        }
        compose.runOnIdle { assertEquals(listOf("earlier", "now", "later"), actions) }
    }
}
