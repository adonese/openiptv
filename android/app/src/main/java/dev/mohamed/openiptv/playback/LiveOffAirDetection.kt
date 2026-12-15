@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.annotation.SuppressLint
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.isLiveOffAirRedirect
import dev.mohamed.openiptv.domain.liveOffAirAt
import dev.mohamed.openiptv.domain.withLiveOffAirAt
import java.io.IOException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The player runs behind a MediaController, which keeps a PlaybackException's code and message but
 * not its cause's type. A custom code is the only signal that reliably reaches the player screen.
 */
internal const val LIVE_OFF_AIR_ERROR_CODE = PlaybackException.CUSTOM_ERROR_CODE_BASE + 1

/** A live channel answered with its provider's fixed "nothing on" clip instead of a stream. */
@SuppressLint("WrongConstant")
internal class LiveOffAirException : DataSourceException("Live channel has no event on", null, LIVE_OFF_AIR_ERROR_CODE)

internal fun PlaybackException?.isLiveOffAir(): Boolean = this?.errorCode == LIVE_OFF_AIR_ERROR_CODE

private fun Throwable?.causedByLiveOffAir(): Boolean =
    generateSequence(this) { it.cause }.take(8).any { it is LiveOffAirException }

/** What this device last saw on one live channel: its fixed clip, or a real stream. */
internal data class LiveOffAirObservation(val mediaId: String, val observedAt: Long, val offAir: Boolean)

/** Applies a newer observation over the mark the entry already carries (e.g. from the catalog). */
internal fun MediaEntry.withLiveOffAirObservation(observation: LiveOffAirObservation): MediaEntry {
    if (!isLive || id != observation.mediaId) return this
    val markedAt = liveOffAirAt()
    return if (observation.offAir) {
        if (markedAt != null && markedAt >= observation.observedAt) this else withLiveOffAirAt(observation.observedAt)
    } else {
        if (markedAt != null && markedAt > observation.observedAt) this else withLiveOffAirAt(null)
    }
}

/**
 * Process-wide record of the latest observation per live channel. The playback service, previews and
 * tiles share the app process, so the detector writes here and every list overlays it.
 */
internal class LiveOffAirMarks(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val lock = Any()
    private val latest = object : LinkedHashMap<String, LiveOffAirObservation>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LiveOffAirObservation>?): Boolean =
            size > maxEntries
    }
    private val mutableChanges = MutableSharedFlow<LiveOffAirObservation>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val changes: SharedFlow<LiveOffAirObservation> = mutableChanges.asSharedFlow()

    fun record(mediaId: String, offAir: Boolean, at: Long) {
        if (mediaId.isBlank()) return
        val observation = LiveOffAirObservation(mediaId, at, offAir)
        synchronized(lock) {
            val previous = latest[mediaId]
            if (previous != null && previous.observedAt > at) return
            latest[mediaId] = observation
        }
        // Lists apply this without a reload; an unchanged entry keeps its instance.
        mutableChanges.tryEmit(observation)
    }

    fun overlay(entry: MediaEntry): MediaEntry {
        if (!entry.isLive) return entry
        val observation = synchronized(lock) { latest[entry.id] } ?: return entry
        return entry.withLiveOffAirObservation(observation)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        val shared = LiveOffAirMarks()
    }
}

/** Only the first open of the channel's own address is judged; probes, seeks and segments are not. */
internal fun isLiveChannelOpen(channelUrl: String, requestUrl: String, position: Long): Boolean =
    requestUrl == channelUrl && position == 0L

/** The decision behind [LiveOffAirDetectingDataSource]: a finite file behind a redirect off the stream. */
internal fun isLiveOffAirOpen(channelUrl: String, requestUrl: String, position: Long, length: Long, resolvedUrl: String?): Boolean =
    isLiveChannelOpen(channelUrl, requestUrl, position) && length != C.LENGTH_UNSET.toLong() &&
        isLiveOffAirRedirect(channelUrl, resolvedUrl)

/**
 * Judges the first open of a live channel's own address. A finite file reached through a redirect
 * that leaves the stream's path is the provider's placeholder: the connection is released at once
 * (the account may allow only one) and playback fails with [LIVE_OFF_AIR_ERROR_CODE]. Probes, seeks
 * and HLS segment requests are passed through untouched.
 */
internal class LiveOffAirDetectingDataSource(
    private val upstream: HttpDataSource,
    private val channelUrl: String,
    private val mediaId: String,
    private val marks: LiveOffAirMarks = LiveOffAirMarks.shared,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : HttpDataSource by upstream {
    private var placeholderUri: Uri? = null
    private var placeholderResponseCode = -1

    override fun open(dataSpec: DataSpec): Long {
        placeholderUri = null
        val length = upstream.open(dataSpec)
        val requestUrl = dataSpec.uri.toString()
        if (!isLiveChannelOpen(channelUrl, requestUrl, dataSpec.position)) return length
        val resolved = upstream.uri
        if (isLiveOffAirOpen(channelUrl, requestUrl, dataSpec.position, length, resolved?.toString())) {
            placeholderUri = resolved
            placeholderResponseCode = upstream.responseCode
            try {
                upstream.close()
            } catch (_: IOException) {
            }
            marks.record(mediaId, offAir = true, at = nowMs())
            throw LiveOffAirException()
        }
        marks.record(mediaId, offAir = false, at = nowMs())
        return length
    }

    // Telemetry reads the placeholder's address after the failed open.
    override fun getUri(): Uri? = placeholderUri ?: upstream.uri

    override fun getResponseCode(): Int = if (placeholderUri != null) placeholderResponseCode else upstream.responseCode

    override fun close() {
        placeholderUri = null
        upstream.close()
    }
}

/** The clip will not turn into a stream on retry; fail on the first attempt instead of reconnecting. */
internal class LiveOffAirLoadErrorHandlingPolicy(
    private val delegate: LoadErrorHandlingPolicy = PlaybackLoadErrorHandlingPolicy(),
) : LoadErrorHandlingPolicy {
    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): LoadErrorHandlingPolicy.FallbackSelection? =
        if (loadErrorInfo.exception.causedByLiveOffAir()) null
        else delegate.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (loadErrorInfo.exception.causedByLiveOffAir()) C.TIME_UNSET else delegate.getRetryDelayMsFor(loadErrorInfo)

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = delegate.getMinimumLoadableRetryCount(dataType)

    override fun onLoadTaskConcluded(loadTaskId: Long) = delegate.onLoadTaskConcluded(loadTaskId)
}
