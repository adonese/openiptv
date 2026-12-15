@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import androidx.media3.common.PlaybackException
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlaybackService
import dev.mohamed.openiptv.playback.PlaybackTiming
import dev.mohamed.openiptv.playback.toMediaItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PlayerControllerConnection(
    val controller: MediaController? = null,
    val error: PlaybackException? = null,
)

internal class PlayerControllerConnectionException(cause: Throwable? = null) :
    RuntimeException("The playback service connection failed", cause)

/**
 * One ViewModel-owned connection, started only after source/account authorization. Connecting and
 * preparing do not depend on composition. A healthy connection is reused across playback requests;
 * a failed one is rebuilt only by another authorized request (including explicit Retry).
 * All calls and future callbacks run on the main thread.
 */
@MainThread
internal class PlaybackControllerOwner(
    context: Context,
    private val connect: (Context, MediaController.Listener) -> ListenableFuture<MediaController> = ::connectPlaybackController,
) : AutoCloseable {
    private val context = context.applicationContext
    private val mutableConnection = MutableStateFlow(PlayerControllerConnection())
    val connection: StateFlow<PlayerControllerConnection> = mutableConnection.asStateFlow()
    private var future: ListenableFuture<MediaController>? = null
    private var connectionRevision = 0L
    private var generation = -1L
    private var request: PlaybackSpec? = null
    private var profile = BufferProfile.BALANCED
    private var preparedGeneration = -1L

    fun start(spec: PlaybackSpec, bufferProfile: BufferProfile) {
        check(PlaybackRuntime.current.value == spec)
        val newGeneration = PlaybackRuntime.currentGeneration()
        if (generation == newGeneration) return
        val oldRequest = request
        if (mutableConnection.value.error != null || (oldRequest != null &&
                (oldRequest.progressAccountNamespace != spec.progressAccountNamespace ||
                    oldRequest.progressAccountEpoch != spec.progressAccountEpoch))) {
            releaseConnection()
        }
        generation = newGeneration
        request = spec
        profile = bufferProfile
        mutableConnection.value.controller?.takeIf { it.isConnected }?.let {
            prepareCurrent(it)
            return
        }
        if (future != null) return
        val revision = ++connectionRevision
        fun fail(cause: Throwable? = null) {
            if (revision != connectionRevision) return
            mutableConnection.value = PlayerControllerConnection(error = PlaybackException(
                "Player connection failed", PlayerControllerConnectionException(cause),
                PlaybackException.ERROR_CODE_UNSPECIFIED,
            ))
            if (ownsRequest()) PlaybackRuntime.discardPendingLivePreview()
        }
        val connecting = try {
            connect(context, object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) { fail() }
            })
        } catch (error: Exception) {
            fail(error)
            return
        }
        future = connecting
        connecting.addListener({
            if (revision == connectionRevision) {
                try {
                    val controller = connecting.get()
                    if (controller.isConnected) {
                        PlaybackTiming.mark { "controller connected" }
                        // A reused service can still hold the previous screen's destroyed surface.
                        // This connection has no UI yet; detach it before decoder initialization.
                        controller.clearVideoSurface()
                        // Start loading before publishing the controller to Compose.
                        prepareCurrent(controller)
                        mutableConnection.value = PlayerControllerConnection(controller)
                    } else fail()
                } catch (error: Exception) {
                    fail(error)
                }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun ownsRequest(): Boolean =
        request != null && generation == PlaybackRuntime.currentGeneration()

    private fun prepareCurrent(controller: MediaController) {
        val spec = request ?: return
        if (!ownsRequest() || preparedGeneration == generation) return
        preparedGeneration = generation
        if (PlaybackRuntime.consumeLivePreviewContinuation(spec)) {
            PlaybackRuntime.markPrepared(spec.playbackAttempt, SystemClock.elapsedRealtime())
            PlaybackTiming.mark { "live preview continued" }
            return
        }
        val item = spec.toMediaItem(profile)
        if (spec.isLive) controller.setMediaItem(item)
        else controller.setMediaItem(item, spec.startPositionMs.coerceAtLeast(0L))
        PlaybackRuntime.markPrepared(spec.playbackAttempt, SystemClock.elapsedRealtime())
        controller.prepare()
        controller.play()
        PlaybackTiming.mark { "controller prepared" }
    }

    /** Prevent an in-flight connection from starting media during deferred UI/checkpoint teardown. */
    fun cancelStart() { request = null }

    fun closeIfCurrent(expectedGeneration: Long) {
        if (generation == expectedGeneration) close()
    }

    override fun close() {
        cancelStart()
        if (generation == PlaybackRuntime.currentGeneration()) {
            PlaybackRuntime.stopAndClearIfCurrent(generation)
        }
        releaseConnection()
    }

    private fun releaseConnection() {
        // releaseFuture may synchronously invoke disconnect/completion callbacks.
        connectionRevision++
        val releasing = future
        future = null
        // AndroidView disposal may run after releaseFuture, when the old controller can no
        // longer detach its surface from the service. Do it while the connection is live.
        mutableConnection.value.controller?.takeIf { it.isConnected }?.clearVideoSurface()
        mutableConnection.value = PlayerControllerConnection()
        releasing?.let(MediaController::releaseFuture)
    }
}

private fun connectPlaybackController(
    context: Context,
    listener: MediaController.Listener,
): ListenableFuture<MediaController> {
    val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
    return MediaController.Builder(context, token).setListener(listener).buildAsync()
}
