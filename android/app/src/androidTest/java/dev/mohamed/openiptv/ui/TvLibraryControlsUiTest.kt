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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.SortMode
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLibraryControlsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun largeTextLiveControlsKeepTheirLabelsAndRemoteActions() {
        val multiview = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                val input = LocalInputModeManager.current
                LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television,
                    LocalDensity provides Density(2f, 2f)) {
                    KeepScreenOnForTest()
                    Surface(Modifier.width(640.dp).height(240.dp), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize()) {
                            TvLibraryBrowseChrome(type = ContentType.LIVE, itemCount = 24, loading = false, hasMore = false,
                                sortMode = SortMode.NAME_ASC, categories = emptyList(), selectedCategoryRemoteId = null,
                                selectedCategoryProviderId = null, onSortChange = {}, onSelectCategory = {},
                                categoryPrefixOptions = listOf(LibraryCategoryPrefixOption(LibraryCategoryPrefix(1L, "AR"), "Arabic")),
                                onOpenMultiView = { multiview.incrementAndGet() })
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag(LibraryCategoryPrefixTestTags.Selector)
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitUntilFocused(LibraryCategoryPrefixTestTags.Selector)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("All countries", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        captureUiUxScreen("live-prefix-large-text")
        layouts.single().assertCompleteTextFits("All countries")
        compose.onRoot().pressRemoteKey(KeyEvent.KEYCODE_DPAD_RIGHT, compose)
        val action = compose.onNodeWithTag(TvLibraryBrowseTestTags.More).assertIsFocused().assertIsDisplayed()
        val node = action.fetchSemanticsNode()
        val bounds = node.boundsInRoot
        val chrome = compose.onNodeWithTag(TvLibraryBrowseTestTags.Chrome).fetchSemanticsNode().boundsInRoot
        assertTrue("The selected control must fit the visible toolbar", bounds.left >= chrome.left - 1 && bounds.right <= chrome.right + 1)
        assertEquals("The selected control must not be horizontally clipped", node.layoutInfo.width.toFloat(), bounds.width, 1f)
        assertEquals("The selected control must not be vertically clipped", node.layoutInfo.height.toFloat(), bounds.height, 1f)
        assertTrue("More must keep a usable remote target", bounds.width >= 96f && bounds.height >= 96f)
        captureUiUxScreen("live-controls-large-text")
        action.pressRemoteKey(KeyEvent.KEYCODE_DPAD_CENTER, compose)
        compose.onNodeWithTag(TvLibraryBrowseTestTags.Multiview).assertIsDisplayed().performClick()
        assertEquals(1, multiview.get())
    }
}
