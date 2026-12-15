package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import dev.mohamed.openiptv.provider.RemoteHiddenChannelPreference
import org.json.JSONObject

internal enum class HiddenChannelOperation { UPSERT, REMOVE }

internal data class HiddenChannelPreference(
    val scope: PersonalizationScope,
    val mediaId: String,
    val serverMediaId: String,
    val hidden: Boolean,
    val changedAt: Long,
    val eventId: String,
)

internal data class PendingHiddenChannelMutation(
    val id: Long,
    val preference: HiddenChannelPreference,
    val operation: HiddenChannelOperation,
    val attemptCount: Int,
)

internal fun SQLiteDatabase.createHiddenChannelPreferenceTables() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS hidden_channel_preferences(
            provider_id INTEGER NOT NULL,
            account_namespace TEXT NOT NULL,
            media_id TEXT NOT NULL,
            server_media_id TEXT NOT NULL DEFAULT '',
            hidden INTEGER NOT NULL CHECK(hidden IN (0,1)),
            changed_at INTEGER NOT NULL,
            event_id TEXT NOT NULL,
            PRIMARY KEY(provider_id,account_namespace,media_id),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS hidden_channel_preferences_server " +
            "ON hidden_channel_preferences(provider_id,account_namespace,server_media_id)",
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS hidden_channel_outbox(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            provider_id INTEGER NOT NULL,
            account_namespace TEXT NOT NULL,
            media_id TEXT NOT NULL,
            server_media_id TEXT NOT NULL,
            operation TEXT NOT NULL CHECK(operation IN ('UPSERT','REMOVE')),
            event_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            attempt_count INTEGER NOT NULL DEFAULT 0,
            last_attempt_at INTEGER,
            created_at INTEGER NOT NULL,
            UNIQUE(provider_id,account_namespace,media_id),
            UNIQUE(provider_id,account_namespace,event_id),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS hidden_channel_outbox_pending " +
            "ON hidden_channel_outbox(provider_id,account_namespace,id)",
    )
}

/**
 * Persists the user-owned channel state independently from the provider-owned catalog hidden flag.
 * Unhide rows are retained as tombstones so an older remote hide cannot win after reconnection.
 */
internal fun IptvDatabase.writeHiddenChannelPreference(
    preference: HiddenChannelPreference,
    queueAccountSync: Boolean,
    createdAt: Long = System.currentTimeMillis(),
): Boolean {
    preference.validate()
    require(createdAt >= 0L)
    val db = writableDatabase
    return db.hiddenChannelTransaction {
        requireActivePersonalizationProvider(preference.scope)
        val media = rawQuery(
            "SELECT media.type,providers.type FROM media " +
                "JOIN providers ON providers.id=media.provider_id " +
                "WHERE media.id=? AND media.provider_id=?",
            arrayOf(preference.mediaId, preference.scope.providerId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.getString(0) to cursor.getString(1)
        } ?: error("Channel is no longer available")
        require(media.first == ContentType.LIVE.name) { "Only Live TV channels can be hidden" }
        val providerType = ProviderType.valueOf(media.second)
        requireActiveHiddenChannelNamespace(preference.scope.profileId)
        val effectiveNamespace = preference.scope.profileId
        val previous = hiddenChannelPreference(preference.scope.providerId, preference.mediaId, effectiveNamespace)
        val monotonicChangedAt = previous?.changedAt
            ?.takeIf { it >= preference.changedAt && it < Long.MAX_VALUE }
            ?.plus(1L)
            ?: preference.changedAt
        val stored = preference.copy(
            scope = preference.scope.copy(profileId = effectiveNamespace),
            changedAt = monotonicChangedAt,
        )
        val shouldApply = previous == null || stored.isNewerThan(previous)
        if (shouldApply) {
            insertWithOnConflict(
                "hidden_channel_preferences",
                null,
                stored.values(),
                SQLiteDatabase.CONFLICT_REPLACE,
            ).requireHiddenChannelInserted("Hidden channel preference")
            execSQL(
                "UPDATE media SET user_hidden=? WHERE id=? AND provider_id=?",
                arrayOf<Any>(stored.hidden.booleanInt(), stored.mediaId, stored.scope.providerId),
            )
        }
        if (queueAccountSync) {
            require(providerType == ProviderType.CATALOG_SERVER)
            require(stored.scope.profileId.isAccountPersonalizationNamespace())
            require(stored.serverMediaId.isSafeHiddenChannelServerId())
            delete(
                "hidden_channel_outbox",
                "provider_id=? AND account_namespace=? AND media_id=?",
                stored.scope.args(stored.mediaId),
            )
            insertOrThrow(
                "hidden_channel_outbox",
                null,
                ContentValues().apply {
                    put("provider_id", stored.scope.providerId)
                    put("account_namespace", stored.scope.profileId)
                    put("media_id", stored.mediaId)
                    put("server_media_id", stored.serverMediaId)
                    put(
                        "operation",
                        if (stored.hidden) HiddenChannelOperation.UPSERT.name else HiddenChannelOperation.REMOVE.name,
                    )
                    put("event_id", stored.eventId)
                    put("changed_at", stored.changedAt)
                    put("created_at", createdAt)
                },
            )
        }
        shouldApply
    }
}

internal fun IptvDatabase.hiddenChannelPreference(
    providerId: Long,
    mediaId: String,
    accountNamespace: String? = null,
): HiddenChannelPreference? {
    val namespace = accountNamespace ?: hiddenChannelNamespace(providerId)
    requireActivePersonalizationProvider(PersonalizationScope(providerId, namespace))
    return readableDatabase.hiddenChannelPreference(providerId, mediaId, namespace, activeOwnerPredicate = ownedProviderPredicate())
}

internal fun IptvDatabase.withHiddenChannelPreferences(entries: List<MediaEntry>): List<MediaEntry> {
    if (entries.isEmpty()) return entries
    val namespace = activeHiddenChannelNamespace()
    val hiddenByKey = mutableMapOf<Pair<Long, String>, Boolean>()
    entries.groupBy(MediaEntry::providerId).forEach { (providerId, providerEntries) ->
        val providerNamespace = hiddenChannelNamespace(providerId, namespace)
        providerEntries.map(MediaEntry::id).distinct().chunked(400).forEach { ids ->
            val placeholders = ids.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT media_id,hidden FROM hidden_channel_preferences " +
                    "WHERE provider_id=? AND account_namespace=? AND media_id IN ($placeholders) " +
                    "AND ${ownedProviderPredicate()}",
                arrayOf(providerId.toString(), providerNamespace, *ids.toTypedArray()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    hiddenByKey[providerId to cursor.getString(0)] = cursor.getInt(1) != 0
                }
            }
        }
    }
    if (hiddenByKey.isEmpty()) return entries
    return entries.map { entry ->
        hiddenByKey[entry.providerId to entry.id]?.let { hidden -> entry.copy(userHidden = hidden) } ?: entry
    }
}

internal fun IptvDatabase.pendingHiddenChannelMutations(
    scope: PersonalizationScope,
    limit: Int = 100,
    excludeEventIds: Set<String> = emptySet(),
    prioritizeUnattempted: Boolean = false,
): List<PendingHiddenChannelMutation> {
    require(scope.providerId > 0L && scope.profileId.isAccountPersonalizationNamespace())
    requireCapturedPersonalizationProvider(scope)
    return readableDatabase.query(
        "hidden_channel_outbox",
        null,
        "provider_id=? AND account_namespace=?" + accountSyncExcludedEventsClause(excludeEventIds),
        scope.args() + excludeEventIds,
        null,
        null,
        if (prioritizeUnattempted) "attempt_count ASC, id ASC" else "id ASC",
        limit.coerceIn(1, 500).toString(),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    PendingHiddenChannelMutation(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                        preference = HiddenChannelPreference(
                            scope = scope,
                            mediaId = cursor.string("media_id"),
                            serverMediaId = cursor.string("server_media_id"),
                            hidden = cursor.string("operation") == HiddenChannelOperation.UPSERT.name,
                            changedAt = cursor.long("changed_at"),
                            eventId = cursor.string("event_id"),
                        ),
                        operation = HiddenChannelOperation.valueOf(cursor.string("operation")),
                        attemptCount = cursor.int("attempt_count"),
                    ),
                )
            }
        }
    }
}

internal fun IptvDatabase.recordHiddenChannelMutationAttempt(
    pending: PendingHiddenChannelMutation,
    attemptedAt: Long = System.currentTimeMillis(),
) {
    require(attemptedAt >= 0L)
    requireCapturedPersonalizationProvider(pending.preference.scope)
    writableDatabase.execSQL(
        "UPDATE hidden_channel_outbox SET attempt_count=attempt_count+1,last_attempt_at=? " +
            "WHERE id=? AND provider_id=? AND account_namespace=? AND event_id=?",
        arrayOf<Any>(
            attemptedAt,
            pending.id,
            pending.preference.scope.providerId,
            pending.preference.scope.profileId,
            pending.preference.eventId,
        ),
    )
}

internal fun IptvDatabase.acknowledgeHiddenChannelMutation(pending: PendingHiddenChannelMutation): Boolean {
    requireCapturedPersonalizationProvider(pending.preference.scope)
    return writableDatabase.delete(
        "hidden_channel_outbox",
        "id=? AND provider_id=? AND account_namespace=? AND event_id=?",
        arrayOf(
            pending.id.toString(),
            pending.preference.scope.providerId.toString(),
            pending.preference.scope.profileId,
            pending.preference.eventId,
        ),
    ) == 1
}

/** Merges a canonical account snapshot without allowing it to overtake unsent local actions. */
internal fun IptvDatabase.mergeRemoteHiddenChannelPreferences(
    scope: PersonalizationScope,
    remote: List<RemoteHiddenChannelPreference>,
): Int {
    require(scope.providerId > 0L && scope.profileId.isAccountPersonalizationNamespace())
    requireActivePersonalizationProvider(scope)
    if (remote.isEmpty()) return 0
    remote.forEach { preference ->
        require(preference.serverMediaId.isSafeHiddenChannelServerId())
        require(preference.changedAt > 0L)
        require(preference.eventId.isNotBlank())
    }
    val db = writableDatabase
    return db.hiddenChannelTransaction {
        requireActivePersonalizationProvider(scope)
        requireActiveHiddenChannelNamespace(scope.profileId)
        val pendingServerIds = mutableSetOf<String>()
        val pendingMediaIds = mutableSetOf<String>()
        query(
            "hidden_channel_outbox",
            arrayOf("media_id", "server_media_id"),
            "provider_id=? AND account_namespace=?",
            scope.args(),
            null,
            null,
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                pendingMediaIds += cursor.getString(0)
                pendingServerIds += cursor.getString(1)
            }
        }

        val localIdByServerId = mutableMapOf<String, String>()
        query(
            "hidden_channel_preferences",
            arrayOf("media_id", "server_media_id"),
            "provider_id=? AND account_namespace=? AND server_media_id!=''",
            scope.args(),
            null,
            null,
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                localIdByServerId.putUniqueHiddenChannelMapping(cursor.getString(1), cursor.getString(0))
            }
        }
        query(
            "media",
            arrayOf("id", "metadata_json"),
            "provider_id=? AND type=?",
            arrayOf(scope.providerId.toString(), ContentType.LIVE.name),
            null,
            null,
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val serverMediaId = cursor.getString(1).hiddenChannelServerIdFromMetadata() ?: continue
                localIdByServerId.putUniqueHiddenChannelMapping(serverMediaId, cursor.getString(0))
            }
        }

        var changed = 0
        remote.forEach { canonical ->
            val mediaId = localIdByServerId[canonical.serverMediaId] ?: return@forEach
            if (mediaId in pendingMediaIds || canonical.serverMediaId in pendingServerIds) return@forEach
            val incoming = HiddenChannelPreference(
                scope = scope,
                mediaId = mediaId,
                serverMediaId = canonical.serverMediaId,
                hidden = canonical.hidden,
                changedAt = canonical.changedAt,
                eventId = canonical.eventId,
            )
            val previous = hiddenChannelPreference(scope.providerId, mediaId, scope.profileId)
            val canonicalizesSameEvent = previous?.eventId == incoming.eventId
            if (previous != null && !canonicalizesSameEvent && !incoming.isNewerThan(previous)) return@forEach
            insertWithOnConflict(
                "hidden_channel_preferences",
                null,
                incoming.values(),
                SQLiteDatabase.CONFLICT_REPLACE,
            ).requireHiddenChannelInserted("Remote hidden channel preference")
            execSQL(
                "UPDATE media SET user_hidden=? WHERE id=? AND provider_id=?",
                arrayOf<Any>(incoming.hidden.booleanInt(), mediaId, scope.providerId),
            )
            changed += 1
        }
        changed
    }
}

internal fun IptvDatabase.activeHiddenChannelNamespace(): String = activePersonalizationUserStateNamespace()

private fun IptvDatabase.hiddenChannelNamespace(
    providerId: Long,
    activeNamespace: String = activeHiddenChannelNamespace(),
): String {
    requireActivePersonalizationProvider(PersonalizationScope(providerId, activeNamespace))
    return activeNamespace
}

private fun SQLiteDatabase.hiddenChannelPreference(
    providerId: Long,
    mediaId: String,
    accountNamespace: String,
    activeOwnerPredicate: String? = null,
): HiddenChannelPreference? = query(
    "hidden_channel_preferences",
    null,
    "provider_id=? AND account_namespace=? AND media_id=?" +
        if (activeOwnerPredicate != null) " AND $activeOwnerPredicate" else "",
    arrayOf(providerId.toString(), accountNamespace, mediaId),
    null,
    null,
    null,
).use { cursor ->
    if (!cursor.moveToFirst()) return@use null
    HiddenChannelPreference(
        scope = PersonalizationScope(providerId, accountNamespace),
        mediaId = mediaId,
        serverMediaId = cursor.string("server_media_id"),
        hidden = cursor.int("hidden") != 0,
        changedAt = cursor.long("changed_at"),
        eventId = cursor.string("event_id"),
    )
}

private fun SQLiteDatabase.requireActiveHiddenChannelNamespace(expectedNamespace: String) {
    val active = rawQuery(
        "SELECT account_namespace FROM personalization_user_state_active WHERE slot=1",
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    require(active == expectedNamespace) { "Hidden channel preference crossed the active account boundary" }
}

private fun HiddenChannelPreference.validate() {
    require(scope.providerId > 0L)
    require(mediaId.isNotBlank())
    require(scope.profileId == LEGACY_PERSONALIZATION_NAMESPACE || scope.profileId.isAccountPersonalizationNamespace())
    require(changedAt > 0L)
    require(eventId.isNotBlank())
    require(serverMediaId.isEmpty() || serverMediaId.isSafeHiddenChannelServerId())
}

private fun HiddenChannelPreference.isNewerThan(other: HiddenChannelPreference): Boolean =
    changedAt > other.changedAt || changedAt == other.changedAt && eventId > other.eventId

private fun HiddenChannelPreference.values() = ContentValues().apply {
    put("provider_id", scope.providerId)
    put("account_namespace", scope.profileId)
    put("media_id", mediaId)
    put("server_media_id", serverMediaId)
    put("hidden", hidden.booleanInt())
    put("changed_at", changedAt)
    put("event_id", eventId)
}

private fun String.isSafeHiddenChannelServerId(): Boolean =
    isNotBlank() && length <= 512 && '/' !in this && '\\' !in this

private fun String.hiddenChannelServerIdFromMetadata(): String? = runCatching {
    JSONObject(this).optString(CatalogServerProviderClient.METADATA_SERVER_ID)
        .trim()
        .takeIf(String::isSafeHiddenChannelServerId)
}.getOrNull()

private fun MutableMap<String, String>.putUniqueHiddenChannelMapping(serverMediaId: String, mediaId: String) {
    val existing = this[serverMediaId]
    check(existing == null || existing == mediaId) { "Hidden-channel server id maps to multiple local channels" }
    if (existing == null) this[serverMediaId] = mediaId
}

private fun PersonalizationScope.args(vararg tail: String): Array<String> =
    arrayOf(providerId.toString(), profileId, *tail)

private fun Boolean.booleanInt(): Int = if (this) 1 else 0

private fun Cursor.string(name: String): String = getString(getColumnIndexOrThrow(name)).orEmpty()
private fun Cursor.long(name: String): Long = getLong(getColumnIndexOrThrow(name))
private fun Cursor.int(name: String): Int = getInt(getColumnIndexOrThrow(name))

private fun Long.requireHiddenChannelInserted(label: String) {
    check(this != -1L) { "$label could not be persisted" }
}

private inline fun <T> SQLiteDatabase.hiddenChannelTransaction(block: SQLiteDatabase.() -> T): T {
    beginTransaction()
    return try {
        val result = block()
        setTransactionSuccessful()
        result
    } finally {
        endTransaction()
    }
}
