package dev.mohamed.openiptv.playback

internal class AutoPictureInPictureGate {
    private var suppressNextUserLeave = false

    fun suppressNextUserLeave() {
        suppressNextUserLeave = true
    }

    fun clearSuppression() {
        suppressNextUserLeave = false
    }

    fun shouldEnterOnUserLeave(
        hasActivePlayback: Boolean,
        automaticEntryAllowed: Boolean = true,
    ): Boolean {
        if (suppressNextUserLeave) {
            suppressNextUserLeave = false
            return false
        }
        return automaticEntryAllowed && hasActivePlayback
    }
}
