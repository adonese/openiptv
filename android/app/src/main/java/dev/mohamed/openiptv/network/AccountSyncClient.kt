package dev.mohamed.openiptv.network

import android.util.Log
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.data.AccountFavoriteOperation
import dev.mohamed.openiptv.data.PendingAccountFavoriteMutation
import dev.mohamed.openiptv.data.PendingHiddenChannelMutation
import dev.mohamed.openiptv.data.PendingPersonalizationInteraction
import dev.mohamed.openiptv.data.PendingProgressMutation
import dev.mohamed.openiptv.data.PendingSubtitlePreferenceMutation
import dev.mohamed.openiptv.data.ProgressOutboxOperation
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.provider.ProviderException
import dev.mohamed.openiptv.subtitle.toAccountSelectionJson
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal const val ACCOUNT_SYNC_KIND_PROGRESS = "progress"
internal const val ACCOUNT_SYNC_KIND_FAVORITE = "favorite"
internal const val ACCOUNT_SYNC_KIND_SUBTITLE_PREFERENCE = "subtitle_preference"
internal const val ACCOUNT_SYNC_KIND_HIDDEN_CHANNEL = "hidden_channel"
internal const val ACCOUNT_SYNC_KIND_RECOMMENDATION_EVENT = "recommendation_event"

internal data class AccountSyncBatch(
    val progress: List<PendingProgressMutation> = emptyList(),
    val favorites: List<PendingAccountFavoriteMutation> = emptyList(),
    val subtitlePreferences: List<PendingSubtitlePreferenceMutation> = emptyList(),
    val hiddenChannels: List<PendingHiddenChannelMutation> = emptyList(),
    val recommendationEvents: List<PendingPersonalizationInteraction> = emptyList(),
) {
    val size: Int
        get() = progress.size + favorites.size + subtitlePreferences.size + hiddenChannels.size +
            recommendationEvents.size

    fun eventKinds(): Map<String, String> = buildMap(size) {
        progress.forEach { putUnique(it.progress.eventId, ACCOUNT_SYNC_KIND_PROGRESS) }
        favorites.forEach { putUnique(it.mutation.eventId, ACCOUNT_SYNC_KIND_FAVORITE) }
        subtitlePreferences.forEach { putUnique(it.preference.eventId, ACCOUNT_SYNC_KIND_SUBTITLE_PREFERENCE) }
        hiddenChannels.forEach { putUnique(it.preference.eventId, ACCOUNT_SYNC_KIND_HIDDEN_CHANNEL) }
        recommendationEvents.forEach { putUnique(it.event.eventId, ACCOUNT_SYNC_KIND_RECOMMENDATION_EVENT) }
    }

    fun selectEvents(eventIds: Set<String>): AccountSyncBatch = copy(
        progress = progress.filter { it.progress.eventId in eventIds },
        favorites = favorites.filter { it.mutation.eventId in eventIds },
        subtitlePreferences = subtitlePreferences.filter { it.preference.eventId in eventIds },
        hiddenChannels = hiddenChannels.filter { it.preference.eventId in eventIds },
        recommendationEvents = recommendationEvents.filter { it.event.eventId in eventIds },
    )

    operator fun plus(other: AccountSyncBatch): AccountSyncBatch = AccountSyncBatch(
        progress = progress + other.progress,
        favorites = favorites + other.favorites,
        subtitlePreferences = subtitlePreferences + other.subtitlePreferences,
        hiddenChannels = hiddenChannels + other.hiddenChannels,
        recommendationEvents = recommendationEvents + other.recommendationEvents,
    )

    private fun MutableMap<String, String>.putUnique(eventId: String, kind: String) {
        require(put(eventId, kind) == null) { "Account sync event id is repeated across outboxes" }
    }
}

internal data class AccountSyncMutationResult(
    val eventId: String,
    val kind: String,
    val alreadyAccepted: Boolean,
    val stateApplied: Boolean,
)

internal data class AccountSyncBatchResponse(
    val results: List<AccountSyncMutationResult>,
    val unavailable: AccountSyncBatch = AccountSyncBatch(),
) {
    val unavailableProgress: List<PendingProgressMutation> get() = unavailable.progress
}

/** Missing targets remain durable; WorkManager retries with backoff instead of a tight drain. */
internal class AccountSyncTargetsUnavailableException : IllegalStateException(
    "Some queued account changes refer to titles that are temporarily unavailable",
)

internal class AccountSyncProtocolException(message: String) : IllegalStateException(message)

/** Sends one bounded, idempotent account mutation batch through the trusted bearer boundary. */
internal class AccountSyncClient(
    profile: ProviderProfile,
    private val access: AccountCatalogAccess,
) {
    private val base = UrlTools.normalizeServerUrl(profile.serverUrl.ifBlank { profile.playlistUrl })
        .trimEnd('/')
        .substringBefore("/openapi.yaml")
        .substringBefore("/v1/")
        .removeSuffix("/v1")
        .trimEnd('/')

    /**
     * Isolate a missing target of any kind without acknowledging or deleting it. Successful
     * sub-batches retain the same event ids and payloads, including a retry after partial apply.
     * A batch of N entries needs at most 2*N-1 requests, and non-404 failures never fan out.
     */
    suspend fun postRecoveringMissingTargets(
        batch: AccountSyncBatch,
        expectedNamespace: String,
    ): AccountSyncBatchResponse {
        try {
            return post(batch, expectedNamespace)
        } catch (error: AccountCatalogHttpException) {
            if (error.statusCode != 404 || error.retryable) throw error
            if (batch.size == 1) return AccountSyncBatchResponse(emptyList(), unavailable = batch)
            val groups = if (batch.progress.isNotEmpty() && batch.progress.size < batch.size) {
                // Keep the common lazy-episode recovery path to one progress split plus its
                // unrelated preferences; further splitting also covers a missing preference.
                listOf(AccountSyncBatch(progress = batch.progress), batch.copy(progress = emptyList()))
            } else {
                val events = batch.eventKinds().keys.toList()
                val middle = (events.size + 1) / 2
                listOf(batch.selectEvents(events.take(middle).toSet()), batch.selectEvents(events.drop(middle).toSet()))
            }
            val responses = groups.map { postRecoveringMissingTargets(it, expectedNamespace) }
            return AccountSyncBatchResponse(
                results = responses.flatMap { it.results },
                unavailable = responses.fold(AccountSyncBatch()) { pending, response -> pending + response.unavailable },
            )
        }
    }

    suspend fun post(batch: AccountSyncBatch, expectedNamespace: String): AccountSyncBatchResponse {
        require(batch.size in 1..MAX_BATCH_SIZE) { "Account sync batch size is invalid" }
        require(expectedNamespace.isAccountPersonalizationNamespace()) {
            "Account sync requires a signed-in namespace"
        }
        currentCoroutineContext().ensureActive()
        if (access.activeNamespace(base) != expectedNamespace) throw StaleAccountGenerationException()
        val expected = batch.eventKinds()
        val response = access.sendJson(
            url = "$base/v1/me/sync",
            method = "POST",
            body = batch.toJson().toString(),
            expectedNamespace = expectedNamespace,
        ) ?: throw ProviderException("Signed-in synchronization target is not trusted")
        currentCoroutineContext().ensureActive()
        if (response.namespace != expectedNamespace || !access.isActive(expectedNamespace)) {
            throw StaleAccountGenerationException()
        }
        Log.d(
            API_LOG_TAG,
            "route=account_sync status=${response.statusCode} mutations=${batch.size} " +
                "progress=${batch.progress.size} favorites=${batch.favorites.size} " +
                "subtitles=${batch.subtitlePreferences.size} hidden_channels=${batch.hiddenChannels.size} " +
                "recommendations=${batch.recommendationEvents.size} " +
                "server_timing=${response.headers.headerValue("server-timing").orEmpty()} " +
                "request_id=${response.headers.headerValue("x-request-id").orEmpty()}",
        )
        val resultsJson = runCatching { JSONObject(response.body).getJSONArray("results") }
            .getOrElse { throw AccountSyncProtocolException("Account sync response omitted results") }
        val seen = hashSetOf<String>()
        val results = buildList(resultsJson.length()) {
            repeat(resultsJson.length()) { index ->
                val item = resultsJson.optJSONObject(index)
                    ?: throw AccountSyncProtocolException("Account sync result is not an object")
                val eventId = item.optString("event_id")
                val kind = item.optString("kind")
                if (expected[eventId] != kind || !seen.add(eventId)) {
                    throw AccountSyncProtocolException("Account sync response crossed its request boundary")
                }
                if (!item.has("accepted") || !item.optBoolean("accepted")) {
                    throw AccountSyncProtocolException("Account sync result was not accepted")
                }
                add(
                    AccountSyncMutationResult(
                        eventId = eventId,
                        kind = kind,
                        alreadyAccepted = item.optBoolean("already_accepted"),
                        stateApplied = item.optBoolean("state_applied"),
                    ),
                )
            }
        }
        if (results.size != expected.size || seen != expected.keys) {
            throw AccountSyncProtocolException("Account sync response acknowledged only part of the batch")
        }
        return AccountSyncBatchResponse(results)
    }

    private fun AccountSyncBatch.toJson(): JSONObject = JSONObject().apply {
        if (progress.isNotEmpty()) put("progress", JSONArray().also { output ->
            progress.forEach { pending ->
                val progress = pending.progress
                output.put(
                    JSONObject()
                        .put("event_id", progress.eventId)
                        .put("media_id", pending.serverMediaId)
                        .put(
                            "operation",
                            if (pending.operation == ProgressOutboxOperation.DELETE) "REMOVE" else "UPSERT",
                        )
                        .put("played_at", progress.playedAt.syncInstant())
                        .apply {
                            if (pending.operation == ProgressOutboxOperation.PUT) {
                                put("position_ms", progress.positionMs.coerceAtLeast(0L))
                                put("duration_ms", progress.durationMs.coerceAtLeast(0L))
                                put("completed", progress.completed)
                            }
                        },
                )
            }
        })
        if (favorites.isNotEmpty()) put("favorites", JSONArray().also { output ->
            favorites.forEach { pending ->
                val mutation = pending.mutation
                output.put(
                    JSONObject()
                        .put("event_id", mutation.eventId)
                        .put("media_id", mutation.serverMediaId)
                        .put(
                            "operation",
                            if (mutation.operation == AccountFavoriteOperation.DELETE) "REMOVE" else "UPSERT",
                        )
                        .put("installation_id", mutation.installationId)
                        .put("session_id", mutation.sessionId)
                        .put("event_at", mutation.eventAt.syncInstant()),
                )
            }
        })
        if (subtitlePreferences.isNotEmpty()) put("subtitle_preferences", JSONArray().also { output ->
            subtitlePreferences.forEach { pending ->
                output.put(
                    JSONObject()
                        .put("event_id", pending.preference.eventId)
                        .put("media_id", pending.serverMediaId)
                        .put("operation", "UPSERT")
                        .put("selection", pending.preference.toAccountSelectionJson())
                        .put("delay_ms", pending.preference.delayMs)
                        .put("changed_at", pending.preference.changedAt.syncInstant()),
                )
            }
        })
        if (hiddenChannels.isNotEmpty()) put("hidden_channels", JSONArray().also { output ->
            hiddenChannels.forEach { pending ->
                output.put(
                    JSONObject()
                        .put("event_id", pending.preference.eventId)
                        .put("media_id", pending.preference.serverMediaId)
                        .put("operation", pending.operation.name)
                        .put("changed_at", pending.preference.changedAt.syncInstant()),
                )
            }
        })
        if (recommendationEvents.isNotEmpty()) {
            put("recommendation_events", encodeAccountRecommendationEvents(recommendationEvents))
        }
    }

    private fun Long.syncInstant(): String = synchronized(UTC_DATE_FORMAT) {
        UTC_DATE_FORMAT.format(this)
    }

    private fun Map<String, List<String>>.headerValue(name: String): String? =
        entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }
            ?.value
            ?.singleOrNull()
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private companion object {
        const val MAX_BATCH_SIZE = 100
        const val API_LOG_TAG = "OpenIPTV/API"
        val UTC_DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
    }
}
