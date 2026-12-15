package dev.mohamed.openiptv.debug

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.R
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DebugSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val providerId = intent?.getLongExtra(EXTRA_PROVIDER_ID, 1L) ?: 1L
        startForegroundSync(providerId)
        Log.i(TAG, "Starting debug sync for provider $providerId")
        scope.launch {
            try {
                val app = applicationContext as OpenIptvApplication
                app.container.repository.syncProvider(providerId)
                Log.i(TAG, "Debug sync completed for provider $providerId")
            } catch (error: Throwable) {
                Log.e(TAG, "Debug sync failed for provider $providerId", error)
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSync(providerId: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "OpenIPTV debug sync", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("OpenIPTV debug sync")
            .setContentText("Syncing provider $providerId")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val EXTRA_PROVIDER_ID = "provider_id"
        private const val CHANNEL_ID = "debug-sync"
        private const val NOTIFICATION_ID = 9101
        private const val TAG = "OpenIPTV/DebugSync"
    }
}
