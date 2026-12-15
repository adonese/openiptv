package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvBrowseVisibilityCacheUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun hiddenContentCannotRestoreFromADisposedRouteWhilePreparationIsHeld() =
        assertNarrowedVisibilityClearsProjection(disposeRoute = true)

    @Test
    fun parentalRelockClearsAMountedProjectionWhilePreparationIsHeld() =
        assertNarrowedVisibilityClearsProjection(disposeRoute = false)

    private fun assertNarrowedVisibilityClearsProjection(disposeRoute: Boolean) {
        val visible = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        val preparationStarted = CountDownLatch(1)
        val releasePreparation = CountDownLatch(1)
        try {
            compose.setContent {
                // Match the app shell: the cache owner stays composed while route content leaves.
                val cache = rememberTvBrowsePreparationCache(1L, visible.value)
                if (mounted.value) {
                    CompositionLocalProvider(LocalTvBrowsePreparationCache provides cache) {
                        val capturedVisibility = visible.value
                        val prepared by rememberPreparedTvBrowseProjection(
                            "home", emptyList<String>(), capturedVisibility,
                        ) {
                            if (!capturedVisibility) {
                                preparationStarted.countDown()
                                check(releasePreparation.await(10, TimeUnit.SECONDS))
                            }
                            listOf(if (capturedVisibility) "Locked title" else "Public title")
                        }
                        Column { prepared.projection.forEach { Text(it) } }
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Locked title").fetchSemanticsNodes().isNotEmpty()
            }
            if (disposeRoute) compose.runOnIdle { mounted.value = false }
            compose.runOnIdle { visible.value = false }
            if (disposeRoute) compose.runOnIdle { mounted.value = true }
            compose.waitUntil(5_000) { preparationStarted.count == 0L }
            // Inspect the projection itself, so a later renderer filter cannot mask a cache leak.
            compose.onNodeWithText("Locked title").assertDoesNotExist()
            compose.onNodeWithText("Public title").assertDoesNotExist()
            releasePreparation.countDown()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Public title").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Locked title").assertDoesNotExist()
        } finally {
            releasePreparation.countDown()
        }
    }

    @Test
    fun unchangedVisibilityStillReusesTheProjectionAcrossRouteDisposal() {
        val mounted = mutableStateOf(true)
        val preparations = AtomicInteger(0)
        compose.setContent {
            val cache = rememberTvBrowsePreparationCache(1L, lockedContentVisible = false)
            if (mounted.value) {
                CompositionLocalProvider(LocalTvBrowsePreparationCache provides cache) {
                    val prepared by rememberPreparedTvBrowseProjection("home", emptyList<String>(), "unchanged") {
                        preparations.incrementAndGet()
                        listOf("Retained title")
                    }
                    Column { prepared.projection.forEach { Text(it) } }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Retained title").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { mounted.value = false }
        compose.runOnIdle { mounted.value = true }
        compose.onNodeWithText("Retained title").assertExists()
        compose.runOnIdle { assertEquals(1, preparations.get()) }
    }
}
