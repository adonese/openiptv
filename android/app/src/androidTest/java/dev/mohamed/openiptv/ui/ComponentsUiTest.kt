package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComponentsUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun sectionTitleBoundsLongProviderSubtitles() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(Modifier.width(320.dp)) {
                    SectionTitle(
                        title = "Search",
                        subtitle = "Household Provider Name With Regional Sports Movies Kids News Ultra High Definition Backup Line",
                    )
                }
            }
        }

        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val headerHeight = compose.onNodeWithTag(SectionTitleTestTags.Container)
            .fetchSemanticsNode()
            .boundsInRoot
            .height

        assertTrue("Section subtitles should stay to one line", headerHeight <= 76f * density)
    }
}
