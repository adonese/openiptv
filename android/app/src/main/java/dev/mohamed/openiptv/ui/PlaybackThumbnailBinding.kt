@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlaybackThumbnailCapture
import dev.mohamed.openiptv.playback.playbackMediaRequestKey

@Composable
internal fun rememberPlaybackThumbnailCapture(spec: PlaybackSpec): PlaybackThumbnailCapture? {
    val app = LocalContext.current.applicationContext as? OpenIptvApplication ?: return null
    val owner = LocalLifecycleOwner.current
    val key = spec.playbackMediaRequestKey()
    val generation = PlaybackRuntime.currentGeneration()
    val capture = remember(key, generation, app) {
        val boundary = app.container.repository.personalizationBoundary.value
        PlaybackThumbnailCapture(spec, boundary, app.container.playbackThumbnails, stillCurrent = {
            app.container.repository.personalizationBoundary.value == boundary &&
                (spec.progressAccountNamespace.isBlank() || spec.progressAccountNamespace == boundary.namespace) &&
                (spec.progressAccountEpoch < 0 || spec.progressAccountEpoch == boundary.epoch) &&
                PlaybackRuntime.currentGeneration() == generation &&
                PlaybackRuntime.current.value?.playbackMediaRequestKey() == key
        })
    }
    DisposableEffect(capture, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) capture.capture(force = true)
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            capture.capture(force = true)
            capture.detach()
        }
    }
    return capture
}
