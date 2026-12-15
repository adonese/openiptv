@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.os.RemoteException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException

/** Only Media3's full-buffer deadlock is eligible; decoder/HTTP/DRM failures stay terminal. */
internal fun PlaybackException?.isRecoverableBufferStall(): Boolean {
    if (this?.errorCode != PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK) return false
    return generateSequence(cause) { it.cause }.take(8).any {
        when (it) {
            is StuckPlayerException -> it.stuckType == StuckPlayerException.STUCK_BUFFERING_NOT_LOADING
            // MediaController serializes exceptions. StuckPlayerException has no String
            // constructor, so Media3 recreates its cause as RemoteException with this message.
            is RemoteException -> REMOTE_BUFFER_STALL.matches(it.message.orEmpty())
            else -> false
        }
    }
}

private val REMOTE_BUFFER_STALL = Regex("Player stuck buffering and not loading for [0-9]+ ms")
