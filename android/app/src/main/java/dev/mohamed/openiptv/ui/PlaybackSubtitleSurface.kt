@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.ui.SubtitleView
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle

/** Keeps the downloaded-subtitle renderer attached when Compose reuses the next episode's view. */
@Composable
internal fun PlaybackSubtitleSurface(
    player: Player?,
    subtitleSize: SubtitleSize,
    subtitleStyle: SubtitleStyle,
    externalSubtitlesActive: Boolean,
    externalSubtitleView: Array<SubtitleView?>,
    modifier: Modifier = Modifier,
    thumbnailCapture: dev.mohamed.openiptv.playback.PlaybackThumbnailCapture? = null,
    /** Keeps default-positioned subtitles this far above the bottom, clear of the player's UI. */
    bottomLiftPx: Int = 0,
) {
    DisposableEffect(externalSubtitleView) {
        onDispose { externalSubtitleView[0] = null }
    }
    AndroidView(
        factory = { context -> SubtitlePlaybackView(context) },
        update = { view ->
            if (view.thumbnailCapture !== thumbnailCapture) {
                view.thumbnailCapture?.capture(force = true)
                view.thumbnailCapture?.detach()
                view.thumbnailCapture = thumbnailCapture
            }
            view.configure(player, subtitleSize, subtitleStyle)
            view.setBottomLift(bottomLiftPx)
            thumbnailCapture?.attach(view.playerView)
            // The holder belongs to the media request, but AndroidView can outlive it. Binding
            // only in factory leaves the new episode's holder null and its captions invisible.
            externalSubtitleView[0] = view.subtitleOverlay
            view.subtitleOverlay.visibility = if (externalSubtitlesActive) View.VISIBLE else View.GONE
        },
        onRelease = { view ->
            view.thumbnailCapture?.capture(force = true)
            view.thumbnailCapture?.detach()
            view.thumbnailCapture = null
            view.playerView.player = null
            view.subtitleOverlay.setCues(emptyList())
            if (externalSubtitleView[0] === view.subtitleOverlay) externalSubtitleView[0] = null
        },
        modifier = modifier,
    )
}
