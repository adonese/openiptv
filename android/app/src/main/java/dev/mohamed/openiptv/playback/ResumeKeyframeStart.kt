@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import androidx.media3.common.StreamKey
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/** A resume shows at most this much it already played, to start on a keyframe. */
internal const val RESUME_KEYFRAME_MAX_REWIND_US = 10_000_000L

/**
 * Where a play that starts at [positionUs] begins: the keyframe at or before it ([keyframeUs]) when
 * that is close, so the first picture needs no decoding ahead to the exact saved frame. Never 0: a
 * start at 0 is not a seek, and [ResumeStartExtractor] waits for that seek's cancel.
 */
internal fun resumeKeyframeStartUs(positionUs: Long, keyframeUs: Long): Long =
    if (keyframeUs in 1L..positionUs && positionUs - keyframeUs <= RESUME_KEYFRAME_MAX_REWIND_US) {
        keyframeUs
    } else {
        positionUs
    }

/**
 * Media3 starts a play exactly at its start position: it loads from the keyframe before it and
 * decodes, without showing, every frame up to the saved one (measured 0.4-1.4 s on the Stick's
 * resumes). Seek parameters apply only to later seeks, so this moves the start itself. Later seeks
 * and track changes are untouched.
 */
internal class ResumeKeyframeStartMediaSource(mediaSource: MediaSource) : WrappingMediaSource(mediaSource) {
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        ResumeKeyframeStartMediaPeriod(super.createPeriod(id, allocator, startPositionUs))

    override fun releasePeriod(mediaPeriod: MediaPeriod) =
        super.releasePeriod((mediaPeriod as ResumeKeyframeStartMediaPeriod).wrapped)
}

internal class ResumeKeyframeStartMediaPeriod(val wrapped: MediaPeriod) : MediaPeriod, MediaPeriod.Callback {
    private var callback: MediaPeriod.Callback? = null
    private var firstSelection = true

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        this.callback = callback
        wrapped.prepare(this, positionUs)
    }

    override fun onPrepared(mediaPeriod: MediaPeriod) {
        callback?.onPrepared(this)
    }

    override fun onContinueLoadingRequested(source: MediaPeriod) {
        callback?.onContinueLoadingRequested(this)
    }

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        // The first selection after preparing carries the start position; the player adopts the
        // position returned here as where playback begins.
        val startUs = if (firstSelection && positionUs > 0L) {
            resumeKeyframeStartUs(positionUs, wrapped.getAdjustedSeekPositionUs(positionUs, SeekParameters.PREVIOUS_SYNC))
        } else {
            positionUs
        }
        firstSelection = false
        return wrapped.selectTracks(selections, mayRetainStreamFlags, streams, streamResetFlags, startUs)
    }

    override fun maybeThrowPrepareError() = wrapped.maybeThrowPrepareError()
    override fun getTrackGroups(): TrackGroupArray = wrapped.trackGroups
    override fun getStreamKeys(trackSelections: List<ExoTrackSelection>): List<StreamKey> =
        wrapped.getStreamKeys(trackSelections)
    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = wrapped.discardBuffer(positionUs, toKeyframe)
    override fun readDiscontinuity(): Long = wrapped.readDiscontinuity()
    override fun seekToUs(positionUs: Long): Long = wrapped.seekToUs(positionUs)
    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
        wrapped.getAdjustedSeekPositionUs(positionUs, seekParameters)
    override fun getBufferedPositionUs(): Long = wrapped.bufferedPositionUs
    override fun getNextLoadPositionUs(): Long = wrapped.nextLoadPositionUs
    override fun continueLoading(loadingInfo: LoadingInfo): Boolean = wrapped.continueLoading(loadingInfo)
    override fun isLoading(): Boolean = wrapped.isLoading
    override fun reevaluateBuffer(positionUs: Long) = wrapped.reevaluateBuffer(positionUs)
    override fun setEndPositionUs(endPositionUs: Long): Long = wrapped.setEndPositionUs(endPositionUs)
}
