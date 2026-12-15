package dev.mohamed.openiptv.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import kotlinx.coroutines.CancellationException

class StreamObservationSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val namespace = inputData.getString(KEY_NAMESPACE).orEmpty()
        if (!namespace.isAccountPersonalizationNamespace()) return Result.failure()
        val container = (applicationContext as OpenIptvApplication).container
        return try {
            container.accountSession.initialize()
            if (container.streamTelemetry.sync(namespace)) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StaleAccountGenerationException) {
            Result.success()
        } catch (error: AccountCatalogHttpException) {
            // A catalog rollout may briefly leave an older server without this route.
            if (error.retryable || error.statusCode in setOf(401, 404, 408, 429)) Result.retry() else Result.failure()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_NAMESPACE = "namespace"
        fun accountTag(namespace: String): String = "stream-observations-account-$namespace"
    }
}
