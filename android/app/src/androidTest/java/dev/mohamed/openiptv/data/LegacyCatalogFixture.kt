package dev.mohamed.openiptv.data

import android.database.sqlite.SQLiteDatabase

/** Released catalog columns, independent of the current onCreate implementation. */
internal fun SQLiteDatabase.createLegacyProvidersTable(version: Int) {
    val configurationRevision = if (version >= 8) "configuration_revision INTEGER NOT NULL DEFAULT 0," else ""
    val ownerNamespace = if (version >= 20) "owner_namespace TEXT NOT NULL DEFAULT 'legacy-v1'," else ""
    execSQL(
        """
            CREATE TABLE providers(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                $configurationRevision
                $ownerNamespace
                name TEXT NOT NULL,
                type TEXT NOT NULL,
                server_url TEXT NOT NULL DEFAULT '',
                playlist_url TEXT NOT NULL DEFAULT '',
                epg_url TEXT NOT NULL DEFAULT '',
                user_agent TEXT NOT NULL DEFAULT '',
                mac_address TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1,
                sync_interval_hours INTEGER NOT NULL DEFAULT 6,
                last_sync_at INTEGER,
                last_sync_error TEXT,
                created_at INTEGER NOT NULL
            )
        """.trimIndent(),
    )
}

internal fun SQLiteDatabase.createLegacyMediaTable(version: Int) {
    val searchText = if (version >= 2) "search_text TEXT NOT NULL DEFAULT ''," else ""
    val userHidden = if (version >= 17) "user_hidden INTEGER NOT NULL DEFAULT 0," else ""
    val episodeIdentity = if (version >= 9) """
        series_id TEXT NOT NULL DEFAULT '',
        series_remote_id TEXT NOT NULL DEFAULT '',
        season_number INTEGER,
        episode_number INTEGER,
        episode_available INTEGER NOT NULL DEFAULT 1,
    """.trimIndent() else ""
    execSQL(
        """
            CREATE TABLE media(
                id TEXT PRIMARY KEY,
                provider_id INTEGER NOT NULL,
                remote_id TEXT NOT NULL,
                type TEXT NOT NULL,
                category_remote_id TEXT NOT NULL DEFAULT '',
                name TEXT NOT NULL,
                stream_url TEXT NOT NULL DEFAULT '',
                logo_url TEXT NOT NULL DEFAULT '',
                backdrop_url TEXT NOT NULL DEFAULT '',
                plot TEXT NOT NULL DEFAULT '',
                cast_names TEXT NOT NULL DEFAULT '',
                director TEXT NOT NULL DEFAULT '',
                genre TEXT NOT NULL DEFAULT '',
                release_date TEXT NOT NULL DEFAULT '',
                year INTEGER,
                rating REAL,
                duration_ms INTEGER,
                added_at INTEGER,
                container_extension TEXT NOT NULL DEFAULT '',
                epg_channel_id TEXT NOT NULL DEFAULT '',
                channel_number INTEGER,
                has_catchup INTEGER NOT NULL DEFAULT 0,
                catchup_source TEXT NOT NULL DEFAULT '',
                catchup_days INTEGER NOT NULL DEFAULT 0,
                headers_json TEXT NOT NULL DEFAULT '{}',
                metadata_json TEXT NOT NULL DEFAULT '{}',
                $episodeIdentity
                $userHidden
                favorite INTEGER NOT NULL DEFAULT 0,
                hidden INTEGER NOT NULL DEFAULT 0,
                locked INTEGER NOT NULL DEFAULT 0,
                resume_position_ms INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                $searchText
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent(),
    )
}

internal fun SQLiteDatabase.createLegacyMediaUserStateTable(version: Int) {
    require(version >= 5)
    val progress = if (version >= 9) """
        progress_position_ms INTEGER NOT NULL DEFAULT 0,
        duration_ms INTEGER NOT NULL DEFAULT 0,
        completed INTEGER NOT NULL DEFAULT 0,
        progress_updated_at INTEGER NOT NULL DEFAULT 0,
        progress_event_id TEXT NOT NULL DEFAULT '',
        feed_removed INTEGER NOT NULL DEFAULT 0,
        feed_reconciled_at INTEGER NOT NULL DEFAULT 0,
    """.trimIndent() else ""
    execSQL(
        """
        CREATE TABLE media_user_state(
            media_id TEXT PRIMARY KEY,
            provider_id INTEGER NOT NULL,
            favorite INTEGER NOT NULL DEFAULT 0,
            resume_position_ms INTEGER NOT NULL DEFAULT 0,
            last_played_at INTEGER,
            $progress
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    if (version >= 13) {
        // Account-scoped copies shipped with v13, before the later ownership migration.
        execSQL("""
            CREATE TABLE IF NOT EXISTS personalization_user_state_namespaces(
                account_namespace TEXT PRIMARY KEY,
                initialized_at INTEGER NOT NULL
            )
        """.trimIndent())
        execSQL("""
            CREATE TABLE IF NOT EXISTS personalization_user_state_active(
                slot INTEGER PRIMARY KEY CHECK(slot=1),
                account_namespace TEXT NOT NULL
            )
        """.trimIndent())
        execSQL("""
            CREATE TABLE IF NOT EXISTS personalization_user_state(
                account_namespace TEXT NOT NULL,
                media_id TEXT NOT NULL,
                provider_id INTEGER NOT NULL,
                favorite INTEGER NOT NULL DEFAULT 0,
                resume_position_ms INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                progress_position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                completed INTEGER NOT NULL DEFAULT 0,
                progress_updated_at INTEGER NOT NULL DEFAULT 0,
                progress_event_id TEXT NOT NULL DEFAULT '',
                feed_removed INTEGER NOT NULL DEFAULT 0,
                feed_reconciled_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(account_namespace,media_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        execSQL("CREATE INDEX IF NOT EXISTS personalization_user_state_provider " +
            "ON personalization_user_state(account_namespace,provider_id)")
        execSQL("INSERT OR IGNORE INTO personalization_user_state_namespaces VALUES('legacy-v1',1)")
        execSQL("INSERT OR IGNORE INTO personalization_user_state_active VALUES(1,'legacy-v1')")
        listOf("insert" to "INSERT", "update" to "UPDATE").forEach { (name, operation) ->
            execSQL("""
                CREATE TRIGGER IF NOT EXISTS personalization_user_state_$name
                AFTER $operation ON media_user_state
                WHEN EXISTS(SELECT 1 FROM personalization_user_state_active WHERE slot=1)
                 AND EXISTS(SELECT 1 FROM providers WHERE id=NEW.provider_id AND type='CATALOG_SERVER')
                BEGIN
                    INSERT OR REPLACE INTO personalization_user_state(
                        account_namespace,media_id,provider_id,favorite,resume_position_ms,last_played_at,
                        progress_position_ms,duration_ms,completed,progress_updated_at,progress_event_id,
                        feed_removed,feed_reconciled_at
                    )
                    SELECT account_namespace,NEW.media_id,NEW.provider_id,NEW.favorite,
                           NEW.resume_position_ms,NEW.last_played_at,NEW.progress_position_ms,NEW.duration_ms,
                           NEW.completed,NEW.progress_updated_at,NEW.progress_event_id,NEW.feed_removed,
                           NEW.feed_reconciled_at
                    FROM personalization_user_state_active WHERE slot=1;
                END
            """.trimIndent())
        }
        execSQL("""
            CREATE TRIGGER IF NOT EXISTS personalization_user_state_delete
            AFTER DELETE ON media_user_state
            WHEN EXISTS(SELECT 1 FROM personalization_user_state_active WHERE slot=1)
             AND EXISTS(SELECT 1 FROM providers WHERE id=OLD.provider_id AND type='CATALOG_SERVER')
            BEGIN
                DELETE FROM personalization_user_state
                WHERE account_namespace=(
                    SELECT account_namespace FROM personalization_user_state_active WHERE slot=1
                ) AND media_id=OLD.media_id;
            END
        """.trimIndent())
    }
}
