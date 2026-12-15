package dev.mohamed.openiptv.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.EpisodeMetadataWarmupMarkers
import dev.mohamed.openiptv.data.EpisodeMetadataWarmupOutcome
import dev.mohamed.openiptv.data.EpisodeMetadataWarmupPolicy
import dev.mohamed.openiptv.data.EpisodeMetadataWarmupProvider
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Runs [dev.mohamed.openiptv.data.EpisodeMetadataWarmupRunner] once per account, provider and
 * warm-up version. It is scheduled by startup maintenance, never by Details or Resume. With
 * [KEY_AIRING] it runs the repeating airing revalidation of Continue watching shows instead.
 */
class EpisodeMetadataWarmupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val namespace = inputData.getString(KEY_ACCOUNT_NAMESPACE).orEmpty()
        val airing = inputData.getBoolean(KEY_AIRING, false)
        val ids = inputData.getLongArray(KEY_PROVIDER_IDS) ?: LongArray(0)
        val revisions = inputData.getLongArray(KEY_PROVIDER_REVISIONS) ?: LongArray(0)
        if (namespace.isBlank() || namespace.length > MAX_NAMESPACE_CHARS ||
            ids.isEmpty() || ids.size != revisions.size || ids.size > MAX_PROVIDERS) return Result.failure()
        val providers = ids.indices.map { index -> EpisodeMetadataWarmupProvider(ids[index], revisions[index]) }
        val container = (applicationContext as OpenIptvApplication).container
        container.accountSession.initialize()
        val repository = container.repository
        // A different account, or one that is signed out or offline, leaves the markers unset.
        // The next startup schedules a fresh run for whichever account is then active.
        if (!repository.isActivePersonalizationNamespace(namespace)) return Result.success()
        return try {
            val outcome = if (airing) repository.runAiringEpisodesRevalidation(namespace, providers)
                else repository.runEpisodeMetadataWarmup(namespace, providers)
            when (outcome) {
                EpisodeMetadataWarmupOutcome.DEFERRED ->
                    if (runAttemptCount < MAX_PLAYBACK_DEFERRALS) Result.retry() else Result.success()
                EpisodeMetadataWarmupOutcome.COMPLETED,
                EpisodeMetadataWarmupOutcome.ABORTED,
                EpisodeMetadataWarmupOutcome.FAILED,
                -> Result.success()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Exception messages can carry provider URLs; record only the type.
            Log.w(TAG, "Episode metadata warm-up stopped (${error.javaClass.simpleName})")
            Result.success()
        }
    }

    companion object {
        const val KEY_ACCOUNT_NAMESPACE = "account_namespace"
        const val KEY_PROVIDER_IDS = "provider_ids"
        const val KEY_PROVIDER_REVISIONS = "provider_revisions"
        const val KEY_AIRING = "airing"
        const val TAG = "episode-metadata-warmup"
        private const val MAX_NAMESPACE_CHARS = 128
        private const val MAX_PROVIDERS = 64
        /** Startup has settled by then; the user is usually choosing or watching something. */
        private const val INITIAL_DELAY_SECONDS = 120L
        private const val PLAYBACK_DEFERRAL_MINUTES = 10L
        private const val MAX_PLAYBACK_DEFERRALS = 12

        fun accountTag(namespace: String) = "episode-metadata-warmup-account-$namespace"

        fun workName(namespace: String) =
            "episode-metadata-warmup-v${EpisodeMetadataWarmupPolicy.VERSION}-$namespace"

        fun airingWorkName(namespace: String) = "airing-episodes-$namespace"

        internal fun enqueue(
            workManager: WorkManager,
            namespace: String,
            providers: List<EpisodeMetadataWarmupProvider>,
            airing: Boolean = false,
        ) {
            val captured = providers.distinctBy(EpisodeMetadataWarmupProvider::id).take(MAX_PROVIDERS)
            if (captured.isEmpty()) return
            val request = OneTimeWorkRequestBuilder<EpisodeMetadataWarmupWorker>()
                .setInputData(
                    Data.Builder()
                        .putString(KEY_ACCOUNT_NAMESPACE, namespace)
                        .putLongArray(KEY_PROVIDER_IDS, captured.map { it.id }.toLongArray())
                        .putLongArray(
                            KEY_PROVIDER_REVISIONS,
                            captured.map { it.configurationRevision }.toLongArray(),
                        )
                        .putBoolean(KEY_AIRING, airing)
                        .build(),
                )
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                // Startup maintenance already waited for the first screen. The airing run should
                // reach the newest show before the household presses play on it.
                .setInitialDelay(if (airing) 0L else INITIAL_DELAY_SECONDS, TimeUnit.SECONDS)
                // Retry is used only to wait for playback to finish; errors end the run.
                .setBackoffCriteria(BackoffPolicy.LINEAR, PLAYBACK_DEFERRAL_MINUTES, TimeUnit.MINUTES)
                .addTag(TAG)
                .addTag(accountTag(namespace))
                .build()
            if (airing) {
                // A new startup or foreground runs now instead of waiting out an earlier run's
                // playback back-off; the run only reads lists that are still old.
                workManager.enqueueUniqueWork(airingWorkName(namespace), ExistingWorkPolicy.REPLACE, request)
                return
            }
            // KEEP: a pending or running warm-up already covers this account. Its captured
            // providers run once; anything left for later is captured by a later startup.
            workManager.enqueueUniqueWork(workName(namespace), ExistingWorkPolicy.KEEP, request)
        }
    }
}

/** Device-local markers; the app opts out of backup, so a new install runs the warm-up again. */
internal class SharedPreferencesEpisodeMetadataWarmupMarkers(context: Context) : EpisodeMetadataWarmupMarkers {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    override fun completed(namespace: String, providerId: Long, version: Int): Boolean =
        preferences.getBoolean(key(namespace, providerId, version, "completed"), false)

    override fun failedRuns(namespace: String, providerId: Long, version: Int): Int =
        preferences.getInt(key(namespace, providerId, version, "failed_runs"), 0)

    override fun markCompleted(namespace: String, providerId: Long, version: Int) {
        preferences.edit().putBoolean(key(namespace, providerId, version, "completed"), true).commit()
    }

    override fun recordFailedRun(namespace: String, providerId: Long, version: Int) {
        val key = key(namespace, providerId, version, "failed_runs")
        synchronized(this) {
            preferences.edit().putInt(key, preferences.getInt(key, 0) + 1).commit()
        }
    }

    private fun key(namespace: String, providerId: Long, version: Int, field: String) =
        "v$version/$namespace/$providerId/$field"

    private companion object {
        const val PREFERENCES_NAME = "episode_metadata_warmup"
    }
}
