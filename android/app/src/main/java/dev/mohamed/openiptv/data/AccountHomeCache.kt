package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.mohamed.openiptv.account.MAX_ACCOUNT_CATALOG_RESPONSE_BYTES
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace

internal data class AccountHomeCacheEntry(
    val etag: String,
    val responseBody: String,
    val storedAt: Long,
)

internal fun SQLiteDatabase.createAccountHomeCacheTable() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS account_home_cache(
            provider_id INTEGER NOT NULL,
            account_namespace TEXT NOT NULL,
            query_key TEXT NOT NULL,
            etag TEXT NOT NULL,
            response_body TEXT NOT NULL,
            stored_at INTEGER NOT NULL,
            PRIMARY KEY(provider_id, account_namespace, query_key),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
}

internal fun IptvDatabase.accountHomeCache(
    scope: PersonalizationScope,
    queryKey: String,
): AccountHomeCacheEntry? {
    validateAccountHomeCacheKey(scope, queryKey)
    val db = readableDatabase
    val selection = "provider_id=? AND account_namespace=? AND query_key=? AND " +
        ownedProviderPredicate() + " AND " +
        personalizationProviderOwnerPredicate("provider_id", "account_namespace")
    val args = arrayOf(scope.providerId.toString(), scope.profileId, queryKey)
    // A valid multi-shelf response can exceed Android's CursorWindow row capacity. Keep the
    // existing TEXT storage, but read bounded portions under one transaction so a replacement
    // cannot combine one response's ETag with another response's body. No migration is needed.
    db.beginTransactionNonExclusive()
    try {
        val entry = db.query(
            "account_home_cache",
            arrayOf("etag", "stored_at", "length(response_body)", "length(CAST(response_body AS BLOB))"),
            selection, args, null, null, null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val characters = cursor.getInt(2)
            if (cursor.getLong(3) !in 0L..MAX_HOME_BODY_BYTES.toLong()) return@use null
            val body = StringBuilder(characters)
            var offset = 0
            while (offset < characters) {
                db.rawQuery(
                    "SELECT substr(response_body, ?, ?) FROM account_home_cache WHERE $selection",
                    arrayOf((offset + 1).toString(), HOME_CACHE_CHUNK_CHARACTERS.toString(), *args),
                ).use { part ->
                    check(part.moveToFirst()) { "Account Home cache disappeared during a read" }
                    body.append(part.getString(0))
                }
                // SQLite length/substr count Unicode code points, unlike String.length.
                offset += HOME_CACHE_CHUNK_CHARACTERS
            }
            AccountHomeCacheEntry(cursor.getString(0), body.toString(), cursor.getLong(1))
        }
        db.setTransactionSuccessful()
        return entry
    } finally {
        db.endTransaction()
    }
}

internal fun IptvDatabase.replaceAccountHomeCache(
    scope: PersonalizationScope,
    queryKey: String,
    entry: AccountHomeCacheEntry,
) {
    validateAccountHomeCacheKey(scope, queryKey)
    require(entry.etag.length in 3..256 && entry.responseBody.toByteArray().size <= MAX_HOME_BODY_BYTES)
    require(entry.storedAt >= 0L)
    val db = writableDatabase.also(SQLiteDatabase::createAccountHomeCacheTable)
    db.beginTransactionNonExclusive()
    try {
        requireActivePersonalizationProvider(scope)
        check(
            db.insertWithOnConflict(
                "account_home_cache",
                null,
                ContentValues().apply {
                    put("provider_id", scope.providerId)
                    put("account_namespace", scope.profileId)
                    put("query_key", queryKey)
                    put("etag", entry.etag)
                    put("response_body", entry.responseBody)
                    put("stored_at", entry.storedAt)
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            ) != -1L,
        ) { "Unable to persist the account Home validator" }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

private fun validateAccountHomeCacheKey(scope: PersonalizationScope, queryKey: String) {
    require(scope.providerId > 0L && scope.profileId.isAccountPersonalizationNamespace())
    require(queryKey.length in 1..256 && queryKey.all { it.code in 0x21..0x7e })
}

internal const val MAX_HOME_BODY_BYTES = MAX_ACCOUNT_CATALOG_RESPONSE_BYTES
// Even four-byte UTF-8 code points leave each result comfortably below a 2 MiB CursorWindow.
private const val HOME_CACHE_CHUNK_CHARACTERS = 256 * 1024
