package dev.mohamed.openiptv.playback

import androidx.media3.common.Player

/**
 * Buffering and audio-focus suppression can make isPlaying false while playback is still
 * requested. A toggle must cancel that intent, otherwise Pause restarts as soon as data arrives.
 */
internal fun Player.togglePlaybackIntent(beforeReplay: () -> Unit = {}) {
    if (playbackState == Player.STATE_ENDED) {
        playOrReplay(beforeReplay)
    } else if (playWhenReady) {
        pause()
    } else {
        play()
    }
}

/** Calling play() at end-of-media does not move the ended timeline back to its beginning. */
internal fun Player.playOrReplay(beforeReplay: () -> Unit = {}) {
    if (playbackState == Player.STATE_ENDED) {
        beforeReplay()
        seekToDefaultPosition()
    }
    play()
}

internal fun showPausePlaybackAction(playWhenReady: Boolean, playbackState: Int): Boolean =
    playWhenReady && playbackState != Player.STATE_ENDED

/** A released screen must not stop a newer request, including one opened by a stop callback. */
internal fun Player.stopPlaybackIfOwned(isOwner: () -> Boolean) {
    if (!isOwner()) return
    stop()
    if (isOwner()) clearMediaItems()
}
