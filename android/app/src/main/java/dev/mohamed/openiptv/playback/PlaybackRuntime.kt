package dev.mohamed.openiptv.playback

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object PlaybackRuntime {
    private data class ExplicitSeek(
        val mediaId: String,
        val playbackAttempt: Long,
        val targetMs: Long,
        val expiresAtElapsedRealtimeMs: Long,
    )

    private val _current = MutableStateFlow<PlaybackSpec?>(null)
    private val _liveRecoveryFailure = MutableStateFlow<String?>(null)
    internal val liveRecoveryFailure: StateFlow<String?> = _liveRecoveryFailure
    private var player = WeakReference<Player>(null)
    private var explicitSeek: ExplicitSeek? = null
    private var livePreview: ((PlaybackSpec) -> ExoPlayer?)? = null
    private var pendingLivePreview: ExoPlayer? = null
    private var continuedPreviewRequest: PlaybackMediaRequestKey? = null
    private var generation = 0L
    private val preparedAttempts = object : LinkedHashMap<Long, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean = size > 8
    }
    private val reportedSessions = object : LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean = size > 32
    }
    val current: StateFlow<PlaybackSpec?> = _current
    fun bind(player: Player) { this.player = WeakReference(player) }

    /** The bound main player's position; call on the main thread. Null when no player is bound. */
    internal fun positionMs(): Long? = player.get()?.currentPosition?.coerceAtLeast(0L)

    /** Whether the bound player is advancing its position now (not paused, buffering or ended). */
    internal fun isPlaying(): Boolean = player.get()?.isPlaying == true

    /** The browse route owns its preview until an explicit matching playback request takes it. */
    internal fun registerLivePreview(transfer: (PlaybackSpec) -> ExoPlayer?): () -> Unit {
        livePreview = transfer
        return { if (livePreview === transfer) livePreview = null }
    }

    @Synchronized
    fun set(spec: PlaybackSpec) {
        generation++
        EmbeddedSubtitleCues.reset(generation)
        discardPendingLivePreview()
        pendingLivePreview = livePreview?.invoke(spec)
        continuedPreviewRequest = null
        explicitSeek = null
        _liveRecoveryFailure.value = null
        _current.value = spec
    }

    /** When the controller started loading [playbackAttempt]; read once the attempt ends. */
    @Synchronized
    internal fun markPrepared(playbackAttempt: Long, elapsedRealtimeMs: Long) {
        // Kept for a few attempts: the next episode prepares before the last one's summary is written.
        if (playbackAttempt != 0L) preparedAttempts.putIfAbsent(playbackAttempt, elapsedRealtimeMs)
    }

    @Synchronized
    internal fun preparedElapsedMs(playbackAttempt: Long): Long? = preparedAttempts[playbackAttempt]

    /** True once per attempt, so a recreated player screen cannot report the same attempt twice. */
    @Synchronized
    internal fun claimSessionReport(playbackAttempt: Long): Boolean =
        playbackAttempt != 0L && reportedSessions.put(playbackAttempt, true) == null

    /** Capture before posting teardown: reopening even the same stream owns a new generation. */
    @Synchronized
    internal fun currentGeneration(): Long = generation

    @Synchronized
    internal fun stopAndClearIfCurrent(expectedGeneration: Long): Boolean {
        if (generation != expectedGeneration) return false
        pendingLivePreview?.stop()
        if (generation != expectedGeneration) return false
        val closingPlayer = player.get()
        closingPlayer?.stop()
        // Player callbacks can synchronously publish another playback request on the same player.
        if (generation != expectedGeneration) return false
        closingPlayer?.clearMediaItems()
        if (generation != expectedGeneration) return false
        clear()
        return true
    }

    @Synchronized
    internal fun reportLiveRecoveryFailure(spec: PlaybackSpec) {
        val key = spec.checkpointSessionKey()
        if (_current.value?.checkpointSessionKey() == key) _liveRecoveryFailure.value = key
    }

    internal fun takeLivePreview(): ExoPlayer? {
        val preview = pendingLivePreview ?: return null
        if (preview.playerError != null ||
            preview.playbackState == Player.STATE_IDLE || preview.playbackState == Player.STATE_ENDED
        ) {
            discardPendingLivePreview()
            return null
        }
        pendingLivePreview = null
        continuedPreviewRequest = _current.value?.playbackMediaRequestKey()
        return preview
    }

    /** True when [set] handed an already-loading browse preview to this playback request. */
    @Synchronized
    internal fun hasPendingLivePreview(): Boolean = pendingLivePreview != null

    internal fun discardPendingLivePreview() {
        pendingLivePreview?.release()
        pendingLivePreview = null
    }

    internal fun consumeLivePreviewContinuation(spec: PlaybackSpec): Boolean {
        val request = continuedPreviewRequest
        continuedPreviewRequest = null
        return request != null && request == spec.playbackMediaRequestKey()
    }
    @Synchronized
    fun markExplicitSeek(spec: PlaybackSpec, targetMs: Long) {
        explicitSeek = ExplicitSeek(
            mediaId = spec.mediaId,
            playbackAttempt = spec.playbackAttempt,
            targetMs = targetMs.coerceAtLeast(0L),
            expiresAtElapsedRealtimeMs = SystemClock.elapsedRealtime() + EXPLICIT_SEEK_MARKER_LIFETIME_MS,
        )
    }
    @Synchronized
    internal fun pendingExplicitSeekTarget(spec: PlaybackSpec): Long? {
        val marker = explicitSeek ?: return null
        if (
            marker.mediaId != spec.mediaId ||
            marker.playbackAttempt != spec.playbackAttempt ||
            marker.expiresAtElapsedRealtimeMs < SystemClock.elapsedRealtime()
        ) {
            explicitSeek = null
            return null
        }
        return marker.targetMs
    }
    @Synchronized
    internal fun consumeExplicitSeek(spec: PlaybackSpec, observedPositionMs: Long): Boolean {
        val marker = explicitSeek.also { explicitSeek = null } ?: return false
        val observedMs = observedPositionMs.coerceAtLeast(0L)
        val distanceMs = if (marker.targetMs >= observedMs) {
            marker.targetMs - observedMs
        } else {
            observedMs - marker.targetMs
        }
        return marker.mediaId == spec.mediaId &&
            marker.playbackAttempt == spec.playbackAttempt &&
            marker.expiresAtElapsedRealtimeMs >= SystemClock.elapsedRealtime() &&
            distanceMs <= EXPLICIT_SEEK_POSITION_TOLERANCE_MS
    }
    fun stopPlayer() {
        pendingLivePreview?.stop()
        player.get()?.let {
            it.stop()
            it.clearMediaItems()
        }
    }
    @Synchronized
    fun clear() {
        generation++
        discardPendingLivePreview()
        continuedPreviewRequest = null
        explicitSeek = null
        _liveRecoveryFailure.value = null
        _current.value = null
    }

    private const val EXPLICIT_SEEK_MARKER_LIFETIME_MS = 2_000L
    private const val EXPLICIT_SEEK_POSITION_TOLERANCE_MS = 2_000L
}
