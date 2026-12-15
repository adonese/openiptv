package dev.mohamed.openiptv.playback

import androidx.media3.common.Player
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.net.URI

/** What the viewer experienced in one playback attempt; sent once when the attempt ends. */
internal data class PlaybackSessionSummary(
    val startKind: String,
    val container: String,
    val outcome: String,
    val errorCode: String,
    val requestedAtMs: Long,
    val endedAtMs: Long,
    val prepareMs: Long?,
    val firstFrameMs: Long?,
    val playedMs: Long,
    val stallCount: Int,
    val stallMs: Long,
    val longestStallMs: Long,
    val seekWaitCount: Int,
    val seekWaitMs: Long,
)

/**
 * Measures one playback attempt on the monotonic clock, from the moment playback was requested:
 * the wait for the first frame, then stalls (buffering while the viewer expects motion, not
 * caused by their own seek). Not thread-safe; feed it from the player's main-thread listener.
 */
internal class PlaybackSessionQuality(
    private val requestedElapsedMs: Long,
    private val startKind: String,
    private val container: String,
) {
    private var firstFrameElapsedMs: Long? = null
    private var playWhenReady = true
    private var playingSinceMs: Long? = null
    private var playedMs = 0L
    private var bufferingSinceMs: Long? = null
    private var bufferingAfterSeek = false
    private var lastSeekElapsedMs: Long? = null
    private var stallCount = 0
    private var stallMs = 0L
    private var longestStallMs = 0L
    private var seekWaitCount = 0
    private var seekWaitMs = 0L
    private var errorCode = ""
    private var finished = false

    val hasFirstFrame: Boolean get() = firstFrameElapsedMs != null

    fun onFirstFrame(nowMs: Long) {
        if (finished || firstFrameElapsedMs != null) return
        firstFrameElapsedMs = nowMs.coerceAtLeast(requestedElapsedMs)
    }

    fun onPlayWhenReadyChanged(value: Boolean, nowMs: Long) {
        if (finished) return
        playWhenReady = value
        // A pause during buffering is the viewer's choice; the wait so far still counts.
        if (!value) endBuffering(nowMs)
    }

    fun onPlayingChanged(playing: Boolean, nowMs: Long) {
        if (finished) return
        accruePlayed(nowMs)
        playingSinceMs = if (playing) nowMs else null
    }

    fun onSeek(nowMs: Long) {
        if (finished || firstFrameElapsedMs == null) return
        if (bufferingSinceMs != null) {
            // A seek during a stall ends that stall; what follows is the seek's own wait.
            endBuffering(nowMs)
            bufferingSinceMs = nowMs
            bufferingAfterSeek = true
        } else {
            lastSeekElapsedMs = nowMs
        }
    }

    fun onPlaybackStateChanged(state: Int, nowMs: Long) {
        if (finished) return
        when (state) {
            Player.STATE_BUFFERING -> {
                if (firstFrameElapsedMs == null || bufferingSinceMs != null || !playWhenReady) return
                bufferingSinceMs = nowMs
                // A seek into buffered video never buffers; only a wait that follows it closely is its own.
                bufferingAfterSeek = lastSeekElapsedMs?.let { nowMs - it in 0L..SEEK_BUFFERING_WINDOW_MS } == true
                lastSeekElapsedMs = null
            }
            Player.STATE_READY -> endBuffering(nowMs)
            Player.STATE_ENDED, Player.STATE_IDLE -> endBuffering(nowMs)
        }
    }

    fun onError(code: String, nowMs: Long) {
        if (finished) return
        if (errorCode.isEmpty()) errorCode = code.safePlaybackSessionErrorCode()
        accruePlayed(nowMs)
        playingSinceMs = null
        endBuffering(nowMs)
    }

    /**
     * What [finish] would return now, without ending the attempt: the app is going to the
     * background, where Fire OS may end the process before the attempt ends.
     */
    fun snapshot(nowElapsedMs: Long, nowWallMs: Long, preparedElapsedMs: Long?): PlaybackSessionSummary? {
        if (finished) return null
        val copy = PlaybackSessionQuality(requestedElapsedMs, startKind, container)
        copy.firstFrameElapsedMs = firstFrameElapsedMs
        copy.playWhenReady = playWhenReady
        copy.playingSinceMs = playingSinceMs
        copy.playedMs = playedMs
        copy.bufferingSinceMs = bufferingSinceMs
        copy.bufferingAfterSeek = bufferingAfterSeek
        copy.lastSeekElapsedMs = lastSeekElapsedMs
        copy.stallCount = stallCount
        copy.stallMs = stallMs
        copy.longestStallMs = longestStallMs
        copy.seekWaitCount = seekWaitCount
        copy.seekWaitMs = seekWaitMs
        copy.errorCode = errorCode
        return copy.finish(nowElapsedMs, nowWallMs, preparedElapsedMs)
    }

    /** Returns the summary once; later calls return null. A viewer leaving mid-stall counts that stall. */
    fun finish(nowElapsedMs: Long, nowWallMs: Long, preparedElapsedMs: Long?): PlaybackSessionSummary? {
        if (finished) return null
        accruePlayed(nowElapsedMs)
        playingSinceMs = null
        endBuffering(nowElapsedMs)
        finished = true
        val elapsedSinceRequest = (nowElapsedMs - requestedElapsedMs).coerceIn(0L, MAX_SESSION_SPAN_MS)
        val firstFrame = firstFrameElapsedMs
        return PlaybackSessionSummary(
            startKind = startKind,
            container = container,
            outcome = when {
                firstFrame != null -> "started"
                errorCode.isNotEmpty() -> "failed"
                else -> "abandoned"
            },
            errorCode = errorCode,
            requestedAtMs = nowWallMs - elapsedSinceRequest,
            endedAtMs = nowWallMs,
            prepareMs = preparedElapsedMs
                ?.takeIf { it >= requestedElapsedMs && it <= nowElapsedMs }
                ?.let { it - requestedElapsedMs },
            firstFrameMs = firstFrame?.let { (it - requestedElapsedMs).coerceIn(0L, elapsedSinceRequest) },
            playedMs = playedMs.coerceIn(0L, MAX_SESSION_SPAN_MS),
            stallCount = stallCount,
            stallMs = stallMs.coerceAtMost(MAX_SESSION_SPAN_MS),
            longestStallMs = longestStallMs.coerceAtMost(stallMs.coerceAtMost(MAX_SESSION_SPAN_MS)),
            seekWaitCount = seekWaitCount,
            seekWaitMs = seekWaitMs.coerceAtMost(MAX_SESSION_SPAN_MS),
        )
    }

    private fun accruePlayed(nowMs: Long) {
        val since = playingSinceMs ?: return
        playedMs += (nowMs - since).coerceAtLeast(0L)
        playingSinceMs = nowMs
    }

    private fun endBuffering(nowMs: Long) {
        val since = bufferingSinceMs ?: return
        bufferingSinceMs = null
        val waitedMs = (nowMs - since).coerceAtLeast(0L)
        if (bufferingAfterSeek) {
            seekWaitCount++
            seekWaitMs += waitedMs
        } else if (waitedMs >= MIN_VISIBLE_STALL_MS) {
            stallCount++
            stallMs += waitedMs
            longestStallMs = maxOf(longestStallMs, waitedMs)
        }
        bufferingAfterSeek = false
    }

    companion object {
        /** Shorter buffering is not a visible freeze. */
        const val MIN_VISIBLE_STALL_MS = 250L
        const val SEEK_BUFFERING_WINDOW_MS = 1_000L
        const val MAX_SESSION_SPAN_MS = 7L * 24 * 60 * 60 * 1000
    }
}

internal fun PlaybackSpec.playbackSessionStartKind(): String = when {
    isLive -> "live"
    nextEpisodeHandoff -> "next_episode"
    startPositionMs > 0L -> "resume"
    else -> "beginning"
}

/** The stream's file extension (mp4, mkv, ts, m3u8…), or empty; never any other part of the URL. */
internal fun PlaybackSpec.playbackSessionContainer(): String =
    runCatching { URI(uri).path.orEmpty() }.getOrDefault("")
        .substringAfterLast('/')
        .substringAfterLast('.', "")
        .lowercase()
        .takeIf { it.matches(CONTAINER_PATTERN) }
        .orEmpty()

private val CONTAINER_PATTERN = Regex("^[a-z0-9]{1,8}$")

/** category:code[:http status], e.g. http:io_bad_http_status:404. */
internal fun SafePlaybackFailure.playbackSessionErrorCode(): String =
    listOfNotNull(category, code, httpStatus?.toString()).joinToString(":").safePlaybackSessionErrorCode()

internal fun String.safePlaybackSessionErrorCode(): String =
    map { if (it.isLetterOrDigit() && it.code < 128 || it in "_.:-") it else '_' }.joinToString("").take(128)
