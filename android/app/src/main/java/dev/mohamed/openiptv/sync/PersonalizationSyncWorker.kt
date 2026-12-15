package dev.mohamed.openiptv.sync

import android.content.Context
import android.util.Log
import androidx.work.Data
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.data.DEFAULT_PERSONALIZATION_PROFILE_ID
import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.PersonalizationInteractionProtocolException
import dev.mohamed.openiptv.network.PersonalizationOutboxBlockedException
import kotlinx.coroutines.CancellationException

/** Drains one provider/profile interaction outbox without ever discarding rejected telemetry. */
class PersonalizationSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val providerId = inputData.getLong(KEY_PROVIDER_ID, 0L)
        val profileId = inputData.getString(KEY_PROFILE_ID).orEmpty()
        if (
            providerId <= 0L ||
            profileId.isBlank() ||
            (profileId != DEFAULT_PERSONALIZATION_PROFILE_ID && !profileId.startsWith("legacy-") &&
                !profileId.isAccountPersonalizationNamespace())
        ) return Result.failure()
        val container = (applicationContext as OpenIptvApplication).container
        // WorkManager may be the process entry point; restore the encrypted account boundary
        // before deciding whether an account-scoped durable schedule is active.
        container.accountSession.initialize()
        val repository = container.repository
        if (!repository.isActivePersonalizationNamespace(profileId)) return Result.success()
        return try {
            repository.drainPersonalizationOutbox(PersonalizationScope(providerId, profileId))
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StaleAccountGenerationException) {
            Result.success()
        } catch (error: AccountCatalogHttpException) {
            when (personalizationHttpDisposition(error.statusCode)) {
                PersonalizationHttpDisposition.RETRY -> Result.retry()
                PersonalizationHttpDisposition.BLOCKED -> Result.failure()
            }
        } catch (error: HttpException) {
            when (personalizationHttpDisposition(error.statusCode)) {
                PersonalizationHttpDisposition.RETRY -> {
                    Log.w(TAG, "Interaction sync deferred (HTTP ${error.statusCode})")
                    Result.retry()
                }
                PersonalizationHttpDisposition.BLOCKED -> {
                    Log.w(TAG, "Interaction sync blocked by a permanent HTTP response (${error.statusCode})")
                    Result.failure(
                        Data.Builder()
                            .putString(OUTPUT_FAILURE_KIND, "permanent_http")
                            .putInt(OUTPUT_HTTP_STATUS, error.statusCode)
                            .build(),
                    )
                }
            }
        } catch (error: PersonalizationOutboxBlockedException) {
            Log.w(TAG, "Interaction sync blocked by an incompatible durable event")
            Result.failure(Data.Builder().putString(OUTPUT_FAILURE_KIND, "local_contract").build())
        } catch (error: PersonalizationInteractionProtocolException) {
            Log.w(TAG, "Interaction sync deferred after an invalid acknowledgement")
            Result.retry()
        } catch (error: Exception) {
            Log.w(TAG, "Interaction sync deferred (${error.javaClass.simpleName})")
            Result.retry()
        }
    }

    companion object {
        const val KEY_PROVIDER_ID = "provider_id"
        const val KEY_PROFILE_ID = "profile_id"
        const val OUTPUT_FAILURE_KIND = "failure_kind"
        const val OUTPUT_HTTP_STATUS = "http_status"
        const val TAG = "personalization-sync"
        fun accountTag(namespace: String): String = "personalization-account-$namespace"
        fun providerTag(providerId: Long): String = "personalization-provider-$providerId"

        fun workName(scope: PersonalizationScope): String =
            "personalization-sync-${scope.providerId}-${scope.profileId}"
    }
}

internal enum class PersonalizationHttpDisposition { RETRY, BLOCKED }

internal fun personalizationHttpDisposition(statusCode: Int): PersonalizationHttpDisposition = when {
    statusCode == 408 || statusCode == 425 || statusCode == 429 || statusCode in 500..599 ->
        PersonalizationHttpDisposition.RETRY
    else -> PersonalizationHttpDisposition.BLOCKED
}
