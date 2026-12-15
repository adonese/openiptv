package dev.mohamed.openiptv.recording

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

object NotificationChannels {
    const val RECORDINGS = "recordings"
    const val PROVIDER_SYNC = "provider-sync"
    fun create(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(RECORDINGS, "IPTV recordings", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress and status for scheduled IPTV recordings"
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(PROVIDER_SYNC, "Provider synchronization", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress for IPTV catalog synchronization"
                setShowBadge(false)
            },
        )
    }
}
