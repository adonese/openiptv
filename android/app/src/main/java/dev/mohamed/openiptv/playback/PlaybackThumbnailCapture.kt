@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackSpec
import kotlin.math.roundToInt

/** One bounded copy from the existing renderer; never starts a decoder or network request. */
internal class PlaybackThumbnailCapture(
    private val spec: PlaybackSpec,
    private val boundary: PersonalizationBoundary,
    private val store: PlaybackThumbnailStore,
    private val stillCurrent: () -> Boolean,
    private val intervalMs: Long = 60_000L,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var view: PlayerView? = null
    private var player: Player? = null
    private var inFlight = false
    private var lastCaptureAt = -10_000L
    private var lastSeekAt = -10_000L
    private val periodic = object : Runnable {
        override fun run() {
            if (player?.isPlaying == true) capture()
            if (view != null) handler.postDelayed(this, intervalMs)
        }
    }
    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) capture(force = true)
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                lastSeekAt = SystemClock.elapsedRealtime()
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                handler.removeCallbacks(periodic)
                handler.postDelayed(periodic, if (lastCaptureAt < 0) 2_000L else intervalMs)
            }
        }
    }

    fun attach(target: PlayerView) {
        if (view === target && player === target.player) return
        detach()
        view = target; player = target.player
        player?.addListener(listener)
        handler.postDelayed(periodic, 2_000L)
    }

    fun detach() {
        handler.removeCallbacks(periodic)
        player?.removeListener(listener)
        view = null; player = null
    }

    /** Closing never depends on image encoding or disk IO. */
    fun beforeClose(close: () -> Unit) {
        var completed = false
        val finish = { if (!completed) { completed = true; close() } }
        val timeout = Runnable { finish() }
        handler.postDelayed(timeout, 180L)
        capture(force = true) { handler.removeCallbacks(timeout); finish() }
    }

    fun capture(force: Boolean = false, complete: () -> Unit = {}) {
        val activePlayer = player
        val source = spec.progressSourceSnapshot
        val now = SystemClock.elapsedRealtime()
        // A seek can report its new position before that frame reaches the surface.
        if (inFlight || now - lastSeekAt < 750L || (!force && now - lastCaptureAt < 5_000L) || source == null ||
            source.mediaType !in setOf(ContentType.MOVIE, ContentType.EPISODE) ||
            !spec.durableProgressAllowed || spec.isOneOff || spec.isLive || !stillCurrent() ||
            activePlayer == null || activePlayer.currentMediaItem?.let(spec::matchesPlaybackMediaItem) != true ||
            activePlayer.playbackState != Player.STATE_READY) { complete(); return }
        val surface = view?.videoSurfaceView
        val video = activePlayer.videoSize
        if (surface == null || !surface.isAttachedToWindow || video.width <= 0 || video.height <= 0 ||
            surface.width <= 0 || surface.height <= 0) { complete(); return }
        val position = activePlayer.currentPosition.coerceAtLeast(0L)
        val dimensions = thumbnailDimensions(video.width, video.height, surface.width, surface.height, video.pixelWidthHeightRatio)
        if (dimensions.first < 160 || dimensions.second < 90) { complete(); return }
        val bitmap = runCatching { Bitmap.createBitmap(dimensions.first, dimensions.second, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: run { complete(); return }
        inFlight = true
        fun copied(success: Boolean) {
            inFlight = false
            if (success && stillCurrent() && activePlayer.currentMediaItem?.let(spec::matchesPlaybackMediaItem) == true) {
                lastCaptureAt = now
                store.enqueue(boundary, source, position, bitmap)
            } else bitmap.recycle()
            complete()
        }
        try {
            when {
                surface is SurfaceView && Build.VERSION.SDK_INT >= 24 ->
                    PixelCopy.request(surface, bitmap, { copied(it == PixelCopy.SUCCESS) }, handler)
                surface is TextureView -> { surface.getBitmap(bitmap); copied(true) }
                else -> copied(false)
            }
        } catch (_: Exception) { copied(false) }
    }
}

internal fun thumbnailDimensions(width: Int, height: Int, surfaceWidth: Int, surfaceHeight: Int, pixelRatio: Float = 1f): Pair<Int, Int> {
    val displayWidth = width * (pixelRatio.takeIf { it.isFinite() && it > 0 } ?: 1f).coerceIn(.1f, 10f)
    val scale = minOf(1f, 1920f / displayWidth.coerceAtLeast(1f), 1080f / height.coerceAtLeast(1),
        surfaceWidth / displayWidth.coerceAtLeast(1f), surfaceHeight.toFloat() / height.coerceAtLeast(1))
    return (displayWidth * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}
