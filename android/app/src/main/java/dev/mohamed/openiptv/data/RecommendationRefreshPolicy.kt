package dev.mohamed.openiptv.data

/** Persisted per provider/account. Query includes the provider configuration revision. */
internal data class RecommendationRefreshState(
    val queryKey: String,
    val snapshotId: String,
    val validatedAt: Long,
    val attemptedAt: Long,
    val retryAfterMs: Long,
) {
    fun canReuse(query: String, snapshot: String, expiresAt: Long, now: Long): Boolean =
        queryKey == query && snapshotId == snapshot && snapshot.isNotBlank() &&
            validatedAt > 0 && now >= validatedAt &&
            now - validatedAt < RECOMMENDATION_FRESH_MS && now < expiresAt

    fun shouldBackOff(query: String, now: Long): Boolean =
        queryKey == query && attemptedAt > 0 && now >= attemptedAt &&
            now - attemptedAt < retryAfterMs
}

internal const val RECOMMENDATION_FRESH_MS = 5 * 60_000L
internal const val RECOMMENDATION_FAILURE_BACKOFF_MS = 30_000L

internal data class RecommendationRequestKey(
    val providerId: Long,
    val configurationRevision: Long,
    val namespace: String,
    val accountEpoch: Long,
    val includeLocked: Boolean,
    val limit: Int,
    val cursor: String?,
)

/** Do not reuse validators produced before the shelf-cache contract was fixed. */
internal fun recommendationQueryKey(includeLocked: Boolean, limit: Int, revision: Long): String =
    "home-v2?include_locked=$includeLocked&limit=${limit.coerceIn(1, 50)}&revision=$revision"
