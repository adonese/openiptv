package dev.mohamed.openiptv.data

import android.database.Cursor
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.WatchProgress

/** What the active viewer holds for one media id, as an account progress import reads it. */
internal data class AppliedProgressEvidence(
    val eventId: String,
    val playedAt: Long,
    val sourceEventId: String? = null,
    val sourceKind: String? = null,
    val sourceMediaId: String? = null,
    val sourcePlayedAt: Long? = null,
    val sourceAvailable: Boolean? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

/**
 * Whether importing [remote] would change nothing for a viewer holding [local]. The import never
 * rewrites a held checkpoint of the same event and time, so it could then add only a source proof
 * for the event or the coordinates of an episode target; both must already be held.
 */
internal fun remoteProgressAlreadyApplied(remote: WatchProgress, local: AppliedProgressEvidence?): Boolean {
    if (local == null || local.eventId != remote.eventId || local.playedAt != remote.playedAt) return false
    val origin = remote.sourceOrigin
    if (origin != null) {
        if (local.sourceEventId != remote.eventId || local.sourcePlayedAt != remote.playedAt) return false
        val sameOffer = local.sourceMediaId == origin.mediaId
        val held = when (local.sourceKind) {
            // This device's own proof wins; only the same offer's availability follows the server.
            PlaybackOriginEvidence.LOCAL.name, PlaybackOriginEvidence.RETAINED.name ->
                !sameOffer || local.sourceAvailable == origin.available
            PlaybackOriginEvidence.REMOTE.name -> sameOffer && local.sourceAvailable == origin.available
            else -> false
        }
        if (!held) return false
    }
    val target = remote.episodeTarget?.snapshot
    // A tombstone or a reset binds no target, so its absence is not a difference.
    val bindsTarget = target != null && !remote.removed && (remote.completed || remote.positionMs > 0L)
    return !bindsTarget || (local.seasonNumber == target?.seasonNumber && local.episodeNumber == target?.episodeNumber)
}

/**
 * The rows of an account progress page that the active viewer does not already hold (see
 * [remoteProgressAlreadyApplied]), read in a few batched queries outside the writer. While another
 * viewer is active nothing matches, so every row goes to the import and its namespace check.
 */
internal fun IptvDatabase.remoteProgressNotYetApplied(
    progress: List<WatchProgress>,
    accountNamespace: String,
): List<WatchProgress> {
    if (progress.isEmpty()) return progress
    val held = hashMapOf<String, AppliedProgressEvidence>()
    progress.map(WatchProgress::mediaId).distinct().chunked(APPLIED_PROGRESS_READ_BATCH).forEach { ids ->
        readableDatabase.rawQuery(
            "SELECT state.media_id,state.progress_event_id,state.progress_updated_at," +
                "source.event_id,source.source_kind,source.source_media_id,source.source_played_at," +
                "source.source_available,work.season_number,work.episode_number " +
                "FROM media_user_state AS state " +
                "JOIN personalization_user_state_active AS active_viewer " +
                "ON active_viewer.slot=1 AND active_viewer.account_namespace=? " +
                "LEFT JOIN progress_work_sources AS source " +
                "ON source.account_namespace=active_viewer.account_namespace AND source.media_id=state.media_id " +
                "LEFT JOIN media_work_identity AS work ON work.media_id=state.media_id " +
                "WHERE state.media_id IN (" + ids.joinToString(",") { "?" } + ") AND " +
                ownedProviderPredicate("state.provider_id"),
            (listOf(accountNamespace) + ids).toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                held[cursor.getString(0)] = AppliedProgressEvidence(
                    eventId = cursor.getString(1),
                    playedAt = cursor.getLong(2),
                    sourceEventId = cursor.stringOrNull(3),
                    sourceKind = cursor.stringOrNull(4),
                    sourceMediaId = cursor.stringOrNull(5),
                    sourcePlayedAt = cursor.longOrNull(6),
                    sourceAvailable = cursor.longOrNull(7)?.let { it != 0L },
                    seasonNumber = cursor.longOrNull(8)?.toInt(),
                    episodeNumber = cursor.longOrNull(9)?.toInt(),
                )
            }
        }
    }
    return progress.filterNot { remoteProgressAlreadyApplied(it, held[it.mediaId]) }
}

private fun Cursor.stringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)

private fun Cursor.longOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)

/** Leaves room under SQLite's 999 bound variables on older Android for the namespace argument. */
private const val APPLIED_PROGRESS_READ_BATCH = 400
