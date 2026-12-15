package dev.mohamed.openiptv.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.mohamed.openiptv.MainActivity
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.R
import dev.mohamed.openiptv.data.ProviderSyncSupersededException
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.network.ProviderRequestScope
import dev.mohamed.openiptv.recording.NotificationChannels
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine

class ProviderSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val providerId = inputData.getLong(KEY_PROVIDER_ID, 0L)
        if (providerId == 0L) return Result.failure()
        val repository = (applicationContext as OpenIptvApplication).container.repository
        val requestScope = ProviderRequestScope(providerId, id.toString())
        return try {
            setForeground(foregroundInfo(providerId, 0, 0))
            runProviderSync(repository, providerId, requestScope) { _, current, total ->
                setForegroundAsync(foregroundInfo(providerId, current, total))
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ProviderSyncSupersededException) {
            Result.success()
        } catch (error: Exception) {
            if (error.message == "Provider not found") return Result.success()
            Log.e(TAG, "Provider $providerId worker attempt $runAttemptCount failed", error)
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    private suspend fun runProviderSync(
        repository: IptvRepository,
        providerId: Long,
        requestScope: ProviderRequestScope,
        progress: (String, Int, Int) -> Unit,
    ) = suspendCancellableCoroutine<Unit> { continuation ->
        // CoroutineWorker.onStopped() is final. Bridge legacy blocking provider clients onto a
        // separate IO job so cancellation can close their exact OkHttp calls immediately.
        val syncJob = CoroutineScope(Dispatchers.IO).async {
            repository.syncProvider(providerId, requestScope, progress)
        }
        val terminalSignalSent = AtomicBoolean(false)
        syncJob.invokeOnCompletion { error ->
            repository.releaseScope(requestScope)
            if (terminalSignalSent.compareAndSet(false, true)) {
                continuation.resumeWith(
                    if (error == null) kotlin.Result.success(Unit) else kotlin.Result.failure(error),
                )
            }
        }
        continuation.invokeOnCancellation {
            terminalSignalSent.set(true)
            repository.cancelRequests(requestScope)
            syncJob.cancel()
            syncJob.invokeOnCompletion { repository.releaseScope(requestScope) }
        }
    }

    private fun foregroundInfo(providerId: Long, current: Int, total: Int): ForegroundInfo {
        val intent = Intent(applicationContext, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            applicationContext,
            providerId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(applicationContext, NotificationChannels.PROVIDER_SYNC)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Synchronizing provider")
            // Provider phase/error text can include private endpoints. This notification
            // is device-wide and can survive an account switch.
            .setContentText("Updating catalog data")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .apply {
                if (total > 0) setProgress(total, current.coerceIn(0, total), false)
                else setProgress(0, 0, true)
            }
            .build()
        val notificationId = (20_000 + providerId).toInt()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    companion object {
        const val KEY_PROVIDER_ID = "provider_id"
        const val TAG = "provider-sync"
    }
}
