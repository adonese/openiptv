package dev.mohamed.openiptv.ui

import android.view.TextureView
import android.view.View
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.DiscoveryPreviewState
import dev.mohamed.openiptv.playback.PreviewBlockReason
import dev.mohamed.openiptv.playback.PreviewNetwork
import dev.mohamed.openiptv.playback.PlayerFactory
import dev.mohamed.openiptv.playback.isAudibleTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiscoveryPreviewModalUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun previewUsesTextureViewForInCardCompositing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.runOnIdle {
            val player = PlayerFactory.createDiscoveryPreview(context)
            val playerView = discoveryPreviewPlayerView(context, player)
            try {
                assertTrue(playerView.videoSurfaceView is TextureView)
                assertFalse(playerView.isFocusable)
                assertEquals(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    playerView.importantForAccessibility,
                )
                assertEquals(View.GONE, playerView.subtitleView?.visibility)
            } finally {
                playerView.player = null
                player.release()
            }
        }
    }

    @Test
    fun routeModalSynchronouslySuppressesPreviewAndCloseRedwellsLatestFocus() {
        lateinit var modalState: RouteModalState
        lateinit var preview: DiscoveryPreviewCoordinator
        compose.setContent {
            modalState = remember { RouteModalState() }
            CompositionLocalProvider(LocalRouteModalState provides modalState) {
                val coordinator = rememberDiscoveryPreviewCoordinator(
                    mode = PreviewMode.ALWAYS,
                    resolvePlayback = { mediaId ->
                        PlaybackSpec(
                            mediaId = "preview:$mediaId",
                            title = "Preview",
                            uri = "https://stream.example/preview.m3u8",
                            durableProgressAllowed = false,
                        )
                    },
                )
                SideEffect { preview = coordinator }
                DiscoveryPreviewSurface(coordinator, Modifier.size(320.dp, 180.dp))
            }
        }
        compose.waitForIdle()

        compose.runOnIdle {
            preview.setLifecycleActive(true)
            preview.updateEnvironment(PreviewMode.ALWAYS, PreviewNetwork.WIFI)
            preview.focus(entry("movie-a"))
            val firstWait = preview.state.value as DiscoveryPreviewState.Dwelling

            modalState.onModalActiveChange(true)

            assertEquals(
                DiscoveryPreviewState.Blocked("movie-a", PreviewBlockReason.BACKGROUND),
                preview.state.value,
            )
            assertFalse(preview.state.value.isAudibleTarget(firstWait.token))

            preview.focus(entry("movie-b"))
            assertEquals(
                DiscoveryPreviewState.Blocked("movie-b", PreviewBlockReason.BACKGROUND),
                preview.state.value,
            )

            modalState.onModalActiveChange(false)

            val secondWait = preview.state.value as DiscoveryPreviewState.Dwelling
            assertTrue(secondWait.token > firstWait.token)
            assertEquals("movie-b", secondWait.descriptor.mediaId)
            assertFalse(preview.state.value.isAudibleTarget(firstWait.token))

            // Leave the modal active so the test cannot advance into provider or player work.
            modalState.onModalActiveChange(true)
        }
    }

    @Test
    fun actualTopBarMenuBridgeSuppressesPreviewAndCloseStartsFreshDwell() {
        lateinit var modalState: RouteModalState
        lateinit var topBarContribution: RouteModalContribution
        lateinit var preview: DiscoveryPreviewCoordinator
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                modalState = remember { RouteModalState() }
                topBarContribution = remember(modalState) {
                    RouteModalContribution(modalState)
                }
                CompositionLocalProvider(LocalRouteModalState provides modalState) {
                    TopBarContent(
                        state = AppUiState(initialized = true),
                        deviceClass = AppDeviceClass.Phone,
                        onBack = {},
                        onSelectProvider = {},
                        onNavigateRoot = {},
                        onAddProvider = {},
                        onMenuModalActiveChange = topBarContribution::update,
                    )
                    val coordinator = rememberDiscoveryPreviewCoordinator(
                        mode = PreviewMode.ALWAYS,
                        resolvePlayback = { mediaId ->
                            PlaybackSpec(
                                mediaId = "preview:$mediaId",
                                title = "Preview",
                                uri = "https://stream.example/preview.m3u8",
                                durableProgressAllowed = false,
                            )
                        },
                    )
                    SideEffect { preview = coordinator }
                    DiscoveryPreviewSurface(coordinator, Modifier.size(320.dp, 180.dp))
                }
            }
        }
        compose.waitForIdle()

        lateinit var firstWait: DiscoveryPreviewState.Dwelling
        compose.runOnIdle {
            preview.setLifecycleActive(true)
            preview.updateEnvironment(PreviewMode.ALWAYS, PreviewNetwork.WIFI)
            preview.focus(entry("movie-a"))
            firstWait = preview.state.value as DiscoveryPreviewState.Dwelling
        }

        compose.onNodeWithTag(TopBarTestTags.ProviderSelector).performClick()
        compose.runOnIdle {
            assertTrue(topBarContribution.isActive)
            assertEquals(1, modalState.depth)
            assertEquals(
                DiscoveryPreviewState.Blocked("movie-a", PreviewBlockReason.BACKGROUND),
                preview.state.value,
            )
            assertFalse(preview.state.value.isAudibleTarget(firstWait.token))
        }

        compose.onNode(
            hasText("All providers") and
                hasAnyAncestor(hasTestTag(TopBarTestTags.ProviderMenu)),
        ).performClick()
        compose.runOnIdle {
            val reopened = preview.state.value as DiscoveryPreviewState.Dwelling
            assertFalse(topBarContribution.isActive)
            assertEquals(0, modalState.depth)
            assertTrue(reopened.token > firstWait.token)
            assertEquals("movie-a", reopened.descriptor.mediaId)

            // Cancel the fresh dwell before the test can resolve provider playback.
            topBarContribution.update(true)
        }
    }

    private fun entry(id: String) = MediaEntry(
        id = id,
        providerId = 1L,
        remoteId = id,
        type = ContentType.MOVIE,
        name = "Preview $id",
        durationMs = 7_200_000L,
    )
}
