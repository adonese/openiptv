package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.subtitle.SubtitleFormat
import dev.mohamed.openiptv.subtitle.SubtitlePreference
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import org.json.JSONObject

internal data class PendingSubtitlePreferenceMutation(
    val id: Long,
    val providerId: Long,
    val localMediaId: String,
    val serverMediaId: String,
    val preference: SubtitlePreference,
    val attemptCount: Int,
)

internal fun SQLiteDatabase.createSubtitlePreferencePersistenceTables() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS subtitle_preference_outbox(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            provider_id INTEGER NOT NULL,
            account_namespace TEXT NOT NULL,
            media_id TEXT NOT NULL,
            server_media_id TEXT NOT NULL,
            kind TEXT NOT NULL CHECK(kind IN ('OFF','EMBEDDED','OPEN_SUBTITLES')),
            track_json TEXT NOT NULL DEFAULT '',
            result_id TEXT NOT NULL DEFAULT '',
            file_id INTEGER NOT NULL DEFAULT 0,
            language TEXT NOT NULL DEFAULT '',
            label TEXT NOT NULL DEFAULT '',
            format TEXT NOT NULL DEFAULT '',
            delay_ms INTEGER NOT NULL DEFAULT 0,
            changed_at INTEGER NOT NULL,
            event_id TEXT NOT NULL,
            attempt_count INTEGER NOT NULL DEFAULT 0,
            last_attempt_at INTEGER,
            created_at INTEGER NOT NULL,
            UNIQUE(provider_id, account_namespace, media_id),
            UNIQUE(provider_id, account_namespace, event_id),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS subtitle_preference_outbox_pending " +
            "ON subtitle_preference_outbox(provider_id,account_namespace,id)",
    )
    createSubtitlePreferenceSyncStateTable()
}

private fun SQLiteDatabase.createSubtitlePreferenceSyncStateTable() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS subtitle_preference_sync_state(
            provider_id INTEGER NOT NULL,
            account_namespace TEXT NOT NULL,
            configuration_revision INTEGER NOT NULL,
            unavailable_until INTEGER NOT NULL,
            PRIMARY KEY(provider_id, account_namespace),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
}

/**
 * Temporarily suppresses calls to catalog servers that predate subtitle-preference endpoints.
 * The outbox remains intact, and a provider configuration change immediately permits a new probe.
 */
internal fun IptvDatabase.deferSubtitlePreferenceSync(
    scope: PersonalizationScope,
    configurationRevision: Long,
    unavailableUntil: Long,
) {
    require(scope.providerId > 0L && scope.profileId.isAccountPersonalizationNamespace())
    requireCapturedPersonalizationProvider(scope)
    require(configurationRevision >= 0L)
    require(unavailableUntil >= 0L)
    val db = writableDatabase.also(SQLiteDatabase::createSubtitlePreferenceSyncStateTable)
    check(db.insertWithOnConflict(
        "subtitle_preference_sync_state",
        null,
        ContentValues().apply {
            put("provider_id", scope.providerId)
            put("account_namespace", scope.profileId)
            put("configuration_revision", configurationRevision)
            put("unavailable_until", unavailableUntil)
        },
        SQLiteDatabase.CONFLICT_REPLACE,
    ) != -1L) { "Unable to defer subtitle preference synchronization" }
}

internal fun IptvDatabase.subtitlePreferenceSyncDeferred(
    scope: PersonalizationScope,
    configurationRevision: Long,
    now: Long = System.currentTimeMillis(),
): Boolean {
    require(scope.providerId > 0L && scope.profileId.isAccountPersonalizationNamespace())
    requireCapturedPersonalizationProvider(scope)
    require(configurationRevision >= 0L)
    require(now >= 0L)
    val db = writableDatabase.also(SQLiteDatabase::createSubtitlePreferenceSyncStateTable)
    return db.rawQuery(
        "SELECT 1 FROM subtitle_preference_sync_state " +
            "WHERE provider_id=? AND account_namespace=? AND configuration_revision=? " +
            "AND unavailable_until>? LIMIT 1",
        arrayOf(
            scope.providerId.toString(),
            scope.profileId,
            configurationRevision.toString(),
            now.toString(),
        ),
    ).use(Cursor::moveToFirst)
}

internal fun IptvDatabase.clearSubtitlePreferenceSyncDeferral(scope: PersonalizationScope) {
    require(scope.providerId > 0L && scope.profileId.isAccountPersonalizationNamespace())
    requireCapturedPersonalizationProvider(scope)
    val db = writableDatabase.also(SQLiteDatabase::createSubtitlePreferenceSyncStateTable)
    db.delete(
        "subtitle_preference_sync_state",
        "provider_id=? AND account_namespace=?",
        arrayOf(scope.providerId.toString(), scope.profileId),
    )
}

internal fun IptvDatabase.queueSubtitlePreference(
    preference: SubtitlePreference,
    createdAt: Long = System.currentTimeMillis(),
): PersonalizationScope? {
    require(preference.namespace.isAccountPersonalizationNamespace())
    val db = writableDatabase
    val target = db.rawQuery(
        """
        SELECT media.provider_id,media.type,media.metadata_json,providers.type
        FROM media JOIN providers ON providers.id=media.provider_id
        WHERE media.id=? AND providers.owner_namespace=?
        """.trimIndent(),
        arrayOf(preference.mediaId, db.providerOwnerNamespaceOf(preference.namespace)),
    ).use { cursor ->
        if (!cursor.moveToFirst()) return null
        val providerId = cursor.getLong(0)
        val mediaType = runCatching { ContentType.valueOf(cursor.getString(1)) }.getOrNull()
            ?: return null
        val serverMediaId = cursor.getString(2).subtitleServerMediaId() ?: return null
        val providerType = runCatching { ProviderType.valueOf(cursor.getString(3)) }.getOrNull()
            ?: return null
        if (
            providerType != ProviderType.CATALOG_SERVER ||
            mediaType !in setOf(ContentType.MOVIE, ContentType.EPISODE, ContentType.SERIES)
        ) {
            return null
        }
        Triple(providerId, serverMediaId, mediaType)
    }
    val (providerId, serverMediaId) = target
    val scope = PersonalizationScope(providerId, preference.namespace)
    db.subtitlePreferenceTransaction {
        requireCapturedPersonalizationProvider(scope)
        db.delete(
            "subtitle_preference_outbox",
            "provider_id=? AND account_namespace=? AND media_id=?",
            arrayOf(providerId.toString(), preference.namespace, preference.mediaId),
        )
        val track = preference.track
        db.insertOrThrow(
            "subtitle_preference_outbox",
            null,
            ContentValues().apply {
                put("provider_id", providerId)
                put("account_namespace", preference.namespace)
                put("media_id", preference.mediaId)
                put("server_media_id", serverMediaId)
                put("kind", preference.kind.name)
                put("track_json", track?.toPersistenceJson().orEmpty())
                put("result_id", preference.resultId)
                put("file_id", preference.fileId)
                put("language", preference.language)
                put("label", preference.label)
                put("format", preference.format?.name.orEmpty())
                put("delay_ms", preference.delayMs)
                put("changed_at", preference.changedAt)
                put("event_id", preference.eventId)
                put("created_at", createdAt)
            },
        )
    }
    return scope
}

internal fun IptvDatabase.pendingSubtitlePreferences(
    scope: PersonalizationScope,
    limit: Int = 20,
    excludeEventIds: Set<String> = emptySet(),
    prioritizeUnattempted: Boolean = false,
): List<PendingSubtitlePreferenceMutation> {
    requireCapturedPersonalizationProvider(scope)
    return readableDatabase.query(
        "subtitle_preference_outbox",
        null,
        "provider_id=? AND account_namespace=?" + accountSyncExcludedEventsClause(excludeEventIds),
        arrayOf(scope.providerId.toString(), scope.profileId) + excludeEventIds,
        null,
        null,
        if (prioritizeUnattempted) "attempt_count ASC, id ASC" else "id ASC",
        limit.coerceIn(1, 100).toString(),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.pendingSubtitlePreference())
        }
    }
}

internal fun IptvDatabase.recordSubtitlePreferenceAttempt(
    pending: PendingSubtitlePreferenceMutation,
    attemptedAt: Long = System.currentTimeMillis(),
): Boolean {
    requireCapturedPersonalizationProvider(PersonalizationScope(pending.providerId, pending.preference.namespace))
    return writableDatabase.execUpdate(
        "UPDATE subtitle_preference_outbox SET attempt_count=attempt_count+1,last_attempt_at=? " +
            "WHERE id=? AND provider_id=? AND account_namespace=? AND event_id=?",
        arrayOf<Any>(
            attemptedAt,
            pending.id,
            pending.providerId,
            pending.preference.namespace,
            pending.preference.eventId,
        ),
    ) == 1
}

internal fun IptvDatabase.acknowledgeSubtitlePreference(
    pending: PendingSubtitlePreferenceMutation,
): Boolean {
    requireCapturedPersonalizationProvider(PersonalizationScope(pending.providerId, pending.preference.namespace))
    return writableDatabase.delete(
        "subtitle_preference_outbox",
        "id=? AND provider_id=? AND account_namespace=? AND event_id=?",
        arrayOf(
            pending.id.toString(),
            pending.providerId.toString(),
            pending.preference.namespace,
            pending.preference.eventId,
        ),
    ) == 1
}

internal fun IptvDatabase.localSubtitlePreferenceMediaIds(
    providerId: Long,
    serverMediaIds: Set<String>,
): Map<String, String> {
    requireOwnedProvider(providerId)
    if (serverMediaIds.isEmpty()) return emptyMap()
    return readableDatabase.query(
        "media",
        arrayOf("id", "metadata_json"),
        "provider_id=? AND type IN (?,?,?) AND ${ownedProviderPredicate()}",
        arrayOf(
            providerId.toString(),
            ContentType.MOVIE.name,
            ContentType.EPISODE.name,
            ContentType.SERIES.name,
        ),
        null,
        null,
        null,
    ).use { cursor ->
        buildMap {
            while (cursor.moveToNext()) {
                val serverId = cursor.getString(1).subtitleServerMediaId() ?: continue
                if (serverId in serverMediaIds) put(serverId, cursor.getString(0))
            }
        }
    }
}

private fun Cursor.pendingSubtitlePreference(): PendingSubtitlePreferenceMutation {
    fun column(name: String) = getColumnIndexOrThrow(name)
    val namespace = getString(column("account_namespace"))
    val mediaId = getString(column("media_id"))
    val kind = SubtitlePreferenceKind.valueOf(getString(column("kind")))
    val track = getString(column("track_json")).takeIf(String::isNotBlank)?.subtitleTrackFromJson()
    return PendingSubtitlePreferenceMutation(
        id = getLong(column("id")),
        providerId = getLong(column("provider_id")),
        localMediaId = mediaId,
        serverMediaId = getString(column("server_media_id")),
        preference = SubtitlePreference(
            namespace = namespace,
            mediaId = mediaId,
            kind = kind,
            track = track,
            resultId = getString(column("result_id")),
            fileId = getLong(column("file_id")),
            language = getString(column("language")),
            label = getString(column("label")),
            format = getString(column("format")).takeIf(String::isNotBlank)?.let(SubtitleFormat::valueOf),
            delayMs = getLong(column("delay_ms")),
            changedAt = getLong(column("changed_at")),
            eventId = getString(column("event_id")),
        ),
        attemptCount = getInt(column("attempt_count")),
    )
}

private fun SubtitleTrackDescriptor.toPersistenceJson(): String = JSONObject()
    .put("track_id", trackId)
    .put("language", language)
    .put("label", label)
    .put("mime_type", mimeType)
    .put("role_flags", roleFlags)
    .put("selection_flags", selectionFlags)
    .put("accessibility_channel", accessibilityChannel)
    .toString()

private fun String.subtitleTrackFromJson(): SubtitleTrackDescriptor = JSONObject(this).let { root ->
    SubtitleTrackDescriptor(
        trackId = root.optString("track_id"),
        language = root.optString("language"),
        label = root.optString("label"),
        mimeType = root.optString("mime_type"),
        roleFlags = root.optInt("role_flags"),
        selectionFlags = root.optInt("selection_flags"),
        accessibilityChannel = root.optInt("accessibility_channel", -1),
    )
}

private fun String.subtitleServerMediaId(): String? = runCatching {
    JSONObject(this).optString("openiptv:server_id")
}.getOrNull()?.takeIf { id -> id.isNotBlank() && '/' !in id && '\\' !in id }

private inline fun <T> SQLiteDatabase.subtitlePreferenceTransaction(block: () -> T): T {
    beginTransaction()
    return try {
        block().also { setTransactionSuccessful() }
    } finally {
        endTransaction()
    }
}

private fun SQLiteDatabase.execUpdate(sql: String, args: Array<out Any>): Int =
    compileStatement(sql).use { statement ->
        args.forEachIndexed { index, value ->
            when (value) {
                is String -> statement.bindString(index + 1, value)
                is Long -> statement.bindLong(index + 1, value)
                is Int -> statement.bindLong(index + 1, value.toLong())
                else -> error("Unsupported SQLite bind value")
            }
        }
        statement.executeUpdateDelete()
    }
