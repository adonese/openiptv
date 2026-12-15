@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.MainThread
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.R
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.DISCOVERY_PREVIEW_DWELL_MS
import dev.mohamed.openiptv.playback.DISCOVERY_PREVIEW_STARTUP_TIMEOUT_MS
import dev.mohamed.openiptv.playback.DISCOVERY_PREVIEW_WINDOW_MS
import dev.mohamed.openiptv.playback.previewVideoExceedsDeviceBudget
import dev.mohamed.openiptv.playback.DiscoveryPreviewFailure
import dev.mohamed.openiptv.playback.DiscoveryPreviewResolutionSession
import dev.mohamed.openiptv.playback.DiscoveryPreviewState
import dev.mohamed.openiptv.playback.DiscoveryPreviewStateMachine
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlayerFactory
import dev.mohamed.openiptv.playback.PreviewBlockReason
import dev.mohamed.openiptv.playback.PreviewDescriptor
import dev.mohamed.openiptv.playback.PreviewEligibility
import dev.mohamed.openiptv.playback.PreviewFailureCache
import dev.mohamed.openiptv.playback.PreviewFailureKind
import dev.mohamed.openiptv.playback.PreviewGate
import dev.mohamed.openiptv.playback.PreviewMachineCommand
import dev.mohamed.openiptv.playback.PreviewNetwork
import dev.mohamed.openiptv.playback.PreviewSource
import dev.mohamed.openiptv.playback.PreviewVideoQuality
import dev.mohamed.openiptv.playback.acceptsQualityObservation
import dev.mohamed.openiptv.playback.activateDiscoveryPreviewAudio
import dev.mohamed.openiptv.playback.discoveryPreviewEligibility
import dev.mohamed.openiptv.playback.isAudibleTarget
import dev.mohamed.openiptv.playback.parkDiscoveryPreviewAudio
import dev.mohamed.openiptv.playback.playbackRequestHeaders
import dev.mohamed.openiptv.playback.previewStreamQuality
import dev.mohamed.openiptv.playback.qualityObservationSpec
import dev.mohamed.openiptv.playback.toMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Route-scoped owner for discovery preview playback.
 *
 * One stable focus token must survive the dwell before resolution begins. This deliberately
 * creates one plain route-scoped ExoPlayer; audio stays muted until that token renders video, and
 * the visible/audible window is measured from that first frame. Previews never bind a MediaSession,
 * history, progress, or recommendation telemetry. An explicit live playback request can take ownership.
 */
internal class DiscoveryPreviewCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    initialMode: PreviewMode,
    initialNetwork: PreviewNetwork,
    initialLifecycleActive: Boolean,
    initialRouteActive: Boolean,
    resolvePlayback: suspend (String) -> PlaybackSpec,
    onFailure: (DiscoveryPreviewFailure) -> Unit,
    onQualityObserved: (PlaybackSpec, PreviewVideoQuality) -> Unit = { _, _ -> },
) {
    private val appContext = context.applicationContext
    private var mode = initialMode
    private var network = initialNetwork
    private var lifecycleActive = initialLifecycleActive
    private var routeActive = initialRouteActive
    private val visibleSurfaces = mutableSetOf<Any>()
    private var playbackResolver = resolvePlayback
    private var failureCallback = onFailure
    private var qualityCallback = onQualityObserved
    private val machine = DiscoveryPreviewStateMachine(currentGate())
    private val failureCache = PreviewFailureCache()
    private val mutableState = MutableStateFlow<DiscoveryPreviewState>(machine.state)
    private val mutablePlayer = MutableStateFlow<androidx.media3.exoplayer.ExoPlayer?>(null)
    private var reusablePlayer: androidx.media3.exoplayer.ExoPlayer? = null
    private var reusablePlayerBufferProfile: BufferProfile? = null
    private var activeSpec: PlaybackSpec? = null
    private var activePlayerToken: Long? = null
    private var playerListener: Player.Listener? = null
    private var qualityListener: AnalyticsListener? = null
    private val mutableQuality = MutableStateFlow<PreviewVideoQuality?>(null)
    private var dwellJob: Job? = null
    private var startupJob: Job? = null
    private var windowJob: Job? = null
    private var focusedEligibility: PreviewEligibility =
        PreviewEligibility.Blocked(mediaId = null, reason = PreviewBlockReason.NO_FOCUS)
    private var closed = false
    private val resolutionSession = DiscoveryPreviewResolutionSession(
        scope = scope,
        resolveProviderPlayback = { mediaId -> playbackResolver(mediaId) },
        onResolved = ::startResolved,
        onFailed = { token, error ->
            transition(machine.failed(token, PreviewFailureKind.RESOLUTION, error))
        },
    )

    val state: StateFlow<DiscoveryPreviewState> = mutableState.asStateFlow()
    val player: StateFlow<androidx.media3.exoplayer.ExoPlayer?> = mutablePlayer.asStateFlow()
    val quality: StateFlow<PreviewVideoQuality?> = mutableQuality.asStateFlow()

    /** Reject a collected Playing state from an older focus or player before revealing its view. */
    @MainThread
    internal fun hasRenderedFrame(
        previewPlayer: androidx.media3.exoplayer.ExoPlayer,
        observedState: DiscoveryPreviewState,
    ): Boolean = !closed && mutablePlayer.value === previewPlayer && activePlayerToken?.let { token ->
        observedState.isAudibleTarget(token) && machine.state.isAudibleTarget(token)
    } == true

    /** Latest focus wins; changing focus stops an existing preview before starting a new dwell. */
    @MainThread
    fun focus(entry: MediaEntry?) {
        if (closed) return
        focusedEligibility = discoveryPreviewEligibility(entry)
        transition(machine.focus(focusedEligibility.withFailureCache()))
    }

    /** Clears the focused descriptor's negative-cache entry and performs a fresh dwell attempt. */
    @MainThread
    fun retryFocusedPreview(): Boolean {
        if (closed) return false
        val eligible = focusedEligibility as? PreviewEligibility.Eligible ?: return false
        failureCache.clear(eligible.descriptor.key)
        transition(machine.restart(eligible))
        return true
    }

    /** Allows a route-owned modal or reduced-motion policy to suppress previews without disposal. */
    @MainThread
    fun setRouteActive(active: Boolean) {
        if (closed || routeActive == active) return
        if (!active) {
            // Silence first. The state-machine reset then cancels resolution, dwell and playback.
            reusablePlayer?.parkDiscoveryPreviewAudio()
        }
        routeActive = active
        updateMachineContext()
    }

    /** A focused item may remain composed after its artwork has scrolled out of view. */
    @MainThread
    internal fun setSurfaceVisible(surfaceKey: Any, visible: Boolean) {
        if (closed) return
        val wasVisible = visibleSurfaces.isNotEmpty()
        if (visible) visibleSurfaces.add(surfaceKey) else visibleSurfaces.remove(surfaceKey)
        if (wasVisible == visibleSurfaces.isNotEmpty()) return
        if (!visible) reusablePlayer?.parkDiscoveryPreviewAudio()
        updateMachineContext()
    }

    @MainThread
    internal fun updateEnvironment(updatedMode: PreviewMode, updatedNetwork: PreviewNetwork) {
        if (closed) return
        mode = updatedMode
        network = updatedNetwork
        updateMachineContext()
    }

    @MainThread
    internal fun updateFailureCallback(callback: (DiscoveryPreviewFailure) -> Unit) {
        failureCallback = callback
    }

    internal fun updateQualityCallback(callback: (PlaybackSpec, PreviewVideoQuality) -> Unit) {
        qualityCallback = callback
    }

    @MainThread
    internal fun updatePlaybackResolver(resolver: suspend (String) -> PlaybackSpec) {
        playbackResolver = resolver
    }

    @MainThread
    internal fun setLifecycleActive(active: Boolean) {
        if (closed || lifecycleActive == active) return
        lifecycleActive = active
        updateMachineContext()
    }

    @MainThread
    fun close() {
        if (closed) return
        closed = true
        transition(machine.close())
        failureCache.clear()
    }

    /** Release an unmatched or still-starting preview before the main player can open a stream. */
    internal fun handoffOrClose(spec: PlaybackSpec): androidx.media3.exoplayer.ExoPlayer? =
        takeLivePlayer(spec).also { if (it == null) close() }

    /** Transfer ownership before navigation disposes the browse route; never seek or reopen. */
    @MainThread
    internal fun takeLivePlayer(spec: PlaybackSpec): androidx.media3.exoplayer.ExoPlayer? {
        if (closed || !spec.isLive) return null
        val playing = machine.state as? DiscoveryPreviewState.Playing ?: return null
        if (playing.descriptor.source != PreviewSource.LIVE || playing.descriptor.mediaId != spec.mediaId) return null
        val previewSpec = activeSpec ?: return null
        if (previewSpec.uri != spec.uri || previewSpec.mimeType != spec.mimeType ||
            previewSpec.playbackRequestHeaders() != spec.playbackRequestHeaders() ||
            previewSpec.progressAccountNamespace != spec.progressAccountNamespace ||
            previewSpec.progressAccountEpoch != spec.progressAccountEpoch
        ) return null
        val player = mutablePlayer.value ?: return null
        if (player.playerError != null || !player.playWhenReady ||
            player.playbackState !in listOf(Player.STATE_READY, Player.STATE_BUFFERING)
        ) return null
        val currentItem = player.currentMediaItem ?: return null
        qualityListener?.let(player::removeAnalyticsListener)
        playerListener?.let(player::removeListener)
        qualityListener = null
        playerListener = null
        // Detach while the preview view is still alive. Compose may destroy its TextureView
        // before AndroidView.onRelease runs; a decoder using that abandoned surface can fail
        // before the playback service takes ownership. The stream and buffered position stay intact.
        player.clearVideoSurface()
        reusablePlayer = null
        close()
        // HLS can update metadata in place only if its live configuration stays identical.
        player.replaceMediaItem(
            player.currentMediaItemIndex,
            spec.toMediaItem().buildUpon().setLiveConfiguration(currentItem.liveConfiguration).build(),
        )
        return player
    }

    private fun currentGate(): PreviewGate = PreviewGate(
        mode = mode,
        network = network,
        foreground = lifecycleActive && routeActive,
        surfaceVisible = visibleSurfaces.isNotEmpty(),
    )

    private fun updateMachineContext() {
        transition(machine.updateContext(currentGate(), focusedEligibility.withFailureCache()))
    }

    private fun transition(commands: List<PreviewMachineCommand>) {
        mutableState.value = machine.state
        commands.forEach(::execute)
    }

    private fun execute(command: PreviewMachineCommand) {
        when (command) {
            PreviewMachineCommand.Reset -> {
                resolutionSession.cancel()
                resetPlayback()
            }
            is PreviewMachineCommand.ScheduleDwell -> {
                dwellJob?.cancel()
                dwellJob = scope.launch {
                    // A focus/reset transition cancels this before it can make a resolver request.
                    delay(DISCOVERY_PREVIEW_DWELL_MS)
                    transition(machine.dwellElapsed(command.token))
                }
            }
            is PreviewMachineCommand.Start -> resolutionSession.start(command.token, command.descriptor)
            is PreviewMachineCommand.ScheduleStartupTimeout -> {
                startupJob?.cancel()
                startupJob = scope.launch {
                    delay(DISCOVERY_PREVIEW_STARTUP_TIMEOUT_MS)
                    transition(machine.startupTimedOut(command.token))
                }
            }
            is PreviewMachineCommand.ScheduleWindowStop -> {
                startupJob?.cancel()
                startupJob = null
                windowJob?.cancel()
                windowJob = scope.launch {
                    // Scheduled only by firstFrameRendered, alongside the guarded audio unmute.
                    delay(DISCOVERY_PREVIEW_WINDOW_MS)
                    transition(machine.windowElapsed(command.token))
                }
            }
            is PreviewMachineCommand.ReportFailure -> {
                failureCache.record(command.failure.descriptorKey, SystemClock.elapsedRealtime())
                runCatching { failureCallback(command.failure) }
            }
        }
    }

    private fun PreviewEligibility.withFailureCache(): PreviewEligibility {
        val eligible = this as? PreviewEligibility.Eligible ?: return this
        return if (failureCache.blocks(eligible.descriptor.key, SystemClock.elapsedRealtime())) {
            PreviewEligibility.Blocked(eligible.descriptor.mediaId, PreviewBlockReason.RECENT_FAILURE)
        } else {
            eligible
        }
    }

    private fun startResolved(token: Long, descriptor: PreviewDescriptor, spec: PlaybackSpec) {
        if (
            closed ||
            !machine.acceptsResolvedPlayback(token) ||
            spec.mediaId != "preview:${descriptor.mediaId}"
        ) {
            return
        }
        val previewPlayer = try {
            val liveBufferProfile = if (descriptor.source == PreviewSource.LIVE) {
                (appContext as? OpenIptvApplication)?.container?.settings?.settings?.value?.bufferProfile
                    ?: BufferProfile.BALANCED
            } else null
            if (reusablePlayerBufferProfile != liveBufferProfile) {
                reusablePlayer?.release()
                reusablePlayer = null
            }
            reusablePlayer ?: PlayerFactory.createDiscoveryPreview(appContext, liveBufferProfile).also {
                reusablePlayer = it
                reusablePlayerBufferProfile = liveBufferProfile
            }
        } catch (error: Throwable) {
            transition(machine.failed(token, PreviewFailureKind.PLAYER_CREATION, error))
            return
        }
        previewPlayer.parkDiscoveryPreviewAudio()
        val observeCallback = qualityCallback
        var lastRecordedQuality: PreviewVideoQuality? = null
        var selectedVideoFormat: Format? = null
        var selectedVideoDecoder: String? = null
        fun acceptsVideoBudget(format: Format?): Boolean {
            if (closed || activePlayerToken != token || mutablePlayer.value !== previewPlayer) return false
            if (format != null && previewVideoExceedsDeviceBudget(appContext, format, selectedVideoDecoder)) {
                transition(machine.failed(token, PreviewFailureKind.PLAYBACK,
                    IllegalStateException("Preview video exceeds device budget")))
                return false
            }
            return true
        }
        fun observeQuality(format: Format? = previewPlayer.videoFormat) {
            if (closed || activePlayerToken != token || mutablePlayer.value !== previewPlayer ||
                !machine.state.acceptsQualityObservation(token, previewPlayer.currentMediaItem?.mediaId)
            ) return
            val quality = previewPlayer.previewStreamQuality(format) ?: return
            mutableQuality.value = quality
            if (quality != lastRecordedQuality) {
                lastRecordedQuality = quality
                descriptor.qualityObservationSpec(spec)?.let { observationSpec ->
                    observeCallback(observationSpec, quality)
                }
            }
        }
        val analytics = object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (eventTime.timeline.isEmpty || eventTime.timeline
                        .getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem.mediaId != spec.mediaId
                ) return
                selectedVideoDecoder = decoderName
                acceptsVideoBudget(selectedVideoFormat ?: previewPlayer.videoFormat)
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                // Input format changes include adaptive switches, which onTracksChanged can miss.
                if (eventTime.timeline.isEmpty || eventTime.timeline
                        .getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem.mediaId != spec.mediaId
                ) return
                selectedVideoFormat = format
                if (acceptsVideoBudget(format)) observeQuality(format)
            }
        }
        qualityListener = analytics
        previewPlayer.addAnalyticsListener(analytics)
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!acceptsVideoBudget(selectedVideoFormat ?: previewPlayer.videoFormat)) return
                transition(machine.firstFrameRendered(token))
                if (
                    activePlayerToken == token &&
                    mutablePlayer.value === previewPlayer &&
                    machine.state.isAudibleTarget(token)
                ) {
                    previewPlayer.activateDiscoveryPreviewAudio()
                    observeQuality()
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                val video = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
                selectedVideoFormat = video?.let { group ->
                    (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat)
                }
                if (acceptsVideoBudget(selectedVideoFormat)) observeQuality()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                observeQuality()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                observeQuality()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    transition(machine.playbackEnded(token))
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                transition(machine.failed(token, PreviewFailureKind.PLAYBACK, error))
            }
        }
        playerListener = listener
        previewPlayer.addListener(listener)
        activeSpec = spec
        activePlayerToken = token
        try {
            val mediaItem = spec.toMediaItem(BufferProfile.LOW_LATENCY)
            if (spec.isLive) {
                previewPlayer.setMediaItem(mediaItem)
            } else {
                previewPlayer.setMediaItem(mediaItem, spec.startPositionMs.coerceAtLeast(0L))
            }
            mutablePlayer.value = previewPlayer
            transition(machine.playerCreated(token))
            previewPlayer.prepare()
            previewPlayer.play()
        } catch (error: Throwable) {
            discardReusablePlayer(previewPlayer)
            transition(machine.failed(token, PreviewFailureKind.PLAYER_CREATION, error))
        }
    }

    private fun resetPlayback() {
        dwellJob?.cancel()
        dwellJob = null
        startupJob?.cancel()
        startupJob = null
        windowJob?.cancel()
        windowJob = null
        val previewPlayer = reusablePlayer
        // Silence before detaching/stopping so a stale callback can never remain audible.
        previewPlayer?.parkDiscoveryPreviewAudio()
        mutablePlayer.value = null
        mutableQuality.value = null
        qualityListener?.let { listener -> previewPlayer?.removeAnalyticsListener(listener) }
        qualityListener = null
        playerListener?.let { listener -> previewPlayer?.removeListener(listener) }
        playerListener = null
        activePlayerToken = null
        activeSpec = null
        if (closed || !lifecycleActive) {
            reusablePlayer = null
            previewPlayer?.release()
        } else {
            previewPlayer?.stop()
            previewPlayer?.clearMediaItems()
        }
    }

    private fun discardReusablePlayer(player: androidx.media3.exoplayer.ExoPlayer) {
        player.parkDiscoveryPreviewAudio()
        mutableQuality.value = null
        qualityListener?.let(player::removeAnalyticsListener)
        qualityListener = null
        playerListener?.let(player::removeListener)
        playerListener = null
        activePlayerToken = null
        activeSpec = null
        mutablePlayer.value = null
        if (reusablePlayer === player) reusablePlayer = null
        player.release()
    }
}

/**
 * Remembers exactly one coordinator for the current route and releases it on route disposal or
 * whenever the host lifecycle leaves RESUMED.
 */
@Composable
internal fun rememberDiscoveryPreviewCoordinator(
    mode: PreviewMode,
    resolvePlayback: suspend (String) -> PlaybackSpec,
    onFailure: (DiscoveryPreviewFailure) -> Unit = {},
    onQualityObserved: (PlaybackSpec, PreviewVideoQuality) -> Unit = { _, _ -> },
): DiscoveryPreviewCoordinator {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val routeModalState = LocalRouteModalState.current
    val scope = rememberCoroutineScope()
    val network = rememberDiscoveryPreviewNetwork()
    val coordinator = remember(context.applicationContext, scope, lifecycleOwner, routeModalState) {
        DiscoveryPreviewCoordinator(
            context = context,
            scope = scope,
            initialMode = mode,
            initialNetwork = network,
            initialLifecycleActive = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
            initialRouteActive = routeModalState?.isActive != true,
            resolvePlayback = resolvePlayback,
            onFailure = onFailure,
            onQualityObserved = onQualityObserved,
        )
    }

    SideEffect {
        coordinator.updatePlaybackResolver(resolvePlayback)
        coordinator.updateFailureCallback(onFailure)
        coordinator.updateQualityCallback(onQualityObserved)
        coordinator.updateEnvironment(mode, network)
    }
    DisposableEffect(coordinator, lifecycleOwner) {
        val unregisterLivePreview = PlaybackRuntime.registerLivePreview(coordinator::handoffOrClose)
        val stopObservingRouteModals = routeModalState?.observe { modalActive ->
            coordinator.setRouteActive(!modalActive)
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> coordinator.setLifecycleActive(true)
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY,
                -> coordinator.setLifecycleActive(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            unregisterLivePreview()
            stopObservingRouteModals?.invoke()
            lifecycleOwner.lifecycle.removeObserver(observer)
            coordinator.close()
        }
    }
    return coordinator
}

/** A positioning callback from a removed surface must never reopen the preview gate. */
private class DiscoveryPreviewSurfaceRegistration(private val coordinator: DiscoveryPreviewCoordinator) {
    private var disposed = false

    fun update(visible: Boolean) {
        if (!disposed) coordinator.setSurfaceVisible(this, visible)
    }

    fun close() {
        disposed = true
        coordinator.setSurfaceVisible(this, false)
    }
}

/** Passive, non-focusable surface. Keep normal artwork behind it for dwell/loading/failure fallback. */
@Composable
internal fun DiscoveryPreviewSurface(
    coordinator: DiscoveryPreviewCoordinator,
    modifier: Modifier = Modifier,
    // Stream stats only help when comparing streams (the stream chooser); elsewhere they're noise.
    showQualityBadge: Boolean = false,
) {
    val surface = remember(coordinator) { DiscoveryPreviewSurfaceRegistration(coordinator) }
    val previewPlayer by coordinator.player.collectAsStateWithLifecycle()
    val previewState by coordinator.state.collectAsStateWithLifecycle()
    val quality by coordinator.quality.collectAsStateWithLifecycle()
    DisposableEffect(surface) {
        onDispose(surface::close)
    }
    // Keep the surface's layout present during dwell/loading. Playback is allowed only while
    // at least half the artwork is in the clipped window, never merely because it has focus.
    Box(
        modifier.onGloballyPositioned { coordinates ->
            val visibleBounds = coordinates.boundsInWindow()
            val fullBounds = coordinates.boundsInWindow(clipBounds = false)
            val fullArea = fullBounds.width * fullBounds.height
            surface.update(
                coordinates.isAttached && fullArea > 0f &&
                    visibleBounds.width * visibleBounds.height >= fullArea * .5f,
            )
        },
    ) {
        previewPlayer?.let { attachedPlayer ->
            val showVideo = coordinator.hasRenderedFrame(attachedPlayer, previewState)
            AndroidView(
                factory = { viewContext ->
                    discoveryPreviewPlayerView(viewContext, attachedPlayer).apply { alpha = 0f }
                },
                update = { playerView ->
                    playerView.player = attachedPlayer
                    // Keep TextureView attached and VISIBLE so decoding can produce a first
                    // frame, while transparent startup preserves the poster underneath it.
                    playerView.alpha = if (coordinator.hasRenderedFrame(attachedPlayer, previewState)) 1f else 0f
                },
                onRelease = { playerView -> playerView.player = null },
                modifier = Modifier.matchParentSize(),
            )
            if (showQualityBadge && showVideo) quality?.let {
                DiscoveryPreviewQualityBadge(it, Modifier.align(Alignment.BottomStart).padding(8.dp))
            }
        }
    }
}

@Composable
internal fun DiscoveryPreviewQualityBadge(quality: PreviewVideoQuality, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.testTag("discovery-preview-quality"),
        color = Color.Black.copy(alpha = .8f),
        contentColor = Color.White,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            quality.label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun discoveryPreviewPlayerView(context: Context, player: Player): PlayerView =
    (LayoutInflater.from(context).inflate(R.layout.discovery_preview_player_view, null, false) as PlayerView).apply {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        setShutterBackgroundColor(AndroidColor.TRANSPARENT)
        setKeepContentOnPlayerReset(false)
        subtitleView?.visibility = View.GONE
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        isLongClickable = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        // PlayerView retains controller descendants even when its controller is disabled. Hide
        // that entire passive subtree so an invisible seek bar cannot steal TV/accessibility focus.
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        this.player = player
    }

@Composable
private fun rememberDiscoveryPreviewNetwork(): PreviewNetwork {
    val context = LocalContext.current
    val connectivity = remember(context.applicationContext) {
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    val scope = rememberCoroutineScope()
    val networkState = remember(connectivity) { mutableStateOf(connectivity.currentPreviewNetwork()) }
    DisposableEffect(connectivity, scope) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()

            override fun onLost(network: Network) = refresh()

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val classified = networkCapabilities.previewNetwork()
                scope.launch { networkState.value = classified }
            }

            private fun refresh() {
                scope.launch { networkState.value = connectivity.currentPreviewNetwork() }
            }
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connectivity.registerDefaultNetworkCallback(callback)
            } else {
                connectivity.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    callback,
                )
            }
            true
        }.getOrDefault(false)
        onDispose {
            if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
    }
    return networkState.value
}

private fun ConnectivityManager.currentPreviewNetwork(): PreviewNetwork {
    val active = activeNetwork ?: return PreviewNetwork.OFFLINE
    return getNetworkCapabilities(active)?.previewNetwork() ?: PreviewNetwork.OFFLINE
}

private fun NetworkCapabilities.previewNetwork(): PreviewNetwork =
    when {
        !hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> PreviewNetwork.OFFLINE
        // A television on wired Ethernet is every bit as safe for preview traffic as Wi-Fi.
        // NET_CAPABILITY_NOT_METERED also preserves that intent through a VPN transport.
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> PreviewNetwork.WIFI
        else -> PreviewNetwork.OTHER
    }
