@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.view.View
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.ui.SubtitleView
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackSubtitleSurfaceTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun nextEpisodeRebindsItsCaptionHolderWithoutRecreatingTheVideoSurface() {
        val episode = mutableStateOf("episode:one")
        val visible = mutableStateOf(true)
        val latestHolder = AtomicReference<Array<SubtitleView?>>()
        compose.setContent {
            if (visible.value) {
                // Match PlayerScreen's per-media holder and its reused AndroidView slot.
                val holder = remember(episode.value) { arrayOfNulls<SubtitleView>(1) }
                SideEffect { latestHolder.set(holder) }
                PlaybackSubtitleSurface(
                    player = null,
                    subtitleSize = SubtitleSize.SYSTEM,
                    subtitleStyle = SubtitleStyle.CLEAN,
                    externalSubtitlesActive = true,
                    externalSubtitleView = holder,
                    modifier = Modifier.size(320.dp),
                )
            }
        }
        compose.waitForIdle()
        val firstHolder = latestHolder.get()
        val firstOverlay = firstHolder[0]
        assertNotNull(firstOverlay)

        compose.runOnIdle { episode.value = "episode:two" }
        compose.waitForIdle()

        val secondHolder = latestHolder.get()
        assertNotSame(firstHolder, secondHolder)
        assertSame("The second episode must reach the reused subtitle renderer", firstOverlay, secondHolder[0])
        assertEquals(View.VISIBLE, secondHolder[0]?.visibility)
        assertNull("The departed episode must release its view reference", firstHolder[0])

        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        assertNull("Closing playback must release the final view binding", secondHolder[0])
    }
}
