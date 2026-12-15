package dev.mohamed.openiptv.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.network.HttpException
import kotlinx.coroutines.CancellationException

/** Drains one provider's durable, ordered progress outbox. WorkManager supplies network retry. */
class ProgressSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val providerId = inputData.getLong(KEY_PROVIDER_ID, 0L)
        val accountNamespace = inputData.getString(KEY_ACCOUNT_NAMESPACE).orEmpty()
        if (
            providerId == 0L ||
            accountNamespace.isBlank() ||
            accountNamespace.length > MAX_NAMESPACE_CHARS
        ) return Result.failure()
        val container = (applicationContext as OpenIptvApplication).container
        // WorkManager may start a cold process before any Activity touches AccountSession.
        container.accountSession.initialize()
        val repository = container.repository
        if (!repository.isActivePersonalizationNamespace(accountNamespace)) return Result.success()
        return try {
            repository.drainProgressOutbox(providerId, accountNamespace)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StaleAccountGenerationException) {
            Result.success()
        } catch (error: HttpException) {
            Log.w(TAG, "Progress sync deferred (HTTP ${error.statusCode})")
            // Structural poison events are consumed one-by-one by the repository. Anything that
            // reaches the worker (including expired credentials) must remain durable for retry.
            Result.retry()
        } catch (error: Exception) {
            Log.w(TAG, "Progress sync deferred (${error.javaClass.simpleName})")
            Result.retry()
        }
    }

    companion object {
        const val KEY_PROVIDER_ID = "provider_id"
        const val KEY_ACCOUNT_NAMESPACE = "account_namespace"
        const val TAG = "progress-sync"
        fun accountTag(namespace: String): String = "progress-account-$namespace"
        fun providerTag(providerId: Long): String = "progress-provider-$providerId"
        fun workName(providerId: Long, accountNamespace: String): String =
            "progress-sync-$providerId-$accountNamespace"

        private const val MAX_NAMESPACE_CHARS = 128
    }
}
