package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.SortMode
import org.junit.Assert.assertEquals
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SortSelectorUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun tvSortSelectorShowsRemoteFriendlyOptions() {
        var selected by mutableStateOf(SortMode.PROVIDER_ORDER)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    SortSelector(value = selected, onSelect = { selected = it })
                }
            }
        }

        compose.onNodeWithTag(SortSelectorTestTags.Row).assertIsDisplayed()
        compose.onNodeWithTag(SortSelectorTestTags.option(SortMode.NAME_DESC))
            .assertIsDisplayed()
            .performClick()

        assertEquals(SortMode.NAME_DESC, selected)
    }

    @Test
    fun phoneSortSelectorKeepsCompactMenu() {
        var selected by mutableStateOf(SortMode.PROVIDER_ORDER)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    SortSelector(value = selected, onSelect = { selected = it })
                }
            }
        }

        compose.onNodeWithTag(SortSelectorTestTags.Row)
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf("Sort by"),
                ),
            )
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    SortMode.PROVIDER_ORDER.label,
                ),
            )
            .performClick()
        compose.onNodeWithText(SortMode.RATING.label).performClick()

        assertEquals(SortMode.RATING, selected)
    }

    @Test
    fun compactTvSortSelectorUsesOneRemoteFriendlyMenuButton() {
        var selected by mutableStateOf(SortMode.PROVIDER_ORDER)
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    SortSelector(value = selected, onSelect = { selected = it }, compact = true)
                }
            }
        }

        compose.onNodeWithTag(SortSelectorTestTags.Row).assertIsDisplayed().performClick()
        compose.onNodeWithText(SortMode.NAME_DESC.label).assertIsDisplayed().performClick()

        assertEquals(SortMode.NAME_DESC, selected)
    }

    @Test
    fun compactSortMenuContainsTvShortcutKeys() {
        var selected by mutableStateOf(SortMode.PROVIDER_ORDER)
        val bubbledKeyCount = AtomicInteger()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                Box(
                    Modifier.onKeyEvent {
                        if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                            bubbledKeyCount.incrementAndGet()
                        }
                        false
                    },
                ) {
                    CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                        SortSelector(value = selected, onSelect = { selected = it })
                    }
                }
            }
        }

        compose.onNodeWithTag(SortSelectorTestTags.Row).assertIsDisplayed().performClick()
        compose.onNodeWithText(SortMode.RATING.label).assertIsDisplayed()
        listOf(
            NativeKeyEvent.KEYCODE_SEARCH,
            NativeKeyEvent.KEYCODE_GUIDE,
            NativeKeyEvent.KEYCODE_TV,
            NativeKeyEvent.KEYCODE_MENU,
            NativeKeyEvent.KEYCODE_CHANNEL_UP,
        ).forEach { keyCode ->
            compose.onNodeWithText(SortMode.RATING.label).performKeyPress(nativeKey(keyCode))
        }

        compose.onNodeWithText(SortMode.RATING.label).assertIsDisplayed()
        assertEquals(SortMode.PROVIDER_ORDER, selected)
        assertEquals(0, bubbledKeyCount.get())
    }

    private fun nativeKey(keyCode: Int): KeyEvent =
        KeyEvent(NativeKeyEvent(NativeKeyEvent.ACTION_DOWN, keyCode))
}
