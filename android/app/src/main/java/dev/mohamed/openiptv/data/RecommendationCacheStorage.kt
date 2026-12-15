package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import org.json.JSONObject

/** v17 -> v18: preserve provider IDs, progress, account scopes and every cached row. */
internal fun SQLiteDatabase.upgradeRecommendationShelfCache() {
    fun addColumn(table: String, column: String, declaration: String) {
        val columns = rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
        }
        // Older upgrades may already have created the current schema.
        if (columns.isNotEmpty() && column !in columns) execSQL("ALTER TABLE $table ADD COLUMN $column $declaration")
    }
    addColumn("recommendation_sections", "next_cursor", "TEXT NOT NULL DEFAULT ''")
    addColumn("recommendation_sections", "semantic_json", "TEXT NOT NULL DEFAULT ''")
    addColumn("recommendation_items", "source_section_id", "TEXT NOT NULL DEFAULT ''")
    addColumn("recommendation_items", "source_row_index", "INTEGER")
    val hasItems = rawQuery("PRAGMA table_info(recommendation_items)", null).use { it.moveToFirst() }
    if (!hasItems) return
    execSQL("DROP INDEX IF EXISTS recommendation_items_work")
    execSQL(
        "CREATE UNIQUE INDEX recommendation_items_work " +
            "ON recommendation_items(provider_id, profile_id, section_id, canonical_work_id)",
    )
}

internal fun FeedSectionSemantic?.toRecommendationCacheJson(): String = this?.let {
    JSONObject().put("dimension", dimension).put("value", value)
        .put("content_type", contentType.name).toString()
}.orEmpty()

internal fun String.recommendationCacheSemanticOrNull(): FeedSectionSemantic? {
    if (isBlank()) return null
    return runCatching {
        val json = JSONObject(this)
        val dimension = json.getString("dimension")
        val value = json.getString("value")
        val type = ContentType.valueOf(json.getString("content_type"))
        require(dimension.isNotBlank() && value.isNotBlank())
        require(type == ContentType.MOVIE || type == ContentType.SERIES)
        FeedSectionSemantic(dimension, value, type)
    }.getOrNull()
}

internal fun SQLiteDatabase.createRecommendationRefreshTable() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS recommendation_refresh_state(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            query_key TEXT NOT NULL,
            snapshot_id TEXT NOT NULL,
            validated_at INTEGER NOT NULL,
            attempted_at INTEGER NOT NULL,
            retry_after_ms INTEGER NOT NULL,
            PRIMARY KEY(provider_id, profile_id),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
}

internal fun IptvDatabase.recommendationRefreshState(scope: PersonalizationScope): RecommendationRefreshState? =
    readableDatabase.query(
        "recommendation_refresh_state",
        arrayOf("query_key", "snapshot_id", "validated_at", "attempted_at", "retry_after_ms"),
        "provider_id=? AND profile_id=? AND ${ownedProviderPredicate()} AND " +
            personalizationProviderOwnerPredicate("provider_id", "profile_id"),
        arrayOf(scope.providerId.toString(), scope.profileId),
        null, null, null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else RecommendationRefreshState(
            cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getLong(3), cursor.getLong(4),
        )
    }

internal fun IptvDatabase.replaceRecommendationRefreshState(
    scope: PersonalizationScope,
    state: RecommendationRefreshState,
) {
    require(scope.providerId > 0 && scope.profileId.isNotBlank())
    require(state.validatedAt >= 0 && state.attemptedAt >= 0 && state.retryAfterMs >= 0)
    val db = writableDatabase
    db.beginTransactionNonExclusive()
    try {
        requireActivePersonalizationProvider(scope)
        check(db.insertWithOnConflict(
            "recommendation_refresh_state", null, ContentValues().apply {
                put("provider_id", scope.providerId)
                put("profile_id", scope.profileId)
                put("query_key", state.queryKey)
                put("snapshot_id", state.snapshotId)
                put("validated_at", state.validatedAt)
                put("attempted_at", state.attemptedAt)
                put("retry_after_ms", state.retryAfterMs)
            }, SQLiteDatabase.CONFLICT_REPLACE,
        ) != -1L) { "Unable to persist recommendation freshness" }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

/** An explicit authorization denial invalidates remote shelves, not the user's history. */
internal fun IptvDatabase.clearRejectedAccountRecommendationCaches(scope: PersonalizationScope) {
    val db = writableDatabase
    db.beginTransactionNonExclusive()
    try {
        requireActivePersonalizationProvider(scope)
        val args = arrayOf(scope.providerId.toString(), scope.profileId)
        // Snapshot children are deleted by their foreign keys in this same transaction.
        db.delete("recommendation_snapshots", "provider_id=? AND profile_id=?", args)
        db.delete("recommendation_refresh_state", "provider_id=? AND profile_id=?", args)
        db.delete("account_home_cache", "provider_id=? AND account_namespace=?", args)
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}
