package dev.mohamed.openiptv.ui

import android.content.Context

/** The device's 12/24-hour choice for programme times, read when the app comes to the front. */
internal object DeviceClock {
    @Volatile
    var uses24Hour: Boolean = true

    fun update(context: Context) {
        uses24Hour = android.text.format.DateFormat.is24HourFormat(context)
    }
}

/** "21:30" on a 24-hour device, "9:30 PM" otherwise, as the player banner shows it. */
internal fun clockTimePattern(uses24Hour: Boolean): String = if (uses24Hour) "HH:mm" else "h:mm a"
