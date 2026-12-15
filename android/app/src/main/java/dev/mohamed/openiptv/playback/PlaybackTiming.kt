package dev.mohamed.openiptv.playback

import android.os.SystemClock
import android.util.Log

/**
 * Developer timing markers for physical-device measurements that must not change the user's
 * settings. `adb shell setprop log.tag.OpenIPTVTiming D` enables them until reboot (and also
 * enables the Media3 load/decoder diagnostics); `setprop log.tag.OpenIPTVTiming ""` disables them.
 * Messages carry only event names and monotonic times, never URLs, titles or account data.
 */
internal object PlaybackTiming {
    const val TAG = "OpenIPTVTiming"

    fun enabled(): Boolean =
        try {
            Log.isLoggable(TAG, Log.DEBUG)
        } catch (_: RuntimeException) {
            false
        }

    /** [event] is evaluated only while enabled. Info level: release-like builds strip Log.d/v. */
    inline fun mark(event: () -> String) {
        if (enabled()) Log.i(TAG, "uptime=${SystemClock.uptimeMillis()} ${event()}")
    }
}
