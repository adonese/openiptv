package dev.mohamed.openiptv.playback

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.data.SettingsStore
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settings: SettingsStore
    private lateinit var repository: IptvRepository
    private var activeBufferProfile: BufferProfile = BufferProfile.BALANCED
    private var observedPlayer: Player? = null
    private var periodicCheckpointJob: Job? = null
    private var liveStreamRecoveryJob: Job? = null
    private val checkpointWriteMutex = Mutex()
    private var checkpointSessionKey: String? = null
    private var resumeCheckpointFloorMs: Long = 0L
    private var readySeen = false
    private lateinit var liveStreamRecovery: LiveStreamRecovery
    private val progressListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            liveStreamRecovery.onPlaybackChanged()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> readySeen = true
                Player.STATE_ENDED -> requestProgressCheckpoint(ended = true)
                Player.STATE_IDLE -> if (readySeen) requestProgressCheckpoint(ended = false)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying && readySeen) requestProgressCheckpoint(ended = false)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val spec = PlaybackRuntime.current.value
            val sessionFloorMs = spec?.let {
                if (checkpointSessionKey == it.checkpointSessionKey()) {
                    resumeCheckpointFloorMs
                } else {
                    it.resumeCheckpointMs.coerceAtLeast(0L)
                }
            } ?: 0L
            val explicitBackwardSeek = spec != null &&
                reason == Player.DISCONTINUITY_REASON_SEEK &&
                shouldReleaseResumeFloorForSeek(
                    explicitSeekMatched = PlaybackRuntime.consumeExplicitSeek(spec, newPosition.positionMs),
                    observedPositionMs = newPosition.positionMs,
                    resumeCheckpointFloorMs = sessionFloorMs,
                )
            requestProgressCheckpoint(ended = false, explicitBackwardSeek = explicitBackwardSeek)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val container = (application as OpenIptvApplication).container
        settings = container.settings
        repository = container.repository
        activeBufferProfile = settings.settings.value.bufferProfile
        val player = PlayerFactory.create(this, activeBufferProfile) { settings.settings.value.diagnosticsEnabled }
        session = MediaSession.Builder(this, player).build()
        liveStreamRecovery = LiveStreamRecovery(
            scope = serviceScope,
            snapshot = ::liveStreamRecoverySnapshot,
            reconnect = ::reconnectLiveStream,
            nowMs = SystemClock::elapsedRealtime,
            onExhausted = ::failLiveStream,
        )
        observeProgress(player)
        serviceScope.launch {
            settings.settings
                .map { it.bufferProfile }
                .distinctUntilChanged()
                .drop(1)
                .collect { replacePlayerForProfile(it) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        val currentSession = session ?: return null
        PlaybackRuntime.takeLivePreview()?.let { preview ->
            val oldPlayer = currentSession.player
            PlayerFactory.promoteDiscoveryPreview(this, preview) { settings.settings.value.diagnosticsEnabled }
            currentSession.player = preview
            observeProgress(preview)
            oldPlayer.release()
        }
        return currentSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        requestProgressCheckpoint(ended = observedPlayer?.playbackState == Player.STATE_ENDED)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val finalCheckpoint = progressCheckpoint(
            ended = observedPlayer?.playbackState == Player.STATE_ENDED,
            explicitBackwardSeek = false,
        )
        observedPlayer?.removeListener(progressListener)
        liveStreamRecovery.reset()
        observedPlayer = null
        periodicCheckpointJob?.cancel()
        liveStreamRecoveryJob?.cancel()
        serviceScope.cancel()
        if (finalCheckpoint != null) {
            runBlocking {
                try {
                    withTimeoutOrNull(FINAL_LOCAL_CHECKPOINT_TIMEOUT_MS) {
                        repository.updateHistory(
                            mediaId = finalCheckpoint.mediaId,
                            positionMs = finalCheckpoint.positionMs,
                            durationMs = finalCheckpoint.durationMs,
                            ended = finalCheckpoint.ended,
                            expectedBoundary = finalCheckpoint.boundary,
                            expectedSnapshot = finalCheckpoint.sourceSnapshot,
                        )
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // Account switching intentionally invalidates the captured playback boundary.
                } catch (error: Exception) {
                    Log.w(TAG, "Final playback checkpoint was not saved (${error.javaClass.simpleName})")
                }
            }
        }
        session?.run { player.release(); release() }
        session = null
        PlaybackRuntime.clear()
        super.onDestroy()
    }

    private fun replacePlayerForProfile(profile: BufferProfile) {
        if (profile == activeBufferProfile) return
        val currentSession = session ?: return
        val oldPlayer = currentSession.player
        val mediaItems = List(oldPlayer.mediaItemCount) { index -> oldPlayer.getMediaItemAt(index) }
        val currentIndex = restoredMediaItemIndex(oldPlayer.currentMediaItemIndex, mediaItems.size)
        val currentPosition = restoredPlaybackPositionMs(oldPlayer.currentPosition)
        val playWhenReady = oldPlayer.playWhenReady
        val repeatMode = oldPlayer.repeatMode
        val shuffleModeEnabled = oldPlayer.shuffleModeEnabled
        val trackSelectionParameters = oldPlayer.trackSelectionParameters
        val activeSpec = PlaybackRuntime.current.value
        val activeCapabilities = activeSpec?.classifyPlaybackCapabilities(oldPlayer.observePlaybackTimeline(activeSpec))

        val newPlayer = PlayerFactory.create(this, profile) { settings.settings.value.diagnosticsEnabled }
        newPlayer.repeatMode = repeatMode
        newPlayer.shuffleModeEnabled = shuffleModeEnabled
        newPlayer.trackSelectionParameters = trackSelectionParameters
        when {
            activeSpec != null && shouldRestorePositionOnPlayerReplacement(activeCapabilities) ->
                newPlayer.setMediaItem(activeSpec.toMediaItem(profile), currentPosition)
            activeSpec != null -> newPlayer.setMediaItem(activeSpec.toMediaItem(profile))
            mediaItems.isNotEmpty() -> newPlayer.setMediaItems(mediaItems, currentIndex, currentPosition)
        }
        if (newPlayer.mediaItemCount > 0) {
            newPlayer.prepare()
        }
        newPlayer.playWhenReady = playWhenReady
        currentSession.player = newPlayer
        observeProgress(newPlayer)
        oldPlayer.release()
        activeBufferProfile = profile
    }

    private fun observeProgress(player: Player) {
        observedPlayer?.removeListener(progressListener)
        liveStreamRecovery.reset()
        observedPlayer = player
        player.addListener(progressListener)
        liveStreamRecoveryJob?.cancel()
        liveStreamRecoveryJob = serviceScope.launch {
            while (isActive) {
                delay(1_000L)
                liveStreamRecovery.onPlaybackChanged()
            }
        }
        periodicCheckpointJob?.cancel()
        periodicCheckpointJob = serviceScope.launch {
            while (isActive) {
                delay(SERVICE_PROGRESS_CHECKPOINT_INTERVAL_MS)
                requestProgressCheckpoint(ended = false)
            }
        }
    }

    private fun liveStreamRecoverySnapshot(): LiveStreamRecoverySnapshot? {
        val player = observedPlayer ?: return null
        val spec = PlaybackRuntime.current.value ?: return null
        val item = player.currentMediaItem ?: return null
        if (!spec.matchesPlaybackMediaItem(item)) return null
        val capabilities = spec.classifyPlaybackCapabilities(player.observePlaybackTimeline(spec))
        return LiveStreamRecoverySnapshot(
            sessionKey = spec.checkpointSessionKey(),
            catalogIsLive = spec.isLive,
            correctedLiveCatalogHint = capabilities.correctedLiveCatalogHint,
            playbackState = player.playbackState,
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            positionMs = player.currentPosition,
            playbackSuppressed = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            hasPlayerError = player.playerError != null,
            recoverableBufferStall = player.playerError.isRecoverableBufferStall(),
        )
    }

    private fun reconnectLiveStream(attempt: Int) {
        val player = observedPlayer ?: return
        if (liveStreamRecoverySnapshot()?.canRecover != true) return
        val item = player.currentMediaItem ?: return
        Log.i(TAG, "Live stream stopped progressing; reconnecting attempt=$attempt state=${player.playbackState}")
        // Seeking can replay the exhausted buffer. Replacing the item opens a fresh connection
        // from the original URL and preserves its provider headers and live configuration.
        player.setMediaItem(item)
        player.prepare()
        player.play()
    }

    private fun failLiveStream() {
        val player = observedPlayer ?: return
        if (liveStreamRecoverySnapshot()?.canRecover != true) return
        val spec = PlaybackRuntime.current.value ?: return
        PlaybackRuntime.reportLiveRecoveryFailure(spec)
        player.pause()
        player.stop()
        Log.w(TAG, "Live stream recovery exhausted; waiting for an explicit retry")
    }

    private fun requestProgressCheckpoint(
        ended: Boolean,
        explicitBackwardSeek: Boolean = false,
    ) {
        val checkpoint = progressCheckpoint(ended, explicitBackwardSeek) ?: return
        serviceScope.launch { persist(checkpoint) }
    }

    private fun progressCheckpoint(
        ended: Boolean,
        explicitBackwardSeek: Boolean,
    ): ServiceProgressCheckpoint? {
        val player = observedPlayer ?: return null
        val spec = PlaybackRuntime.current.value ?: return null
        val currentItem = player.currentMediaItem ?: return null
        if (!spec.matchesPlaybackMediaItem(currentItem)) return null
        val boundary = spec.capturedProgressBoundary() ?: return null
        val sessionKey = spec.checkpointSessionKey()
        if (checkpointSessionKey != sessionKey) {
            checkpointSessionKey = sessionKey
            resumeCheckpointFloorMs = spec.resumeCheckpointMs.coerceAtLeast(0L)
            readySeen = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED
        }
        val observedPositionMs = checkpointObservedPositionMs(
            playerPositionMs = player.currentPosition,
            pendingExplicitSeekTargetMs = PlaybackRuntime.pendingExplicitSeekTarget(spec),
        )
        resumeCheckpointFloorMs = updatedResumeCheckpointFloorMs(
            currentFloorMs = resumeCheckpointFloorMs,
            observedPositionMs = observedPositionMs,
            explicitBackwardSeek = explicitBackwardSeek,
        )
        val capabilities = spec.classifyPlaybackCapabilities(player.observePlaybackTimeline(spec))
        if (!spec.durableProgressAllowed || !capabilities.supportsDurableProgress) return null
        val durationMs = player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: return null
        val positionMs = durableCheckpointPositionMs(observedPositionMs, resumeCheckpointFloorMs)
            .coerceAtMost(durationMs)
        val checkpointEnded = effectiveCheckpointEnded(ended, player.playbackState)
        if (!checkpointEnded && positionMs <= 0L) return null
        return ServiceProgressCheckpoint(
            mediaId = spec.mediaId,
            positionMs = positionMs,
            durationMs = durationMs,
            ended = checkpointEnded,
            boundary = boundary,
            sourceSnapshot = spec.progressSourceSnapshot,
        )
    }

    private suspend fun persist(checkpoint: ServiceProgressCheckpoint) {
        checkpointWriteMutex.withLock {
            try {
                repository.updateHistory(
                    mediaId = checkpoint.mediaId,
                    positionMs = checkpoint.positionMs,
                    durationMs = checkpoint.durationMs,
                    ended = checkpoint.ended,
                    expectedBoundary = checkpoint.boundary,
                    expectedSnapshot = checkpoint.sourceSnapshot,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Playback checkpoint was not saved (${error.javaClass.simpleName})")
            }
        }
    }

    private data class ServiceProgressCheckpoint(
        val mediaId: String,
        val positionMs: Long,
        val durationMs: Long,
        val ended: Boolean,
        val boundary: PersonalizationBoundary,
        val sourceSnapshot: PlaybackProgressSourceSnapshot?,
    )

    private companion object {
        const val TAG = "OpenIPTV/Playback"
        const val FINAL_LOCAL_CHECKPOINT_TIMEOUT_MS = 750L
    }
}

internal fun PlaybackSpec.capturedProgressBoundary(): PersonalizationBoundary? =
    progressAccountNamespace.takeIf(String::isNotBlank)?.let { namespace ->
        PersonalizationBoundary(namespace, progressAccountEpoch).takeIf { progressAccountEpoch >= 0L }
    }

internal fun PlaybackSpec.checkpointSessionKey(): String =
    "${mediaId}\u0000${playbackAttempt}\u0000${uri}\u0000${progressAccountNamespace}\u0000${progressAccountEpoch}"

internal fun effectiveCheckpointEnded(requestedEnded: Boolean, playbackState: Int): Boolean =
    requestedEnded || playbackState == Player.STATE_ENDED

internal fun restoredMediaItemIndex(currentIndex: Int, itemCount: Int): Int =
    if (itemCount > 0) currentIndex.coerceIn(0, itemCount - 1) else 0

internal fun restoredPlaybackPositionMs(positionMs: Long): Long = positionMs.coerceAtLeast(0L)

internal fun shouldRestorePositionOnPlayerReplacement(capabilities: PlaybackCapabilities?): Boolean =
    capabilities?.canSeekWithinSession == true
