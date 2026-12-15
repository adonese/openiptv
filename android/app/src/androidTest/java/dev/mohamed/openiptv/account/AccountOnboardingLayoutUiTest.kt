package dev.mohamed.openiptv.account

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.ui.OpenIptvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountOnboardingLayoutUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun televisionWelcomeCapsContentWidthAndKeepsBothActionsReachable() {
        checkWelcome(fontScale = 1f)
    }

    @Test
    fun televisionWelcomeKeepsBothActionsReachableAtLargeFontScale() {
        checkWelcome(fontScale = 1.75f)
    }

    private fun checkWelcome(fontScale: Float) {
        val actions = mutableListOf<String>()
        val initialFocusRequester = FocusRequester()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = fontScale)) {
                    Box(Modifier.requiredSize(960.dp, 540.dp)) {
                        AccountWelcomeContent(
                            isTelevision = true,
                            initialFocusRequester = initialFocusRequester,
                            onSignIn = { actions += "sign-in" },
                            onContinueLocally = { actions += "local" },
                        )
                    }
                }
            }
        }

        val primary = compose.onNodeWithTag(AccountOnboardingTestTags.PrimaryAction)
        val secondary = compose.onNodeWithTag(AccountOnboardingTestTags.SecondaryAction)
        primary.performScrollTo().assertIsDisplayed().performClick()
        secondary.performScrollTo().assertIsDisplayed().performClick()
        val firstBounds = primary.fetchSemanticsNode().boundsInRoot
        val secondBounds = secondary.fetchSemanticsNode().boundsInRoot
        assertTrue("TV actions should sit side by side", firstBounds.right <= secondBounds.left)
        assertTrue("Welcome content must respect its 720 dp width limit", secondBounds.right - firstBounds.left <= 721f)
        compose.runOnIdle { assertEquals(listOf("sign-in", "local"), actions) }
    }
}
