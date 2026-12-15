package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.ContentType

/** Only a trusted managed-provider binding can recover an identity after cache eviction. */
internal fun uncachedAccountServerMediaId(
    mediaId: String,
    localProviderId: Long,
    serverProviderId: Long?,
    types: Set<ContentType>,
): String? {
    if (serverProviderId == null || serverProviderId <= 0L) return null
    val parts = mediaId.split(':', limit = 3)
    if (parts.size != 3 || parts[0] != localProviderId.toString()) return null
    val type = types.firstOrNull { it.name.equals(parts[1], ignoreCase = true) } ?: return null
    val remoteId = parts[2]
    if (remoteId.isBlank() || remoteId.length > 256 || remoteId.any { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f }) return null
    return "$serverProviderId:${type.name.lowercase(java.util.Locale.ROOT)}:$remoteId"
}

internal enum class ProgressOutboxOperation { PUT, DELETE }

internal data class PendingProgressMutation(
    val id: Long,
    val providerId: Long,
    val mediaId: String,
    val serverMediaId: String,
    val operation: ProgressOutboxOperation,
    val progress: WatchProgress,
    val attemptCount: Int,
    val accountNamespace: String,
)

internal data class ProgressSyncKey(
    val providerId: Long,
    val accountNamespace: String,
)

internal data class ProgressWriteResult(
    val providerId: Long,
    val progress: WatchProgress,
    val queuedForServer: Boolean,
    val accountNamespace: String = dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE,
    val applied: Boolean = true,
)

internal class PlaybackProgressSourceChangedException : IllegalStateException("Media changed since this playback was selected")

internal fun Throwable.isPermanentProgressRejection(): Boolean =
    progressHttpStatus()?.let { status ->
        status in 400..499 && status !in setOf(401, 403, 408, 425, 429)
    } == true

internal fun Throwable.progressHttpStatus(): Int? = when (this) {
    is dev.mohamed.openiptv.network.HttpException -> statusCode
    is dev.mohamed.openiptv.account.AccountCatalogHttpException -> statusCode
    else -> null
}
