@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.data.SettingsStore
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.subtitle.DirectionalSubtitleOutput
import java.io.IOException

internal data class VideoTrackConstraints(
    val maxWidth: Int,
    val maxHeight: Int,
    val maxBitrate: Int,
)

internal data class DiscoveryPreviewAudioPolicy(
    val handleAudioFocus: Boolean,
    val volume: Float,
)

private val discoveryPreviewAudioAttributes = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
    .build()

object PlayerFactory {
    fun create(context: Context, settings: SettingsStore): ExoPlayer {
        return create(context, settings.settings.value.bufferProfile) { settings.settings.value.diagnosticsEnabled }
    }

    fun create(context: Context, profile: BufferProfile, diagnosticsEnabled: () -> Boolean = { false }): ExoPlayer {
        val televisionDevice = isTelevisionDevice(context)
        val loadControl = loadControl(profile, constrainedStreaming = televisionDevice)
        return ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory(context, televisionDevice))
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector(context, televisionDevice))
            .setVideoChangeFrameRateStrategy(videoChangeFrameRateStrategy(context))
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .setMediaSourceFactory(PlaybackMediaSourceFactory(context, iptvExtractors(tapSubtitleCues = true)))
            .build()
            .apply {
                PlaybackRuntime.bind(this)
                setAudioAttributes(
                    AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                    true,
                )
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_NETWORK)
                addAnalyticsListener(PlaybackAnalyticsLogger { diagnosticsEnabled() || PlaybackTiming.enabled() })
            }
    }

    fun createTile(context: Context, spec: PlaybackSpec): ExoPlayer {
        val televisionDevice = isTelevisionDevice(context)
        return ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory(context, televisionDevice))
            .setLoadControl(loadControl(BufferProfile.LOW_LATENCY, multiviewTile = true, constrainedStreaming = televisionDevice))
            .setTrackSelector(trackSelector(context, televisionDevice, multiviewTile = true))
            .setMediaSourceFactory(PlaybackMediaSourceFactory(context, iptvExtractors(), streamKind = "multiview"))
            .build()
            .apply {
                setMediaItem(spec.toMediaItem(BufferProfile.LOW_LATENCY))
                volume = 0f
                prepare()
                playWhenReady = true
            }
    }

    /**
     * Creates the single route-scoped discovery player without starting a request.
     *
     * The caller owns media-item selection, listener registration, prepare/play, and release. The
     * per-item media-source factory reads request headers from each tagged [MediaItem], so this
     * player can be reused safely when focus moves between providers.
     */
    internal fun createDiscoveryPreview(context: Context, liveBufferProfile: BufferProfile? = null): ExoPlayer {
        val televisionDevice = isTelevisionDevice(context)
        val previewTrackSelector = DefaultTrackSelector(context).apply {
            setParameters(
                discoveryPreviewTrackSelectionParameters(buildUponParameters()),
            )
        }
        return ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory(context, televisionDevice))
            .setLoadControl(
                // Live previews can become full playback, so provision their normal buffer now.
                liveBufferProfile?.let { loadControl(it, constrainedStreaming = televisionDevice) }
                    ?: loadControl(discoveryPreviewLoadControlPolicy()),
            )
            .setTrackSelector(previewTrackSelector)
            .setVideoChangeFrameRateStrategy(videoChangeFrameRateStrategy(context))
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .setMediaSourceFactory(PlaybackMediaSourceFactory(context, iptvExtractors(), discoveryPreview = true))
            .build()
            .apply {
                // Keep focus handling enabled for the player's lifetime. Fire OS does not
                // reliably acquire focus when this flag is switched on after playback starts.
                setAudioAttributes(
                    discoveryPreviewAudioAttributes,
                    discoveryPreviewAudioPolicy(audible = false).handleAudioFocus,
                )
                parkDiscoveryPreviewAudio()
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_NETWORK)
            }
    }

    /** Lift preview quality limits without replacing the stream, buffer, or live position. */
    internal fun promoteDiscoveryPreview(context: Context, player: ExoPlayer, diagnosticsEnabled: () -> Boolean) {
        player.trackSelectionParameters = playbackTrackSelectionParameters(context, isTelevisionDevice(context))
        player.addAnalyticsListener(PlaybackAnalyticsLogger { diagnosticsEnabled() || PlaybackTiming.enabled() })
        PlaybackRuntime.bind(player)
    }

    private fun renderersFactory(context: Context, televisionDevice: Boolean): DefaultRenderersFactory =
        object : DefaultRenderersFactory(context) {
            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) {
                super.buildTextRenderers(context, DirectionalSubtitleOutput(output), outputLooper, extensionRendererMode, out)
            }
        }
            .setEnableDecoderFallback(decoderFallbackEnabled(televisionDevice))

    private fun trackSelector(context: Context, televisionDevice: Boolean, multiviewTile: Boolean = false): DefaultTrackSelector =
        DefaultTrackSelector(context).apply {
            parameters = playbackTrackSelectionParameters(context, televisionDevice, multiviewTile)
        }

    private fun playbackTrackSelectionParameters(
        context: Context,
        televisionDevice: Boolean,
        multiviewTile: Boolean = false,
    ): DefaultTrackSelector.Parameters =
        DefaultTrackSelector.Parameters.getDefaults(context).buildUpon().apply {
            videoTrackConstraints(televisionDevice, multiviewTile)?.let { constraints ->
                setMaxVideoSize(constraints.maxWidth, constraints.maxHeight)
                setMaxVideoBitrate(constraints.maxBitrate)
                setExceedVideoConstraintsIfNecessary(true)
            }
        }.build()

    private fun videoChangeFrameRateStrategy(context: Context): Int =
        if (isTelevisionDevice(context)) {
            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        } else {
            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        }

    private fun isTelevisionDevice(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        return mode == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun loadControl(
        profile: BufferProfile,
        multiviewTile: Boolean = false,
        constrainedStreaming: Boolean = false,
    ): DefaultLoadControl = loadControl(loadControlPolicy(profile, multiviewTile, constrainedStreaming))

    internal fun loadControl(policy: LoadControlPolicy): DefaultLoadControl {
        val durations = policy.durations
        return DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(
                durations.minBufferMs,
                durations.maxBufferMs,
                durations.bufferForPlaybackMs,
                durations.bufferForPlaybackAfterRebufferMs,
            )
            .setPrioritizeTimeOverSizeThresholdsForStreaming(policy.prioritizeTimeOverSizeThresholds)
            .apply { policy.targetBufferBytes?.let(::setTargetBufferBytes) }
            .build()
    }

    private fun httpDataSourceFactory(
        defaultHeaders: Map<String, String> = emptyMap(),
        live: Boolean = false,
    ): DefaultHttpDataSource.Factory {
        val userAgent = defaultHeaders.entries.firstOrNull { (name, _) -> name.equals("User-Agent", ignoreCase = true) }?.value
            ?: "OpenIPTV/0.1 Android"
        val requestHeaders = defaultHeaders.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        return DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            // A silent socket must fail, and be closed by the loader's own retry, before the 20 s
            // stall Retry or live recovery opens a second connection: the provider allows one.
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(if (live) LIVE_READ_TIMEOUT_MS else READ_TIMEOUT_MS)
            .setUserAgent(userAgent)
            .apply { if (requestHeaders.isNotEmpty()) setDefaultRequestProperties(requestHeaders) }
    }

    private fun observedHttpDataSourceFactory(
        context: Context,
        headers: Map<String, String>,
        spec: PlaybackSpec?,
        kind: String,
        streamTelemetry: Boolean = true,
    ): DataSource.Factory {
        val http = httpDataSourceFactory(headers, live = spec?.isLive == true)
        // Later opens of the same stream (container probing, seeks, reconnects) skip the provider redirector.
        val channel = spec?.takeIf { it.isLive && it.uri.isNotBlank() }
        val upstream = {
            val redirecting = RedirectReusingHttpDataSource(http.createDataSource(), headers, spec)
            if (channel == null) redirecting else LiveOffAirDetectingDataSource(redirecting, channel.uri, channel.mediaId)
        }
        if (!streamTelemetry) return DataSource.Factory { upstream() }
        val sink = runCatching {
            spec?.let {
                (context.applicationContext as? dev.mohamed.openiptv.OpenIptvApplication)?.container?.streamTelemetry?.sink(it.streamObservationSpec(), kind)
            }
        }.getOrNull() ?: return DataSource.Factory { upstream() }
        return DataSource.Factory { ObservedHttpDataSource(upstream(), sink) }
    }

    private class PlaybackMediaSourceFactory(
        context: Context,
        private val extractorsFactory: ExtractorsFactory,
        private val discoveryPreview: Boolean = false,
        private val streamKind: String = if (discoveryPreview) "preview" else "playback",
        private val streamTelemetry: Boolean = true,
    ) : MediaSource.Factory {
        private val appContext = context.applicationContext
        private var drmSessionManagerProvider: DrmSessionManagerProvider? = null
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null

        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
            this.drmSessionManagerProvider = drmSessionManagerProvider
            return this
        }

        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
            this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
            return this
        }

        override fun getSupportedTypes(): IntArray = delegate(emptyMap()).supportedTypes

        // An off-air clip fails on its first open; any retry would reopen it, so that check stays outermost.
        private fun loadErrorPolicy(): LoadErrorHandlingPolicy =
            LiveOffAirLoadErrorHandlingPolicy(loadErrorHandlingPolicy ?: PlaybackLoadErrorHandlingPolicy())

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val headers = mediaItem.playbackRequestHeaders(PlaybackRuntime.current.value)
            val config = mediaItem.localConfiguration
            val spec = (config?.tag as? PlaybackMediaItemTag)?.spec
                ?: PlaybackRuntime.current.value?.takeIf { it.matchesPlaybackMediaItem(mediaItem) }?.streamObservationSpec()
            if (mediaItem.takesIptvHlsBranch()) {
                return HlsMediaSource.Factory(DefaultDataSource.Factory(appContext,
                    observedHttpDataSourceFactory(appContext, headers, spec, streamKind, streamTelemetry)))
                    .setExtractorFactory(IptvHlsExtractorFactory())
                    .apply {
                        if (discoveryPreview && mediaItem.mediaId.startsWith("preview:")) {
                            setPlaylistParserFactory(PreviewHlsPlaylistParserFactory(appContext))
                        }
                        drmSessionManagerProvider?.let(::setDrmSessionManagerProvider)
                        setLoadErrorHandlingPolicy(loadErrorPolicy())
                    }
                    .createMediaSource(mediaItem)
            }
            // The player item's tag keeps no start position; the attempt's own spec has it.
            val resume = streamKind == "playback" && streamTelemetry &&
                PlaybackRuntime.current.value?.takeIf { it.matchesPlaybackMediaItem(mediaItem) }
                    ?.let { !it.isLive && it.startPositionMs > 0L } == true
            val source = delegate(headers, spec, resume).createMediaSource(mediaItem)
            return if (resume) ResumeKeyframeStartMediaSource(source) else source
        }

        private fun delegate(
            headers: Map<String, String>,
            spec: PlaybackSpec? = null,
            resume: Boolean = false,
        ): DefaultMediaSourceFactory =
            DefaultMediaSourceFactory(DefaultDataSource.Factory(appContext,
                observedHttpDataSourceFactory(appContext, headers, spec, streamKind, streamTelemetry)),
                if (resume) ResumeStartExtractorsFactory(extractorsFactory) else extractorsFactory)
                .apply {
                    drmSessionManagerProvider?.let(::setDrmSessionManagerProvider)
                    setLoadErrorHandlingPolicy(loadErrorPolicy())
                }
    }

    private fun iptvExtractors(tapSubtitleCues: Boolean = false): ExtractorsFactory =
        IptvExtractorsFactory(tapSubtitleCues = tapSubtitleCues)

    /**
     * Container headers only (Other versions): playback's request headers, extractors and
     * redirect reuse, without stream telemetry, since a header read is not a playback attempt.
     */
    internal fun headerReadMediaSourceFactory(context: Context): MediaSource.Factory =
        PlaybackMediaSourceFactory(context, iptvExtractors(), streamTelemetry = false)

    private class PlaybackAnalyticsLogger(
        private val diagnosticsEnabled: () -> Boolean,
    ) : AnalyticsListener {
        private val createdAtMs = SystemClock.elapsedRealtime()

        override fun onLoadStarted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            retryCount: Int,
        ) {
            if (!diagnosticsEnabled()) return
            log(
                "load started retry=$retryCount type=${mediaLoadData.dataType} track=${mediaLoadData.trackType} " +
                    "uri=${HttpClient.redact(loadEventInfo.uri.toString())}",
            )
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            if (!diagnosticsEnabled()) return
            log(
                "load completed type=${mediaLoadData.dataType} track=${mediaLoadData.trackType} " +
                    "durationMs=${loadEventInfo.loadDurationMs} bytes=${loadEventInfo.bytesLoaded} " +
                    "uri=${HttpClient.redact(loadEventInfo.uri.toString())}",
            )
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            error: IOException,
            wasCanceled: Boolean,
        ) {
            if (!diagnosticsEnabled()) return
            log(
                "load error canceled=$wasCanceled type=${mediaLoadData.dataType} track=${mediaLoadData.trackType} " +
                    "durationMs=${loadEventInfo.loadDurationMs} bytes=${loadEventInfo.bytesLoaded} " +
                    "uri=${HttpClient.redact(loadEventInfo.uri.toString())}: ${error.javaClass.simpleName}: ${HttpClient.redact(error.message.orEmpty())}",
            )
        }

        override fun onBandwidthEstimate(
            eventTime: AnalyticsListener.EventTime,
            totalLoadTimeMs: Int,
            totalBytesLoaded: Long,
            bitrateEstimate: Long,
        ) {
            if (!diagnosticsEnabled()) return
            log("bandwidth estimate=${bitrateEstimate / 1_000}kbps loadMs=$totalLoadTimeMs bytes=$totalBytesLoaded")
        }

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            if (!diagnosticsEnabled()) return
            log(
                "playback state=${state.playbackStateLabel()} positionMs=${eventTime.currentPlaybackPositionMs} " +
                    "bufferedMs=${eventTime.totalBufferedDurationMs}",
            )
        }

        override fun onRendererReadyChanged(
            eventTime: AnalyticsListener.EventTime,
            rendererIndex: Int,
            rendererTrackType: Int,
            isRendererReady: Boolean,
        ) {
            if (!diagnosticsEnabled()) return
            log(
                "renderer ready=$isRendererReady index=$rendererIndex track=$rendererTrackType " +
                    "positionMs=${eventTime.currentPlaybackPositionMs} bufferedMs=${eventTime.totalBufferedDurationMs}",
            )
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            if (!diagnosticsEnabled()) return
            log("audio format=${format.sampleMimeType} rate=${format.sampleRate} channels=${format.channelCount}")
        }

        override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) {
            if (!diagnosticsEnabled()) return
            log("playWhenReady=$playWhenReady reason=$reason")
        }

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
            if (!diagnosticsEnabled()) return
            val cause = error.cause
            val causeSummary = cause?.let {
                " cause=${it.javaClass.simpleName}: ${HttpClient.redact(it.message.orEmpty())}"
            }.orEmpty()
            log("player error=${error.errorCodeName}: ${HttpClient.redact(error.message.orEmpty())}$causeSummary")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (!diagnosticsEnabled()) return
            log("video decoder=$decoderName initMs=$initializationDurationMs")
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
        ) {
            if (!diagnosticsEnabled()) return
            log("video format=${format.diagnosticSummary()}")
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (!diagnosticsEnabled()) return
            log("video firstFrame renderTimeMs=$renderTimeMs")
        }

        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
            if (!diagnosticsEnabled() || droppedFrames <= 0) return
            log("video droppedFrames=$droppedFrames elapsedMs=$elapsedMs")
        }

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long,
        ) {
            if (!diagnosticsEnabled()) return
            log("audio underrun bufferSize=$bufferSize bufferMs=$bufferSizeMs elapsedSinceLastFeedMs=$elapsedSinceLastFeedMs")
        }

        private fun log(message: String) {
            if (!diagnosticsEnabled()) return
            Log.i(TAG, "t+${SystemClock.elapsedRealtime() - createdAtMs}ms $message")
        }
    }

    private fun Format.diagnosticSummary(): String =
        buildList {
            if (width > 0 && height > 0) add("${width}x$height")
            sampleMimeType?.takeIf(String::isNotBlank)?.let(::add)
            codecs?.takeIf(String::isNotBlank)?.let { add("codecs=$it") }
            if (bitrate > 0) add("${bitrate / 1_000}kbps")
        }.ifEmpty { listOf(id.orEmpty().ifBlank { "<unknown>" }) }.joinToString(" ")

    private fun Int.playbackStateLabel(): String =
        when (this) {
            Player.STATE_IDLE -> "idle"
            Player.STATE_BUFFERING -> "buffering"
            Player.STATE_READY -> "ready"
            Player.STATE_ENDED -> "ended"
            else -> toString()
        }

    private const val TAG = "OpenIPTV/Playback"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val LIVE_READ_TIMEOUT_MS = 10_000
}

/** A preview may need more than the tile byte target to reach playable A/V after a seek. */
internal fun discoveryPreviewLoadControlPolicy(): LoadControlPolicy =
    loadControlPolicy(BufferProfile.LOW_LATENCY, multiviewTile = true)
        .copy(prioritizeTimeOverSizeThresholds = true)

internal fun decoderFallbackEnabled(televisionDevice: Boolean): Boolean = !televisionDevice

internal fun discoveryPreviewTrackSelectionParameters(
    builder: DefaultTrackSelector.Parameters.Builder,
): DefaultTrackSelector.Parameters =
    builder
        .setMaxVideoSize(DISCOVERY_PREVIEW_MAX_WIDTH, DISCOVERY_PREVIEW_MAX_HEIGHT)
        .setMaxVideoBitrate(DISCOVERY_PREVIEW_MAX_BITRATE)
        // Adapt within the HD budget instead of pinning every preview to its lowest rendition.
        .setForceLowestBitrate(false)
        // Permit a single hardware HD rendition. The preview manifest/input-format guards
        // independently reject UHD and expensive software decoding before playback continues.
        .setExceedVideoConstraintsIfNecessary(true)
        .build()

internal fun discoveryPreviewAudioPolicy(audible: Boolean): DiscoveryPreviewAudioPolicy =
    DiscoveryPreviewAudioPolicy(handleAudioFocus = true, volume = if (audible) 1f else 0f)

internal fun ExoPlayer.parkDiscoveryPreviewAudio() {
    val policy = discoveryPreviewAudioPolicy(audible = false)
    // Pausing abandons audio focus while preserving the player's stable focus configuration.
    volume = policy.volume
    playWhenReady = false
}

internal fun ExoPlayer.activateDiscoveryPreviewAudio() {
    val policy = discoveryPreviewAudioPolicy(audible = true)
    // Playback already owns focus; expose the already-decoding audio track with the first frame.
    volume = policy.volume
}

internal fun videoTrackConstraints(televisionDevice: Boolean, multiviewTile: Boolean = false): VideoTrackConstraints? =
    when {
        multiviewTile -> VideoTrackConstraints(maxWidth = 1280, maxHeight = 720, maxBitrate = 4_000_000)
        televisionDevice -> VideoTrackConstraints(maxWidth = 1920, maxHeight = 1080, maxBitrate = 12_000_000)
        else -> null
    }
