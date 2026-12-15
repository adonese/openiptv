package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.mohamed.openiptv.domain.CanonicalEpisodeTarget
import dev.mohamed.openiptv.domain.workIdentity
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.ExactMediaWorkIdentity
import dev.mohamed.openiptv.domain.ExactMediaWorkIndex
import dev.mohamed.openiptv.domain.CatalogExactWorkContext
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONTEXT
import dev.mohamed.openiptv.domain.CATALOG_EXACT_WORK_CONFIGURATION_REVISION
import dev.mohamed.openiptv.domain.LOCAL_EXACT_WORK_ROOT_IDS
import dev.mohamed.openiptv.domain.catalogExactWorkContext
import dev.mohamed.openiptv.domain.parseCatalogExactWorkContext
import dev.mohamed.openiptv.domain.catalogExactWorkPairAllowed
import dev.mohamed.openiptv.domain.effectiveCatalogExactWorkContexts
import dev.mohamed.openiptv.domain.withExactWorkRootIds
import dev.mohamed.openiptv.domain.exactMediaWorkIdentity
import dev.mohamed.openiptv.domain.compatibleExactMediaWorkSnapshot
import dev.mohamed.openiptv.domain.sameExactMediaWork
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.EpisodeFillerKeys
import dev.mohamed.openiptv.domain.episodeFillerSignature
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.domain.PlaybackOriginEvidence
import dev.mohamed.openiptv.domain.PlaybackSourceOrigin
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.compatiblePlaybackProgressSnapshots
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.Recording
import dev.mohamed.openiptv.domain.RecordingPlaybackIntent
import dev.mohamed.openiptv.domain.RecordingStatus
import dev.mohamed.openiptv.domain.SEARCH_CATEGORY_NAMES_METADATA
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.SeriesResumeTarget
import dev.mohamed.openiptv.domain.stableMediaId
import dev.mohamed.openiptv.domain.WatchProgress
import dev.mohamed.openiptv.domain.WatchProgressRestore
import dev.mohamed.openiptv.domain.withoutMediaTechnicalMetadata
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import java.util.UUID
import java.util.Locale
import org.json.JSONObject

internal data class LocalPersonalizationMigrationCounts(
    val favorites: Int,
    val progress: Int,
    val watched: Int,
    val interactions: Int,
    val recommendationSnapshots: Int,
) {
    val total: Int get() = favorites + progress + watched + interactions + recommendationSnapshots
}

internal data class AccountSynchronizationCounts(
    val providerErrors: Int,
    val queuedPersonalization: Int,
    val queuedProgress: Int,
    val quarantinedProgressFailures: Int,
)

/** One step of a deferred shared-progress replay; [lastMediaId] is null when nothing was left. */
internal data class ProgressReconcileBatch(
    val lastMediaId: String?,
    val changed: Boolean,
    val finished: Boolean,
)

internal class SeriesIdentityChangedException : IllegalStateException("Series changed while its episodes were loading")

class IptvDatabase(context: Context) : SQLiteOpenHelper(context, "open_iptv.db", null, DATABASE_VERSION) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE providers(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                configuration_revision INTEGER NOT NULL DEFAULT 0,
                owner_namespace TEXT NOT NULL DEFAULT 'legacy-v1',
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
        """.trimIndent())
        db.execSQL("CREATE INDEX providers_owner ON providers(owner_namespace,id)")
        db.createProviderSecretMutationsTable()
        db.execSQL("""
            CREATE TABLE categories(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                provider_id INTEGER NOT NULL,
                remote_id TEXT NOT NULL,
                name TEXT NOT NULL,
                prefix TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT '',
                type TEXT NOT NULL,
                sort_order INTEGER NOT NULL DEFAULT 0,
                hidden INTEGER NOT NULL DEFAULT 0,
                locked INTEGER NOT NULL DEFAULT 0,
                UNIQUE(provider_id, type, remote_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("""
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
                series_id TEXT NOT NULL DEFAULT '',
                series_remote_id TEXT NOT NULL DEFAULT '',
                season_number INTEGER,
                episode_number INTEGER,
                episode_available INTEGER NOT NULL DEFAULT 1,
                favorite INTEGER NOT NULL DEFAULT 0,
                user_hidden INTEGER NOT NULL DEFAULT 0,
                hidden INTEGER NOT NULL DEFAULT 0,
                locked INTEGER NOT NULL DEFAULT 0,
                resume_position_ms INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                search_text TEXT NOT NULL DEFAULT '',
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        db.createMediaUserStateTable()
        db.createScopedMediaUserStateTables(seedLegacy = false)
        db.createProgressOutboxTable()
        db.createPersonalizationPersistenceTables()
        db.createHiddenChannelPreferenceTables()
        db.createAccountHomeCacheTable()
        db.createRecommendationRefreshTable()
        db.createSubtitlePreferencePersistenceTables()
        db.execSQL("""
            CREATE TABLE programs(
                id TEXT PRIMARY KEY,
                provider_id INTEGER NOT NULL,
                channel_id TEXT NOT NULL,
                title TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                start_at INTEGER NOT NULL,
                end_at INTEGER NOT NULL,
                icon_url TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                episode_number TEXT NOT NULL DEFAULT '',
                rating TEXT NOT NULL DEFAULT '',
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE recordings(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                account_namespace TEXT NOT NULL DEFAULT 'legacy-v1',
                media_id TEXT NOT NULL,
                title TEXT NOT NULL,
                source_uri TEXT NOT NULL,
                headers_json TEXT NOT NULL DEFAULT '{}',
                playback_intent TEXT NOT NULL DEFAULT 'LEGACY_SOURCE',
                program_json TEXT NOT NULL DEFAULT '',
                pending_destination_uri TEXT NOT NULL DEFAULT '',
                finalization_status TEXT NOT NULL DEFAULT 'COMPLETED',
                destination_uri TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL,
                start_at INTEGER NOT NULL,
                end_at INTEGER NOT NULL,
                bytes_written INTEGER NOT NULL DEFAULT 0,
                error TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX media_provider_type_category ON media(provider_id, type, category_remote_id)")
        db.execSQL("CREATE INDEX media_name ON media(name COLLATE NOCASE)")
        db.execSQL("CREATE INDEX media_favorite ON media(favorite, provider_id, type)")
        db.execSQL("CREATE INDEX media_episode_series_order ON media(provider_id, series_remote_id, season_number, episode_number)")
        db.execSQL("CREATE INDEX programs_channel_time ON programs(provider_id, channel_id, start_at, end_at)")
        db.execSQL("CREATE INDEX recordings_status_start ON recordings(status, start_at)")
        db.createPerformanceIndexes()
        db.createSeriesEpisodeSnapshotsTable()
        db.createExactWorkIdentityTables()
        db.createViewerOwnerTable()
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v24 is additive: household viewers map to their account-wide provider owner. Create it
        // first because every owned-provider predicate below resolves through it; existing rows,
        // including the primary viewer's original namespace, need no rewrite.
        db.createViewerOwnerTable()
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE media ADD COLUMN search_text TEXT NOT NULL DEFAULT ''")
            backfillSearchText(db)
        }
        if (oldVersion < 3) {
            rebuildSearchText(db)
        }
        if (oldVersion < 4) {
            db.createPerformanceIndexes()
        }
        if (oldVersion < 5) {
            db.createMediaUserStateTable()
            db.seedMediaUserState()
        }
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE recordings ADD COLUMN playback_intent TEXT NOT NULL DEFAULT 'LEGACY_SOURCE'")
            db.execSQL("ALTER TABLE recordings ADD COLUMN program_json TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE recordings ADD COLUMN pending_destination_uri TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE recordings ADD COLUMN finalization_status TEXT NOT NULL DEFAULT 'COMPLETED'")
        }
        if (oldVersion < 8) {
            if (db.hasTable("providers") && !db.hasColumn("providers", "configuration_revision")) {
                db.execSQL("ALTER TABLE providers ADD COLUMN configuration_revision INTEGER NOT NULL DEFAULT 0")
            }
            db.createProviderSecretMutationsTable()
        }
        if (oldVersion < 9) {
            db.upgradeEpisodeIdentityColumns()
            db.upgradeProgressPersistence()
        }
        if (oldVersion < 10) {
            db.createPersonalizationPersistenceTables()
        }
        if (oldVersion < 11 && db.hasTable("recommendation_items") && !db.hasColumn("recommendation_items", "offer_id")) {
            db.execSQL("ALTER TABLE recommendation_items ADD COLUMN offer_id TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 12 && db.hasTable("recommendation_items")) {
            db.upgradeRecommendationDeliveryIndex()
        }
        if (oldVersion < 13) {
            // Providers created before configuration revisions were introduced have revision 0.
            // Promote them once so explicit adoption can preview them without changing IDs or
            // touching the separately encrypted credential store.
            if (db.hasTable("providers") && db.hasColumn("providers", "configuration_revision")) {
                db.execSQL("UPDATE providers SET configuration_revision=1 WHERE configuration_revision<=0")
            }
            db.upgradeAccountScopedProgressPersistence()
            db.upgradeAccountScopedPersonalizationEvents()
            db.seedLegacyRecommendationCacheFromDefault()
            db.createAccountFavoriteOutboxTable()
            db.createMediaUserStateTable()
            db.createScopedMediaUserStateTables(seedLegacy = true)
        }
        if (oldVersion < 14) {
            db.createSubtitlePreferencePersistenceTables()
        }
        if (oldVersion < 15) {
            db.createAccountHomeCacheTable()
        }
        if (oldVersion < 16 && db.hasTable("categories")) {
            if (!db.hasColumn("categories", "prefix")) {
                db.execSQL("ALTER TABLE categories ADD COLUMN prefix TEXT NOT NULL DEFAULT ''")
            }
            if (!db.hasColumn("categories", "description")) {
                db.execSQL("ALTER TABLE categories ADD COLUMN description TEXT NOT NULL DEFAULT ''")
            }
        }
        if (oldVersion < 17) {
            if (db.hasTable("media") && !db.hasColumn("media", "user_hidden")) {
                db.execSQL("ALTER TABLE media ADD COLUMN user_hidden INTEGER NOT NULL DEFAULT 0")
            }
            db.createHiddenChannelPreferenceTables()
        }
        if (oldVersion < 18) {
            // Additive cache-only upgrade: preserve providers, history, credentials and IDs.
            db.upgradeRecommendationShelfCache()
            db.createRecommendationRefreshTable()
        }
        if (oldVersion < 19 && db.hasTable("recordings") && !db.hasColumn("recordings", "account_namespace")) {
            db.execSQL("ALTER TABLE recordings ADD COLUMN account_namespace TEXT NOT NULL DEFAULT 'legacy-v1'")
        }
        if (oldVersion < 20 && db.hasTable("providers") && !db.hasColumn("providers", "owner_namespace")) {
            // Unowned local sources remain guest data; ownership is never inferred from credentials.
            db.execSQL("ALTER TABLE providers ADD COLUMN owner_namespace TEXT NOT NULL DEFAULT 'legacy-v1'")
            db.execSQL("CREATE INDEX providers_owner ON providers(owner_namespace,id)")
        }
        if (oldVersion < 21) db.createSeriesEpisodeSnapshotsTable()
        if (oldVersion < 22) {
            db.createExactWorkIdentityTables()
            // Newly created identity tables have no projections to reconcile per catalog row.
            // Build their complete cohorts first; only sparse watch evidence needs origins/state.
            db.backfillExactWorkIdentities(captureProgressSources = false)
            val watchedIds = db.query("media_user_state", arrayOf("media_id"),
                exactWorkWatchEvidence() + " AND " + ownedProviderPredicate(), null, null, null, null)
                .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
            db.reconcileSharedProgress(watchedIds)
        }
        if (oldVersion < 23) {
            // Sparse provenance upgrade: existing origins remain usable but unproven. No catalog
            // scan or progress projection runs while opening an already-v22 database.
            listOf(
                "source_kind" to "TEXT NOT NULL DEFAULT 'INFERRED'",
                "source_provider_id" to "INTEGER NOT NULL DEFAULT 0",
                "source_played_at" to "INTEGER NOT NULL DEFAULT 0",
                "source_available" to "INTEGER NOT NULL DEFAULT 1",
            ).forEach { (column, declaration) ->
                if (!db.hasColumn("progress_work_sources", column)) {
                    db.execSQL("ALTER TABLE progress_work_sources ADD COLUMN $column $declaration")
                }
            }
        }
    }

    /**
     * Household viewer namespaces share their account's providers. A namespace without a row is
     * its own owner, which is exactly the pre-viewer behavior for legacy and primary namespaces.
     */
    private fun SQLiteDatabase.createViewerOwnerTable() {
        execSQL(
            """
            CREATE TABLE IF NOT EXISTS personalization_viewer_owners(
                viewer_namespace TEXT PRIMARY KEY,
                owner_namespace TEXT NOT NULL,
                is_kids INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    /**
     * Durably binds [viewerNamespace] to the account-wide provider [ownerNamespace]. [isKids] only
     * selects the Kids recommendation policy for reads captured in that namespace.
     */
    internal fun registerViewerNamespace(viewerNamespace: String, ownerNamespace: String, isKids: Boolean = false) {
        require(viewerNamespace.isAccountPersonalizationNamespace() && ownerNamespace.isAccountPersonalizationNamespace())
        if (viewerNamespace == ownerNamespace) {
            // The primary viewer owns the account and is never a Kids viewer.
            require(!isKids) { "The primary viewer cannot be a Kids viewer" }
            return
        }
        val db = writableDatabase
        db.transaction {
            val existing = db.rawQuery(
                "SELECT owner_namespace FROM personalization_viewer_owners WHERE viewer_namespace=?",
                arrayOf(viewerNamespace),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            // A viewer namespace is derived from the account subject, so it can never move owners.
            check(existing == null || existing == ownerNamespace) { "Viewer belongs to another account" }
            if (existing == null) {
                db.execSQL(
                    "INSERT INTO personalization_viewer_owners(viewer_namespace,owner_namespace,is_kids,created_at) VALUES(?,?,?,?)",
                    arrayOf<Any>(viewerNamespace, ownerNamespace, if (isKids) 1 else 0, System.currentTimeMillis()),
                )
            } else {
                db.execSQL(
                    "UPDATE personalization_viewer_owners SET is_kids=? WHERE viewer_namespace=?",
                    arrayOf<Any>(if (isKids) 1 else 0, viewerNamespace),
                )
            }
        }
        viewerOwnerCache[viewerNamespace] = ownerNamespace
        viewerKidsCache[viewerNamespace] = isKids
    }

    /** True only for a registered Kids viewer; the primary and legacy namespaces never are. */
    internal fun isKidsViewerNamespace(namespace: String): Boolean = viewerKidsCache[namespace]
        ?: readableDatabase.rawQuery(
            "SELECT is_kids FROM personalization_viewer_owners WHERE viewer_namespace=?",
            arrayOf(namespace),
        ).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) != 0 }.also { viewerKidsCache[namespace] = it }

    private val viewerKidsCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private val viewerOwnerCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * The provider owner of a personalization namespace; unmapped namespaces own themselves. A
     * viewer's owner never changes once written, so lookups are cached for main-thread callers.
     */
    internal fun providerOwnerNamespaceFor(namespace: String): String =
        viewerOwnerCache[namespace] ?: readableDatabase.providerOwnerNamespaceOf(namespace).also { owner ->
            // Registration overwrites this entry, so caching a self-owned namespace is safe.
            viewerOwnerCache[namespace] = owner
        }

    internal fun activeProviderOwnerNamespace(): String =
        providerOwnerNamespaceFor(activePersonalizationUserStateNamespace())

    private fun SQLiteDatabase.createSeriesEpisodeSnapshotsTable() {
        execSQL("""
            CREATE TABLE IF NOT EXISTS series_episode_snapshots(
                provider_id INTEGER NOT NULL,
                series_remote_id TEXT NOT NULL,
                configuration_revision INTEGER NOT NULL,
                fetched_at INTEGER NOT NULL,
                episode_count INTEGER NOT NULL,
                PRIMARY KEY(provider_id, series_remote_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
    }

    /**
     * Catalog identity survives cache eviction. Progress captures an immutable origin so later
     * metadata corrections or reused provider ids cannot turn an old alias copy into new evidence.
     */
    private fun SQLiteDatabase.createExactWorkIdentityTables() {
        execSQL("""
            CREATE TABLE IF NOT EXISTS media_work_identity(
                media_id TEXT PRIMARY KEY,
                provider_id INTEGER NOT NULL,
                configuration_revision INTEGER NOT NULL,
                content_type TEXT NOT NULL,
                root_media_id TEXT NOT NULL,
                canonical_title TEXT NOT NULL DEFAULT '',
                work_year INTEGER,
                imdb_id TEXT NOT NULL DEFAULT '',
                tmdb_id TEXT NOT NULL DEFAULT '',
                tvdb_id TEXT NOT NULL DEFAULT '',
                season_number INTEGER,
                episode_number INTEGER,
                episode_available INTEGER NOT NULL DEFAULT 1,
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        execSQL("CREATE INDEX IF NOT EXISTS media_work_title ON media_work_identity(content_type,canonical_title)")
        listOf("imdb", "tmdb", "tvdb").forEach { namespace ->
            execSQL("CREATE INDEX IF NOT EXISTS media_work_" + namespace + " ON media_work_identity(content_type," + namespace + "_id)")
        }
        execSQL("CREATE INDEX IF NOT EXISTS media_work_episode ON media_work_identity(root_media_id,season_number,episode_number,episode_available)")
        execSQL("""
            CREATE TABLE IF NOT EXISTS progress_work_sources(
                account_namespace TEXT NOT NULL,
                media_id TEXT NOT NULL,
                provider_id INTEGER NOT NULL,
                source_media_id TEXT NOT NULL,
                source_root_media_id TEXT NOT NULL,
                work_type TEXT NOT NULL,
                canonical_title TEXT NOT NULL,
                work_year INTEGER,
                imdb_id TEXT NOT NULL DEFAULT '',
                tmdb_id TEXT NOT NULL DEFAULT '',
                tvdb_id TEXT NOT NULL DEFAULT '',
                season_number INTEGER,
                episode_number INTEGER,
                event_id TEXT NOT NULL DEFAULT '',
                source_kind TEXT NOT NULL DEFAULT 'INFERRED',
                source_provider_id INTEGER NOT NULL DEFAULT 0,
                source_played_at INTEGER NOT NULL DEFAULT 0,
                source_available INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY(account_namespace,media_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        execSQL("CREATE INDEX IF NOT EXISTS progress_work_origin ON progress_work_sources(account_namespace,source_root_media_id)")
    }

    private data class WorkIdentityRow(
        val mediaId: String,
        val providerId: Long,
        val contentType: ContentType,
        val rootMediaId: String,
        val work: ExactMediaWorkIdentity,
        val season: Int?,
        val episode: Int?,
        val available: Boolean,
        val rootMetadata: String = "",
    ) {
        val catalogContext: CatalogExactWorkContext? by lazy(LazyThreadSafetyMode.NONE) {
            if (!rootMetadata.contains(CATALOG_EXACT_WORK_CONTEXT)) null else runCatching {
                parseCatalogExactWorkContext(JSONObject(rootMetadata).optString(CATALOG_EXACT_WORK_CONTEXT))
                    ?.takeIf { it.rootId == rootMediaId && it.providerId == providerId &&
                        compatibleExactMediaWorkSnapshot(it.work, work) }
            }.getOrNull()
        }
    }

    private data class ExactWorkCohortReadKey(
        val root: WorkIdentityRow,
        val source: ExactMediaWorkIdentity?,
    )

    private data class CanonicalTargetRoot(
        val row: WorkIdentityRow,
        val profile: ProviderProfile,
        val serverId: String,
        val serverProviderId: Long,
    )

    /** Transaction-local reads; mutable progress entries are evicted by their persistence helpers. */
    private class ExactWorkReadCache(val database: SQLiteDatabase) {
        val rows = mutableMapOf<Pair<String, Boolean>, WorkIdentityRow?>()
        val candidates = mutableMapOf<Pair<ContentType, ExactMediaWorkIdentity>, List<WorkIdentityRow>>()
        val cohorts = mutableMapOf<ExactWorkCohortReadKey, ExactWorkCohort>()
        val peers = mutableMapOf<String, List<String>>()
        val coordinates = mutableMapOf<Triple<String, Int?, Int?>, Boolean>()
        val canonicalRoots = mutableMapOf<String, CanonicalTargetRoot?>()
        val progressSources = mutableMapOf<String, ProgressWorkSource?>()
        val userStates = mutableMapOf<String, UserState?>()
        val mediaStates = mutableMapOf<String, UserState?>()

        fun <K, V> read(values: MutableMap<K, V>, key: K, load: () -> V): V {
            if (values.containsKey(key)) return values.getValue(key)
            // Sparse startup histories can contain many works. Bound retained row/JSON/index
            // objects even there; eviction only repeats reads, never drops identity witnesses.
            if (values.size >= WRITE_BATCH_SIZE) values.clear()
            return load().also { values[key] = it }
        }

        fun clear() {
            rows.clear()
            candidates.clear()
            cohorts.clear()
            peers.clear()
            coordinates.clear()
            canonicalRoots.clear()
            progressSources.clear()
            userStates.clear()
            mediaStates.clear()
        }
    }

    private val exactWorkReadCache = ThreadLocal<ExactWorkReadCache?>()

    private fun SQLiteDatabase.currentExactWorkReadCache(): ExactWorkReadCache? =
        exactWorkReadCache.get()?.takeIf { it.database === this }

    private inline fun <T> SQLiteDatabase.withExactWorkReadCache(block: () -> T): T {
        if (currentExactWorkReadCache() != null) return block()
        check(inTransaction()) { "Work fact reuse requires a database snapshot" }
        val previous = exactWorkReadCache.get()
        exactWorkReadCache.set(ExactWorkReadCache(this))
        return try {
            block()
        } finally {
            if (previous == null) exactWorkReadCache.remove() else exactWorkReadCache.set(previous)
        }
    }

    private data class ProgressWorkSource(
        val mediaId: String,
        val rootMediaId: String,
        val work: ExactMediaWorkIdentity,
        val season: Int?,
        val episode: Int?,
        val eventId: String = "",
        val providerId: Long = 0L,
        val playedAt: Long = 0L,
        val available: Boolean = true,
        val evidence: PlaybackOriginEvidence = PlaybackOriginEvidence.INFERRED,
    )

    private fun Cursor.workIdentity() = WorkIdentityRow(
        mediaId = string("media_id"),
        providerId = long("provider_id"),
        contentType = ContentType.valueOf(string("content_type")),
        rootMediaId = string("root_media_id"),
        work = ExactMediaWorkIdentity(
            type = if (string("content_type") == ContentType.MOVIE.name) ContentType.MOVIE else ContentType.SERIES,
            title = string("canonical_title"),
            year = nullInt("work_year"),
            externalIds = workExternalIds(),
        ),
        season = nullInt("season_number"),
        episode = nullInt("episode_number"),
        available = int("episode_available") != 0,
        rootMetadata = getColumnIndex("root_metadata_json").takeIf { it >= 0 }?.let(::getString).orEmpty(),
    )

    private fun Cursor.workExternalIds(): Map<String, String> = buildMap {
        listOf("imdb", "tmdb", "tvdb").forEach { namespace ->
            string(namespace + "_id").takeIf(String::isNotBlank)?.let { put(namespace, it) }
        }
    }

    private fun SQLiteDatabase.identityOwnerPredicate(alias: String = "media_work_identity", requireEnabled: Boolean = true): String =
        ownedProviderPredicate(alias + ".provider_id") +
            " AND EXISTS (SELECT 1 FROM providers p WHERE p.id=" + alias + ".provider_id" +
            (if (requireEnabled) " AND p.enabled=1" else "") +
            " AND p.configuration_revision=" + alias + ".configuration_revision)"

    private fun SQLiteDatabase.workIdentityRows(
        selection: String,
        args: Array<String>,
        order: String = "work.media_id",
    ): List<WorkIdentityRow> = rawQuery(
        "SELECT work.*, root.metadata_json AS root_metadata_json FROM media_work_identity work " +
            "LEFT JOIN media root ON root.id=work.root_media_id AND root.provider_id=work.provider_id " +
            "WHERE " + selection + " ORDER BY " + order,
        args,
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.workIdentity()) } }

    private fun SQLiteDatabase.currentWorkIdentity(id: String, requireEnabled: Boolean = true): WorkIdentityRow? {
        fun load() = workIdentityRows("work.media_id=? AND " + identityOwnerPredicate("work", requireEnabled),
            arrayOf(id)).firstOrNull()
        val cache = currentExactWorkReadCache() ?: return load()
        return cache.read(cache.rows, id to requireEnabled, ::load)
    }

    private fun SQLiteDatabase.rootIdentity(row: WorkIdentityRow, requireEnabled: Boolean = true): WorkIdentityRow? =
        if (row.contentType == ContentType.EPISODE) currentWorkIdentity(row.rootMediaId, requireEnabled) else row

    private fun SQLiteDatabase.workCandidates(root: WorkIdentityRow): List<WorkIdentityRow> {
        val cache = currentExactWorkReadCache() ?: return loadWorkCandidates(root)
        return cache.read(cache.candidates, root.contentType to root.work) { loadWorkCandidates(root) }
    }

    private fun SQLiteDatabase.loadWorkCandidates(root: WorkIdentityRow): List<WorkIdentityRow> {
        val clauses = mutableListOf("work.canonical_title=?")
        val args = mutableListOf(root.work.title)
        root.work.externalIds.forEach { (namespace, id) ->
            clauses += "work." + namespace + "_id=?"
            args += id
        }
        args.add(0, root.work.type.name)
        val direct = workIdentityRows(
            "work.content_type=? AND (" + clauses.joinToString(" OR ") + ") AND " + identityOwnerPredicate("work"),
            args.toTypedArray(),
        )
        // A direct translated peer may supply the other side of a namespace comparison.
        // Include that one indexed hop in the ambiguity universe without recursively walking it.
        val peerKeys = direct.flatMap { it.work.externalIds.toList() }.distinct()
            .filter { (namespace, id) -> root.work.externalIds[namespace] != id }
        val extra = peerKeys.chunked(MAX_SQL_BIND_CHANNELS - 1).flatMap { keys ->
            workIdentityRows(
                "work.content_type=? AND (" + keys.joinToString(" OR ") { "work." + it.first + "_id=?" } +
                    ") AND " + identityOwnerPredicate("work"),
                (listOf(root.work.type.name) + keys.map { it.second }).toTypedArray(),
            )
        }
        return (direct + extra).distinctBy(WorkIdentityRow::mediaId)
    }

    private data class ExactWorkCohort(
        val candidates: List<WorkIdentityRow>,
        val index: ExactMediaWorkIndex,
        val contexts: Map<String, CatalogExactWorkContext?>,
    ) {
        fun pairAllowed(first: WorkIdentityRow, second: WorkIdentityRow): Boolean =
            catalogExactWorkPairAllowed(first.mediaId, first.providerId, contexts[first.mediaId],
                second.mediaId, second.providerId, contexts[second.mediaId])
    }

    private fun SQLiteDatabase.exactWorkCohort(
        root: WorkIdentityRow,
        candidates: List<WorkIdentityRow>? = null,
        extraIdentity: ExactMediaWorkIdentity? = null,
    ): ExactWorkCohort {
        fun load(): ExactWorkCohort {
            val rows = ((candidates ?: workCandidates(root)) + root).distinctBy(WorkIdentityRow::mediaId)
            val identities = rows.associate { it.mediaId to it.work }
            val contexts = effectiveCatalogExactWorkContexts(identities, rows.associate { it.mediaId to it.catalogContext })
            val index = ExactMediaWorkIndex(identities.values + listOfNotNull(extraIdentity) +
                contexts.values.filterNotNull().flatMap { it.witnesses })
            return ExactWorkCohort(rows, index, contexts)
        }
        val cache = currentExactWorkReadCache()
        // A supplied/synthetic anchor can carry newer metadata than a stored row. Only actual
        // current roots with the same complete candidate lookup can share a parsed cohort.
        return if (cache != null && candidates == null && root == currentWorkIdentity(root.mediaId)) {
            cache.read(cache.cohorts, ExactWorkCohortReadKey(root, extraIdentity), ::load)
        } else load()
    }

    private fun SQLiteDatabase.sharedRootIdentities(
        root: WorkIdentityRow,
        candidates: List<WorkIdentityRow>? = null,
    ): List<WorkIdentityRow> {
        val cohort = exactWorkCohort(root, candidates)
        return cohort.candidates.filter { it.mediaId == root.mediaId ||
            (cohort.pairAllowed(root, it) && cohort.index.same(root.work, it.work)) }
    }

    private fun SQLiteDatabase.sharedProgressPeers(id: String): List<String> {
        val cache = currentExactWorkReadCache() ?: return loadSharedProgressPeers(id)
        return cache.read(cache.peers, id) { loadSharedProgressPeers(id) }
    }

    private fun SQLiteDatabase.loadSharedProgressPeers(id: String): List<String> {
        val row = currentWorkIdentity(id) ?: return listOf(id)
        val root = rootIdentity(row) ?: return listOf(id)
        val roots = sharedRootIdentities(root)
        if (row.contentType != ContentType.EPISODE) return roots.map(WorkIdentityRow::mediaId)
        if (!usableEpisodeCoordinate(row)) return listOf(id)
        val peers = roots.flatMap { related ->
            val episodes = query(
                "media_work_identity", null,
                "content_type='EPISODE' AND root_media_id=? AND season_number=? AND episode_number=? AND " + identityOwnerPredicate(),
                arrayOf(related.mediaId, row.season.toString(), row.episode.toString()), null, null, "media_id ASC",
            ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.workIdentity() else null }.toList() }
            // Retired ids can inherit the one currently available copy. Multiple active rows at
            // one coordinate are ambiguous provider data, never evidence of equivalent episodes.
            if (episodes.count(WorkIdentityRow::available) > 1) emptyList() else episodes.map(WorkIdentityRow::mediaId)
        }
        return (listOf(id) + peers).distinct()
    }

    private fun SQLiteDatabase.usableEpisodeCoordinate(row: WorkIdentityRow): Boolean {
        if (row.contentType != ContentType.EPISODE) return true
        if (row.season == null || row.season < 0 || row.episode == null || row.episode <= 0) return false
        fun load() = query("media_work_identity", arrayOf("media_id"),
            "root_media_id=? AND season_number=? AND episode_number=? AND episode_available=1 AND " + identityOwnerPredicate(),
            arrayOf(row.rootMediaId, row.season.toString(), row.episode.toString()), null, null, null)
            .use { it.count <= 1 }
        val cache = currentExactWorkReadCache() ?: return load()
        return cache.read(cache.coordinates, Triple(row.rootMediaId, row.season, row.episode), ::load)
    }

    /**
     * The other versions of a movie, series or episode in this account's catalog: the ids watch
     * progress is shared with (the same work and, for an episode, the same season and episode).
     */
    internal fun exactWorkPeerMediaIds(mediaId: String): List<String> =
        readableDatabase.sharedProgressPeers(mediaId).filter { it != mediaId }

    /** Indexed exact-work lookup: opening a series never parses its provider's entire catalog. */
    internal fun exactWorkMediaVersions(mediaId: String): List<MediaEntry> {
        val db = readableDatabase
        val row = db.currentWorkIdentity(mediaId) ?: return emptyList()
        if (row.contentType !in setOf(ContentType.MOVIE, ContentType.SERIES)) return emptyList()
        return db.sharedRootIdentities(row).filter { it.mediaId != mediaId }
            .mapNotNull { db.mediaByIdInternal(it.mediaId) }
    }

    internal fun withCurrentExactWorkContext(entries: List<MediaEntry>): List<MediaEntry> {
        if (entries.isEmpty()) return entries
        val db = readableDatabase
        val profiles = providers().filter(ProviderProfile::enabled).associateBy(ProviderProfile::id)
        val cohorts = mutableMapOf<ExactMediaWorkIdentity, List<WorkIdentityRow>>()
        return entries.map { entry ->
            if (entry.type !in setOf(ContentType.MOVIE, ContentType.SERIES) || entry.providerId !in profiles) return@map entry
            val work = entry.exactMediaWorkIdentity()
            val row = WorkIdentityRow(entry.id, entry.providerId, entry.type, entry.id, work, null, null, true,
                JSONObject(entry.metadata - LOCAL_EXACT_WORK_ROOT_IDS).toString())
            val candidates = cohorts.getOrPut(work) { db.workCandidates(row) }
            entry.withExactWorkRootIds(db.sharedRootIdentities(row, candidates).mapTo(mutableSetOf(), WorkIdentityRow::mediaId))
        }
    }

    private fun SQLiteDatabase.persistWorkIdentity(entry: MediaEntry, captureProgressSources: Boolean = true): Boolean {
        if (entry.type !in setOf(ContentType.MOVIE, ContentType.SERIES, ContentType.EPISODE)) return false
        currentExactWorkReadCache()?.clear()
        val profile = provider(entry.providerId) ?: return false
        val episode = entry.type == ContentType.EPISODE
        val previousRoot = if (episode) null else currentWorkIdentity(entry.id, requireEnabled = false)
        val parentId = if (episode) entry.metadata["series_id"].orEmpty() else entry.id
        if (parentId.isBlank()) return false
        val work = if (episode) {
            currentWorkIdentity(parentId)?.work ?: entry.copy(
                type = ContentType.SERIES, name = entry.metadata["series_name"].orEmpty(),
            ).exactMediaWorkIdentity()
        } else entry.exactMediaWorkIdentity()
        val identity = ContentValues().apply {
            put("media_id", entry.id)
            put("provider_id", entry.providerId)
            put("configuration_revision", profile.configurationRevision)
            put("content_type", entry.type.name)
            put("root_media_id", parentId)
            put("canonical_title", work.title)
            put("work_year", work.year)
            listOf("imdb", "tmdb", "tvdb").forEach { put(it + "_id", work.externalIds[it].orEmpty()) }
            put("season_number", entry.metadata["season_number"]?.toIntOrNull())
            put("episode_number", entry.metadata["episode_number"]?.toIntOrNull())
            put("episode_available", 1)
        }
        // Feeds, search and Details re-admit the same rows all the time; only a real change is a
        // new identity (and a reason for other viewers to re-project progress later).
        if (!workIdentityRowMatches(entry.id, identity)) {
            insertWithOnConflict("media_work_identity", null, identity, SQLiteDatabase.CONFLICT_REPLACE)
            workIdentityChanged()
        }
        currentExactWorkReadCache()?.clear()
        if (!captureProgressSources) return false
        bindUnboundProgressSource(entry.id)
        if (episode) return clearInvalidProjectedProgress(entry.id)
        val changedWork = previousRoot != null && !compatibleExactMediaWorkSnapshot(previousRoot.work, work)
        if (changedWork && entry.type == ContentType.SERIES) {
            // A reused series id cannot make the old show's URLs a complete snapshot of the new one.
            update("media", ContentValues().apply { put("episode_available", 0) },
                "provider_id=? AND type='EPISODE' AND series_id=?", arrayOf(entry.providerId.toString(), entry.id))
            if (update("media_work_identity", ContentValues().apply { put("episode_available", 0) },
                    "provider_id=? AND content_type='EPISODE' AND root_media_id=?",
                    arrayOf(entry.providerId.toString(), entry.id)) > 0) workIdentityChanged()
            delete("series_episode_snapshots", "provider_id=? AND series_remote_id=?",
                arrayOf(entry.providerId.toString(), entry.remoteId))
            currentExactWorkReadCache()?.clear()
        }
        return invalidateFormerProjections(entry.id) || changedWork
    }

    private fun SQLiteDatabase.invalidateFormerProjections(rootId: String): Boolean =
        // A watched series can project progress onto hundreds of episodes that all share one
        // exact-work cohort. Validate them against one immutable snapshot of work facts, as the
        // shared-progress reconciliation already does, instead of re-reading and re-parsing the
        // same cohort for every episode. The writes below never change cached identity facts.
        if (inTransaction()) {
            withExactWorkReadCache { invalidateFormerProjectionsOnce(rootId) }
        } else {
            invalidateFormerProjectionsOnce(rootId)
        }

    private fun SQLiteDatabase.invalidateFormerProjectionsOnce(rootId: String): Boolean {
        val ids = query("progress_work_sources", arrayOf("media_id"),
            "source_root_media_id=? AND account_namespace=(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)",
            arrayOf(rootId), null, null, null)
            .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
        var changed = false
        ids.chunked(PROGRESS_READ_BATCH_SIZE).forEach { batch ->
            preloadProgressReads(batch)
            batch.forEach { id ->
                changed = clearInvalidProjectedProgress(id) || changed
                val source = progressSource(id)
                val state = userStateById(id)
                if (source != null && state != null && !(if (source.mediaId == id)
                        isOriginalProgressCompatible(id, source) else isProgressWorkCompatible(id, source))) {
                    delete("progress_outbox", "media_id=? AND event_id=? AND account_namespace=" +
                        "(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)",
                        arrayOf(id, state.progressEventId))
                }
            }
        }
        return changed
    }

    private fun SQLiteDatabase.backfillExactWorkIdentities(
        providerId: Long? = null,
        captureProgressSources: Boolean = true,
    ) {
        query("media", null,
            "type IN ('MOVIE','SERIES','EPISODE')" + if (providerId != null) " AND provider_id=?" else "",
            providerId?.let { arrayOf(it.toString()) }, null, null,
            "CASE WHEN type='EPISODE' THEN 1 ELSE 0 END, id",
        ).use { cursor ->
            // Migrations must not retain the whole provider cache on a TV app heap.
            while (cursor.moveToNext()) persistWorkIdentity(cursor.media(), captureProgressSources)
        }
        bindRetainedProgressSources(providerId)
        // The ordinary parser does not expose availability as MediaEntry metadata.
        execSQL("""
            UPDATE media_work_identity SET episode_available=COALESCE(
                (SELECT episode_available FROM media WHERE media.id=media_work_identity.media_id), 0)
            WHERE content_type='EPISODE'
        """.trimIndent())
        workIdentityChanged()
    }

    private fun SQLiteDatabase.progressSource(id: String): ProgressWorkSource? {
        fun load() = query("progress_work_sources", null,
            "media_id=? AND account_namespace=(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)",
            arrayOf(id), null, null, null,
        ).use { if (it.moveToFirst()) it.progressWorkSource() else null }
        val cache = currentExactWorkReadCache() ?: return load()
        return cache.read(cache.progressSources, id, ::load)
    }

    private fun Cursor.progressWorkSource() = ProgressWorkSource(
        mediaId = string("source_media_id"),
        rootMediaId = string("source_root_media_id"),
        work = ExactMediaWorkIdentity(ContentType.valueOf(string("work_type")),
            string("canonical_title"), nullInt("work_year"), workExternalIds()),
        season = nullInt("season_number"), episode = nullInt("episode_number"),
        eventId = string("event_id"), providerId = long("source_provider_id"),
        playedAt = long("source_played_at"), available = int("source_available") != 0,
        evidence = runCatching { PlaybackOriginEvidence.valueOf(string("source_kind")) }
            .getOrDefault(PlaybackOriginEvidence.INFERRED),
    )

    /** Bound SQLite round trips across the validation, winner selection and projection passes. */
    private fun SQLiteDatabase.preloadProgressReads(ids: List<String>) {
        val cache = currentExactWorkReadCache() ?: return
        check(ids.size <= PROGRESS_READ_BATCH_SIZE)
        fun <V> prepare(values: MutableMap<String, V?>): List<String> {
            if (values.size + ids.size > WRITE_BATCH_SIZE) values.clear()
            return ids.filter { !values.containsKey(it) }.also { missing -> missing.forEach { values[it] = null } }
        }
        fun placeholders(ids: List<String>) = ids.joinToString(",") { "?" }
        val states = prepare(cache.userStates)
        if (states.isNotEmpty()) query("media_user_state", USER_STATE_COLUMNS.toTypedArray(),
            "media_id IN (" + placeholders(states) + ") AND " + ownedProviderPredicate(),
            states.toTypedArray(), null, null, null).use { cursor ->
            while (cursor.moveToNext()) cache.userStates[cursor.string("media_id")] = cursor.userState()
        }
        val sources = prepare(cache.progressSources)
        if (sources.isNotEmpty()) query("progress_work_sources", null,
            "media_id IN (" + placeholders(sources) + ") AND account_namespace=" +
                "(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)",
            sources.toTypedArray(), null, null, null).use { cursor ->
            while (cursor.moveToNext()) cache.progressSources[cursor.string("media_id")] = cursor.progressWorkSource()
        }
        val media = prepare(cache.mediaStates)
        if (media.isNotEmpty()) query("media", arrayOf("id", "provider_id", "favorite", "resume_position_ms", "last_played_at", "duration_ms"),
            "id IN (" + placeholders(media) + ") AND " + ownedProviderPredicate(),
            media.toTypedArray(), null, null, null).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.string("id")
                cache.mediaStates[id] = cursor.mediaUserState(cache.userStates[id])
            }
        }
        if (cache.rows.size + ids.size > WRITE_BATCH_SIZE) cache.rows.clear()
        val identities = ids.filter { !cache.rows.containsKey(it to true) }
        if (identities.isNotEmpty()) {
            identities.forEach { cache.rows[it to true] = null }
            workIdentityRows("work.media_id IN (" + placeholders(identities) + ") AND " + identityOwnerPredicate("work"),
                identities.toTypedArray()).forEach { cache.rows[it.mediaId to true] = it }
        }
    }

    private fun SQLiteDatabase.captureProgressSource(id: String): ProgressWorkSource? {
        val row = currentWorkIdentity(id) ?: return null
        val root = rootIdentity(row) ?: return null
        return ProgressWorkSource(id, root.mediaId, root.work, row.season, row.episode,
            providerId = row.providerId, available = row.available)
    }

    private fun SQLiteDatabase.persistProgressSource(
        id: String,
        providerId: Long,
        source: ProgressWorkSource,
        retainedNamespace: String? = null,
        retainedEventId: String? = null,
    ) {
        currentExactWorkReadCache()?.progressSources?.remove(id)
        val namespace = retainedNamespace ?: rawQuery("SELECT account_namespace FROM personalization_user_state_active WHERE slot=1", null)
            .use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
        insertWithOnConflict("progress_work_sources", null, ContentValues().apply {
            put("account_namespace", namespace)
            put("media_id", id)
            put("provider_id", providerId)
            put("source_media_id", source.mediaId)
            put("source_root_media_id", source.rootMediaId)
            put("work_type", source.work.type.name)
            put("canonical_title", source.work.title)
            put("work_year", source.work.year)
            listOf("imdb", "tmdb", "tvdb").forEach { put(it + "_id", source.work.externalIds[it].orEmpty()) }
            put("season_number", source.season)
            put("episode_number", source.episode)
            val state = userStateById(id)
            put("event_id", retainedEventId ?: state?.progressEventId.orEmpty())
            put("source_kind", source.evidence.name)
            put("source_provider_id", source.providerId)
            put("source_played_at", source.playedAt.takeIf { it > 0L } ?: state?.progressUpdatedAt ?: 0L)
            put("source_available", source.available.booleanInt())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Series listing timestamps are not episode checkpoints; LIVE history cannot share VOD state. */
    private fun exactWorkWatchEvidence(alias: String = "media_user_state"): String =
        "$alias.progress_updated_at>0 AND EXISTS (" +
            "SELECT 1 FROM media_work_identity work WHERE work.media_id=$alias.media_id AND (" +
            "work.content_type IN ('MOVIE','EPISODE') OR (work.content_type='SERIES' AND " +
            "($alias.progress_position_ms>0 OR $alias.completed=1 OR $alias.feed_removed=1 OR " +
            "$alias.progress_event_id!=''))))"

    /** Capture inactive owner histories before cache/source revisions can erase their old facts. */
    private fun SQLiteDatabase.bindRetainedProgressSources(providerId: Long? = null) {
        val providerFilter = if (providerId == null) "" else " AND providers.id=?"
        val args = providerId?.let { arrayOf(it.toString(), it.toString()) }
        rawQuery(
            """
                SELECT state.account_namespace AS namespace,state.media_id,state.provider_id,state.progress_event_id
                FROM personalization_user_state state JOIN providers ON providers.id=state.provider_id
                WHERE ${exactWorkWatchEvidence("state")} AND providers.owner_namespace=${viewerOwnerSql("state.account_namespace")} $providerFilter
                UNION ALL
                SELECT CASE WHEN providers.owner_namespace=${viewerOwnerSql(ACTIVE_VIEWER_NAMESPACE_SQL)}
                            THEN $ACTIVE_VIEWER_NAMESPACE_SQL ELSE providers.owner_namespace END AS namespace,
                       state.media_id,state.provider_id,state.progress_event_id
                FROM media_user_state state JOIN providers ON providers.id=state.provider_id
                WHERE ${exactWorkWatchEvidence("state")} $providerFilter
            """.trimIndent(), args,
        ).use { histories ->
            while (histories.moveToNext()) {
                val namespace = histories.string("namespace")
                val id = histories.string("media_id")
                val owner = histories.long("provider_id")
                val bound = rawQuery("SELECT 1 FROM progress_work_sources WHERE account_namespace=? AND media_id=?",
                    arrayOf(namespace, id)).use(Cursor::moveToFirst)
                if (bound) continue
                fun retainedIdentity(mediaId: String): WorkIdentityRow? = query(
                    "media_work_identity", null,
                    "media_id=? AND provider_id=? AND EXISTS(SELECT 1 FROM providers p WHERE p.id=media_work_identity.provider_id " +
                        "AND p.owner_namespace=? AND p.configuration_revision=media_work_identity.configuration_revision)",
                    arrayOf(mediaId, owner.toString(), providerOwnerNamespaceOf(namespace)), null, null, null,
                ).use { identity -> if (identity.moveToFirst()) identity.workIdentity() else null }
                val row = retainedIdentity(id) ?: continue
                val root = if (row.contentType == ContentType.EPISODE) retainedIdentity(row.rootMediaId) else row
                if (root == null) continue
                persistProgressSource(id, owner,
                    ProgressWorkSource(id, root.mediaId, root.work, row.season, row.episode),
                    retainedNamespace = namespace, retainedEventId = histories.string("progress_event_id"))
            }
        }
    }

    private fun SQLiteDatabase.bindUnboundProgressSource(id: String) {
        val retained = progressSource(id)
        if (retained != null && (retained.evidence != PlaybackOriginEvidence.REMOTE ||
            (retained.work.title.isNotBlank() && (retained.work.type != ContentType.SERIES ||
                (retained.season != null && retained.episode != null && retained.episode > 0))))) return
        if ((userStateById(id)?.progressUpdatedAt ?: 0L) <= 0L) return
        val target = captureProgressSource(id) ?: return
        if (retained != null) {
            // Wire origin can precede any episode/catalog snapshot. Bind only previously unknown
            // facts; an already identified work or coordinate never changes to fit a new snapshot.
            if (retained.evidence != PlaybackOriginEvidence.REMOTE) return
            val origin = captureProgressSource(retained.mediaId)
            val root = origin?.work ?: currentWorkIdentity(retained.rootMediaId)?.work ?: target.work
            if (!compatibleExactMediaWorkSnapshot(retained.work, root) ||
                !compatibleExactMediaWorkSnapshot(root, target.work)) return
            val work = if (retained.work.title.isBlank() && retained.work.externalIds.isEmpty() &&
                retained.work.year == null) root else retained.work
            val facts = origin ?: target
            val bound = retained.copy(
                work = work,
                season = retained.season ?: facts.season,
                episode = retained.episode?.takeIf { it > 0 } ?: facts.episode,
            )
            if (bound != retained) persistProgressSource(id, target.providerId, bound)
            return
        }
        persistProgressSource(id, target.providerId, target)
    }

    private fun SQLiteDatabase.isProgressWorkCompatible(id: String, source: ProgressWorkSource): Boolean {
        val row = currentWorkIdentity(id) ?: return false
        val root = rootIdentity(row) ?: return false
        return isProgressWorkCompatible(root, source)
    }

    private fun SQLiteDatabase.isProgressWorkCompatible(
        root: WorkIdentityRow,
        source: ProgressWorkSource,
        candidates: List<WorkIdentityRow>? = null,
    ): Boolean {
        val cohort = exactWorkCohort(root, candidates, extraIdentity = source.work)
        if (!cohort.index.same(source.work, root.work)) return false
        val currentOrigin = currentWorkIdentity(source.mediaId, requireEnabled = false)?.let { rootIdentity(it, requireEnabled = false) }
            ?: currentWorkIdentity(source.rootMediaId, requireEnabled = false)
        val originProvider = currentOrigin?.providerId ?: source.providerId.takeIf { it > 0L }
            ?: source.rootMediaId.substringBefore(':').toLongOrNull() ?: return false
        if (!catalogExactWorkPairAllowed(root.mediaId, root.providerId, cohort.contexts[root.mediaId],
                source.rootMediaId, originProvider, cohort.contexts[currentOrigin?.mediaId] ?: currentOrigin?.catalogContext)) return false
        if (currentOrigin != null && !cohort.index.same(source.work, currentOrigin.work)) return false
        return currentOrigin == null || cohort.index.same(root.work, currentOrigin.work)
    }

    private fun SQLiteDatabase.isShareableProgress(id: String, source: ProgressWorkSource): Boolean {
        val row = currentWorkIdentity(id) ?: return false
        if (!usableEpisodeCoordinate(row)) return false
        if (row.contentType == ContentType.EPISODE &&
            (source.season != row.season || source.episode != row.episode ||
                source.season == null || source.season < 0 || source.episode == null || source.episode <= 0)) return false
        val originRow = currentWorkIdentity(source.mediaId)
        if (originRow != null && !usableEpisodeCoordinate(originRow)) return false
        if (originRow?.contentType == ContentType.EPISODE &&
            (originRow.season != source.season || originRow.episode != source.episode)) return false
        return isProgressWorkCompatible(id, source)
    }

    private fun SQLiteDatabase.isOriginalProgressCompatible(id: String, source: ProgressWorkSource): Boolean {
        // Temporary cache/provider unavailability does not relabel an original checkpoint.
        val row = currentWorkIdentity(id, requireEnabled = false)
        val root = row?.let { rootIdentity(it, requireEnabled = false) }
            ?: currentWorkIdentity(source.rootMediaId, requireEnabled = false) ?: return true
        if (row?.contentType == ContentType.EPISODE) {
            if (source.season != null && source.season >= 0 && row.season != null && row.season >= 0 &&
                source.season != row.season) return false
            if (source.episode != null && source.episode > 0 && row.episode != null && row.episode > 0 &&
                source.episode != row.episode) return false
        }
        return compatibleExactMediaWorkSnapshot(source.work, root.work)
    }

    private fun SQLiteDatabase.clearInvalidProjectedProgress(id: String): Boolean {
        val source = progressSource(id) ?: return false
        val compatible = if (source.mediaId == id) isOriginalProgressCompatible(id, source) else isShareableProgress(id, source)
        if (compatible) return false
        val state = userStateById(id)?.takeIf { it.progressUpdatedAt > 0L } ?: return false
        delete("progress_outbox", "media_id=? AND event_id=? AND account_namespace=" +
            "(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)", arrayOf(id, state.progressEventId))
        persistUserState(id, state.copy(
            resume = 0L, lastPlayed = null, progressPosition = 0L, duration = 0L, completed = false,
            progressUpdatedAt = 0L, progressEventId = "", feedRemoved = false, feedReconciledAt = 0L,
        ))
        update("media", ContentValues().apply { put("resume_position_ms", 0L); putNull("last_played_at") }, "id=?", arrayOf(id))
        // Retain the rejected origin/event to prevent a late ack from resurrecting this projection.
        return true
    }

    private fun SQLiteDatabase.latestSharedProgress(ids: List<String>): Pair<UserState, ProgressWorkSource>? =
        ids.mapNotNull { id ->
            val state = userStateById(id)?.takeIf { it.progressUpdatedAt > 0L } ?: return@mapNotNull null
            val source = progressSource(id) ?: return@mapNotNull null
            // A bounded feed omission is a cache visibility hint, not a new deletion event.
            val eventState = if (state.feedReconciledAt > 0L) state.copy(feedRemoved = false, feedReconciledAt = 0L) else state
            if (isShareableProgress(id, source)) eventState to source else null
        }.maxWithOrNull(compareBy<Pair<UserState, ProgressWorkSource>> { it.first.progressUpdatedAt }
            .thenBy { it.first.progressEventId }.thenBy { it.second.evidence.ordinal })

    private fun SQLiteDatabase.projectProgress(
        id: String,
        providerId: Long,
        state: UserState,
        source: ProgressWorkSource,
        forceMatchingEvent: Boolean = false,
    ): Boolean {
        val existing = userStateFromMedia(id) ?: userStateById(id) ?: UserState(providerId, false, 0L, null)
        val incoming = state.progress(id) ?: return false
        val existingSource = progressSource(id)
        if (existing.progress(id) == incoming && existingSource != null) {
            if (existingSource == source) return false
            persistProgressSource(id, providerId, source)
            return true
        }
        if (existing.feedReconciledAt > 0L && existing.progressUpdatedAt == state.progressUpdatedAt &&
            existing.progressEventId == state.progressEventId && !state.feedRemoved) return false
        val matchingEvent = incoming.eventId.isNotBlank() && incoming.eventId == existing.progressEventId &&
            (forceMatchingEvent || incoming.playedAt == existing.progressUpdatedAt)
        if (!matchingEvent && !remoteProgressWins(incoming, existing)) return false
        val resume = if (state.completed || state.feedRemoved) 0L else state.progressPosition.coerceAtLeast(0L)
        persistUserState(id, existing.copy(
            resume = resume, lastPlayed = state.progressUpdatedAt, progressPosition = state.progressPosition,
            duration = state.duration, completed = state.completed, progressUpdatedAt = state.progressUpdatedAt,
            progressEventId = state.progressEventId, feedRemoved = state.feedRemoved,
            feedReconciledAt = state.feedReconciledAt,
        ))
        update("media", ContentValues().apply {
            put("resume_position_ms", resume)
            put("last_played_at", state.progressUpdatedAt)
        }, "id=?", arrayOf(id))
        persistProgressSource(id, providerId, source)
        return true
    }

    private fun SQLiteDatabase.reconcileSharedProgress(ids: List<String>): Boolean = withExactWorkReadCache {
        val visited = mutableSetOf<String>()
        var changed = false
        ids.chunked(PROGRESS_READ_BATCH_SIZE).forEach { batch ->
            preloadProgressReads(batch)
            batch.forEach outer@ { id ->
                if (id in visited) return@outer
                val peers = sharedProgressPeers(id)
                peers.forEach {
                    bindUnboundProgressSource(it)
                    changed = clearInvalidProjectedProgress(it) || changed
                }
                visited += peers
                val (state, source) = latestSharedProgress(peers) ?: return@outer
                peers.forEach inner@ { peer ->
                    val providerId = currentWorkIdentity(peer)?.providerId ?: return@inner
                    if (isShareableProgress(peer, source)) changed = projectProgress(peer, providerId, state, source) || changed
                }
            }
        }
        changed
    }

    private fun SQLiteDatabase.reconcileRootProgress(entry: MediaEntry): Boolean =
        reconcileRootsProgress(listOf(entry.id))

    private fun SQLiteDatabase.reconcileRootsProgress(rootIds: Collection<String>): Boolean = withExactWorkReadCache {
        if (rootIds.isEmpty()) return@withExactWorkReadCache false
        // Visit each potential cohort once, including unplayed ambiguity witnesses.
        val related = rootIds.flatMap { id -> currentWorkIdentity(id)?.let { workCandidates(it) }.orEmpty() }
            .distinctBy(WorkIdentityRow::mediaId)
        val ids = related.flatMap { row ->
            listOf(row.mediaId) + query("media_work_identity", arrayOf("media_id"),
                "root_media_id=? AND EXISTS (SELECT 1 FROM media_user_state state " +
                    "WHERE state.media_id=media_work_identity.media_id AND state.progress_updated_at>0)",
                arrayOf(row.mediaId), null, null, null).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList()
            }
        }.distinct()
        reconcileSharedProgress(ids)
    }

    internal fun seriesSnapshotFetchedAt(series: MediaEntry, episodeCount: Int): Long? {
        val provider = provider(series.providerId) ?: return null
        return readableDatabase.query(
            "series_episode_snapshots", arrayOf("fetched_at"),
            "provider_id=? AND series_remote_id=? AND configuration_revision=? AND episode_count=?",
            arrayOf(provider.id.toString(), series.remoteId, provider.configurationRevision.toString(), episodeCount.toString()),
            null, null, null,
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
    }

    /** When [seriesMediaId]'s saved episode list was last fetched, without reading the list. */
    internal fun seriesListFetchedAt(seriesMediaId: String): Long? =
        readableDatabase.rawQuery(
            "SELECT s.fetched_at FROM media m JOIN providers p ON p.id=m.provider_id " +
                "JOIN series_episode_snapshots s ON s.provider_id=m.provider_id AND " +
                "s.series_remote_id=m.remote_id AND s.configuration_revision=p.configuration_revision " +
                "WHERE m.id=? AND m.type=? AND ${ownedProviderPredicate("m.provider_id")}",
            arrayOf(seriesMediaId, ContentType.SERIES.name),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    /** The saved available episodes of [series] as (id, season, episode), without parsing them. */
    internal fun savedEpisodeKeys(series: MediaEntry): Set<Triple<String, Int, Int>> =
        readableDatabase.query(
            "media", arrayOf("id", "season_number", "episode_number"),
            "provider_id=? AND type=? AND series_remote_id=? AND episode_available=1 AND ${ownedProviderPredicate()}",
            arrayOf(series.providerId.toString(), ContentType.EPISODE.name, series.remoteId),
            null, null, null,
        ).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getInt(1), cursor.getInt(2))) }
        }

    /** [series]'s saved filler labels by episode id ([episodeFillerSignature]); unlabelled rows are left out. */
    internal fun savedEpisodeFillerLabels(series: MediaEntry): Map<String, String> =
        readableDatabase.query(
            "media", arrayOf("id", "metadata_json"),
            "provider_id=? AND type=? AND series_remote_id=? AND episode_available=1 AND metadata_json LIKE ? AND " +
                ownedProviderPredicate(),
            arrayOf(series.providerId.toString(), ContentType.EPISODE.name, series.remoteId, "%${EpisodeFillerKeys.KIND}%"),
            null, null, null,
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    episodeFillerSignature(jsonMap(cursor.getString(1))).takeIf(String::isNotEmpty)
                        ?.let { put(cursor.getString(0), it) }
                }
            }
        }

    /** Marks [series]'s saved episode list as re-read just now and found unchanged. */
    internal fun touchSeriesListFetchedAt(series: MediaEntry, fetchedAt: Long) {
        val provider = provider(series.providerId) ?: return
        writableDatabase.update(
            "series_episode_snapshots",
            ContentValues().apply { put("fetched_at", fetchedAt) },
            "provider_id=? AND series_remote_id=? AND configuration_revision=?",
            arrayOf(provider.id.toString(), series.remoteId, provider.configurationRevision.toString()),
        )
    }

    /** A missing active namespace grants no access. Guest is an explicit durable namespace. */
    internal fun ownedProviderPredicate(column: String = "provider_id"): String =
        "$column IN (SELECT id FROM providers WHERE owner_namespace=" +
            viewerOwnerSql("(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)") + ")"

    internal fun requireOwnedProvider(providerId: Long) {
        check(provider(providerId) != null) { "Provider is unavailable for the active account" }
    }

    // Used only for encrypted-secret journal recovery and subject-bound account reconciliation.
    internal fun providerForOwner(id: Long, namespace: String): ProviderProfile? = readableDatabase.query(
        "providers", null, "id=? AND owner_namespace=?", arrayOf(id.toString(), namespace), null, null, null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.provider() else null }

    internal fun providersForOwner(namespace: String): List<ProviderProfile> = readableDatabase.query(
        "providers", null, "owner_namespace=?", arrayOf(namespace), null, null, "created_at ASC",
    ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.provider() else null }.toList() }

    internal fun providerExistsForSecretRecovery(id: Long): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM providers WHERE id=?", arrayOf(id.toString()),
    ).use(Cursor::moveToFirst)

    /** Only an existing trusted registry journal may recover a legacy row owner. */
    internal fun claimLegacyProviderOwnership(id: Long, revision: Long, namespace: String): Boolean {
        require(namespace.isAccountPersonalizationNamespace())
        return writableDatabase.update("providers", ContentValues().apply { put("owner_namespace", namespace) },
            "id=? AND configuration_revision=? AND owner_namespace=?",
            arrayOf(id.toString(), revision.toString(), LEGACY_PERSONALIZATION_NAMESPACE)) == 1
    }

    private fun SQLiteDatabase.createProviderSecretMutationsTable() {
        execSQL("""
            CREATE TABLE IF NOT EXISTS provider_secret_mutations(
                provider_id INTEGER PRIMARY KEY,
                operation TEXT NOT NULL CHECK(operation IN ('SAVE', 'DELETE')),
                target_ciphertext TEXT,
                created_at INTEGER NOT NULL,
                CHECK(
                    (operation = 'SAVE' AND target_ciphertext IS NOT NULL) OR
                    (operation = 'DELETE' AND target_ciphertext IS NULL)
                )
            )
        """.trimIndent())
    }

    private fun SQLiteDatabase.hasColumn(table: String, column: String): Boolean =
        rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            generateSequence { if (cursor.moveToNext()) cursor.getString(nameIndex) else null }
                .any { it == column }
        }

    private fun SQLiteDatabase.hasTable(table: String): Boolean = rawQuery(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
        arrayOf(table),
    ).use(Cursor::moveToFirst)

    private fun SQLiteDatabase.createMediaUserStateTable() {
        execSQL("""
            CREATE TABLE IF NOT EXISTS media_user_state(
                media_id TEXT PRIMARY KEY,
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
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        execSQL("CREATE INDEX IF NOT EXISTS media_user_state_provider ON media_user_state(provider_id)")
        execSQL(
            "CREATE INDEX IF NOT EXISTS media_user_state_feed " +
                "ON media_user_state(provider_id, feed_removed, completed, last_played_at DESC)",
        )
    }

    private fun SQLiteDatabase.createScopedMediaUserStateTables(seedLegacy: Boolean) {
        execSQL(
            """
            CREATE TABLE IF NOT EXISTS personalization_user_state_namespaces(
                account_namespace TEXT PRIMARY KEY,
                initialized_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        execSQL(
            """
            CREATE TABLE IF NOT EXISTS personalization_user_state_active(
                slot INTEGER PRIMARY KEY CHECK(slot=1),
                account_namespace TEXT NOT NULL
            )
            """.trimIndent(),
        )
        execSQL(
            """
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
            """.trimIndent(),
        )
        execSQL(
            "CREATE INDEX IF NOT EXISTS personalization_user_state_provider " +
                "ON personalization_user_state(account_namespace,provider_id)",
        )
        val now = System.currentTimeMillis()
        execSQL(
            "INSERT OR IGNORE INTO personalization_user_state_namespaces(account_namespace,initialized_at) " +
                "VALUES(?,?)",
            arrayOf<Any>(LEGACY_PERSONALIZATION_NAMESPACE, now),
        )
        if (seedLegacy) {
            execSQL(
                """
                INSERT OR IGNORE INTO personalization_user_state(
                    account_namespace,media_id,provider_id,favorite,resume_position_ms,last_played_at,
                    progress_position_ms,duration_ms,completed,progress_updated_at,progress_event_id,
                    feed_removed,feed_reconciled_at
                )
                SELECT ?,media_id,provider_id,favorite,resume_position_ms,last_played_at,
                       progress_position_ms,duration_ms,completed,progress_updated_at,progress_event_id,
                       feed_removed,feed_reconciled_at
                FROM media_user_state
                WHERE provider_id IN (SELECT id FROM providers WHERE type='CATALOG_SERVER')
                """.trimIndent(),
                arrayOf(LEGACY_PERSONALIZATION_NAMESPACE),
            )
        }
        execSQL(
            "INSERT OR IGNORE INTO personalization_user_state_active(slot,account_namespace) VALUES(1,?)",
            arrayOf(LEGACY_PERSONALIZATION_NAMESPACE),
        )
        execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS personalization_user_state_insert
            AFTER INSERT ON media_user_state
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
            """.trimIndent(),
        )
        execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS personalization_user_state_update
            AFTER UPDATE ON media_user_state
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
            """.trimIndent(),
        )
        execSQL(
            """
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
            """.trimIndent(),
        )
    }

    private fun SQLiteDatabase.createProgressOutboxTable() {
        execSQL("""
            CREATE TABLE IF NOT EXISTS progress_outbox(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                provider_id INTEGER NOT NULL,
                account_namespace TEXT NOT NULL DEFAULT 'legacy-v1',
                media_id TEXT NOT NULL,
                server_media_id TEXT NOT NULL,
                operation TEXT NOT NULL CHECK(operation IN ('PUT', 'DELETE')),
                position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                completed INTEGER NOT NULL DEFAULT 0,
                played_at INTEGER NOT NULL,
                event_id TEXT NOT NULL,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                last_attempt_at INTEGER,
                created_at INTEGER NOT NULL,
                UNIQUE(provider_id, account_namespace, event_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        execSQL(
            "CREATE INDEX IF NOT EXISTS progress_outbox_provider_order " +
                "ON progress_outbox(provider_id, account_namespace, id)",
        )
        execSQL(
            "CREATE INDEX IF NOT EXISTS progress_outbox_media_order " +
                "ON progress_outbox(provider_id, account_namespace, media_id, id)",
        )
        execSQL("""
            CREATE TABLE IF NOT EXISTS progress_sync_failures(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                provider_id INTEGER NOT NULL,
                account_namespace TEXT NOT NULL DEFAULT 'legacy-v1',
                media_id TEXT NOT NULL,
                server_media_id TEXT NOT NULL,
                operation TEXT NOT NULL,
                event_id TEXT NOT NULL,
                http_status INTEGER NOT NULL,
                failed_at INTEGER NOT NULL,
                UNIQUE(provider_id, account_namespace, event_id),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
        execSQL(
            "CREATE INDEX IF NOT EXISTS progress_sync_failures_provider_time " +
                "ON progress_sync_failures(provider_id, account_namespace, failed_at DESC)",
        )
        execSQL("""
            CREATE TABLE IF NOT EXISTS progress_sync_schedule(
                provider_id INTEGER NOT NULL,
                account_namespace TEXT NOT NULL DEFAULT 'legacy-v1',
                scheduled_at INTEGER NOT NULL,
                PRIMARY KEY(provider_id, account_namespace),
                FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
            )
        """.trimIndent())
    }

    /**
     * What importing account progress depends on locally besides the rows it writes: the
     * provider's configuration, whether it is enabled and who owns it, the namespace's
     * initialization (a reset viewer starts over) and the schema. Not last_sync_at: a catalog
     * server's "sync" only validates and stamps it, on every start and viewer switch. Media
     * admitted later binds its own progress. Null when the provider is gone.
     */
    /**
     * Counts changes to work identities in this process: new copies, moved roots, availability
     * and revision changes. A viewer who was away while it moved may have watched works with new
     * copies to project progress onto (see IptvRepository.scheduleDeferredProgressReconcile).
     */
    private val workIdentityChanges = java.util.concurrent.atomic.AtomicLong(0L)
    internal val workIdentityRevision: Long get() = workIdentityChanges.get()

    private fun workIdentityChanged() {
        workIdentityChanges.incrementAndGet()
    }

    private fun SQLiteDatabase.workIdentityRowMatches(mediaId: String, identity: ContentValues): Boolean =
        query("media_work_identity", null, "media_id=?", arrayOf(mediaId), null, null, null).use { cursor ->
            cursor.moveToFirst() && identity.keySet().all { column ->
                val index = cursor.getColumnIndex(column)
                index >= 0 && if (cursor.isNull(index)) identity.get(column) == null
                else cursor.getString(index) == identity.getAsString(column)
            }
        }

    internal fun accountProgressImportBasis(providerId: Long, namespace: String): String? {
        val db = readableDatabase
        val provider = db.rawQuery(
            "SELECT configuration_revision,enabled,owner_namespace FROM providers WHERE id=?",
            arrayOf(providerId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            listOf(cursor.getLong(0), cursor.getInt(1), cursor.getString(2)).joinToString(":")
        }
        val initializedAt = db.rawQuery(
            "SELECT initialized_at FROM personalization_user_state_namespaces WHERE account_namespace=?",
            arrayOf(namespace),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0).toString() else "" }
        return "$DATABASE_VERSION:$provider:$namespace:$initializedAt"
    }

    internal fun activePersonalizationUserStateNamespace(): String = readableDatabase.rawQuery(
        "SELECT account_namespace FROM personalization_user_state_active WHERE slot=1",
        null,
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else error("Active provider namespace is unavailable")
    }

    internal fun requireActivePersonalizationNamespace(
        providerId: Long,
        expectedNamespace: String,
    ) {
        writableDatabase.requireActivePersonalizationNamespace(providerId, expectedNamespace)
    }

    internal fun localPersonalizationMigrationCounts(providerId: Long): LocalPersonalizationMigrationCounts {
        requireOwnedProvider(providerId)
        val db = readableDatabase
        fun stateCount(predicate: String): Int = db.rawQuery(
            "SELECT COUNT(*) FROM personalization_user_state " +
                "WHERE account_namespace=? AND provider_id=? AND $predicate",
            arrayOf(LEGACY_PERSONALIZATION_NAMESPACE, providerId.toString()),
        ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
        val interactions = db.rawQuery(
            "SELECT COUNT(*) FROM personalization_interaction_outbox " +
                "WHERE provider_id=? AND profile_id IN (?,?)",
            arrayOf(
                providerId.toString(),
                LEGACY_PERSONALIZATION_NAMESPACE,
                DEFAULT_PERSONALIZATION_PROFILE_ID,
            ),
        ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
        val snapshots = db.rawQuery(
            "SELECT COUNT(*) FROM recommendation_snapshots " +
                "WHERE provider_id=? AND profile_id IN (?,?)",
            arrayOf(
                providerId.toString(),
                LEGACY_PERSONALIZATION_NAMESPACE,
                DEFAULT_PERSONALIZATION_PROFILE_ID,
            ),
        ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0).coerceAtMost(1) }
        val latestValidProgressAt = System.currentTimeMillis() + MAX_FUTURE_CLOCK_SKEW_MS
        return LocalPersonalizationMigrationCounts(
            favorites = stateCount("favorite!=0"),
            progress = stateCount(
                "progress_updated_at>0 AND progress_updated_at<=$latestValidProgressAt " +
                    "AND progress_position_ms>=0 AND resume_position_ms>=0 AND duration_ms>=0 " +
                    "AND (duration_ms=0 OR (progress_position_ms<=duration_ms " +
                    "AND resume_position_ms<=duration_ms)) AND completed=0",
            ),
            watched = stateCount("completed!=0"),
            interactions = interactions,
            recommendationSnapshots = snapshots,
        )
    }

    internal fun accountSynchronizationCounts(accountNamespace: String): AccountSynchronizationCounts {
        require(accountNamespace.isAccountPersonalizationNamespace())
        val db = readableDatabase
        fun count(sql: String, vararg args: String): Int = db.rawQuery(
            sql,
            args.toList().toTypedArray(),
        ).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }
        return AccountSynchronizationCounts(
            providerErrors = count(
                "SELECT COUNT(*) FROM providers WHERE enabled=1 AND type=? " +
                    "AND last_sync_error IS NOT NULL AND TRIM(last_sync_error)!='' AND owner_namespace=?",
                ProviderType.CATALOG_SERVER.name,
                providerOwnerNamespaceFor(accountNamespace),
            ),
            queuedPersonalization = count(
                "SELECT " +
                    "(SELECT COUNT(*) FROM personalization_interaction_outbox " +
                    " WHERE profile_id=? AND state='PENDING') + " +
                    "(SELECT COUNT(*) FROM account_favorite_outbox WHERE account_namespace=?) + " +
                    "(SELECT COUNT(*) FROM hidden_channel_outbox WHERE account_namespace=?) + " +
                    "(SELECT COUNT(*) FROM subtitle_preference_outbox WHERE account_namespace=?) + " +
                    "(SELECT COUNT(*) FROM personalization_sync_schedule WHERE profile_id=?)",
                accountNamespace,
                accountNamespace,
                accountNamespace,
                accountNamespace,
                accountNamespace,
            ),
            queuedProgress = count(
                "SELECT " +
                    "(SELECT COUNT(*) FROM progress_outbox WHERE account_namespace=?) + " +
                    "(SELECT COUNT(*) FROM progress_sync_schedule WHERE account_namespace=?)",
                accountNamespace,
                accountNamespace,
            ),
            quarantinedProgressFailures = count(
                "SELECT COUNT(*) FROM progress_sync_failures WHERE account_namespace=?",
                accountNamespace,
            ),
        )
    }

    /** Merges legacy materialized state only after the user-approved checkpoint is durable. */
    internal fun mergeLegacyPersonalizationUserStateIntoAccount(
        providerId: Long,
        accountNamespace: String,
        mergedAt: Long,
    ) {
        require(providerId > 0L && accountNamespace.isAccountPersonalizationNamespace() && mergedAt >= 0L)
        requireOwnedProvider(providerId)
        val db = writableDatabase
        db.transaction {
            db.requireActivePersonalizationNamespace(providerId, accountNamespace)
            db.execSQL(
                "INSERT OR IGNORE INTO personalization_user_state_namespaces(account_namespace,initialized_at) " +
                    "VALUES(?,?)",
                arrayOf<Any>(accountNamespace, mergedAt),
            )
            val changedProgressIds = mutableListOf<String>()
            db.query(
                "personalization_user_state",
                null,
                "account_namespace=? AND provider_id=?",
                arrayOf(LEGACY_PERSONALIZATION_NAMESPACE, providerId.toString()),
                null,
                null,
                "media_id ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val legacy = cursor.scopedPersonalizationUserState()
                    val target = db.query(
                        "personalization_user_state",
                        null,
                        "account_namespace=? AND media_id=?",
                        arrayOf(accountNamespace, legacy.mediaId),
                        null,
                        null,
                        null,
                    ).use { targetCursor ->
                        if (targetCursor.moveToFirst()) targetCursor.scopedPersonalizationUserState() else null
                    }
                    val merged = legacy.mergeInto(target, mergedAt)
                    db.insertWithOnConflict(
                        "personalization_user_state",
                        null,
                        merged.values(accountNamespace),
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                    if (db.rawQuery("SELECT 1 FROM media WHERE id=? LIMIT 1", arrayOf(merged.mediaId))
                            .use(Cursor::moveToFirst)
                    ) {
                        val mergedState = merged.toUserState()
                        db.persistUserState(merged.mediaId, mergedState)
                        if (mergedState.progress(merged.mediaId) != target?.toUserState()?.progress(merged.mediaId)) {
                            changedProgressIds += merged.mediaId
                        }
                        db.execSQL(
                            "UPDATE media SET favorite=?,resume_position_ms=?,last_played_at=? WHERE id=?",
                            arrayOf<Any?>(
                                merged.favorite.booleanInt(),
                                merged.resume,
                                merged.lastPlayed,
                                merged.mediaId,
                            ),
                        )
                    }
                }
            }
            // Account activation may already have completed before this explicit adoption.
            // Bind and project its changed checkpoints here, without relying on a later startup
            // to replay the entire account history. Unchanged merges do no exact-work reads.
            if (changedProgressIds.isNotEmpty()) db.reconcileSharedProgress(changedProgressIds)
        }
    }

    /**
     * Atomically swaps the legacy/account materialized view used by the existing UI queries.
     * Triggers write every subsequent media_user_state mutation through to only this namespace.
     *
     * With [deferProgressReconcile], the newly active owner's watched works are not replayed
     * here; the caller must run [reconcileActiveProgressBatch] afterwards. Returns true when a
     * different owner became active (and a deferred replay is therefore due).
     */
    internal fun switchPersonalizationUserState(
        targetNamespace: String,
        seedFromLegacyIfNew: Boolean,
        switchedAt: Long = System.currentTimeMillis(),
        deferProgressReconcile: Boolean = false,
    ): Boolean {
        require(
            targetNamespace == LEGACY_PERSONALIZATION_NAMESPACE ||
                targetNamespace.isAccountPersonalizationNamespace(),
        )
        require(switchedAt >= 0L)
        val db = writableDatabase
        return db.timedTransaction("IptvDatabase.switchPersonalizationUserState") transaction@ {
            // Viewers of one account share its providers; only their personalization differs.
            val owner = db.providerOwnerNamespaceOf(targetNamespace)
            val current = db.rawQuery(
                "SELECT account_namespace FROM personalization_user_state_active WHERE slot=1",
                null,
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            if (current != targetNamespace) {
                // Disable mirror triggers while replacing the materialized global compatibility view.
                db.delete("personalization_user_state_active", "slot=1", null)
                val initialized = db.rawQuery(
                    "SELECT 1 FROM personalization_user_state_namespaces WHERE account_namespace=? LIMIT 1",
                    arrayOf(targetNamespace),
                ).use(Cursor::moveToFirst)
                if (!initialized) {
                    db.execSQL(
                        "INSERT INTO personalization_user_state_namespaces(account_namespace,initialized_at) " +
                            "VALUES(?,?)",
                        arrayOf<Any>(targetNamespace, switchedAt),
                    )
                    if (seedFromLegacyIfNew) {
                        db.execSQL(
                            """
                            INSERT INTO personalization_user_state(
                                account_namespace,media_id,provider_id,favorite,resume_position_ms,last_played_at,
                                progress_position_ms,duration_ms,completed,progress_updated_at,progress_event_id,
                                feed_removed,feed_reconciled_at
                            )
                            SELECT ?,media_id,provider_id,favorite,resume_position_ms,last_played_at,
                                   progress_position_ms,duration_ms,completed,progress_updated_at,
                                   progress_event_id,feed_removed,feed_reconciled_at
                            FROM personalization_user_state WHERE account_namespace=? AND provider_id IN (SELECT id FROM providers WHERE owner_namespace=?)
                            """.trimIndent(),
                            arrayOf(targetNamespace, LEGACY_PERSONALIZATION_NAMESPACE, owner),
                        )
                    }
                }
                db.execSQL(
                    "UPDATE media SET favorite=0,user_hidden=0,resume_position_ms=0,last_played_at=NULL " +
                        "WHERE provider_id IN (SELECT id FROM providers WHERE type=? AND owner_namespace=?)",
                    arrayOf(ProviderType.CATALOG_SERVER.name, owner),
                )
                db.execSQL(
                    "DELETE FROM media_user_state WHERE provider_id IN " +
                        "(SELECT id FROM providers WHERE type=? AND owner_namespace=?)",
                    arrayOf(ProviderType.CATALOG_SERVER.name, owner),
                )
                db.execSQL(
                    """
                    INSERT INTO media_user_state(
                        media_id,provider_id,favorite,resume_position_ms,last_played_at,
                        progress_position_ms,duration_ms,completed,progress_updated_at,progress_event_id,
                        feed_removed,feed_reconciled_at
                    )
                    SELECT media_id,provider_id,favorite,resume_position_ms,last_played_at,
                           progress_position_ms,duration_ms,completed,progress_updated_at,progress_event_id,
                           feed_removed,feed_reconciled_at
                    FROM personalization_user_state
                    WHERE account_namespace=?
                      AND provider_id IN (SELECT id FROM providers WHERE type='CATALOG_SERVER' AND owner_namespace=?)
                    """.trimIndent(),
                    arrayOf(targetNamespace, owner),
                )
                db.execSQL(
                    """
                    UPDATE media
                    SET favorite=COALESCE((
                            SELECT favorite FROM media_user_state WHERE media_id=media.id
                        ),0),
                        resume_position_ms=COALESCE((
                            SELECT resume_position_ms FROM media_user_state WHERE media_id=media.id
                        ),0),
                        last_played_at=(
                            SELECT last_played_at FROM media_user_state WHERE media_id=media.id
                        ),
                        user_hidden=COALESCE((
                            SELECT hidden FROM hidden_channel_preferences
                            WHERE provider_id=media.provider_id
                              AND account_namespace=?
                              AND media_id=media.id
                        ),0)
                    WHERE provider_id IN (SELECT id FROM providers WHERE type='CATALOG_SERVER' AND owner_namespace=?)
                    """.trimIndent(),
                    arrayOf(targetNamespace, owner),
                )
                db.execSQL(
                    "INSERT INTO personalization_user_state_active(slot,account_namespace) VALUES(1,?)",
                    arrayOf(targetNamespace),
                )
            }
            db.selectPersonalizationNamespace(targetNamespace, switchedAt)
            if (current != targetNamespace && !deferProgressReconcile) {
                // Inactive owners need their migrated histories bound when their view becomes
                // active. The upgrade already reconciles its active owner, and subsequent
                // catalog/progress writes maintain those projections. Reopening that same owner
                // (including a foreground account sync) must not replay every watched work.
                val watchedIds = db.query("media_user_state", arrayOf("media_id"),
                    exactWorkWatchEvidence() + " AND " + ownedProviderPredicate(), null, null, null, null)
                    .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
                db.reconcileSharedProgress(watchedIds)
            }
            current != targetNamespace
        }
    }

    /**
     * One short step of the replay [switchPersonalizationUserState] deferred: re-projects shared
     * progress for up to [limit] watched works of [namespace] ordered after [afterMediaId].
     *
     * A household viewer switch replays thousands of works; doing it inside the switch held the
     * database and the switch for tens of seconds. Each step is its own transaction, so a later
     * switch waits for one step at most. Returns null once [namespace] is no longer active.
     */
    internal fun reconcileActiveProgressBatch(
        namespace: String,
        afterMediaId: String,
        limit: Int = DEFERRED_PROGRESS_RECONCILE_BATCH,
    ): ProgressReconcileBatch? {
        require(limit > 0)
        val db = writableDatabase
        return db.timedTransaction("IptvDatabase.reconcileActiveProgressBatch") transaction@ {
            val active = db.rawQuery(
                "SELECT account_namespace FROM personalization_user_state_active WHERE slot=1",
                null,
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            if (active != namespace) return@transaction null
            val ids = db.query(
                "media_user_state",
                arrayOf("media_id"),
                exactWorkWatchEvidence() + " AND " + ownedProviderPredicate() + " AND media_id>?",
                arrayOf(afterMediaId),
                null,
                null,
                "media_id",
                limit.toString(),
            ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
            ProgressReconcileBatch(
                lastMediaId = ids.lastOrNull(),
                changed = ids.isNotEmpty() && db.reconcileSharedProgress(ids),
                finished = ids.size < limit,
            )
        }
    }

    private fun SQLiteDatabase.selectPersonalizationNamespace(namespace: String, selectedAt: Long) {
        if (
            !hasTable("personalization_profiles") ||
            !hasTable("personalization_profile_selection")
        ) return
        execSQL(
            """
            INSERT OR IGNORE INTO personalization_profiles(provider_id,profile_id,created_at,last_seen_at)
            SELECT id,?, ?, ? FROM providers WHERE type=?
            """.trimIndent(),
            arrayOf<Any>(namespace, selectedAt, selectedAt, ProviderType.CATALOG_SERVER.name),
        )
        execSQL(
            "UPDATE personalization_profiles SET last_seen_at=MAX(last_seen_at,?) WHERE profile_id=?",
            arrayOf<Any>(selectedAt, namespace),
        )
        execSQL(
            """
            INSERT OR REPLACE INTO personalization_profile_selection(provider_id,profile_id,selected_at)
            SELECT id,?,? FROM providers WHERE type=?
            """.trimIndent(),
            arrayOf<Any>(namespace, selectedAt, ProviderType.CATALOG_SERVER.name),
        )
    }

    private fun SQLiteDatabase.upgradeAccountScopedProgressPersistence() {
        if (hasTable("progress_outbox") && !hasColumn("progress_outbox", "account_namespace")) {
            execSQL(
                "ALTER TABLE progress_outbox ADD COLUMN account_namespace TEXT NOT NULL " +
                    "DEFAULT '$LEGACY_PERSONALIZATION_NAMESPACE'",
            )
        }
        if (hasTable("progress_sync_failures") && !hasColumn("progress_sync_failures", "account_namespace")) {
            execSQL(
                "ALTER TABLE progress_sync_failures ADD COLUMN account_namespace TEXT NOT NULL " +
                "DEFAULT '$LEGACY_PERSONALIZATION_NAMESPACE'",
            )
        }
        rebuildAccountScopedProgressOutbox()
        rebuildAccountScopedProgressFailures()
        if (hasTable("progress_sync_schedule")) {
            execSQL("ALTER TABLE progress_sync_schedule RENAME TO progress_sync_schedule_legacy")
            execSQL(
                """
                    CREATE TABLE progress_sync_schedule(
                        provider_id INTEGER NOT NULL,
                        account_namespace TEXT NOT NULL DEFAULT '$LEGACY_PERSONALIZATION_NAMESPACE',
                        scheduled_at INTEGER NOT NULL,
                        PRIMARY KEY(provider_id, account_namespace),
                        FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                    )
                """.trimIndent(),
            )
            execSQL(
                "INSERT OR IGNORE INTO progress_sync_schedule(provider_id,account_namespace,scheduled_at) " +
                    "SELECT provider_id,'$LEGACY_PERSONALIZATION_NAMESPACE',scheduled_at " +
                    "FROM progress_sync_schedule_legacy",
            )
            execSQL("DROP TABLE progress_sync_schedule_legacy")
        }
        execSQL("DROP INDEX IF EXISTS progress_outbox_provider_order")
        execSQL("DROP INDEX IF EXISTS progress_outbox_media_order")
        execSQL("DROP INDEX IF EXISTS progress_sync_failures_provider_time")
        execSQL(
            "CREATE INDEX IF NOT EXISTS progress_outbox_provider_order " +
                "ON progress_outbox(provider_id, account_namespace, id)",
        )
        execSQL(
            "CREATE INDEX IF NOT EXISTS progress_outbox_media_order " +
                "ON progress_outbox(provider_id, account_namespace, media_id, id)",
        )
        execSQL(
            "CREATE INDEX IF NOT EXISTS progress_sync_failures_provider_time " +
                "ON progress_sync_failures(provider_id, account_namespace, failed_at DESC)",
        )
    }

    /** SQLite cannot widen an existing UNIQUE constraint, so v12 tables must be rebuilt. */
    private fun SQLiteDatabase.rebuildAccountScopedProgressOutbox() {
        if (!hasTable("progress_outbox")) return
        execSQL("ALTER TABLE progress_outbox RENAME TO progress_outbox_v12")
        execSQL(
            """
                CREATE TABLE progress_outbox(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider_id INTEGER NOT NULL,
                    account_namespace TEXT NOT NULL DEFAULT '$LEGACY_PERSONALIZATION_NAMESPACE',
                    media_id TEXT NOT NULL,
                    server_media_id TEXT NOT NULL,
                    operation TEXT NOT NULL CHECK(operation IN ('PUT', 'DELETE')),
                    position_ms INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    completed INTEGER NOT NULL DEFAULT 0,
                    played_at INTEGER NOT NULL,
                    event_id TEXT NOT NULL,
                    attempt_count INTEGER NOT NULL DEFAULT 0,
                    last_attempt_at INTEGER,
                    created_at INTEGER NOT NULL,
                    UNIQUE(provider_id, account_namespace, event_id),
                    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                )
            """.trimIndent(),
        )
        execSQL(
            """
                INSERT INTO progress_outbox(
                    id,provider_id,account_namespace,media_id,server_media_id,operation,
                    position_ms,duration_ms,completed,played_at,event_id,attempt_count,
                    last_attempt_at,created_at
                )
                SELECT id,provider_id,account_namespace,media_id,server_media_id,operation,
                       position_ms,duration_ms,completed,played_at,event_id,attempt_count,
                       last_attempt_at,created_at
                FROM progress_outbox_v12
            """.trimIndent(),
        )
        execSQL("DROP TABLE progress_outbox_v12")
    }

    private fun SQLiteDatabase.rebuildAccountScopedProgressFailures() {
        if (!hasTable("progress_sync_failures")) return
        execSQL("ALTER TABLE progress_sync_failures RENAME TO progress_sync_failures_v12")
        execSQL(
            """
                CREATE TABLE progress_sync_failures(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider_id INTEGER NOT NULL,
                    account_namespace TEXT NOT NULL DEFAULT '$LEGACY_PERSONALIZATION_NAMESPACE',
                    media_id TEXT NOT NULL,
                    server_media_id TEXT NOT NULL,
                    operation TEXT NOT NULL,
                    event_id TEXT NOT NULL,
                    http_status INTEGER NOT NULL,
                    failed_at INTEGER NOT NULL,
                    UNIQUE(provider_id, account_namespace, event_id),
                    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                )
            """.trimIndent(),
        )
        execSQL(
            """
                INSERT INTO progress_sync_failures(
                    id,provider_id,account_namespace,media_id,server_media_id,operation,
                    event_id,http_status,failed_at
                )
                SELECT id,provider_id,account_namespace,media_id,server_media_id,operation,
                       event_id,http_status,failed_at
                FROM progress_sync_failures_v12
            """.trimIndent(),
        )
        execSQL("DROP TABLE progress_sync_failures_v12")
    }

    private fun SQLiteDatabase.upgradeProgressPersistence() {
        if (hasTable("media_user_state")) {
            listOf(
                "progress_position_ms INTEGER NOT NULL DEFAULT 0",
                "duration_ms INTEGER NOT NULL DEFAULT 0",
                "completed INTEGER NOT NULL DEFAULT 0",
                "progress_updated_at INTEGER NOT NULL DEFAULT 0",
                "progress_event_id TEXT NOT NULL DEFAULT ''",
                "feed_removed INTEGER NOT NULL DEFAULT 0",
                "feed_reconciled_at INTEGER NOT NULL DEFAULT 0",
            ).forEach { definition ->
                val column = definition.substringBefore(' ')
                if (!hasColumn("media_user_state", column)) {
                    execSQL("ALTER TABLE media_user_state ADD COLUMN $definition")
                }
            }
            val mediaDuration = if (hasColumn("media", "duration_ms")) {
                "COALESCE((SELECT media.duration_ms FROM media WHERE media.id=media_user_state.media_id), 0)"
            } else {
                "0"
            }
            execSQL("""
                UPDATE media_user_state
                SET progress_position_ms=resume_position_ms,
                    duration_ms=$mediaDuration,
                    progress_updated_at=COALESCE(last_played_at, 0)
            """.trimIndent())
        } else {
            createMediaUserStateTable()
            if (hasTable("media")) seedMediaUserState()
        }
        createMediaUserStateTable()
        createProgressOutboxTable()
        seedMigratedCatalogServerProgressOutbox()
    }

    /**
     * Carries pre-v9 Catalog Server resume state into the new durable protocol. Without this,
     * an upgraded device would not converge until playback happened to emit another checkpoint.
     */
    private fun SQLiteDatabase.seedMigratedCatalogServerProgressOutbox() {
        val requiredMediaColumns = listOf("provider_id", "type", "metadata_json")
        if (
            !hasTable("providers") ||
            !hasColumn("providers", "type") ||
            requiredMediaColumns.any { !hasColumn("media", it) }
        ) return
        rawQuery(
            """
                SELECT media.id, media.provider_id, media.type, media.metadata_json,
                       media_user_state.progress_position_ms, media_user_state.duration_ms,
                       media_user_state.progress_updated_at
                FROM media
                JOIN media_user_state ON media_user_state.media_id=media.id
                JOIN providers ON providers.id=media.provider_id
                WHERE providers.type=?
                  AND media.type IN (?, ?)
                  AND media_user_state.progress_position_ms>0
                  AND media_user_state.duration_ms>0
                  AND media_user_state.progress_updated_at>0
            """.trimIndent(),
            arrayOf(ProviderType.CATALOG_SERVER.name, ContentType.MOVIE.name, ContentType.EPISODE.name),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val mediaId = cursor.getString(0)
                val providerId = cursor.getLong(1)
                val type = runCatching { ContentType.valueOf(cursor.getString(2)) }.getOrNull() ?: continue
                val serverId = jsonMap(cursor.getString(3))[SERVER_MEDIA_ID_METADATA].orEmpty()
                if (!serverId.isValidProgressServerId(type)) continue
                val eventId = UUID.randomUUID().toString()
                val playedAt = cursor.getLong(6)
                insertWithOnConflict(
                    "progress_outbox",
                    null,
                    ContentValues().apply {
                        put("provider_id", providerId)
                        put("media_id", mediaId)
                        put("server_media_id", serverId)
                        put("operation", ProgressOutboxOperation.PUT.name)
                        put("position_ms", cursor.getLong(4))
                        put("duration_ms", cursor.getLong(5))
                        put("completed", 0)
                        put("played_at", playedAt)
                        put("event_id", eventId)
                        put("created_at", playedAt)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                execSQL(
                    "UPDATE media_user_state SET progress_event_id=? WHERE media_id=? AND progress_event_id=''",
                    arrayOf(eventId, mediaId),
                )
            }
        }
    }

    private fun String.isValidProgressServerId(type: ContentType): Boolean {
        val parts = split(':', limit = 3)
        if (parts.size != 3 || parts[0].isBlank() || parts[2].isBlank()) return false
        return parts[1].equals(type.name, ignoreCase = true)
    }

    private fun SQLiteDatabase.upgradeEpisodeIdentityColumns() {
        if (!hasTable("media")) return
        listOf(
            "series_id TEXT NOT NULL DEFAULT ''",
            "series_remote_id TEXT NOT NULL DEFAULT ''",
            "season_number INTEGER",
            "episode_number INTEGER",
            "episode_available INTEGER NOT NULL DEFAULT 1",
        ).forEach { definition ->
            val column = definition.substringBefore(' ')
            if (!hasColumn("media", column)) execSQL("ALTER TABLE media ADD COLUMN $definition")
        }
        if (hasColumn("media", "metadata_json")) {
            query("media", arrayOf("id", "metadata_json"), "type=?", arrayOf(ContentType.EPISODE.name), null, null, null).use { cursor ->
                while (cursor.moveToNext()) {
                    val metadata = jsonMap(cursor.string("metadata_json"))
                    update(
                        "media",
                        ContentValues().apply {
                            put("series_id", metadata["series_id"].orEmpty())
                            put("series_remote_id", metadata["series_remote_id"].orEmpty())
                            metadata["season_number"]?.toIntOrNull()?.let { put("season_number", it) }
                            metadata["episode_number"]?.toIntOrNull()?.let { put("episode_number", it) }
                        },
                        "id=?",
                        arrayOf(cursor.string("id")),
                    )
                }
            }
        }
        if (hasColumn("media", "provider_id")) {
            execSQL(
                "CREATE INDEX IF NOT EXISTS media_episode_series_order " +
                    "ON media(provider_id, series_remote_id, season_number, episode_number)",
            )
        }
    }

    private fun SQLiteDatabase.seedMediaUserState() {
        val mediaDuration = if (hasColumn("media", "duration_ms")) "COALESCE(duration_ms, 0)" else "0"
        execSQL("""
            INSERT OR REPLACE INTO media_user_state(
                media_id,
                provider_id,
                favorite,
                resume_position_ms,
                last_played_at,
                progress_position_ms,
                duration_ms,
                completed,
                progress_updated_at,
                progress_event_id,
                feed_removed
                ,feed_reconciled_at
            )
            SELECT
                id,
                provider_id,
                favorite,
                resume_position_ms,
                last_played_at,
                resume_position_ms,
                $mediaDuration,
                0,
                COALESCE(last_played_at, 0),
                '',
                0
                ,0
            FROM media
            WHERE favorite != 0
               OR resume_position_ms > 0
               OR last_played_at IS NOT NULL
        """.trimIndent())
    }

    private fun SQLiteDatabase.createPerformanceIndexes() {
        execSQL("CREATE INDEX IF NOT EXISTS media_provider_type_hidden_name ON media(provider_id, type, hidden, name COLLATE NOCASE)")
        execSQL("CREATE INDEX IF NOT EXISTS media_provider_type_hidden_channel ON media(provider_id, type, hidden, channel_number)")
        execSQL("CREATE INDEX IF NOT EXISTS media_type_hidden_provider ON media(type, hidden, provider_id)")
        execSQL("CREATE INDEX IF NOT EXISTS programs_channel_end_start ON programs(provider_id, channel_id, end_at, start_at)")
    }

    fun saveProvider(profile: ProviderProfile): Long = saveProviderConfiguration(profile, targetCiphertext = null).id

    internal fun saveProviderWithSecretMutation(
        profile: ProviderProfile,
        targetCiphertext: String,
        invalidateCatalog: Boolean = false,
        invalidatePrograms: Boolean = false,
        ownerNamespace: String = activeProviderOwnerNamespace(),
        preserveAccountProgress: Boolean = false,
    ): ProviderProfile = saveProviderConfiguration(
        profile = profile,
        targetCiphertext = targetCiphertext,
        invalidateCatalog = invalidateCatalog,
        invalidatePrograms = invalidatePrograms,
        ownerNamespace = ownerNamespace,
        preserveAccountProgress = preserveAccountProgress,
    )

    private fun saveProviderConfiguration(
        profile: ProviderProfile,
        targetCiphertext: String?,
        invalidateCatalog: Boolean = false,
        invalidatePrograms: Boolean = false,
        ownerNamespace: String = activeProviderOwnerNamespace(),
        preserveAccountProgress: Boolean = false,
    ): ProviderProfile {
        val db = writableDatabase
        require(ownerNamespace == LEGACY_PERSONALIZATION_NAMESPACE || ownerNamespace.isAccountPersonalizationNamespace())
        require(!preserveAccountProgress || (ownerNamespace.isAccountPersonalizationNamespace() && profile.type == ProviderType.CATALOG_SERVER))
        return db.transaction {
            if (profile.id > 0L && invalidateCatalog && preserveAccountProgress) {
                db.bindRetainedProgressSources(profile.id)
            }
            val previouslyEnabled = profile.id.takeIf { it > 0L }?.let { db.provider(it)?.enabled }
            val ownedProfile = profile.copy(ownerNamespace = ownerNamespace)
            val id: Long
            val revision: Long
            if (profile.id == 0L) {
                revision = 1L
                id = db.insertOrThrow("providers", null, ownedProfile.insertValues(revision))
            } else {
                revision = profile.configurationRevision + 1L
                val values = ownedProfile.editableValues(revision)
                val changed = db.update(
                    "providers",
                    values,
                    "id=? AND configuration_revision=? AND owner_namespace=?",
                    arrayOf(profile.id.toString(), profile.configurationRevision.toString(), ownerNamespace),
                )
                if (changed != 1) throw ProviderConfigurationChangedException()
                id = profile.id
            }
            if (targetCiphertext != null) {
                db.insertWithOnConflict(
                    "provider_secret_mutations",
                    null,
                    ProviderSecretMutation(
                        providerId = id,
                        operation = ProviderSecretMutationOperation.SAVE,
                        targetCiphertext = targetCiphertext,
                    ).values(),
                    SQLiteDatabase.CONFLICT_REPLACE,
                ).also { check(it != -1L) { "Provider credential mutation could not be staged" } }
            }
            if (!invalidateCatalog) {
                db.update("media_work_identity", ContentValues().apply { put("configuration_revision", revision) },
                    "provider_id=?", arrayOf(id.toString()))
                workIdentityChanged()
            }
            if (invalidateCatalog) {
                if (!preserveAccountProgress) {
                    db.delete("progress_outbox", "provider_id=?", arrayOf(id.toString()))
                }
                db.delete("categories", "provider_id=?", arrayOf(id.toString()))
                db.delete("media", "provider_id=?", arrayOf(id.toString()))
                db.delete("programs", "provider_id=?", arrayOf(id.toString()))
            } else if (invalidatePrograms) {
                db.delete("programs", "provider_id=?", arrayOf(id.toString()))
            }
            if (!invalidateCatalog && previouslyEnabled != null && previouslyEnabled != profile.enabled &&
                ownerNamespace == activeProviderOwnerNamespace()) {
                // Enabling retained identities can introduce conflicting evidence without a new
                // catalog snapshot. Revalidate sparse watched rows before any direct queue reads.
                val watchedIds = db.query("media_user_state", arrayOf("media_id"),
                    exactWorkWatchEvidence() + " AND " + ownedProviderPredicate(), null, null, null, null)
                    .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
                db.reconcileSharedProgress(watchedIds)
            }
            db.provider(id) ?: error("Saved provider could not be reloaded")
        }
    }

    fun providers(): List<ProviderProfile> = readableDatabase.query(
        "providers", null, ownedProviderPredicate("id"), null, null, null, "created_at ASC",
    ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.provider() else null }.toList() }

    fun provider(id: Long): ProviderProfile? = readableDatabase.query(
        "providers", null, "id=? AND ${ownedProviderPredicate("id")}", arrayOf(id.toString()), null, null, null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.provider() else null }

    fun deleteProvider(id: Long) { writableDatabase.delete("providers", "id=? AND ${ownedProviderPredicate("id")}", arrayOf(id.toString())) }

    internal fun deleteProviderWithSecretMutation(id: Long, ownerNamespace: String = activeProviderOwnerNamespace()): Boolean {
        val db = writableDatabase
        return db.transaction {
            if (providerForOwner(id, ownerNamespace) == null) return@transaction false
            db.insertWithOnConflict(
                "provider_secret_mutations",
                null,
                ProviderSecretMutation(
                    providerId = id,
                    operation = ProviderSecretMutationOperation.DELETE,
                ).values(),
                SQLiteDatabase.CONFLICT_REPLACE,
            ).also { check(it != -1L) { "Provider credential deletion could not be staged" } }
            check(db.delete("providers", "id=?", arrayOf(id.toString())) == 1) {
                "Provider could not be deleted"
            }
            true
        }
    }

    internal fun providerSecretMutation(providerId: Long): ProviderSecretMutation? = readableDatabase.query(
        "provider_secret_mutations",
        null,
        "provider_id=?",
        arrayOf(providerId.toString()),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.providerSecretMutation() else null }

    internal fun providerSecretMutations(): List<ProviderSecretMutation> = readableDatabase.query(
        "provider_secret_mutations",
        null,
        null,
        null,
        null,
        null,
        "created_at ASC, provider_id ASC",
    ).use { cursor ->
        generateSequence { if (cursor.moveToNext()) cursor.providerSecretMutation() else null }.toList()
    }

    internal fun clearProviderSecretMutation(expected: ProviderSecretMutation): Boolean {
        val where: String
        val args: Array<String>
        if (expected.operation == ProviderSecretMutationOperation.SAVE) {
            where = "provider_id=? AND operation=? AND target_ciphertext=?"
            args = arrayOf(expected.providerId.toString(), expected.operation.name, checkNotNull(expected.targetCiphertext))
        } else {
            where = "provider_id=? AND operation=? AND target_ciphertext IS NULL"
            args = arrayOf(expected.providerId.toString(), expected.operation.name)
        }
        return writableDatabase.delete("provider_secret_mutations", where, args) == 1
    }

    fun updateProviderSync(id: Long, configurationRevision: Long, at: Long?, error: String?): Boolean =
        writableDatabase.update("providers", ContentValues().apply {
            put("last_sync_at", at)
            put("last_sync_error", error)
        }, "id=? AND configuration_revision=? AND ${ownedProviderPredicate("id")}", arrayOf(id.toString(), configurationRevision.toString())) == 1

    internal fun updateProviderProgressSyncError(id: Long, configurationRevision: Long, error: String?): Boolean {
        val values = ContentValues().apply { put("last_sync_error", error) }
        val where = if (error == null) {
            "id=? AND configuration_revision=? AND last_sync_error LIKE 'Progress sync:%'"
        } else {
            "id=? AND configuration_revision=? AND (last_sync_error IS NULL OR last_sync_error LIKE 'Progress sync:%')"
        }
        return writableDatabase.update(
            "providers",
            values,
            "($where) AND ${ownedProviderPredicate("id")}",
            arrayOf(id.toString(), configurationRevision.toString()),
        ) == 1
    }

    fun replaceCatalog(
        providerId: Long,
        categories: List<Category>,
        media: List<MediaEntry>,
        preferIncomingWatchState: Boolean = false,
        expectedConfigurationRevision: Long? = null,
        beforePublish: () -> Unit = {},
    ) {
        replaceCatalogStreaming(
            providerId = providerId,
            categories = categories,
            preferIncomingWatchState = preferIncomingWatchState,
            expectedConfigurationRevision = expectedConfigurationRevision,
            beforePublish = beforePublish,
        ) { insert ->
            media.forEach(insert)
        }
    }

    fun replaceCatalogStreaming(
        providerId: Long,
        categories: List<Category>,
        preferIncomingWatchState: Boolean = false,
        expectedConfigurationRevision: Long? = null,
        beforePublish: () -> Unit = {},
        writeMedia: ((MediaEntry) -> Unit) -> Unit,
    ) {
        replaceCatalogStreaming(
            providerId = providerId,
            preferIncomingWatchState = preferIncomingWatchState,
            expectedConfigurationRevision = expectedConfigurationRevision,
            beforePublish = beforePublish,
        ) { insertCategory, insertMedia ->
            categories.forEach(insertCategory)
            writeMedia(insertMedia)
        }
    }

    fun replaceCatalogStreaming(
        providerId: Long,
        preferIncomingWatchState: Boolean = false,
        expectedConfigurationRevision: Long? = null,
        beforePublish: () -> Unit = {},
        writeCatalog: (insertCategory: (Category) -> Unit, insertMedia: (MediaEntry) -> Unit) -> Unit,
    ) {
        val db = writableDatabase
        val state = userStateForProvider(providerId)
        val categoryStage = stagingTable("category_stage", providerId)
        val mediaStage = stagingTable("media_stage", providerId)
        val categoryNameByTypeAndRemoteId = mutableMapOf<Pair<ContentType, String>, String>()
        try {
            db.createStageTable(categoryStage, "categories", CATEGORY_COLUMNS)
            db.execSQL(
                "CREATE UNIQUE INDEX ${categoryStage}_identity " +
                    "ON $categoryStage(provider_id, type, remote_id)",
            )
            db.createStageTable(mediaStage, "media", MEDIA_COLUMNS)
            db.execSQL("CREATE INDEX " + mediaStage + "_id ON " + mediaStage + "(id)")
            val pendingCategories = ArrayList<ContentValues>(WRITE_BATCH_SIZE)
            val pendingMedia = ArrayList<ContentValues>(WRITE_BATCH_SIZE)
            fun flushPendingCategories() {
                if (pendingCategories.isEmpty()) return
                db.transaction {
                    pendingCategories.forEach { values ->
                        val rowId = db.insertWithOnConflict(
                            categoryStage,
                            null,
                            values,
                            SQLiteDatabase.CONFLICT_REPLACE,
                        )
                        check(rowId != -1L) { "Could not stage category" }
                    }
                }
                pendingCategories.clear()
            }
            fun flushPendingMedia() {
                if (pendingMedia.isEmpty()) return
                db.transaction {
                    pendingMedia.forEach { values -> db.insertOrThrow(mediaStage, null, values) }
                }
                pendingMedia.clear()
            }
            writeCatalog(
                { category ->
                    require(category.providerId == providerId) { "Category belongs to another provider" }
                    categoryNameByTypeAndRemoteId[category.type to category.remoteId] = category.name
                    pendingCategories += category.values()
                    if (pendingCategories.size >= WRITE_BATCH_SIZE) flushPendingCategories()
                },
                { entry ->
                    require(entry.providerId == providerId) { "Media belongs to another provider" }
                    db.requireMediaIdentityProvider(entry.id, providerId)
                    val old = state[entry.id]
                    val watchState = mergeWatchState(old, entry, preferIncomingWatchState)
                    pendingMedia += entry.copy(
                        favorite = watchState.favorite,
                        resumePositionMs = watchState.resume,
                        lastPlayedAt = watchState.lastPlayed,
                    ).values(categoryName = categoryNameByTypeAndRemoteId[entry.type to entry.categoryRemoteId])
                    if (pendingMedia.size >= WRITE_BATCH_SIZE) flushPendingMedia()
                },
            )
            flushPendingCategories()
            flushPendingMedia()
            db.timedTransaction("IptvDatabase.replaceCatalog.publish") transaction@ {
                beforePublish()
                db.requireProviderConfigurationRevision(providerId, expectedConfigurationRevision)
                db.requireStageIdentityOwnership(mediaStage, "media")
                db.retainCurrentExactWorkContextInStage(mediaStage, providerId, categoryNameByTypeAndRemoteId)
                db.mergeLatestUserStateIntoStage(mediaStage)
                db.delete("categories", "provider_id=?", arrayOf(providerId.toString()))
                // Episodes are details-cache rows rather than members of the provider root catalog.
                // Keeping them makes history/feed/queues available offline after any root refresh.
                db.delete(
                    "media",
                    "provider_id=? AND type!=?",
                    arrayOf(providerId.toString(), ContentType.EPISODE.name),
                )
                db.insertFromStage("categories", categoryStage, CATEGORY_COLUMNS, replace = true)
                db.insertFromStage("media", mediaStage, MEDIA_COLUMNS, replace = true)
                db.persistUserStateFromStage(mediaStage)
                db.backfillExactWorkIdentities(providerId)
                val watchedIds = db.query("media_user_state", arrayOf("media_id"),
                    exactWorkWatchEvidence() + " AND " + ownedProviderPredicate(), null, null, null, null)
                    .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
                db.reconcileSharedProgress(watchedIds)
                beforePublish()
            }
        } finally {
            db.dropStageTable(categoryStage)
            db.dropStageTable(mediaStage)
        }
    }

    private fun mergeWatchState(old: UserState?, entry: MediaEntry, preferIncoming: Boolean): UserState {
        if (old == null) {
            return UserState(
                providerId = entry.providerId,
                favorite = entry.favorite,
                resume = entry.resumePositionMs,
                lastPlayed = entry.lastPlayedAt,
            )
        }
        if (!preferIncoming) {
            return old.copy(lastPlayed = old.lastPlayed ?: entry.lastPlayedAt)
        }
        val incomingHasWatchState = entry.resumePositionMs > 0L || entry.lastPlayedAt != null
        if (!incomingHasWatchState) return old
        val incomingTime = entry.lastPlayedAt ?: Long.MIN_VALUE
        val oldTime = old.lastPlayed ?: Long.MIN_VALUE
        return if (old.resume <= 0L || incomingTime >= oldTime) {
            old.copy(
                resume = entry.resumePositionMs,
                lastPlayed = entry.lastPlayedAt ?: old.lastPlayed,
            )
        } else {
            old.copy(lastPlayed = old.lastPlayed ?: entry.lastPlayedAt)
        }
    }

    fun replacePrograms(
        providerId: Long,
        programs: List<Program>,
        expectedConfigurationRevision: Long? = null,
        beforePublish: () -> Unit = {},
    ) {
        replaceProgramsStreaming(
            providerId = providerId,
            expectedConfigurationRevision = expectedConfigurationRevision,
            beforePublish = beforePublish,
            writeProgram = { insert -> programs.forEach(insert) },
        )
    }

    /** Publish a response root and its episode collection under the original selected intent. */
    internal fun cacheVerifiedSeriesDetails(
        selected: MediaEntry,
        details: SeriesDetails,
        configurationRevision: Long,
        namespace: String,
    ): Boolean = writableDatabase.transaction {
        val db = writableDatabase
        db.requireActivePersonalizationNamespace(selected.providerId, namespace)
        db.requireProviderConfigurationRevision(selected.providerId, configurationRevision)
        val current = db.mediaByIdInternal(selected.id) ?: throw SeriesIdentityChangedException()
        val proof = details.series
        val serverId = selected.metadata["openiptv:server_id"]
        if (current.id != selected.id || current.providerId != selected.providerId ||
            current.type != ContentType.SERIES || current.remoteId != selected.remoteId ||
            proof.id != current.id || proof.providerId != current.providerId ||
            proof.type != ContentType.SERIES || proof.remoteId != current.remoteId ||
            (serverId != null && (current.metadata["openiptv:server_id"] != serverId ||
                proof.metadata["openiptv:server_id"] != serverId ||
                current.metadata["openiptv:server_provider_id"]?.takeIf(String::isNotBlank)?.toLongOrNull()
                    ?.let { it != serverId.substringBefore(':').toLongOrNull() } == true ||
                proof.metadata["openiptv:server_provider_id"]?.takeIf(String::isNotBlank)?.toLongOrNull()
                    ?.let { it != serverId.substringBefore(':').toLongOrNull() } == true)) ||
            !compatibleExactMediaWorkSnapshot(selected.exactMediaWorkIdentity(), current.exactMediaWorkIdentity()) ||
            !compatibleExactMediaWorkSnapshot(current.exactMediaWorkIdentity(), proof.exactMediaWorkIdentity())) {
            throw SeriesIdentityChangedException()
        }
        val before = current.catalogExactWorkContext()
        val next = proof.catalogExactWorkContext()
        if (before != null && (next == null || next.revision < before.revision ||
                (next.revision == before.revision && !next.sameFacts(before)))) throw SeriesIdentityChangedException()
        val evidence = if (next != null) mergeRemoteExactWorkRoots(listOf(proof), namespace, configurationRevision) else null
        if (proof.id in evidence?.rejectedRootIds.orEmpty()) throw SeriesIdentityChangedException()
        upsertSeriesEpisodes(proof, details.seasons, configurationRevision) || evidence?.changed == true
    }

    fun upsertSeriesEpisodes(
        series: MediaEntry,
        seasons: Map<Int, List<Episode>>,
        expectedConfigurationRevision: Long? = null,
        completeSnapshot: Boolean = true,
        fetchedAt: Long = System.currentTimeMillis(),
    ): Boolean {
        val episodes = seasons.values.flatten()
        val db = writableDatabase
        return db.transaction {
            db.requireProviderConfigurationRevision(series.providerId, expectedConfigurationRevision)
            val currentSeries = db.mediaByIdInternal(series.id)?.takeIf { it.type == ContentType.SERIES }
            if (currentSeries != null && !compatibleExactMediaWorkSnapshot(
                    series.exactMediaWorkIdentity(), currentSeries.exactMediaWorkIdentity())) {
                throw SeriesIdentityChangedException()
            }
            // A delayed response may still be compatible but lack newly learned year/ids. Keep
            // the current root metadata rather than rolling its identity back to the request.
            val hydratedSeries = currentSeries ?: series
            var sharedProgressChanged = upsertMediaSnapshots(listOf(hydratedSeries))
            if (completeSnapshot) {
                db.update(
                    "media",
                    ContentValues().apply { put("episode_available", 0) },
                    "provider_id=? AND type=? AND series_remote_id=?",
                    arrayOf(hydratedSeries.providerId.toString(), ContentType.EPISODE.name, hydratedSeries.remoteId),
                )
                if (db.update("media_work_identity", ContentValues().apply { put("episode_available", 0) },
                        "provider_id=? AND content_type='EPISODE' AND root_media_id=?",
                        arrayOf(hydratedSeries.providerId.toString(), hydratedSeries.id)) > 0) workIdentityChanged()
                db.insertWithOnConflict(
                    "series_episode_snapshots", null,
                    ContentValues().apply {
                        put("provider_id", hydratedSeries.providerId)
                        put("series_remote_id", hydratedSeries.remoteId)
                        put("configuration_revision", requireNotNull(db.provider(hydratedSeries.providerId)).configurationRevision)
                        put("fetched_at", fetchedAt)
                        put("episode_count", episodes.map(Episode::id).distinct().size)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            if (episodes.isEmpty()) return@transaction sharedProgressChanged
            val ids = episodes.map(Episode::id).distinct()
            val state = userStateByMediaId(ids)
            val incomingProgressIds = mutableListOf<String>()
            val snapshots = episodes.map { episode ->
                require(episode.providerId == hydratedSeries.providerId) { "Episode belongs to another provider" }
                db.requireMediaIdentityProvider(episode.id, hydratedSeries.providerId)
                val old = state[episode.id]
                val incomingProgress = episode.watchProgress
                    ?.takeIf { it.mediaId == episode.id && !it.removed }
                val entry = episode.toMediaEntry(hydratedSeries).copy(
                    favorite = old?.favorite ?: false,
                    hidden = hydratedSeries.hidden,
                    locked = hydratedSeries.locked,
                    resumePositionMs = old?.resume
                        ?: incomingProgress?.let { if (it.completed) 0L else it.positionMs }
                        ?: episode.resumePositionMs,
                    lastPlayedAt = old?.lastPlayed ?: incomingProgress?.playedAt ?: episode.lastPlayedAt,
                )
                entry
            }
            sharedProgressChanged = upsertMediaSnapshots(snapshots) || sharedProgressChanged
            episodes.forEach { episode ->
                val old = state[episode.id]
                val incomingProgress = episode.watchProgress?.takeIf { it.mediaId == episode.id && !it.removed }
                if (old == null && incomingProgress != null) {
                    db.persistUserState(
                        episode.id,
                        UserState(
                            providerId = episode.providerId,
                            favorite = false,
                            resume = if (incomingProgress.completed) 0L else incomingProgress.positionMs,
                            lastPlayed = incomingProgress.playedAt,
                            progressPosition = incomingProgress.positionMs,
                            duration = incomingProgress.durationMs.takeIf { it > 0L }
                                ?: episode.durationMs
                                ?: 0L,
                            completed = incomingProgress.completed,
                            progressUpdatedAt = incomingProgress.playedAt,
                            progressEventId = incomingProgress.eventId,
                        ),
                    )
                    db.bindUnboundProgressSource(episode.id)
                    incomingProgressIds += episode.id
                }
            }
            sharedProgressChanged = db.reconcileSharedProgress(incomingProgressIds) || sharedProgressChanged
            if (completeSnapshot) db.reconcileRootProgress(hydratedSeries) || sharedProgressChanged
            else sharedProgressChanged
        }
    }

    fun replaceProgramsStreaming(
        providerId: Long,
        expectedConfigurationRevision: Long? = null,
        beforePublish: () -> Unit = {},
        writeProgram: ((Program) -> Unit) -> Unit,
    ) {
        val db = writableDatabase
        val programStage = stagingTable("program_stage", providerId)
        try {
            db.createStageTable(programStage, "programs", PROGRAM_COLUMNS)
            val pending = ArrayList<ContentValues>(WRITE_BATCH_SIZE)
            fun flushPendingPrograms() {
                if (pending.isEmpty()) return
                db.transaction {
                    pending.forEach { values -> db.insertOrThrow(programStage, null, values) }
                }
                pending.clear()
            }
            writeProgram { program ->
                require(program.providerId == providerId) { "Program belongs to another provider" }
                pending += program.values()
                if (pending.size >= WRITE_BATCH_SIZE) flushPendingPrograms()
            }
            flushPendingPrograms()
            db.transaction {
                beforePublish()
                db.requireProviderConfigurationRevision(providerId, expectedConfigurationRevision)
                db.requireStageIdentityOwnership(programStage, "programs")
                db.delete("programs", "provider_id=?", arrayOf(providerId.toString()))
                db.insertFromStage("programs", programStage, PROGRAM_COLUMNS, replace = true)
                beforePublish()
            }
        } finally {
            db.dropStageTable(programStage)
        }
    }

    private fun SQLiteDatabase.requireStageIdentityOwnership(stage: String, target: String) {
        // Recheck under the publication transaction: another import may have committed while staging.
        val conflicts = rawQuery(
            "SELECT 1 FROM $stage incoming JOIN $target existing ON existing.id=incoming.id " +
                "WHERE existing.provider_id!=incoming.provider_id LIMIT 1", null,
        ).use(Cursor::moveToFirst)
        check(!conflicts) { "Catalog identity belongs to another provider" }
    }

    private fun SQLiteDatabase.requireMediaIdentityProvider(mediaId: String, providerId: Long) {
        val existing = rawQuery("SELECT provider_id FROM media WHERE id=?", arrayOf(mediaId))
            .use { if (it.moveToFirst()) it.getLong(0) else null }
        check(existing == null || existing == providerId) { "Media identity belongs to another provider" }
    }

    private fun SQLiteDatabase.requireProviderConfigurationRevision(
        providerId: Long,
        expectedConfigurationRevision: Long?,
    ) {
        requireOwnedProvider(providerId)
        if (expectedConfigurationRevision == null) return
        val matches = rawQuery(
            "SELECT 1 FROM providers WHERE id=? AND configuration_revision=?",
            arrayOf(providerId.toString(), expectedConfigurationRevision.toString()),
        ).use(Cursor::moveToFirst)
        if (!matches) throw ProviderSyncSupersededException()
    }

    fun requireProviderConfigurationRevision(providerId: Long, expectedConfigurationRevision: Long) {
        // One statement keeps owner and revision in the same read snapshot without joining
        // SQLite's writer queue. Mutation callers keep using the transaction-owned guard above.
        readableDatabase.query(
            "providers",
            arrayOf("configuration_revision"),
            "id=? AND ${ownedProviderPredicate("id")}",
            arrayOf(providerId.toString()),
            null,
            null,
            null,
        ).use { cursor ->
            check(cursor.moveToFirst()) { "Provider is unavailable for the active account" }
            if (cursor.getLong(0) != expectedConfigurationRevision) throw ProviderSyncSupersededException()
        }
    }

    fun prunePrograms(before: Long) { writableDatabase.delete("programs", "end_at<? AND ${ownedProviderPredicate()}", arrayOf(before.toString())) }

    fun withStoredUserState(entries: List<MediaEntry>): List<MediaEntry> {
        if (entries.isEmpty()) return entries
        entries.map(MediaEntry::providerId).distinct().forEach(::requireOwnedProvider)
        val entriesWithHiddenPreferences = withHiddenChannelPreferences(entries)
        val state = userStateByMediaId(entries.map(MediaEntry::id))
        if (state.isEmpty()) return entriesWithHiddenPreferences
        return entriesWithHiddenPreferences.map { entry ->
            val old = state[entry.id] ?: return@map entry
            entry.copy(
                favorite = old.favorite,
                resumePositionMs = old.resume,
                lastPlayedAt = old.lastPlayed ?: entry.lastPlayedAt,
            )
        }
    }

    private fun SQLiteDatabase.rootSnapshotsById(ids: List<String>, ownedOnly: Boolean = true): Map<String, MediaEntry> {
        if (ids.isEmpty()) return emptyMap()
        return buildMap {
            ids.distinct().chunked(MAX_SQL_BIND_CHANNELS).forEach { chunk ->
                query("media", null, "id IN (" + chunk.joinToString(",") { "?" } + ")" +
                    (if (ownedOnly) " AND " + ownedProviderPredicate() else ""),
                    chunk.toTypedArray(), null, null, null).use { cursor ->
                    while (cursor.moveToNext()) { val entry = cursor.media(); put(entry.id, entry) }
                }
            }
        }
    }

    /**
     * A selected new movie edition must see its compatible saved checkpoint even while SQLite is
     * busy admitting search pages. This is the read-only equivalent of shared progress projection;
     * source provenance and catalog pair authority are checked against the same ambiguity universe.
     */
    internal fun withPendingSearchPlaybackState(entry: MediaEntry, pendingRoots: List<MediaEntry>): MediaEntry {
        if (entry.type != ContentType.MOVIE) return entry
        val db = readableDatabase
        fun MediaEntry.rootRow() = WorkIdentityRow(id, providerId, type, id, exactMediaWorkIdentity(), null, null,
            true, JSONObject(metadata - LOCAL_EXACT_WORK_ROOT_IDS).toString())
        val root = entry.rootRow()
        val candidates = (listOf(root) + pendingRoots.filter { it.type == ContentType.MOVIE }.map { it.rootRow() } +
            db.workCandidates(root)).distinctBy(WorkIdentityRow::mediaId)
        val cohort = db.sharedRootIdentities(root, candidates)
        val previousSource = db.progressSource(entry.id)
        val fallback = if (previousSource != null && !db.isProgressWorkCompatible(root, previousSource, candidates)) {
            entry.copy(resumePositionMs = 0L, lastPlayedAt = null)
        } else entry
        val latest = (listOf(entry.id) + cohort.map(WorkIdentityRow::mediaId)).distinct().mapNotNull { id ->
            val state = db.userStateById(id)?.takeIf { it.progressUpdatedAt > 0L } ?: return@mapNotNull null
            val source = db.progressSource(id) ?: return@mapNotNull null
            // These WAL reads need no writer transaction, but a concurrent checkpoint may
            // commit between them. Never pair one event with another event source proof.
            if (source.eventId != state.progressEventId || source.playedAt != state.progressUpdatedAt) return@mapNotNull null
            if (id != entry.id && !db.isShareableProgress(id, source)) return@mapNotNull null
            if (!db.isProgressWorkCompatible(root, source, candidates)) return@mapNotNull null
            val event = if (state.feedReconciledAt > 0L) state.copy(feedRemoved = false, feedReconciledAt = 0L) else state
            event to source
        }.maxWithOrNull(compareBy<Pair<UserState, ProgressWorkSource>> { it.first.progressUpdatedAt }
            .thenBy { it.first.progressEventId }.thenBy { it.second.evidence.ordinal })?.first ?: return fallback
        return entry.copy(
            resumePositionMs = if (latest.completed || latest.feedRemoved) 0L else latest.progressPosition.coerceAtLeast(0L),
            lastPlayedAt = latest.progressUpdatedAt,
        )
    }

    /** Read-only counterpart of snapshot admission for cards shown before their cache write. */
    internal fun withCurrentRemoteMediaState(entries: List<MediaEntry>): List<MediaEntry> {
        val stored = readableDatabase.rootSnapshotsById(entries.filter {
            it.type == ContentType.MOVIE || it.type == ContentType.SERIES
        }.map(MediaEntry::id))
        return withStoredUserState(entries.map { retainCurrentExactWorkContext(it, stored[it.id]) })
    }

    internal fun withStoredRootMetadata(entries: List<MediaEntry>): List<MediaEntry> {
        val roots = readableDatabase.rootSnapshotsById(entries.filter {
            it.type == ContentType.MOVIE || it.type == ContentType.SERIES }.map(MediaEntry::id))
        return entries.map { roots[it.id] ?: it }
    }

    private fun retainCurrentExactWorkContext(incoming: MediaEntry, stored: MediaEntry?): MediaEntry {
        val clean = incoming.copy(metadata = incoming.metadata - LOCAL_EXACT_WORK_ROOT_IDS -
            CATALOG_EXACT_WORK_CONFIGURATION_REVISION)
        if (clean.type !in setOf(ContentType.MOVIE, ContentType.SERIES)) return clean
        val storedContext = stored?.catalogExactWorkContext()
        val incomingContext = clean.catalogExactWorkContext()
        if (stored != null && storedContext != null &&
            ((incomingContext != null && incomingContext.revision < storedContext.revision) ||
                ((incomingContext == null || incomingContext.revision == storedContext.revision) &&
                    !compatibleExactMediaWorkSnapshot(stored.exactMediaWorkIdentity(), clean.exactMediaWorkIdentity())))) {
            // A stale whole DTO must not roll identity, lock state, metadata or playable URLs back.
            return stored.copy(metadata = stored.metadata - LOCAL_EXACT_WORK_ROOT_IDS -
                CATALOG_EXACT_WORK_CONFIGURATION_REVISION)
        }
        val current = storedContext
            ?.takeIf { compatibleExactMediaWorkSnapshot(it.work, clean.exactMediaWorkIdentity()) }
        val next = clean.catalogExactWorkContext()
        val context = if (current != null && (next == null || next.revision < current.revision)) current else next
        return clean.copy(metadata = clean.metadata - CATALOG_EXACT_WORK_CONTEXT +
            (context?.let { mapOf(CATALOG_EXACT_WORK_CONTEXT to it.metadataJson()) } ?: emptyMap()))
    }

    internal data class ExactWorkRootImportResult(val changed: Boolean, val rejectedRootIds: Set<String>)

    /** Sparse, bounded evidence ingress before checkpoint projection, including unchanged replays. */
    internal fun mergeRemoteExactWorkRoots(
        roots: List<MediaEntry>,
        accountNamespace: String,
        expectedConfigurationRevision: Long? = null,
        requirePublicationAuthority: (() -> Unit)? = null,
    ): ExactWorkRootImportResult {
        if (roots.isEmpty()) return ExactWorkRootImportResult(false, emptySet())
        val db = writableDatabase
        db.currentExactWorkReadCache()?.clear()
        return db.transaction {
            requirePublicationAuthority?.invoke()
            val rejected = mutableSetOf<String>()
            val pending = mutableListOf<MediaEntry>()
            val storedById = db.rootSnapshotsById(roots.map(MediaEntry::id))
            roots.groupBy(MediaEntry::id).values.forEach { copies ->
                val root = copies.maxBy { it.catalogExactWorkContext()?.revision ?: 0L }
                val profile = provider(root.providerId)
                val context = root.catalogExactWorkContext()
                if (profile == null || profile.type != ProviderType.CATALOG_SERVER || context == null) {
                    rejected += root.id
                    return@forEach
                }
                db.requireActivePersonalizationNamespace(root.providerId, accountNamespace)
                val revision = root.metadata[CATALOG_EXACT_WORK_CONFIGURATION_REVISION]?.toLongOrNull()
                    ?: expectedConfigurationRevision
                if (revision == null || revision != profile.configurationRevision) {
                    rejected += root.id
                    return@forEach
                }
                db.requireMediaIdentityProvider(root.id, root.providerId)
                val stored = storedById[root.id]
                if (stored != null && !compatibleExactMediaWorkSnapshot(stored.exactMediaWorkIdentity(),
                        root.exactMediaWorkIdentity())) {
                    rejected += root.id
                    return@forEach
                }
                val existingContext = stored?.catalogExactWorkContext()
                if (existingContext != null && existingContext.revision >= context.revision) return@forEach
                val merged = retainCurrentExactWorkContext(
                    stored?.copy(name = root.name, year = root.year ?: stored.year, locked = root.locked,
                        metadata = stored.metadata + root.metadata) ?: root, stored)
                val epochOnly = existingContext != null && existingContext.sameFacts(context) &&
                    db.currentWorkIdentity(root.id, requireEnabled = false)?.let {
                        !db.catalogContextChangesProgress(it, context)
                    } == true
                if (epochOnly) {
                    // A global epoch that changes no effective cohort facts needs only metadata.
                    db.update("media", ContentValues().apply {
                        put("metadata_json", JSONObject(merged.metadata).toString())
                        put("name", merged.name)
                        put("year", merged.year)
                        put("locked", if (merged.locked) 1 else 0)
                    }, "id=? AND provider_id=?", arrayOf(root.id, root.providerId.toString()))
                } else pending += merged
            }
            db.currentExactWorkReadCache()?.clear()
            val progressChanged = upsertMediaSnapshots(pending,
                expectedPersonalizationNamespace = accountNamespace)
            // New matching facts also invalidate visible Search/version grouping without history.
            requirePublicationAuthority?.invoke()
            ExactWorkRootImportResult(pending.isNotEmpty() || progressChanged, rejected)
        }
    }

    /** Legacy checkpoints may precede source binding. Find only missing proofs in indexed SQL,
     * without materializing or validating the already-bound episode history on each refresh. */
    private fun SQLiteDatabase.unboundSnapshotProgressIds(entries: List<MediaEntry>): List<String> =
        entries.filter { it.type in setOf(ContentType.MOVIE, ContentType.SERIES, ContentType.EPISODE) }
            .distinctBy(MediaEntry::id).chunked(MAX_SQL_BIND_CHANNELS / 2).flatMap { batch ->
                val ids = batch.map(MediaEntry::id)
                val roots = batch.filter { it.type != ContentType.EPISODE }.map(MediaEntry::id)
                val selection = "work.media_id IN (" + ids.joinToString(",") { "?" } + ")" +
                    if (roots.isEmpty()) "" else " OR work.root_media_id IN (" + roots.joinToString(",") { "?" } + ")"
                rawQuery("SELECT work.media_id FROM media_work_identity work " +
                    "JOIN media_user_state state ON state.media_id=work.media_id " +
                    "LEFT JOIN progress_work_sources source ON source.media_id=work.media_id AND " +
                    "source.account_namespace=(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1) " +
                    "WHERE (" + selection + ") AND " + identityOwnerPredicate("work") +
                    " AND state.progress_updated_at>0 AND source.media_id IS NULL AND " +
                    "(work.content_type IN ('MOVIE','EPISODE') OR (work.content_type='SERIES' AND " +
                    "(state.progress_position_ms>0 OR state.completed=1 OR state.feed_removed=1 OR state.progress_event_id!='')))",
                    (ids + roots).toTypedArray()).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
                }
            }.distinct()

    /** A read-only no-op proof: concurrent writers own their own reconciliation, so skipping
     * cannot overwrite newer state. Any changed/missing fact is re-read under the writer below. */
    private fun SQLiteDatabase.mediaSnapshotsUnchanged(entries: List<MediaEntry>): Boolean {
        val stored = rootSnapshotsById(entries.map(MediaEntry::id))
        if (entries.any { stored[it.id]?.providerId != it.providerId }) return false
        val state = userStateByMediaId(entries.map(MediaEntry::id))
        val snapshots = withHiddenChannelPreferences(entries).map { incoming ->
            val entry = retainCurrentExactWorkContext(incoming, stored[incoming.id])
            val old = state[entry.id]
            entry.copy(favorite = old?.favorite ?: entry.favorite,
                resumePositionMs = old?.resume ?: entry.resumePositionMs,
                lastPlayedAt = old?.lastPlayed ?: entry.lastPlayedAt)
        }
        if (snapshots.any { it != stored[it.id] || it.snapshotUserStateChanged(state[it.id]) }) return false
        val identities = entries.map(MediaEntry::id).distinct().chunked(MAX_SQL_BIND_CHANNELS).flatMap { ids ->
            workIdentityRows("work.media_id IN (" + ids.joinToString(",") { "?" } + ") AND " +
                identityOwnerPredicate("work", requireEnabled = false), ids.toTypedArray())
        }.associateBy(WorkIdentityRow::mediaId)
        return snapshots.none { snapshotWorkChanged(it, identities[it.id]) } && unboundSnapshotProgressIds(entries).isEmpty()
    }

    private fun SQLiteDatabase.catalogContextChangesProgress(previous: WorkIdentityRow, next: CatalogExactWorkContext?): Boolean {
        val before = previous.catalogContext
        if (before == next) return false
        if (before == null || next == null || !before.sameFacts(next)) return true
        // A global epoch alone is usually irrelevant, but can supersede another root's denial.
        // Compare effective cohort facts before skipping both snapshot and canonical-root ingress.
        val candidates = (workCandidates(previous) + previous).distinctBy(WorkIdentityRow::mediaId)
        val identities = candidates.associate { it.mediaId to it.work }
        val contexts = candidates.associate { it.mediaId to it.catalogContext }
        fun facts(values: Map<String, CatalogExactWorkContext?>) = effectiveCatalogExactWorkContexts(identities, values)
            .mapValues { it.value?.copy(revision = 0L) }
        return facts(contexts) != facts(contexts + (previous.mediaId to next))
    }

    private fun SQLiteDatabase.snapshotWorkChanged(entry: MediaEntry, previous: WorkIdentityRow?): Boolean {
        if (entry.type !in setOf(ContentType.MOVIE, ContentType.SERIES, ContentType.EPISODE)) return false
        val episode = entry.type == ContentType.EPISODE
        val rootId = if (episode) entry.metadata["series_id"].orEmpty() else entry.id
        val work = if (episode) currentWorkIdentity(rootId)?.work ?: entry.copy(
            type = ContentType.SERIES, name = entry.metadata["series_name"].orEmpty(),
        ).exactMediaWorkIdentity() else entry.exactMediaWorkIdentity()
        // Compare facts, not compatibility: enrichment and context epochs can change a cohort.
        return previous == null || previous.providerId != entry.providerId || previous.contentType != entry.type ||
            previous.rootMediaId != rootId || previous.work != work || !previous.available ||
            previous.season != entry.metadata["season_number"]?.toIntOrNull() ||
            previous.episode != entry.metadata["episode_number"]?.toIntOrNull() ||
            (!episode && catalogContextChangesProgress(previous, entry.catalogExactWorkContext(work)))
    }

    fun upsertMediaSnapshots(
        entries: List<MediaEntry>,
        expectedConfigurationRevision: Long? = null,
        expectedPersonalizationNamespace: String? = null,
        requirePublicationAuthority: (() -> Unit)? = null,
    ): Boolean {
        if (entries.isEmpty()) return false
        val db = writableDatabase
        if (!db.inTransaction() && db.mediaSnapshotsUnchanged(entries)) {
            requirePublicationAuthority?.invoke()
            val providerIds = entries.map(MediaEntry::providerId).distinct()
            providerIds.forEach(::requireOwnedProvider)
            if (expectedConfigurationRevision != null || expectedPersonalizationNamespace != null) {
                require(providerIds.size == 1) { "A guarded media snapshot batch must belong to one provider" }
                db.requireProviderConfigurationRevision(providerIds.single(), expectedConfigurationRevision)
                expectedPersonalizationNamespace?.let { db.requireActivePersonalizationNamespace(providerIds.single(), it) }
            }
            requirePublicationAuthority?.invoke()
            return false
        }
        return db.transaction {
            // A queued search cache write can acquire the writer after a same-owner new session.
            // Namespace alone cannot authorize that old response; validate after acquiring it.
            requirePublicationAuthority?.invoke()
            var sharedProgressChanged = false
            val providerIds = entries.map(MediaEntry::providerId).distinct()
            providerIds.forEach(::requireOwnedProvider)
            if (expectedConfigurationRevision != null || expectedPersonalizationNamespace != null) {
                require(providerIds.size == 1) { "A guarded media snapshot batch must belong to one provider" }
                val providerId = providerIds.single()
                if (expectedConfigurationRevision != null) {
                    db.requireProviderConfigurationRevision(providerId, expectedConfigurationRevision)
                }
                expectedPersonalizationNamespace?.let { namespace ->
                    db.requireActivePersonalizationNamespace(providerId, namespace)
                }
            }
            // Read the admitted ids once, including foreign rows solely to reject collisions.
            // Never let the owner filter hide a conflicting primary key from the write guard.
            val storedById = db.rootSnapshotsById(entries.map(MediaEntry::id), ownedOnly = false).toMutableMap()
            val owners = storedById.mapValues { it.value.providerId }.toMutableMap()
            entries.forEach { entry ->
                check(owners.put(entry.id, entry.providerId).let { it == null || it == entry.providerId }) {
                    "Media identity belongs to another provider"
                }
            }
            val state = userStateByMediaId(entries.map(MediaEntry::id))
            val identities = entries.map(MediaEntry::id).distinct().chunked(MAX_SQL_BIND_CHANNELS).flatMap { ids ->
                db.workIdentityRows("work.media_id IN (" + ids.joinToString(",") { "?" } + ") AND " +
                    db.identityOwnerPredicate("work", requireEnabled = false), ids.toTypedArray())
            }.associateBy(WorkIdentityRow::mediaId).toMutableMap()
            val changedIds = db.unboundSnapshotProgressIds(entries).toMutableSet()
            val changedRoots = mutableSetOf<String>()
            withHiddenChannelPreferences(entries).forEach { incoming ->
                val stored = storedById[incoming.id]
                val entry = retainCurrentExactWorkContext(incoming, stored)
                val old = state[entry.id]
                val snapshot = entry.copy(
                    favorite = old?.favorite ?: entry.favorite,
                    resumePositionMs = old?.resume ?: entry.resumePositionMs,
                    lastPlayedAt = old?.lastPlayed ?: entry.lastPlayedAt,
                )
                val previous = identities[entry.id]
                val episode = entry.type == ContentType.EPISODE
                val rootId = if (episode) entry.metadata["series_id"].orEmpty() else entry.id
                val identityChanged = db.snapshotWorkChanged(entry, previous)
                if (identityChanged && episode) {
                    previous?.rootMediaId?.let(changedRoots::add)
                    if (rootId.isNotBlank()) changedRoots += rootId
                }
                if (identityChanged && !episode) {
                    // A removed ambiguity witness can enable the OLD cohort as well as changing
                    // the new one. Capture those roots before replacing its indexed facts.
                    previous?.let { db.workCandidates(it).forEach { row -> changedRoots += row.mediaId } }
                    changedRoots += entry.id
                }
                if (snapshot != stored || identityChanged) {
                    db.insertWithOnConflict("media", null, snapshot.values(), SQLiteDatabase.CONFLICT_REPLACE)
                    db.currentExactWorkReadCache()?.clear()
                    storedById[entry.id] = snapshot
                }
                db.persistUserState(snapshot, old)
                if (identityChanged) {
                    sharedProgressChanged = db.persistWorkIdentity(snapshot) || sharedProgressChanged
                    changedIds += entry.id
                    // Duplicate ids within a response must compare against their newly admitted facts.
                    identities[entry.id] = db.currentWorkIdentity(entry.id, requireEnabled = false) ?: return@forEach
                }
            }
            val changed = db.withExactWorkReadCache {
                db.reconcileRootsProgress(changedRoots) || sharedProgressChanged
            }.let { rootsChanged ->
                db.reconcileSharedProgress(changedIds.toList()) || rootsChanged
            }
            requirePublicationAuthority?.invoke()
            changed
        }
    }

    fun deleteMediaSnapshot(
        mediaId: String,
        providerId: Long,
        expectedConfigurationRevision: Long,
    ): Boolean {
        val db = writableDatabase
        return db.transaction {
            db.requireProviderConfigurationRevision(providerId, expectedConfigurationRevision)
            db.delete(
                "media",
                "id=? AND provider_id=?",
                arrayOf(mediaId, providerId.toString()),
            ) == 1
        }
    }

    fun categories(providerId: Long?, type: ContentType): List<Category> {
        val where = buildList {
            add("type=?")
            add(ownedProviderPredicate())
            if (providerId != null) add("provider_id=?")
            else add("EXISTS (SELECT 1 FROM providers WHERE providers.id=categories.provider_id AND providers.enabled=1)")
        }.joinToString(" AND ")
        val args = buildList {
            add(type.name)
            providerId?.let { add(it.toString()) }
        }.toTypedArray()
        return readableDatabase.query("categories", null, where, args, null, null, "sort_order ASC, name COLLATE NOCASE ASC")
            .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.category() else null }.toList() }
    }

    fun categoriesForMedia(entries: List<MediaEntry>): List<Category> = entries
        .asSequence()
        .filter { entry -> entry.categoryRemoteId.isNotBlank() }
        .groupBy { entry -> entry.providerId to entry.type }
        .flatMap { (providerAndType, providerEntries) ->
            val (providerId, type) = providerAndType
            providerEntries
                .map(MediaEntry::categoryRemoteId)
                .distinct()
                .chunked(CATEGORY_LOOKUP_CHUNK_SIZE)
                .flatMap { remoteIds ->
                    val placeholders = remoteIds.joinToString(",") { "?" }
                    val args = buildList {
                        add(providerId.toString())
                        add(type.name)
                        addAll(remoteIds)
                    }.toTypedArray()
                    readableDatabase.query(
                        "categories",
                        null,
                        "provider_id=? AND type=? AND remote_id IN ($placeholders) AND ${ownedProviderPredicate()}",
                        args,
                        null,
                        null,
                        "sort_order ASC, name COLLATE NOCASE ASC",
                    ).use { cursor ->
                        generateSequence { if (cursor.moveToNext()) cursor.category() else null }.toList()
                    }
                }
        }
        .distinctBy { category -> Triple(category.providerId, category.type, category.remoteId) }
        .sortedWith(compareBy<Category>(Category::sortOrder).thenBy { category -> category.name.lowercase() })


    fun mediaForProviderType(providerId: Long, type: ContentType): List<MediaEntry> =
        readableDatabase.query(
            "media",
            null,
            "provider_id=? AND type=? AND ${ownedProviderPredicate()}",
            arrayOf(providerId.toString(), type.name),
            null,
            null,
            "rowid ASC",
        ).use { cursor ->
            generateSequence { if (cursor.moveToNext()) cursor.media() else null }.toList()
        }

    fun queryMedia(type: ContentType, filter: LibraryFilter, limit: Int, includeLocked: Boolean = true): List<MediaEntry> {
        if (limit <= 0) return emptyList()
        val safeLimit = limit.coerceAtMost(MAX_QUERY_LIMIT)
        val clauses = mutableListOf("type=?", ownedProviderPredicate())
        val args = mutableListOf(type.name)
        if (filter.providerId == null) {
            clauses += "EXISTS (SELECT 1 FROM providers WHERE providers.id=media.provider_id AND providers.enabled=1)"
        } else {
            clauses += "provider_id=?"
            args += filter.providerId.toString()
        }
        if (filter.query.isBlank()) {
            filter.categoryRemoteId?.let {
                clauses += "category_remote_id=?"
                args += it
                filter.categoryProviderId?.let { categoryProviderId ->
                    clauses += "provider_id=?"
                    args += categoryProviderId.toString()
                }
            }
        }
        if (filter.query.isNotBlank()) {
            val aliasGroups = SearchQuery.aliasGroups(filter.query)
            val intentTypes = SearchQuery.contentTypes(filter.query)
            if (aliasGroups.isEmpty() && intentTypes.isEmpty()) return emptyList()
            if (aliasGroups.isEmpty() && intentTypes.isNotEmpty() && type !in intentTypes) return emptyList()
            addSearchClausesForGroups(
                clauses = clauses,
                args = args,
                aliasGroups = aliasGroups,
            )
        }
        if (filter.favoritesOnly) clauses += "favorite=1"
        clauses += "hidden=0"
        if (!filter.showHidden) clauses += "user_hidden=0"
        if (!includeLocked) clauses += "locked=0"
        val order = when (filter.sortMode) {
            SortMode.PROVIDER_ORDER -> "COALESCE(channel_number, 2147483647), rowid"
            SortMode.NAME_ASC -> "name COLLATE NOCASE ASC"
            SortMode.NAME_DESC -> "name COLLATE NOCASE DESC"
            SortMode.NEWEST -> "COALESCE(added_at, 0) DESC, name COLLATE NOCASE"
            SortMode.RATING -> "COALESCE(rating, 0) DESC, name COLLATE NOCASE"
            SortMode.RECENTLY_WATCHED -> "COALESCE(last_played_at, 0) DESC"
        }
        return readableDatabase.query("media", null, clauses.joinToString(" AND "), args.toTypedArray(), null, null, order, safeLimit.toString())
            .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.media() else null }.toList() }
            .let { items ->
                if (filter.query.isBlank()) items else items.sortedWith(SearchResultRanker.comparator(filter.query))
            }
    }

    /**
     * Shows of one owned provider with local episode activity for the active account. Shows still in
     * Continue watching (activity not removed from the feed) come first, each group newest first.
     */
    internal fun episodeMetadataWarmupHistory(providerId: Long, limit: Int): EpisodeMetadataWarmupHistory {
        if (limit <= 0) return EpisodeMetadataWarmupHistory(emptyList(), emptyList())
        val rows = readableDatabase.rawQuery(
            """
                SELECT media.series_id AS series_id,
                       MAX(media_user_state.progress_updated_at) AS played_at,
                       MAX(media_user_state.feed_removed=0) AS in_feed
                FROM media_user_state
                CROSS JOIN media ON media.id=media_user_state.media_id
                WHERE media.provider_id=? AND media.type=? AND media.series_id!='' AND media.hidden=0
                  AND media_user_state.progress_updated_at>0
                  AND ${ownedProviderPredicate("media.provider_id")}
                GROUP BY media.series_id
                ORDER BY in_feed DESC, played_at DESC, series_id
                LIMIT ?
            """.trimIndent(),
            arrayOf(providerId.toString(), ContentType.EPISODE.name, limit.coerceAtMost(MAX_QUERY_LIMIT).toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0) to (cursor.getInt(2) != 0))
            }
        }
        return EpisodeMetadataWarmupHistory(
            continueWatching = rows.filter { it.second }.map { it.first },
            recentlyPlayed = rows.filterNot { it.second }.map { it.first },
        )
    }

    fun resumeMedia(type: ContentType, providerId: Long?, limit: Int, includeLocked: Boolean = true): List<MediaEntry> {
        if (limit <= 0) return emptyList()
        val safeLimit = limit.coerceAtMost(MAX_QUERY_LIMIT)
        val clauses = mutableListOf("type=?", "hidden=0", "resume_position_ms>0", ownedProviderPredicate())
        val args = mutableListOf(type.name)
        clauses += "(duration_ms IS NULL OR duration_ms<=0 OR resume_position_ms < duration_ms * $RESUME_COMPLETION_THRESHOLD)"
        if (!includeLocked) clauses += "locked=0"
        if (providerId == null) {
            clauses += "EXISTS (SELECT 1 FROM providers WHERE providers.id=media.provider_id AND providers.enabled=1)"
        } else {
            clauses += "provider_id=?"
            args += providerId.toString()
        }
        return readableDatabase.query(
            "media",
            null,
            clauses.joinToString(" AND "),
            args.toTypedArray(),
            null,
            null,
            "COALESCE(last_played_at, 0) DESC, name COLLATE NOCASE ASC",
            safeLimit.toString(),
        ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.media() else null }.toList() }
    }

    fun searchAll(query: String, providerId: Long?, limit: Int = 300, includeLocked: Boolean = true): List<MediaEntry> {
        if (query.isBlank() || limit <= 0) return emptyList()
        val safeLimit = limit.coerceAtMost(MAX_QUERY_LIMIT)
        val clauses = mutableListOf("hidden=0", "user_hidden=0", ownedProviderPredicate())
        val args = mutableListOf<String>()
        val aliasGroups = SearchQuery.aliasGroups(query)
        val intentTypes = SearchQuery.contentTypes(query)
        if (aliasGroups.isEmpty() && intentTypes.isEmpty()) return emptyList()
        addSearchClausesForGroups(
            clauses = clauses,
            args = args,
            aliasGroups = aliasGroups,
        )
        if (intentTypes.isNotEmpty()) {
            clauses += intentTypes.joinToString(separator = ",", prefix = "type IN (", postfix = ")") { "?" }
            args += intentTypes.map(ContentType::name)
        }
        if (!includeLocked) clauses += "locked=0"
        if (providerId == null) {
            clauses += "EXISTS (SELECT 1 FROM providers WHERE providers.id=media.provider_id AND providers.enabled=1)"
        } else {
            clauses += "provider_id=?"
            args += providerId.toString()
        }
        val candidateLimit = (safeLimit * SEARCH_CANDIDATE_MULTIPLIER).coerceAtLeast(safeLimit).coerceAtMost(MAX_SEARCH_CANDIDATES)
        return readableDatabase.query("media", null, clauses.joinToString(" AND "), args.toTypedArray(), null, null, searchCandidateOrder(query), candidateLimit.toString())
            .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.media() else null }.toList() }
            .sortedWith(SearchResultRanker.comparator(query))
            .take(safeLimit)
    }

    fun mediaById(id: String): MediaEntry? = readableDatabase.query("media", null,
        "id=? AND (type!='EPISODE' OR episode_available=1) AND ${ownedProviderPredicate()}",
        arrayOf(id), null, null, null).use { cursor -> if (cursor.moveToFirst()) cursor.media() else null }

    internal fun requirePlayableMediaSnapshot(entry: MediaEntry, work: ExactMediaWorkIdentity?) {
        val current = mediaById(entry.id) ?: error("Media item is no longer available")
        if (entry.type == ContentType.EPISODE) {
            val beforeSeason = entry.metadata["season_number"]?.toIntOrNull()
            val currentSeason = current.metadata["season_number"]?.toIntOrNull()
            val beforeEpisode = entry.metadata["episode_number"]?.toIntOrNull()
            val currentEpisode = current.metadata["episode_number"]?.toIntOrNull()
            check(beforeSeason == null || beforeSeason < 0 || currentSeason == null || currentSeason < 0 ||
                beforeSeason == currentSeason) { "Episode changed while playback was loading" }
            check(beforeEpisode == null || beforeEpisode <= 0 || currentEpisode == null || currentEpisode <= 0 ||
                beforeEpisode == currentEpisode) { "Episode changed while playback was loading" }
        }
        val root = if (current.type == ContentType.EPISODE) {
            current.metadata["series_id"]?.let(::mediaById)
        } else current
        check(work == null || root == null || compatibleExactMediaWorkSnapshot(work, root.exactMediaWorkIdentity())) {
            "Media changed while playback was loading"
        }
    }

    /** Includes completed titles and series outside the bounded Continue Watching page. */
    internal fun engagedRecommendationMediaIds(providerId: Long?): Set<String> = readableDatabase.rawQuery(
        """
            SELECT DISTINCT CASE WHEN m.type='EPISODE' AND m.series_id!='' THEN m.series_id ELSE m.id END
            FROM media m JOIN media_user_state u ON u.media_id=m.id
            WHERE ${ownedProviderPredicate("m.provider_id")} AND u.feed_removed=0 AND (u.completed=1 OR u.progress_position_ms>=30000)
            ${if (providerId == null) "" else "AND m.provider_id=?"}
        """.trimIndent(),
        providerId?.let { arrayOf(it.toString()) } ?: emptyArray(),
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    internal fun localPersonalizedFeed(
        includeLocked: Boolean,
        limit: Int,
        generatedAt: Long = System.currentTimeMillis(),
        providerId: Long? = null,
    ): PersonalizedFeed {
        val namespace = activePersonalizationUserStateNamespace()
        if (limit <= 0) return PersonalizedFeed(generatedAt, emptyList(), profileId = namespace)
        val db = readableDatabase
        val ownedProviders = ownedProviderPredicate("media.provider_id")
        val lockedClause = if (includeLocked) "" else "AND media.locked=0"
        val providerClause = if (providerId == null) "" else "AND media.provider_id=?"
        val providerArgs = providerId?.let { listOf(it.toString()) }.orEmpty()
        val columns = """
            media.*, media_user_state.progress_position_ms AS state_position_ms,
            media_user_state.duration_ms AS state_duration_ms,
            media_user_state.completed AS state_completed,
            media_user_state.progress_updated_at AS state_updated_at,
            media_user_state.progress_event_id AS state_event_id
        """.trimIndent()
        val from = """
            FROM media_user_state
            CROSS JOIN media ON media.id=media_user_state.media_id
            JOIN providers ON providers.id=media.provider_id
        """.trimIndent()
        val finished = finishedCheckpointSql("media_user_state")
        val predicate = """
            providers.enabled=1 AND $ownedProviders AND media.hidden=0
            AND media.type IN ('MOVIE', 'EPISODE')
            AND media_user_state.progress_updated_at>0 AND media_user_state.feed_removed=0
            AND (media.type='EPISODE' OR NOT $finished)
            AND (media.type!='EPISODE' OR media.episode_available=1 OR $finished)
            $lockedClause $providerClause
        """.trimIndent()
        // Only these rows may stand for their series; the predicate above then applies to them.
        val newest = newestLocalFeedCheckpointIds(providerId)
        val newestIds = newest.toHashSet()
        fun Cursor.candidate(): LocalFeedCandidate {
            val media = media()
            return LocalFeedCandidate(media, WatchProgress(
                mediaId = media.id,
                positionMs = long("state_position_ms"),
                durationMs = long("state_duration_ms"),
                // Stopped in the credits counts as finished here, as on the server: an episode
                // offers the next one and a film leaves the row.
                completed = int("state_completed") != 0 ||
                    isFinishedCheckpoint(long("state_position_ms"), long("state_duration_ms")),
                playedAt = long("state_updated_at"),
                eventId = string("state_event_id"),
            ))
        }
        fun sourceCandidate(id: String): LocalFeedCandidate? = if (id !in newestIds) null else db.rawQuery(
            "SELECT $columns $from WHERE $predicate AND media_user_state.media_id=?",
            (providerArgs + id).toTypedArray(),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.candidate() else null }
        fun candidateRootId(candidate: LocalFeedCandidate): String =
            candidate.media.metadata["series_id"].orEmpty().ifBlank { candidate.media.id }
        fun sharedRootsOf(rootId: String): List<String> =
            db.currentWorkIdentity(rootId)?.let { db.sharedRootIdentities(it).map(WorkIdentityRow::mediaId) } ?: listOf(rootId)
        /**
         * The copy this checkpoint was actually played on, proven by that copy's own row: its
         * recorded origin is itself, it is available and it holds the same event. The catalog can
         * share one event across copies this device does not match (2026-11-06: "PT - O Genro"
         * listed without its TMDB id carried the checkpoint of "GR - Son-In-Law"); the event, not
         * the local title match, says it is one viewing.
         */
        fun provenEventOrigin(candidate: LocalFeedCandidate): LocalFeedCandidate? {
            val eventId = candidate.progress.eventId.takeIf(String::isNotBlank) ?: return null
            val originIds = db.query("progress_work_sources", arrayOf("source_media_id"),
                "event_id=? AND source_kind!=? AND source_media_id!=? AND account_namespace=" +
                    "(SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)",
                arrayOf(eventId, PlaybackOriginEvidence.INFERRED.name, candidate.media.id),
                null, null, "source_media_id ASC", "8",
            ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
                .distinct()
            return originIds.firstNotNullOfOrNull { id ->
                val own = db.playbackSourceOrigin(id)?.takeIf {
                    it.mediaId == id && it.available && it.evidence != PlaybackOriginEvidence.INFERRED
                } ?: return@firstNotNullOfOrNull null
                sourceCandidate(own.mediaId)?.takeIf { it.progress.eventId == eventId }
            }
        }

        val items = mutableListOf<FeedItem>()
        val sharedRootsSeen = mutableSetOf<String>()
        val pageSize = limit.coerceIn(32, 128)
        for (ids in newest.chunked(pageSize)) {
            val found = db.rawQuery(
                "SELECT $columns $from WHERE $predicate AND media_user_state.media_id IN (${ids.joinToString(",") { "?" }})",
                (providerArgs + ids).toTypedArray(),
            ).use { cursor ->
                buildMap { while (cursor.moveToNext()) cursor.candidate().let { put(it.media.id, it) } }
            }
            val page = ids.mapNotNull(found::get)
            for (candidate in page) {
                val rootId = candidateRootId(candidate)
                if (rootId in sharedRootsSeen) continue
                val root = db.currentWorkIdentity(rootId)
                val sharedRoots = root?.let { db.sharedRootIdentities(it).map(WorkIdentityRow::mediaId) }
                    ?: listOf(rootId)
                val source = db.playbackSourceOrigin(candidate.media.id)
                if (source != null && source.evidence != PlaybackOriginEvidence.INFERRED && !source.available &&
                    source.mediaId == candidate.media.id && !candidate.progress.completed) continue
                // Read the actual played offer by primary key; it may be outside this bounded page.
                // A completed retired episode still anchors an available NEXT on its own offer.
                val origin = source?.takeIf { it.available || candidate.progress.completed ||
                    it.evidence == PlaybackOriginEvidence.INFERRED }?.mediaId
                val inCohort = origin?.takeIf { it != candidate.media.id }?.let(::sourceCandidate)
                    ?.takeIf { it.progress.playedAt == candidate.progress.playedAt &&
                        it.progress.eventId == candidate.progress.eventId && candidateRootId(it) in sharedRoots }
                // A row that is not itself the proven origin may still carry another copy's
                // checkpoint, even one this device does not match by title or id. Show the played
                // copy, once; fall back to this row only when that copy is gone or hidden.
                val provenSelf = source != null && source.mediaId == candidate.media.id &&
                    source.evidence != PlaybackOriginEvidence.INFERRED
                val proven = if (inCohort == null && !provenSelf) {
                    provenEventOrigin(candidate)?.takeIf { candidateRootId(it) !in sharedRoots }
                } else null
                val provenRoots = proven?.let { sharedRootsOf(candidateRootId(it)) }
                if (proven != null && candidateRootId(proven) in sharedRootsSeen) {
                    sharedRootsSeen += sharedRoots
                    continue
                }
                val selected = inCohort ?: proven ?: candidate
                fun continuation(candidate: LocalFeedCandidate): FeedItem? {
                    val media = candidate.media
                    return if (media.type == ContentType.EPISODE && candidate.progress.completed) {
                        nextEpisodeAfter(media, includeLocked)?.let { next ->
                            val nextProgress = watchProgress(next.id)?.takeUnless { it.removed || it.completed }
                            localFeedItem(next,
                                if ((nextProgress?.positionMs ?: 0L) > 0L) FeedContinuationType.CONTINUE else FeedContinuationType.NEXT,
                                nextProgress, sourceOrigin = db.playbackSourceOrigin(media.id), namespace = namespace)
                        }
                    } else {
                        localFeedItem(media, FeedContinuationType.CONTINUE, candidate.progress,
                            sourceOrigin = db.playbackSourceOrigin(media.id), namespace = namespace)
                    }
                }
                // An actual offer without this next coordinate cannot manufacture its stream.
                // Keep looking for a playable alias; prefer actual NEXT whenever it is present.
                val item = continuation(selected)
                    ?: candidate.takeIf { it.media.id != selected.media.id }?.let(::continuation)
                if (item != null) {
                    sharedRootsSeen += sharedRoots
                    provenRoots?.let { sharedRootsSeen += it }
                    val itemRoots = provenRoots?.takeIf { item.media.id == proven?.media?.id } ?: sharedRoots
                    items += item.copy(exactWorkRootIds = itemRoots.toSet())
                }
                if (items.size >= limit) break
            }
            if (items.size >= limit) break
        }
        return PersonalizedFeed(
            generatedAt = generatedAt,
            sections = listOfNotNull(
                FeedSection("continue_watching", "Continue watching", items).takeIf { items.isNotEmpty() },
            ),
            profileId = namespace,
        )
    }

    /**
     * Progress ids in Continue watching order (latest play first), keeping only the newest
     * checkpoint of each series: later played, then later event, then an available copy, then the
     * lower id. A hidden or removed newest row still holds its series. One narrow pass replaces a
     * correlated "newer episode" subquery that ran for every progress row before each page.
     */
    private fun newestLocalFeedCheckpointIds(providerId: Long?): List<String> {
        val rows = readableDatabase.rawQuery(
            """
                SELECT media_user_state.media_id, media.type, media.provider_id, media.series_remote_id,
                    media.series_id, media_user_state.progress_updated_at, media_user_state.progress_event_id,
                    media.episode_available
                FROM media_user_state
                CROSS JOIN media ON media.id=media_user_state.media_id
                JOIN providers ON providers.id=media.provider_id
                WHERE providers.enabled=1 AND ${ownedProviderPredicate("media.provider_id")}
                    AND media.type IN ('MOVIE', 'EPISODE') AND media_user_state.progress_updated_at>0
                    ${if (providerId == null) "" else "AND media.provider_id=?"}
                ORDER BY media_user_state.progress_updated_at DESC, media_user_state.progress_event_id DESC, media.id
            """.trimIndent(),
            providerId?.let { arrayOf(it.toString()) } ?: emptyArray(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val seriesId = cursor.getString(4)
                    add(LocalFeedCheckpoint(
                        id = cursor.getString(0),
                        series = if (cursor.getString(1) == ContentType.EPISODE.name && seriesId.isNotEmpty()) {
                            Triple(cursor.getLong(2), cursor.getString(3), seriesId)
                        } else null,
                        playedAt = cursor.getLong(5),
                        eventId = cursor.getString(6),
                        available = cursor.getInt(7),
                    ))
                }
            }
        }
        val newestBySeries = HashMap<Triple<Long, String, String>, Int>()
        val superseded = BooleanArray(rows.size)
        rows.forEachIndexed { index, row ->
            val series = row.series ?: return@forEachIndexed
            val shownIndex = newestBySeries[series]
            if (shownIndex == null) {
                newestBySeries[series] = index
                return@forEachIndexed
            }
            val shown = rows[shownIndex]
            // Rows tied on play time and event arrive in id order; only an available copy outranks the first.
            if (row.playedAt == shown.playedAt && row.eventId == shown.eventId && row.available > shown.available) {
                superseded[shownIndex] = true
                newestBySeries[series] = index
            } else {
                superseded[index] = true
            }
        }
        return rows.filterIndexed { index, _ -> !superseded[index] }.map(LocalFeedCheckpoint::id)
    }

    private fun localFeedItem(
        media: MediaEntry,
        continuationType: FeedContinuationType,
        progress: WatchProgress?,
        sourceOrigin: PlaybackSourceOrigin?,
        namespace: String,
    ): FeedItem {
        if (media.type != ContentType.EPISODE) {
            return FeedItem(
                id = "local:${media.id}:$continuationType",
                continuationType = continuationType,
                media = media,
                progress = progress,
                sourceOrigin = sourceOrigin,
                personalizationNamespace = namespace,
            )
        }
        val episode = media.toEpisodeSnapshot()
        val seriesId = media.metadata["series_id"].orEmpty()
        val parent = seriesId.takeIf(String::isNotBlank)?.let(::mediaById)
        val queue = episodeWithNext(media)
        return FeedItem(
            id = "local:${media.id}:$continuationType",
            continuationType = continuationType,
            media = media,
            episode = episode,
            parentSeries = parent,
            progress = progress,
            episodeQueue = queue,
            sourceOrigin = sourceOrigin,
            personalizationNamespace = namespace,
        )
    }

    private fun nextEpisodeAfter(media: MediaEntry, includeLocked: Boolean): MediaEntry? {
        val seriesRemoteId = media.metadata["series_remote_id"].orEmpty()
        if (seriesRemoteId.isBlank()) return null
        val season = media.metadata["season_number"]?.toIntOrNull() ?: return null
        val episode = media.metadata["episode_number"]?.toIntOrNull() ?: return null
        return readableDatabase.rawQuery(
            "SELECT media.* FROM media LEFT JOIN media_user_state ON media_user_state.media_id=media.id " +
                "WHERE ${ownedProviderPredicate("media.provider_id")} AND media.provider_id=? AND media.type=? AND media.hidden=0 ${if (includeLocked) "" else "AND media.locked=0"} " +
                "AND media.series_remote_id=? AND (media.season_number>? OR (" +
                "media.season_number=? AND media.episode_number>?)) " +
                "AND media.episode_available=1 AND NOT COALESCE(${finishedCheckpointSql("media_user_state")}, 0) " +
                "AND COALESCE(media_user_state.feed_removed, 0)=0 " +
                "ORDER BY media.season_number, media.episode_number LIMIT 1",
            arrayOf(media.providerId.toString(), ContentType.EPISODE.name, seriesRemoteId, season.toString(), season.toString(), episode.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.media() else null }
    }

    private fun cachedEpisodeQueue(providerId: Long, seriesRemoteId: String): List<Episode> {
        if (seriesRemoteId.isBlank()) return emptyList()
        val episodes = readableDatabase.query(
            "media",
            null,
            "provider_id=? AND type=? AND series_remote_id=? AND episode_available=1 AND ${ownedProviderPredicate()}",
            arrayOf(providerId.toString(), ContentType.EPISODE.name, seriesRemoteId),
            null,
            null,
            "season_number, episode_number",
        ).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.media().toEpisodeSnapshot() else null }.toList() }
        return episodes.withSavedProgress()
    }

    private fun List<Episode>.withSavedProgress(): List<Episode> {
        val state = userStateByMediaId(map(Episode::id))
        return map { episode ->
            val progressState = state[episode.id]
            episode.copy(
                resumePositionMs = progressState?.resume ?: episode.resumePositionMs,
                lastPlayedAt = progressState?.lastPlayed ?: episode.lastPlayedAt,
                watchProgress = progressState?.progress(episode.id),
            )
        }
    }

    internal fun episodeQueue(series: MediaEntry): List<Episode> =
        cachedEpisodeQueue(series.providerId, series.remoteId)

    /**
     * [media] and the next available episode after it, with saved progress: all a Continue
     * watching card and the player's first moments use. Playback loads the full list once it
     * opens; building it per card read up to 700 episodes for every show on every Home load.
     */
    internal fun episodeWithNext(media: MediaEntry): List<Episode> {
        val seriesRemoteId = media.metadata["series_remote_id"].orEmpty()
        val season = media.metadata["season_number"]?.toIntOrNull()
        val number = media.metadata["episode_number"]?.toIntOrNull()
        val next = if (seriesRemoteId.isBlank() || season == null || number == null) null else readableDatabase.query(
            "media",
            null,
            "provider_id=? AND type=? AND series_remote_id=? AND episode_available=1 AND " +
                "(season_number>? OR (season_number=? AND episode_number>?)) AND ${ownedProviderPredicate()}",
            arrayOf(media.providerId.toString(), ContentType.EPISODE.name, seriesRemoteId,
                season.toString(), season.toString(), number.toString()),
            null,
            null,
            "season_number, episode_number",
            "1",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.media() else null }
        return listOfNotNull(media, next).map { it.toEpisodeSnapshot() }.withSavedProgress()
    }

    /** The newest checkpoint among [series]' available episodes, as its full episode list gives it. */
    internal fun latestEpisodeProgress(series: MediaEntry): WatchProgress? {
        if (series.remoteId.isBlank()) return null
        return readableDatabase.rawQuery(
            // Without the hint SQLite walks every episode of the provider by its type index.
            "SELECT media_user_state.* FROM media INDEXED BY media_episode_series_order " +
                "JOIN media_user_state ON media_user_state.media_id=media.id " +
                "WHERE media.provider_id=? AND media.type=? AND media.series_remote_id=? AND media.episode_available=1 " +
                "AND ${ownedProviderPredicate("media.provider_id")} AND ${ownedProviderPredicate("media_user_state.provider_id")} " +
                "AND media_user_state.progress_updated_at>0 " +
                "ORDER BY media_user_state.progress_updated_at DESC, media_user_state.progress_event_id DESC, " +
                "media.season_number, media.episode_number LIMIT 1",
            arrayOf(series.providerId.toString(), ContentType.EPISODE.name, series.remoteId),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.userState().progress(cursor.string("media_id")) else null }
    }

    /** Keep the owned root, episode checkpoints, completeness and match context in one snapshot. */
    internal fun cachedSeriesDetails(mediaId: String): CachedSeriesDetails? = readableDatabase.timedTransaction("IptvDatabase.cachedSeriesDetails") transaction@ {
        val entry = mediaById(mediaId)?.takeIf { it.type == ContentType.SERIES } ?: return@transaction null
        val episodes = episodeQueue(entry)
        val fetchedAt = seriesSnapshotFetchedAt(entry, episodes.size)
        if (episodes.isEmpty() && fetchedAt == null) return@transaction null
        CachedSeriesDetails(
            SeriesDetails(withCurrentExactWorkContext(listOf(entry)).single(),
                episodes.groupBy(Episode::seasonNumber).toSortedMap()),
            fetchedAt,
        )
    }

    /** Read a sparse saved target even when its playable cache row has been evicted. */
    internal fun savedSeriesEpisodeTarget(mediaId: String): SavedSeriesEpisodeTarget? =
        readableDatabase.transaction {
            readableDatabase.withExactWorkReadCache { readableDatabase.savedSeriesEpisodeTargetInternal(mediaId) }
        }

    /** The already playable saved target and its activity hint come from the same DB snapshot. */
    internal fun cachedSavedSeriesEpisodeDetails(mediaId: String): CachedSeriesDetails? =
        readableDatabase.transaction {
            val db = readableDatabase
            val target = db.withExactWorkReadCache { db.savedSeriesEpisodeTargetInternal(mediaId) }
                ?: return@transaction null
            if (mediaById(target.snapshot.mediaId)?.streamUrl?.isNotBlank() != true) return@transaction null
            cachedSeriesDetails(mediaId)?.withSavedTarget(target)
        }

    private fun CachedSeriesDetails.withSavedTarget(target: SavedSeriesEpisodeTarget) = copy(
        details = details.copy(savedResumeTarget = SeriesResumeTarget(
            target.snapshot.mediaId, target.activity.playedAt, target.activity.eventId,
        )),
    )

    private fun SQLiteDatabase.savedSeriesEpisodeTargetInternal(mediaId: String): SavedSeriesEpisodeTarget? {
        val series = mediaByIdInternal(mediaId)?.takeIf { it.type == ContentType.SERIES && !it.hidden } ?: return null
        val profile = provider(series.providerId)?.takeIf { it.enabled && it.type == ProviderType.CATALOG_SERVER } ?: return null
        val root = currentWorkIdentity(mediaId) ?: return null
        val serverRootId = series.metadata["openiptv:server_id"] ?: return null
        val serverProviderId = serverRootId.substringBefore(':').toLongOrNull()?.takeIf { it > 0L } ?: return null
        if (serverRootId != stableMediaId(serverProviderId, ContentType.SERIES, series.remoteId) ||
            series.metadata["openiptv:server_provider_id"]?.toLongOrNull()?.let { it != serverProviderId } == true) return null
        // Only current target-child identities participate; an origin from another offer never
        // supplies the child's id. The series/coordinate index bounds this to the selected root.
        val watched = rawQuery(
            "SELECT work.*, root.metadata_json AS root_metadata_json FROM media_work_identity work " +
                "JOIN media root ON root.id=work.root_media_id AND root.provider_id=work.provider_id " +
                "JOIN media_user_state state ON state.media_id=work.media_id AND state.provider_id=work.provider_id " +
                "WHERE work.root_media_id=? AND work.provider_id=? AND work.content_type='EPISODE' " +
                "AND (work.episode_available=1 OR state.completed=1 OR NOT EXISTS " +
                "(SELECT 1 FROM media playable WHERE playable.id=work.media_id)) " +
                "AND work.season_number>=0 AND work.episode_number>0 " +
                "AND " + identityOwnerPredicate("work") +
                " AND state.progress_updated_at>0 AND state.feed_removed=0 " +
                "AND (state.completed=1 OR (state.progress_position_ms>0 AND " +
                "(state.duration_ms<=0 OR state.progress_position_ms<state.duration_ms*0.95))) " +
                "ORDER BY state.progress_updated_at DESC,state.progress_event_id DESC,work.media_id LIMIT 32",
            arrayOf(mediaId, series.providerId.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.workIdentity()) } }
        for (watchedRow in watched) {
            if (!usableEpisodeCoordinate(watchedRow) ||
                !compatibleExactMediaWorkSnapshot(watchedRow.work, root.work)) continue
            val state = userStateById(watchedRow.mediaId) ?: continue
            val origin = progressSource(watchedRow.mediaId) ?: continue
            if (origin.eventId != state.progressEventId ||
                !(if (origin.mediaId == watchedRow.mediaId) isOriginalProgressCompatible(watchedRow.mediaId, origin)
                    else isShareableProgress(watchedRow.mediaId, origin))) continue
            val activity = state.progress(watchedRow.mediaId) ?: continue
            val target = if (!state.completed) watchedRow else {
                // Use an already discovered owned next coordinate. Do not invent episode N+1.
                val next = workIdentityRows(
                    "work.root_media_id=? AND work.provider_id=? AND work.content_type='EPISODE' " +
                        "AND work.episode_available=1 AND work.season_number>=0 AND work.episode_number>0 " +
                        "AND (work.season_number>? OR (work.season_number=? AND work.episode_number>?)) " +
                        "AND " + identityOwnerPredicate("work") +
                        " AND NOT EXISTS (SELECT 1 FROM media_user_state state WHERE state.media_id=work.media_id " +
                        "AND (state.completed=1 OR state.feed_removed=1))",
                    arrayOf(mediaId, series.providerId.toString(), watchedRow.season.toString(),
                        watchedRow.season.toString(), watchedRow.episode.toString()),
                    "work.season_number,work.episode_number,work.media_id LIMIT 1",
                ).firstOrNull()
                if (next != null && usableEpisodeCoordinate(next) &&
                    compatibleExactMediaWorkSnapshot(next.work, root.work)) next
                else if (watchedRow.available) watchedRow else return null
            }
            return SavedSeriesEpisodeTarget(
                withCurrentExactWorkContext(listOf(series)).single(),
                PlaybackProgressSourceSnapshot(
                    mediaId = target.mediaId, providerId = target.providerId, rootMediaId = root.mediaId,
                    mediaType = ContentType.EPISODE, canonicalTitle = root.work.title, year = root.work.year,
                    externalIds = root.work.externalIds, seasonNumber = target.season, episodeNumber = target.episode,
                    providerConfigurationRevision = profile.configurationRevision,
                ),
                activity, serverRootId, serverProviderId,
            )
        }
        return null
    }

    /** Publish just the recovered row against current facts and current canonical progress. */
    internal fun cacheRecoveredSeriesEpisode(
        target: SavedSeriesEpisodeTarget,
        episode: Episode,
        expectedNamespace: String,
    ): RecoveredSeriesEpisode = writableDatabase.transaction {
        val db = writableDatabase
        if (activePersonalizationUserStateNamespace() != expectedNamespace) {
            return@transaction RecoveredSeriesEpisode(null, false)
        }
        db.requireProviderConfigurationRevision(target.series.providerId, target.snapshot.providerConfigurationRevision)
        var currentRoot = db.mediaByIdInternal(target.series.id)?.takeIf {
            it.type == ContentType.SERIES && it.providerId == target.series.providerId &&
                it.remoteId == target.series.remoteId &&
                it.metadata["openiptv:server_id"] == target.serverSeriesId &&
                it.metadata["openiptv:server_provider_id"]?.toLongOrNull()?.let { id -> id != target.serverProviderId } != true &&
                compatibleExactMediaWorkSnapshot(target.series.exactMediaWorkIdentity(), it.exactMediaWorkIdentity())
        } ?: return@transaction RecoveredSeriesEpisode(null, false)
        episode.currentSeriesRoot?.let { proof ->
            if (proof.id != currentRoot.id || proof.providerId != currentRoot.providerId ||
                proof.metadata["openiptv:server_id"] != target.serverSeriesId ||
                proof.metadata["openiptv:server_provider_id"]?.toLongOrNull() != target.serverProviderId ||
                !compatibleExactMediaWorkSnapshot(currentRoot.exactMediaWorkIdentity(), proof.exactMediaWorkIdentity()) ||
                currentRoot.catalogExactWorkContext()?.let { existing ->
                    val incoming = proof.catalogExactWorkContext()
                    incoming == null || incoming.revision < existing.revision ||
                        (incoming.revision == existing.revision && !incoming.sameFacts(existing))
                } == true) {
                return@transaction RecoveredSeriesEpisode(null, false)
            }
            if (proof.catalogExactWorkContext() != null) {
                val imported = mergeRemoteExactWorkRoots(listOf(proof), expectedNamespace,
                    target.snapshot.providerConfigurationRevision)
                if (proof.id in imported.rejectedRootIds) return@transaction RecoveredSeriesEpisode(null, false)
                currentRoot = db.mediaByIdInternal(currentRoot.id) ?: return@transaction RecoveredSeriesEpisode(null, false)
            }
        }
        // A complete response published while this request was in flight wins intact, including
        // its receipt, row headers, metadata and any episodes not present in the short lookup.
        val rowCount = db.rawQuery(
            "SELECT COUNT(*) FROM media WHERE provider_id=? AND type='EPISODE' " +
                "AND series_remote_id=? AND episode_available=1",
            arrayOf(currentRoot.providerId.toString(), currentRoot.remoteId),
        ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
        if (seriesSnapshotFetchedAt(currentRoot, rowCount) != null) {
            return@transaction RecoveredSeriesEpisode(cachedSeriesDetails(currentRoot.id), false)
        }
        val current = db.withExactWorkReadCache { db.savedSeriesEpisodeTargetInternal(currentRoot.id) }
            ?: return@transaction RecoveredSeriesEpisode(null, false)
        if (!compatiblePlaybackProgressSnapshots(target.snapshot, current.snapshot) ||
            episode.id != current.snapshot.mediaId || episode.providerId != current.snapshot.providerId ||
            episode.seriesRemoteId != current.series.remoteId || episode.seasonNumber != current.snapshot.seasonNumber ||
            episode.episodeNumber != current.snapshot.episodeNumber || episode.streamUrl.isBlank() ||
            episode.metadata["openiptv:parent_server_id"] != current.serverSeriesId ||
            episode.metadata["openiptv:server_id"] != stableMediaId(current.serverProviderId, ContentType.EPISODE,
                current.snapshot.mediaId.substringAfter(":episode:", ""))) {
            return@transaction RecoveredSeriesEpisode(null, false)
        }
        // A newer partial publisher may already have materialized the same target.
        if (mediaById(current.snapshot.mediaId)?.streamUrl?.isNotBlank() == true) {
            return@transaction RecoveredSeriesEpisode(cachedSeriesDetails(currentRoot.id)?.withSavedTarget(current), false)
        }
        upsertSeriesEpisodes(current.series, mapOf(episode.seasonNumber to listOf(
            episode.copy(watchProgress = null, resumePositionMs = 0L, lastPlayedAt = null, currentSeriesRoot = null),
        )), current.snapshot.providerConfigurationRevision, completeSnapshot = false)
        RecoveredSeriesEpisode(cachedSeriesDetails(current.series.id)?.withSavedTarget(current), true)
    }

    /**
     * Reads viewing evidence for each exact edition, independently of the bounded continuation
     * shelf. A series lookup uses its provider/remote-id index and materializes only the latest
     * played episode, including an episode that has since left the provider's current snapshot.
     */
    internal fun cachedWatchHistory(entries: List<MediaEntry>): Map<String, MediaWatchHistory> {
        val owned = entries.distinctBy(MediaEntry::id).filter { provider(it.providerId) != null }
        val db = writableDatabase
        return db.transaction {
            val series = owned.filter { it.type == ContentType.SERIES }
            series.forEach { db.reconcileRootProgress(it) }
            val rootsBySeries = series.associate { entry ->
                entry.id to (db.currentWorkIdentity(entry.id)?.let { db.sharedRootIdentities(it) }.orEmpty())
            }
            val allRoots = rootsBySeries.values.flatten().mapNotNull { db.mediaByIdInternal(it.mediaId) }
            val exact = cachedExactWatchHistory((owned + allRoots).distinctBy(MediaEntry::id))
            buildMap {
                owned.forEach { entry ->
                    if (entry.type != ContentType.SERIES) {
                        exact[entry.id]?.let { put(entry.id, it) }
                        return@forEach
                    }
                    val own = exact[entry.id]
                    val alternatives = rootsBySeries[entry.id].orEmpty().mapNotNull { root ->
                        exact[root.mediaId]?.takeIf { history ->
                            val ep = history.episode
                            val source = db.progressSource(history.mediaId)
                            if (root.mediaId == entry.id) true else ep != null && ep.seasonNumber >= 0 &&
                                ep.episodeNumber > 0 && source != null && db.isShareableProgress(history.mediaId, source) &&
                                db.query("media_work_identity", arrayOf("media_id"),
                                    "root_media_id=? AND season_number=? AND episode_number=? AND episode_available=1",
                                    arrayOf(entry.id, ep.seasonNumber.toString(), ep.episodeNumber.toString()),
                                    null, null, null).use { it.count <= 1 }
                        }
                    }
                    val newest = (listOfNotNull(own) + alternatives).maxByOrNull(MediaWatchHistory::playedAt)
                    newest?.let { put(entry.id, if (it === own) it else it.copy(available = false)) }
                }
            }
        }
    }

    private fun cachedExactWatchHistory(entries: List<MediaEntry>): Map<String, MediaWatchHistory> = buildMap {
        entries.distinctBy(MediaEntry::id).forEach { entry ->
            val series = entry.type == ContentType.SERIES
            if (entry.type == ContentType.LIVE || series && entry.remoteId.isBlank()) return@forEach
            val identityPredicate = if (series) {
                "media.provider_id=? AND media.type='EPISODE' AND media.series_remote_id=?"
            } else {
                "media.provider_id=? AND media.id=? AND media.type=?"
            }
            val identityArgs = if (series) {
                arrayOf(entry.providerId.toString(), entry.remoteId)
            } else {
                arrayOf(entry.providerId.toString(), entry.id, entry.type.name)
            }
            val mediaIndex = if (series) "INDEXED BY media_episode_series_order" else ""
            readableDatabase.rawQuery(
                """
                    SELECT media.*, media_user_state.progress_position_ms AS history_position_ms,
                           media_user_state.duration_ms AS history_duration_ms,
                           media_user_state.completed AS history_completed,
                           media_user_state.progress_updated_at AS history_played_at,
                           media_user_state.progress_event_id AS history_event_id
                    FROM media $mediaIndex
                    CROSS JOIN media_user_state ON media_user_state.media_id=media.id
                        AND media_user_state.provider_id=media.provider_id
                    WHERE ${ownedProviderPredicate("media.provider_id")} AND $identityPredicate
                      AND media_user_state.progress_updated_at>0
                      AND (media_user_state.progress_position_ms>0 OR media_user_state.completed=1)
                      AND (media_user_state.feed_removed=0 OR media_user_state.feed_reconciled_at>0)
                    ORDER BY media_user_state.progress_updated_at DESC, media.id ASC
                    LIMIT 1
                """.trimIndent(),
                identityArgs,
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use
                val played = cursor.media()
                val progress = WatchProgress(
                    mediaId = played.id,
                    positionMs = cursor.long("history_position_ms").coerceAtLeast(0L),
                    durationMs = cursor.long("history_duration_ms").takeIf { it > 0L }
                        ?: played.durationMs?.coerceAtLeast(0L)
                        ?: 0L,
                    completed = cursor.int("history_completed") != 0,
                    playedAt = cursor.long("history_played_at"),
                    eventId = cursor.string("history_event_id"),
                )
                // Inferred feed absence is not a user deletion. The predicate above excludes
                // explicit tombstones, so retained history is safe to present as positive evidence.
                val episode = played.takeIf { it.type == ContentType.EPISODE }?.toEpisodeSnapshot()?.copy(
                    resumePositionMs = if (progress.completed) 0L else progress.positionMs,
                    lastPlayedAt = progress.playedAt,
                    watchProgress = progress,
                )
                put(
                    entry.id,
                    MediaWatchHistory(
                        mediaId = played.id,
                        positionMs = progress.positionMs,
                        durationMs = progress.durationMs,
                        completed = progress.completed,
                        playedAt = progress.playedAt,
                        episode = episode,
                        available = episode == null || cursor.int("episode_available") != 0,
                    ),
                )
            }
        }
    }

    private fun MediaEntry.toEpisodeSnapshot(): Episode = Episode(
        id = id,
        providerId = providerId,
        seriesRemoteId = metadata["series_remote_id"].orEmpty(),
        seasonNumber = metadata["season_number"]?.toIntOrNull() ?: 0,
        episodeNumber = metadata["episode_number"]?.toIntOrNull() ?: 0,
        name = name,
        streamUrl = streamUrl,
        containerExtension = containerExtension,
        plot = plot,
        imageUrl = logoUrl,
        durationMs = durationMs,
        rating = rating,
        headers = headers,
        metadata = metadata,
        resumePositionMs = resumePositionMs,
        lastPlayedAt = lastPlayedAt,
        observedVideoWidth = observedVideoWidth,
        observedVideoHeight = observedVideoHeight,
        videoTrackObservedAt = videoTrackObservedAt,
        videoTrackVerificationScope = videoTrackVerificationScope,
    )

    private data class LocalFeedCandidate(val media: MediaEntry, val progress: WatchProgress)

    private data class LocalFeedCheckpoint(
        val id: String,
        /** Provider, series remote id and series id of an episode; null for a film or loose episode. */
        val series: Triple<Long, String, String>?,
        val playedAt: Long,
        val eventId: String,
        val available: Int,
    )

    internal fun toggleFavorite(
        id: String,
        interactionCreatedAt: Long = System.currentTimeMillis(),
        personalizationNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        accountFavoriteMutation: ((Boolean) -> AccountFavoriteMutation)? = null,
        favoriteInteraction: (() -> PersonalizationInteractionEvent)? = null,
    ): Boolean {
        val db = writableDatabase
        return db.transaction {
            db.requireActivePersonalizationNamespaceForMedia(id, personalizationNamespace)
            val changed = db.compileStatement(
                "UPDATE media SET favorite=CASE WHEN favorite=0 THEN 1 ELSE 0 END WHERE id=?",
            ).use { statement ->
                statement.bindString(1, id)
                statement.executeUpdateDelete()
            }
            check(changed == 1) { "Media item is not available for favorites" }
            val state = checkNotNull(db.userStateFromMedia(id)) {
                "Favorite update did not produce a media row"
            }
            db.persistUserState(id, state)
            if (state.favorite && favoriteInteraction != null) {
                val event = favoriteInteraction()
                require(event.type == PersonalizationInteractionType.FAVORITE) {
                    "Favorite transition requires a favorite interaction"
                }
                require(event.scope.providerId == state.providerId) {
                    "Favorite interaction crossed the provider boundary"
                }
                enqueuePersonalizationInteraction(event, interactionCreatedAt)
            }
            accountFavoriteMutation?.invoke(state.favorite)?.let { mutation ->
                require(mutation.mediaId == id && mutation.scope.providerId == state.providerId) {
                    "Favorite mutation crossed its local media boundary"
                }
                db.replaceAccountFavoriteMutation(mutation, interactionCreatedAt)
            }
            state.favorite
        }
    }

    internal fun updateHistory(
        id: String,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
        playedAt: Long = System.currentTimeMillis(),
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): ProgressWriteResult? = writeProgress(
        id = id,
        positionMs = positionMs,
        durationMs = durationMs,
        // A seek or a buffering checkpoint near the end is not proof that playback completed.
        // The 92% rule remains a presentation policy for hiding stale resume affordances, while
        // durable completion is written only from the player's explicit ended signal.
        completed = ended,
        removed = false,
        requestedPlayedAt = playedAt,
        operation = ProgressOutboxOperation.PUT,
        ignoreStaleCallback = true,
        accountNamespace = accountNamespace,
        expectedSnapshot = expectedSnapshot,
    )

    internal fun startOver(
        id: String,
        playedAt: Long = System.currentTimeMillis(),
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): Pair<WatchProgressRestore, ProgressWriteResult>? {
        val old = watchProgressRestore(id) ?: return null
        val result = writeProgress(
            id = id,
            positionMs = 0L,
            durationMs = old.durationMs,
            completed = false,
            removed = false,
            requestedPlayedAt = playedAt,
            operation = ProgressOutboxOperation.PUT,
            accountNamespace = accountNamespace,
            expectedSnapshot = expectedSnapshot,
        ) ?: return null
        return old to result
    }

    internal fun markWatched(
        id: String,
        playedAt: Long = System.currentTimeMillis(),
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): Pair<WatchProgressRestore, ProgressWriteResult>? {
        val old = watchProgressRestore(id) ?: return null
        val result = writeProgress(
            id = id,
            positionMs = old.durationMs,
            durationMs = old.durationMs,
            completed = true,
            removed = false,
            requestedPlayedAt = playedAt,
            operation = ProgressOutboxOperation.PUT,
            accountNamespace = accountNamespace,
            expectedSnapshot = expectedSnapshot,
        ) ?: return null
        return old to result
    }

    internal fun removeFromFeed(
        id: String,
        playedAt: Long = System.currentTimeMillis(),
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): Pair<WatchProgressRestore, ProgressWriteResult>? {
        val old = watchProgressRestore(id) ?: return null
        val result = writeProgress(
            id = id,
            positionMs = 0L,
            durationMs = old.durationMs,
            completed = false,
            removed = true,
            requestedPlayedAt = playedAt,
            operation = ProgressOutboxOperation.DELETE,
            accountNamespace = accountNamespace,
            expectedSnapshot = expectedSnapshot,
        ) ?: return null
        return old to result
    }

    internal fun restoreWatchProgress(
        restore: WatchProgressRestore,
        playedAt: Long = System.currentTimeMillis(),
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
    ): ProgressWriteResult? = writeProgress(
        id = restore.mediaId,
        positionMs = restore.positionMs,
        durationMs = restore.durationMs,
        completed = restore.completed,
        removed = restore.removed || !restore.existed,
        requestedPlayedAt = playedAt,
        operation = if (restore.removed || !restore.existed) ProgressOutboxOperation.DELETE else ProgressOutboxOperation.PUT,
        accountNamespace = accountNamespace,
        expectedSnapshot = restore.sourceSnapshot,
    )

    private fun writeProgress(
        id: String,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean,
        removed: Boolean,
        requestedPlayedAt: Long,
        operation: ProgressOutboxOperation,
        eventId: String = UUID.randomUUID().toString(),
        ignoreStaleCallback: Boolean = false,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        expectedSnapshot: PlaybackProgressSourceSnapshot? = null,
    ): ProgressWriteResult? {
        require(accountNamespace.isNotBlank() && accountNamespace.length <= 128)
        val db = writableDatabase
        return db.transaction {
            db.withExactWorkReadCache {
                val initial = db.userStateFromMedia(id) ?: db.userStateById(id) ?: return@transaction null
                db.requireActivePersonalizationNamespace(initial.providerId, accountNamespace)
                if (expectedSnapshot != null && !db.isPlaybackProgressSourceSnapshotCurrent(id, expectedSnapshot)) {
                    return@transaction null
                }
                db.reconcileSharedProgress(listOf(id))
                val existing = db.userStateFromMedia(id) ?: db.userStateById(id) ?: return@transaction null
                val peers = db.sharedProgressPeers(id)
                if (
                    ignoreStaleCallback &&
                    requestedPlayedAt < existing.progressUpdatedAt &&
                    existing.progressUpdatedAt <= System.currentTimeMillis() + MAX_FUTURE_CLOCK_SKEW_MS
                ) {
                    // Player callbacks can arrive out of order. Ignore a genuinely stale callback,
                    // while still allowing a new session to heal a persisted future-clock value.
                    return@transaction ProgressWriteResult(
                        existing.providerId,
                        checkNotNull(existing.progress(id)),
                        queuedForServer = false,
                        accountNamespace = accountNamespace,
                        applied = false,
                    )
                }
                val playedAt = requestedPlayedAt.coerceAtLeast(existing.progressUpdatedAt + 1L)
                val normalizedDuration = durationMs.coerceAtLeast(0L)
                val normalizedPosition = positionMs.coerceIn(0L, normalizedDuration.takeIf { it > 0L } ?: Long.MAX_VALUE)
                val resume = if (completed || removed) 0L else normalizedPosition
                db.update("media", ContentValues().apply {
                    put("resume_position_ms", resume)
                    put("last_played_at", playedAt)
                    // Only a player checkpoint positively measures this offer's own duration.
                    if (ignoreStaleCallback && normalizedDuration > 0L) put("duration_ms", normalizedDuration)
                }, "id=?", arrayOf(id))
                val updated = existing.copy(
                    resume = resume,
                    lastPlayed = playedAt,
                    progressPosition = normalizedPosition,
                    duration = normalizedDuration.takeIf { it > 0L } ?: existing.duration,
                    completed = completed,
                    progressUpdatedAt = playedAt,
                    progressEventId = eventId,
                    feedRemoved = removed,
                    feedReconciledAt = 0L,
                )
                db.persistUserState(id, updated)
                val retained = db.progressSource(id)?.takeIf { previous ->
                    if (previous.mediaId == id) db.isOriginalProgressCompatible(id, previous)
                    else db.isShareableProgress(id, previous)
                }
                val source = (if (ignoreStaleCallback) db.captureProgressSource(id)
                    ?.copy(evidence = PlaybackOriginEvidence.LOCAL) else retained ?: db.captureProgressSource(id))
                    ?.copy(eventId = eventId, playedAt = playedAt)
                if (source != null) {
                    db.persistProgressSource(id, existing.providerId, source)
                    peers.filter { it != id }.forEach { peer ->
                        val peerProvider = db.currentWorkIdentity(peer)?.providerId
                        if (peerProvider != null && db.isShareableProgress(peer, source)) {
                            db.projectProgress(peer, peerProvider, updated, source)
                        }
                    }
                }
                val entry = db.mediaByIdInternal(id)
                fun canSync(candidate: MediaEntry?): Boolean = candidate != null &&
                    candidate.serverProgressMediaId().isNotBlank() &&
                    db.providerType(candidate.providerId) == ProviderType.CATALOG_SERVER &&
                    when (operation) {
                        ProgressOutboxOperation.PUT -> candidate.type == ContentType.MOVIE || candidate.type == ContentType.EPISODE
                        ProgressOutboxOperation.DELETE -> candidate.type in setOf(ContentType.MOVIE, ContentType.EPISODE, ContentType.SERIES)
                    }
                val syncEntry = entry?.takeIf(::canSync)
                    ?: peers.asSequence().mapNotNull { db.mediaByIdInternal(it) }.firstOrNull(::canSync)
                val queued = syncEntry != null
                val serverId = syncEntry?.serverProgressMediaId().orEmpty()
                if (queued) {
                    // One absolute event supersedes older unsent aliases of the same exact episode.
                    // In-flight acknowledgments are still checked against the latest shared LWW state.
                    peers.chunked(MAX_SQL_BIND_CHANNELS).forEach { chunk ->
                        db.delete("progress_outbox",
                            "account_namespace=? AND media_id IN (" + chunk.joinToString(",") { "?" } + ")",
                            (listOf(accountNamespace) + chunk).toTypedArray())
                    }
                    db.insertOrThrow(
                        "progress_outbox",
                        null,
                        ContentValues().apply {
                            put("provider_id", checkNotNull(syncEntry).providerId)
                            put("account_namespace", accountNamespace)
                            put("media_id", syncEntry.id)
                            put("server_media_id", serverId)
                            put("operation", operation.name)
                            put("position_ms", normalizedPosition)
                            put("duration_ms", updated.duration)
                            put("completed", completed.booleanInt())
                            put("played_at", playedAt)
                            put("event_id", eventId)
                            put("created_at", System.currentTimeMillis())
                        },
                    )
                }
                ProgressWriteResult(
                    syncEntry?.providerId ?: existing.providerId,
                    checkNotNull(updated.progress(id)),
                    queued,
                    accountNamespace,
                )
            }
        }
    }

    private fun SQLiteDatabase.requireActivePersonalizationNamespaceForMedia(
        mediaId: String,
        expectedNamespace: String,
    ) {
        val providerId = rawQuery(
            "SELECT provider_id FROM media WHERE id=? LIMIT 1",
            arrayOf(mediaId),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null } ?: return
        requireActivePersonalizationNamespace(providerId, expectedNamespace)
    }

    private fun SQLiteDatabase.requireActivePersonalizationNamespace(
        providerId: Long,
        expectedNamespace: String,
    ) {
        requireOwnedProvider(providerId)
        require(
            expectedNamespace == LEGACY_PERSONALIZATION_NAMESPACE ||
                expectedNamespace.isAccountPersonalizationNamespace(),
        )
        val active = rawQuery(
            "SELECT account_namespace FROM personalization_user_state_active WHERE slot=1",
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else LEGACY_PERSONALIZATION_NAMESPACE
        }
        check(active == expectedNamespace) { "Personalization account changed during local mutation" }
    }

    private fun watchProgressRestore(id: String): WatchProgressRestore? {
        val state = readableDatabase.userStateFromMedia(id) ?: readableDatabase.userStateById(id) ?: return null
        return WatchProgressRestore(
            mediaId = id,
            existed = state.progressUpdatedAt > 0L,
            positionMs = state.progressPosition,
            durationMs = state.duration,
            completed = state.completed,
            removed = state.feedRemoved,
            sourceSnapshot = readableDatabase.currentPlaybackProgressSourceSnapshot(id),
        )
    }

    internal fun watchProgress(id: String): WatchProgress? =
        (readableDatabase.userStateFromMedia(id) ?: readableDatabase.userStateById(id))?.progress(id)

    internal fun requirePlaybackProgressSourceSnapshot(id: String, expected: PlaybackProgressSourceSnapshot) {
        if (!readableDatabase.isPlaybackProgressSourceSnapshotCurrent(id, expected)) {
            throw PlaybackProgressSourceChangedException()
        }
    }

    private fun SQLiteDatabase.isPlaybackProgressSourceSnapshotCurrent(
        id: String,
        expected: PlaybackProgressSourceSnapshot,
    ): Boolean {
        val current = currentPlaybackProgressSourceSnapshot(id) ?: return false
        return compatiblePlaybackProgressSnapshots(expected, current)
    }

    private fun SQLiteDatabase.currentPlaybackProgressSourceSnapshot(id: String): PlaybackProgressSourceSnapshot? {
        val entry = mediaByIdInternal(id) ?: return null
        val revision = query("providers", arrayOf("configuration_revision"), "id=? AND " + ownedProviderPredicate("id"),
            arrayOf(entry.providerId.toString()), null, null, null)
            .use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null } ?: return null
        val row = currentWorkIdentity(id, requireEnabled = false)
        val root = row?.let { rootIdentity(it, requireEnabled = false) }
        if (entry.type in setOf(ContentType.MOVIE, ContentType.EPISODE) && root == null) return null
        return entry.playbackProgressSourceSnapshot(providerConfigurationRevision = revision).let { snapshot ->
            if (root == null) snapshot else snapshot.copy(
                rootMediaId = root.mediaId, canonicalTitle = root.work.title, year = root.work.year,
                externalIds = root.work.externalIds, seasonNumber = row?.season, episodeNumber = row?.episode,
            )
        }
    }

    internal fun playbackSourceOrigin(id: String): PlaybackSourceOrigin? =
        readableDatabase.playbackSourceOrigin(id)

    private fun SQLiteDatabase.playbackSourceOrigin(id: String): PlaybackSourceOrigin? {
        val source = progressSource(id)?.let { retainedLegacySource(it) } ?: return null
        val state = userStateById(id)?.takeIf { it.progressUpdatedAt > 0L } ?: return null
        if (source.eventId != state.progressEventId) return null
        val currentSource = currentWorkIdentity(source.mediaId)
        val providerId = source.providerId.takeIf { it > 0L }
            ?: currentSource?.providerId ?: source.mediaId.substringBefore(':').toLongOrNull() ?: return null
        val currentRoot = currentSource?.let { rootIdentity(it) }
            ?: currentWorkIdentity(source.rootMediaId)
        return PlaybackSourceOrigin(
            mediaId = source.mediaId,
            parentSeriesMediaId = source.rootMediaId.takeIf { source.work.type == ContentType.SERIES },
            providerId = providerId,
            eventId = source.eventId,
            playedAt = source.playedAt.takeIf { it > 0L } ?: state.progressUpdatedAt,
            available = source.available && currentSource?.available == true && currentRoot != null &&
                isOriginalProgressCompatible(source.mediaId, source),
            evidence = source.evidence,
        )
    }

    private fun SQLiteDatabase.remoteProgressSource(progress: WatchProgress): ProgressWorkSource? {
        val origin = progress.sourceOrigin?.takeIf {
            it.evidence == PlaybackOriginEvidence.REMOTE && it.mediaId.isNotBlank() &&
                it.providerId > 0L && it.eventId.isNotBlank() && it.eventId == progress.eventId &&
                it.playedAt == progress.playedAt
        } ?: return null
        val originOwned = rawQuery("SELECT 1 FROM providers WHERE id=? AND " + ownedProviderPredicate("id"),
            arrayOf(origin.providerId.toString())).use(Cursor::moveToFirst)
        if (!originOwned) return null
        val target = captureProgressSource(progress.mediaId) ?: progressSource(progress.mediaId)
        val source = captureProgressSource(origin.mediaId)
        if (source != null) {
            if (source.providerId != origin.providerId ||
                source.rootMediaId != (origin.parentSeriesMediaId ?: origin.mediaId)) return null
            val candidate = source.copy(eventId = origin.eventId, playedAt = origin.playedAt,
                available = origin.available, evidence = PlaybackOriginEvidence.REMOTE)
            val compatible = if (target == null) true else if (origin.mediaId == progress.mediaId)
                isOriginalProgressCompatible(progress.mediaId, candidate)
                else isShareableProgress(progress.mediaId, candidate)
            return candidate.takeIf { compatible }
        }
        // Authorized server evidence can arrive before its original offer or target is hydrated.
        // Unknown facts stay unknown until a compatible catalog snapshot provides them.
        val rootId = origin.parentSeriesMediaId ?: origin.mediaId
        val root = currentWorkIdentity(rootId)
        val targetRoot = currentWorkIdentity(target?.rootMediaId ?: progress.exactWorkRootId.orEmpty())
        val cohort = targetRoot?.let { exactWorkCohort(it, extraIdentity = root?.work) }
        if (targetRoot != null && !catalogExactWorkPairAllowed(
                targetRoot.mediaId, targetRoot.providerId, cohort?.contexts?.get(targetRoot.mediaId),
                rootId, origin.providerId, root?.catalogContext)) return null
        if (root != null && target != null && cohort?.index?.same(target.work, root.work) == false) return null
        val work = target?.work ?: targetRoot?.work ?: root?.work ?: ExactMediaWorkIdentity(
            if (origin.parentSeriesMediaId != null) ContentType.SERIES else ContentType.MOVIE, "", null)
        return ProgressWorkSource(
            mediaId = origin.mediaId, rootMediaId = rootId, providerId = origin.providerId, work = work,
            season = target?.season, episode = target?.episode,
            eventId = origin.eventId, playedAt = origin.playedAt, available = origin.available,
            evidence = PlaybackOriginEvidence.REMOTE,
        )
    }

    private fun SQLiteDatabase.hasContradictoryOptionalProgressOrigin(progress: WatchProgress): Boolean {
        val origin = progress.sourceOrigin?.takeIf {
            it.evidence == PlaybackOriginEvidence.REMOTE && it.providerId > 0L &&
                it.eventId.isNotBlank() && it.eventId == progress.eventId && it.playedAt == progress.playedAt
        } ?: return false
        val source = captureProgressSource(origin.mediaId) ?: return false
        if (source.providerId != origin.providerId ||
            source.rootMediaId != (origin.parentSeriesMediaId ?: origin.mediaId)) return false
        val target = captureProgressSource(progress.mediaId) ?: return false
        // An unrelated optional origin is not evidence about the canonical target checkpoint.
        // A compatible partial identity denied by its cohort is still a forbidden projection.
        return !compatibleExactMediaWorkSnapshot(source.work, target.work)
    }

    private fun SQLiteDatabase.retainedLegacySource(source: ProgressWorkSource): ProgressWorkSource {
        // v23 assigned zero provider provenance to existing origins. A freshly captured inferred
        // import records its provider and must not gain the preference reserved for old history.
        if (source.evidence != PlaybackOriginEvidence.INFERRED || source.providerId != 0L) return source
        val current = currentWorkIdentity(source.mediaId) ?: return source
        if (providerType(current.providerId) !in setOf(ProviderType.M3U, ProviderType.XTREAM) ||
            !isOriginalProgressCompatible(source.mediaId, source)) return source
        // A cloud projection is imported under a catalog profile. Its copied origin cannot be a
        // non-catalog offer. Retain this pre-v23 selection for its event without calling it playback
        // proof; a newer real event or player checkpoint can still choose another offer.
        return source.copy(providerId = current.providerId, evidence = PlaybackOriginEvidence.RETAINED)
    }

    private fun SQLiteDatabase.preferredProgressSource(
        retained: ProgressWorkSource?,
        remote: ProgressWorkSource?,
        eventId: String,
    ): ProgressWorkSource? {
        val sameEvent = retained?.takeIf { it.eventId == eventId && eventId.isNotBlank() }?.let { retainedLegacySource(it) }
        if (sameEvent != null && sameEvent.evidence in setOf(PlaybackOriginEvidence.LOCAL, PlaybackOriginEvidence.RETAINED)) {
            // A catalog sync target may be an alias of a locally played M3U/Xtream offer.
            return if (remote != null && remote.mediaId == sameEvent.mediaId)
                sameEvent.copy(available = remote.available) else sameEvent
        }
        return remote ?: sameEvent
    }

    private fun SQLiteDatabase.repairProgressSource(
        id: String,
        providerId: Long,
        state: UserState,
        source: ProgressWorkSource,
    ): Boolean {
        if (progressSource(id) == source) return false
        persistProgressSource(id, providerId, source)
        sharedProgressPeers(id).filter { it != id }.forEach { peer ->
            val peerState = userStateById(peer)
            if (peerState?.progressEventId == state.progressEventId &&
                peerState.progressUpdatedAt == state.progressUpdatedAt && isShareableProgress(peer, source)) {
                currentWorkIdentity(peer)?.providerId?.let { persistProgressSource(peer, it, source) }
            }
        }
        return true
    }

    /**
     * Reconciles the bounded server continuation snapshot without resurrecting stale local state.
     * Absence is authoritative only when the server returned fewer than its requested limit.
     * Locally pending rows always win until their idempotent event is acknowledged.
     */
    internal fun reconcileRemoteContinuationSnapshot(
        providerId: Long,
        presentRootIds: Set<String>,
        generatedAt: Long,
        snapshotComplete: Boolean,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
    ) {
        val db = writableDatabase
        db.transaction {
            db.requireActivePersonalizationNamespace(providerId, accountNamespace)
            val pendingMediaIds = db.query(
                "progress_outbox",
                arrayOf("media_id"),
                "account_namespace=? AND " + ownedProviderPredicate(),
                arrayOf(accountNamespace),
                null,
                null,
                null,
            ).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toSet()
            }
            val visibleRoots = presentRootIds.flatMap { id ->
                db.currentWorkIdentity(id)?.let { db.sharedRootIdentities(it).map(WorkIdentityRow::mediaId) } ?: listOf(id)
            }.toSet()
            db.rawQuery(
                """
                    SELECT media.id, media.series_id
                    FROM media
                    JOIN media_user_state ON media_user_state.media_id=media.id
                    WHERE media.provider_id=? AND ${exactWorkWatchEvidence()}
                """.trimIndent(),
                arrayOf(providerId.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getString(0)
                    if (pendingMediaIds.isNotEmpty() &&
                        db.sharedProgressPeers(mediaId).any { it in pendingMediaIds }) continue
                    val state = db.userStateById(mediaId) ?: continue
                    val rootId = cursor.getString(1).orEmpty().ifBlank { mediaId }
                    val shouldRemove = rootId !in visibleRoots
                    if (!shouldRemove) {
                        if (state.feedRemoved && state.feedReconciledAt > 0L) {
                            db.persistUserState(mediaId, state.copy(feedRemoved = false, feedReconciledAt = 0L))
                        }
                        continue
                    }
                    if (shouldRemove && !snapshotComplete) continue
                    // An explicit tombstone must not become an inferred cache omission. A newer
                    // actual progress event clears feedRemoved/feedReconciledAt when imported.
                    if (state.feedRemoved && state.feedReconciledAt == 0L) continue
                    if (state.feedRemoved && state.feedReconciledAt >= generatedAt) continue
                    db.persistUserState(
                        mediaId,
                        state.copy(
                            feedRemoved = true,
                            feedReconciledAt = maxOf(state.feedReconciledAt, generatedAt),
                        ),
                    )
                }
            }
        }
    }

    internal fun pendingProgressMutations(
        providerId: Long,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        limit: Int = 100,
        excludeEventIds: Set<String> = emptySet(),
        prioritizeUnattempted: Boolean = false,
    ): List<PendingProgressMutation> {
        check(providerForOwner(providerId, accountNamespace) != null) { "Progress provider owner changed" }
        return readableDatabase.query(
            "progress_outbox",
            null,
            "provider_id=? AND account_namespace=?" + accountSyncExcludedEventsClause(excludeEventIds),
            arrayOf(providerId.toString(), accountNamespace) + excludeEventIds,
            null,
            null,
            if (prioritizeUnattempted) "attempt_count ASC, id ASC" else "id ASC",
            limit.coerceIn(1, 500).toString(),
        ).use { cursor ->
            generateSequence { if (cursor.moveToNext()) cursor.progressMutation() else null }.toList()
        }
    }

    /**
     * Adds safe local checkpoints to the first account's durable outbox.
     *
     * [UserState.feedRemoved] is also used as an inferred cache-membership marker when a row is
     * absent from a complete (but bounded) continuation response. It is therefore not proof of an
     * explicit user deletion and must never be promoted into an account DELETE here. Explicit
     * removals made after the account boundary is active still enqueue directly in [writeProgress].
     * Reusing the checkpoint's original event id also makes an unchanged server-copy adoption an
     * idempotent replay instead of a same-timestamp event-id race.
     */
    internal fun queueCurrentProgressForAccount(
        providerId: Long,
        accountNamespace: String,
        createdAt: Long = System.currentTimeMillis(),
        managedServerProviderId: Long? = null,
    ): Int {
        require(providerId > 0L)
        require(accountNamespace.isAccountPersonalizationNamespace())
        require(createdAt >= 0L)
        requireActivePersonalizationNamespace(providerId, accountNamespace)
        val db = writableDatabase
        return db.transaction {
            var queued = 0
            db.rawQuery(
                """
                    SELECT media_user_state.media_id,media.remote_id,media.type,media.metadata_json,
                           media_user_state.progress_position_ms,media_user_state.duration_ms,
                           media_user_state.completed,media_user_state.progress_updated_at,
                           media_user_state.progress_event_id,media_user_state.feed_removed
                    FROM media_user_state
                    LEFT JOIN media ON media.id=media_user_state.media_id
                    WHERE media_user_state.provider_id=? AND media_user_state.progress_updated_at>0
                    ORDER BY media_user_state.media_id
                """.trimIndent(),
                arrayOf(providerId.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getString(0)
                    val remoteId = cursor.getString(1)
                    val typeName = cursor.getString(2) ?: mediaId.split(':', limit = 3).getOrNull(1)?.uppercase(Locale.ROOT)
                    val type = runCatching { ContentType.valueOf(typeName.orEmpty()) }.getOrNull()
                        ?: continue
                    val metadata = jsonMap(cursor.getString(3).orEmpty())
                    val declaredServerId = metadata[SERVER_MEDIA_ID_METADATA].orEmpty()
                    val serverId = if (cursor.isNull(2)) {
                        uncachedAccountServerMediaId(
                            mediaId, providerId, managedServerProviderId,
                            setOf(ContentType.MOVIE, ContentType.EPISODE),
                        ).orEmpty()
                    } else if (
                        type == ContentType.EPISODE &&
                        ":episode:" !in declaredServerId.lowercase(Locale.US)
                    ) {
                        metadata[SERVER_PROVIDER_ID_METADATA]
                            ?.takeIf(String::isNotBlank)
                            ?.let { "$it:episode:$remoteId" }
                            .orEmpty()
                    } else {
                        declaredServerId
                    }
                    if (cursor.getInt(9) != 0) continue
                    if (type != ContentType.MOVIE && type != ContentType.EPISODE) continue
                    if (!serverId.isValidProgressServerId(type)) continue
                    val playedAt = cursor.getLong(7)
                    val eventId = cursor.getString(8).orEmpty()
                    if (eventId.isBlank()) continue
                    val existingPlayedAt = db.rawQuery(
                        "SELECT MAX(played_at) FROM progress_outbox " +
                            "WHERE provider_id=? AND account_namespace=? AND media_id=?",
                        arrayOf(providerId.toString(), accountNamespace, mediaId),
                    ).use { existing ->
                        if (existing.moveToFirst() && !existing.isNull(0)) existing.getLong(0) else null
                    }
                    if (existingPlayedAt != null && existingPlayedAt >= playedAt) continue
                    db.delete(
                        "progress_outbox",
                        "provider_id=? AND account_namespace=? AND media_id=?",
                        arrayOf(providerId.toString(), accountNamespace, mediaId),
                    )
                    db.insertOrThrow(
                        "progress_outbox",
                        null,
                        ContentValues().apply {
                            put("provider_id", providerId)
                            put("account_namespace", accountNamespace)
                            put("media_id", mediaId)
                            put("server_media_id", serverId)
                            put("operation", ProgressOutboxOperation.PUT.name)
                            put("position_ms", cursor.getLong(4))
                            put("duration_ms", cursor.getLong(5))
                            put("completed", cursor.getInt(6))
                            put("played_at", playedAt)
                            put("event_id", eventId)
                            put("created_at", createdAt)
                        },
                    )
                    queued += 1
                }
            }
            queued
        }
    }

    internal fun providersWithPendingProgress(): List<ProgressSyncKey> = readableDatabase.rawQuery(
        "SELECT DISTINCT provider_id,account_namespace FROM progress_outbox " +
            "ORDER BY provider_id,account_namespace",
        null,
    ).use { cursor ->
        generateSequence {
            if (cursor.moveToNext()) ProgressSyncKey(cursor.getLong(0), cursor.getString(1)) else null
        }.toList()
    }

    /** Rebuilds scheduler claims after process death and drops obsolete non-server work. */
    internal fun recoverProgressSyncSchedules(): List<ProgressSyncKey> {
        val db = writableDatabase
        return db.transaction {
            db.delete("progress_sync_schedule", null, null)
            db.execSQL(
                "DELETE FROM progress_outbox WHERE provider_id IN " +
                    "(SELECT id FROM providers WHERE type!=?)",
                arrayOf(ProviderType.CATALOG_SERVER.name),
            )
            db.rawQuery(
                "SELECT DISTINCT progress_outbox.provider_id,progress_outbox.account_namespace " +
                    "FROM progress_outbox " +
                    "JOIN providers ON providers.id=progress_outbox.provider_id " +
                    "WHERE providers.type=? " +
                    "ORDER BY progress_outbox.provider_id,progress_outbox.account_namespace",
                arrayOf(ProviderType.CATALOG_SERVER.name),
            ).use { cursor ->
                generateSequence {
                    if (cursor.moveToNext()) {
                        ProgressSyncKey(cursor.getLong(0), cursor.getString(1))
                    } else {
                        null
                    }
                }.toList()
            }
        }
    }

    internal fun discardProgressSyncForLocalProvider(providerId: Long) {
        requireOwnedProvider(providerId)
        val db = writableDatabase
        db.transaction {
            db.delete("progress_outbox", "provider_id=?", arrayOf(providerId.toString()))
            db.delete("progress_sync_schedule", "provider_id=?", arrayOf(providerId.toString()))
        }
    }

    /** Claims the single durable WorkManager slot for a provider. */
    internal fun claimProgressSyncSchedule(
        providerId: Long,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        replace: Boolean = false,
    ): Boolean {
        check(providerForOwner(providerId, accountNamespace) != null) { "Progress provider owner changed" }
        val db = writableDatabase
        return db.transaction {
            if (replace) {
                db.delete(
                    "progress_sync_schedule",
                    "provider_id=? AND account_namespace=?",
                    arrayOf(providerId.toString(), accountNamespace),
                )
            }
            db.insertWithOnConflict(
                "progress_sync_schedule",
                null,
                ContentValues().apply {
                    put("provider_id", providerId)
                    put("account_namespace", accountNamespace)
                    put("scheduled_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            ) != -1L
        }
    }

    /**
     * Atomically releases a completed drain and claims exactly one trailing run if a write raced
     * with its empty-outbox observation.
     */
    internal fun completeProgressSyncSchedule(
        providerId: Long,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
    ): Boolean {
        check(providerForOwner(providerId, accountNamespace) != null) { "Progress provider owner changed" }
        val db = writableDatabase
        return db.transaction {
            db.delete(
                "progress_sync_schedule",
                "provider_id=? AND account_namespace=?",
                arrayOf(providerId.toString(), accountNamespace),
            )
            val hasPending = db.rawQuery(
                "SELECT 1 FROM progress_outbox WHERE provider_id=? AND account_namespace=? LIMIT 1",
                arrayOf(providerId.toString(), accountNamespace),
            ).use(Cursor::moveToFirst)
            hasPending && db.insertWithOnConflict(
                "progress_sync_schedule",
                null,
                ContentValues().apply {
                    put("provider_id", providerId)
                    put("account_namespace", accountNamespace)
                    put("scheduled_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            ) != -1L
        }
    }

    internal fun acknowledgeProgressMutation(mutation: PendingProgressMutation): Boolean {
        check(providerForOwner(mutation.providerId, mutation.accountNamespace) != null) { "Progress provider owner changed" }
        return writableDatabase.delete(
            "progress_outbox",
            "id=? AND provider_id=? AND account_namespace=? AND event_id=?",
            arrayOf(mutation.id.toString(), mutation.providerId.toString(), mutation.accountNamespace, mutation.progress.eventId),
        ) == 1
    }

    internal fun quarantineProgressMutation(
        mutation: PendingProgressMutation,
        httpStatus: Int,
        failedAt: Long = System.currentTimeMillis(),
    ): Boolean {
        check(providerForOwner(mutation.providerId, mutation.accountNamespace) != null) { "Progress provider owner changed" }
        val db = writableDatabase
        return db.transaction {
            val inserted = db.insertWithOnConflict(
                "progress_sync_failures",
                null,
                ContentValues().apply {
                    put("provider_id", mutation.providerId)
                    put("account_namespace", mutation.accountNamespace)
                    put("media_id", mutation.mediaId)
                    put("server_media_id", mutation.serverMediaId)
                    put("operation", mutation.operation.name)
                    put("event_id", mutation.progress.eventId)
                    put("http_status", httpStatus)
                    put("failed_at", failedAt)
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            ) != -1L
            val removed = db.delete(
                "progress_outbox",
                "id=? AND provider_id=? AND account_namespace=? AND event_id=?",
                arrayOf(mutation.id.toString(), mutation.providerId.toString(), mutation.accountNamespace, mutation.progress.eventId),
            ) == 1
            // Retain only recent credential-free diagnostics per account/provider boundary.
            db.execSQL(
                """
                    DELETE FROM progress_sync_failures
                    WHERE provider_id=? AND account_namespace=? AND id NOT IN (
                        SELECT id FROM progress_sync_failures
                        WHERE provider_id=? AND account_namespace=?
                        ORDER BY failed_at DESC, id DESC LIMIT 100
                    )
                """.trimIndent(),
                arrayOf<Any>(
                    mutation.providerId,
                    mutation.accountNamespace,
                    mutation.providerId,
                    mutation.accountNamespace,
                ),
            )
            inserted || removed
        }
    }

    internal fun recordProgressMutationAttempt(mutation: PendingProgressMutation, at: Long = System.currentTimeMillis()) {
        check(providerForOwner(mutation.providerId, mutation.accountNamespace) != null) { "Progress provider owner changed" }
        writableDatabase.execSQL(
            "UPDATE progress_outbox SET attempt_count=attempt_count+1, last_attempt_at=? WHERE id=? AND provider_id=? AND account_namespace=? AND event_id=?",
            arrayOf<Any>(at, mutation.id, mutation.providerId, mutation.accountNamespace, mutation.progress.eventId),
        )
    }

    private fun SQLiteDatabase.canonicalTargetRoot(rootId: String): CanonicalTargetRoot? {
        fun load(): CanonicalTargetRoot? {
            val row = currentWorkIdentity(rootId)?.takeIf { it.contentType == ContentType.SERIES } ?: return null
            val profile = provider(row.providerId)?.takeIf {
                it.enabled && it.type == ProviderType.CATALOG_SERVER
            } ?: return null
            val metadata = JSONObject(row.rootMetadata)
            val serverId = metadata.optString("openiptv:server_id")
            val serverProvider = serverId.substringBefore(':').toLongOrNull()?.takeIf { it > 0L } ?: return null
            if (serverId != stableMediaId(serverProvider, ContentType.SERIES,
                    rootId.substringAfter(":series:", "")) ||
                metadata.optString("openiptv:server_provider_id").takeIf(String::isNotBlank)?.toLongOrNull()
                    ?.let { it != serverProvider } == true) return null
            return CanonicalTargetRoot(row, profile, serverId, serverProvider)
        }
        val cache = currentExactWorkReadCache() ?: return load()
        return cache.read(cache.canonicalRoots, rootId, ::load)
    }

    /** Bind only unavailable child identity facts. The endpoint must still prove availability. */
    private fun SQLiteDatabase.bindCanonicalEpisodeTarget(
        progress: WatchProgress,
        target: CanonicalEpisodeTarget,
        namespace: String,
    ): Boolean? {
        val expected = target.snapshot
        val root = canonicalTargetRoot(expected.rootMediaId) ?: return null
        if (target.accountNamespace != namespace || root.profile.ownerNamespace != providerOwnerNamespaceOf(namespace) ||
            expected.mediaId != progress.mediaId || expected.providerId != root.row.providerId ||
            expected.mediaType != ContentType.EPISODE ||
            expected.providerConfigurationRevision != root.profile.configurationRevision ||
            target.serverSeriesId != root.serverId || target.serverProviderId != root.serverProviderId ||
            target.serverMediaId != stableMediaId(root.serverProviderId, ContentType.EPISODE,
                progress.mediaId.substringAfter(":episode:", "")) ||
            !progress.mediaId.startsWith(root.row.providerId.toString() + ":episode:") ||
            progress.mediaId.substringAfter(":episode:", "").isBlank() ||
            '/' in target.serverMediaId || '\\' in target.serverMediaId ||
            expected.seasonNumber == null || expected.seasonNumber < 0 ||
            expected.episodeNumber == null || expected.episodeNumber <= 0 ||
            target.exactWorkRevision <= 0L ||
            root.row.catalogContext?.revision?.let { it < target.exactWorkRevision } != false ||
            !compatibleExactMediaWorkSnapshot(expected.workIdentity(), root.row.work)) return null
        val retained = currentWorkIdentity(progress.mediaId)
        if (retained != null && !compatiblePlaybackProgressSnapshots(expected,
                PlaybackProgressSourceSnapshot(retained.mediaId, retained.providerId, retained.rootMediaId,
                    retained.contentType, retained.work.title, retained.work.year, retained.work.externalIds,
                    retained.season, retained.episode, root.profile.configurationRevision))) return null
        if (retained != null && retained.season == expected.seasonNumber &&
            retained.episode == expected.episodeNumber) return false
        // A reset/tombstone has no missing playable target to recover. It still imports normally.
        if (progress.removed || (!progress.completed && progress.positionMs <= 0L)) return false
        val existing = userStateById(progress.mediaId)
        if (existing != null && existing.progressEventId != progress.eventId &&
            !remoteProgressWins(progress, existing)) return false
        insertWithOnConflict("media_work_identity", null, ContentValues().apply {
            put("media_id", progress.mediaId)
            put("provider_id", root.row.providerId)
            put("configuration_revision", root.profile.configurationRevision)
            put("content_type", ContentType.EPISODE.name)
            put("root_media_id", root.row.mediaId)
            put("canonical_title", root.row.work.title)
            put("work_year", root.row.work.year)
            listOf("imdb", "tmdb", "tvdb").forEach { put(it + "_id", root.row.work.externalIds[it].orEmpty()) }
            put("season_number", expected.seasonNumber)
            put("episode_number", expected.episodeNumber)
            put("episode_available", if (retained?.available == true) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        workIdentityChanged()
        currentExactWorkReadCache()?.clear()
        return true
    }

    internal fun importRemoteProgressPage(
        progress: List<WatchProgress>,
        accountNamespace: String,
        providerId: Long,
        expectedConfigurationRevision: Long,
    ): Boolean {
        if (progress.isEmpty()) return false
        require(progress.size <= WRITE_BATCH_SIZE) { "Progress page is too large" }
        require(progress.all { it.exactWorkRoot == null }) { "Publish work evidence before importing a progress page" }
        val db = writableDatabase
        return db.transaction {
            db.requireActivePersonalizationNamespace(providerId, accountNamespace)
            db.requireProviderConfigurationRevision(providerId, expectedConfigurationRevision)
            db.withExactWorkReadCache {
                var changed = false
                progress.forEach {
                    changed = importRemoteProgress(it, accountNamespace = accountNamespace,
                        providerIdIfMediaIsMissing = providerId) || changed
                }
                changed
            }
        }
    }

    internal fun importRemoteProgress(
        progress: WatchProgress,
        forceMatchingEvent: Boolean = false,
        accountNamespace: String = LEGACY_PERSONALIZATION_NAMESPACE,
        providerIdIfMediaIsMissing: Long? = null,
    ): Boolean {
        val db = writableDatabase
        return db.transaction {
            val owner = db.mediaByIdInternal(progress.mediaId)?.providerId
                ?: db.userStateById(progress.mediaId)?.providerId
                ?: providerIdIfMediaIsMissing
                ?: progress.episodeTarget?.snapshot?.providerId
                ?: return@transaction false
            db.requireActivePersonalizationNamespace(owner, accountNamespace)
            val rootImport = progress.exactWorkRoot?.let {
                mergeRemoteExactWorkRoots(listOf(it), accountNamespace)
            } ?: ExactWorkRootImportResult(false, emptySet())
            if (progress.exactWorkRoot?.id in rootImport.rejectedRootIds) return@transaction false
            db.withExactWorkReadCache {
                val targetChanged = progress.episodeTarget?.let {
                    db.bindCanonicalEpisodeTarget(progress, it, accountNamespace) ?: return@transaction rootImport.changed
                } ?: false
                val evidenceChanged = rootImport.changed || targetChanged
                val retainedSource = db.progressSource(progress.mediaId)
                val remoteSource = db.remoteProgressSource(progress)
                if (progress.sourceOrigin != null && remoteSource == null &&
                    !(retainedSource != null && retainedSource.eventId == progress.eventId && retainedSource.evidence in
                        setOf(PlaybackOriginEvidence.LOCAL, PlaybackOriginEvidence.RETAINED)) &&
                    !db.hasContradictoryOptionalProgressOrigin(progress)) {
                    return@transaction evidenceChanged
                }
                if (retainedSource?.eventId == progress.eventId && progress.eventId.isNotBlank()) {
                    val compatible = if (retainedSource.mediaId == progress.mediaId)
                        db.isOriginalProgressCompatible(progress.mediaId, retainedSource)
                    else db.isShareableProgress(progress.mediaId, retainedSource)
                    if (!compatible) return@transaction evidenceChanged
                }
                val beforeReconciliation = db.userStateById(progress.mediaId)
                val preferredSource = db.preferredProgressSource(retainedSource, remoteSource, progress.eventId)
                    ?.copy(playedAt = progress.playedAt)
                val repaired = if (beforeReconciliation != null &&
                    beforeReconciliation.progressEventId == progress.eventId &&
                    beforeReconciliation.progressUpdatedAt == progress.playedAt && preferredSource != null) {
                    db.repairProgressSource(progress.mediaId, owner, beforeReconciliation, preferredSource)
                } else false
                if (retainedSource != null && beforeReconciliation != null) {
                    val matchingAck = forceMatchingEvent && progress.eventId.isNotBlank() &&
                        progress.eventId == beforeReconciliation.progressEventId
                    // Account pages replay many projected copies of one event. Metadata/hydration
                    // already reconcile their cohorts; an unchanged event needs no peer walk.
                    if ((!matchingAck && !remoteProgressWins(progress, beforeReconciliation)) ||
                        (matchingAck && beforeReconciliation.progress(progress.mediaId) == progress.copy(sourceOrigin = null, exactWorkRoot = null, exactWorkRootId = null, episodeTarget = null))) return@transaction (repaired || evidenceChanged)
                }
                db.reconcileSharedProgress(listOf(progress.mediaId))
                val existing = db.userStateFromMedia(progress.mediaId) ?: db.userStateById(progress.mediaId)
                    ?: (providerIdIfMediaIsMissing ?: progress.episodeTarget?.snapshot?.providerId)?.let { providerId ->
                        require(providerId > 0L)
                        UserState(
                            providerId = providerId,
                            favorite = false,
                            resume = 0L,
                            lastPlayed = null,
                        )
                    }
                    ?: return@transaction false
                db.requireActivePersonalizationNamespace(existing.providerId, accountNamespace)
                val matchingAck = forceMatchingEvent &&
                    progress.eventId.isNotBlank() &&
                    progress.eventId == existing.progressEventId
                if (!matchingAck && !remoteProgressWins(progress, existing)) return@transaction (repaired || evidenceChanged)
                if (matchingAck && existing.progress(progress.mediaId) == progress.copy(sourceOrigin = null, exactWorkRoot = null, exactWorkRootId = null, episodeTarget = null)) return@transaction (repaired || evidenceChanged)
                val resume = if (progress.completed || progress.removed) 0L else progress.positionMs.coerceAtLeast(0L)
                val previousSource = db.progressSource(progress.mediaId)
                    ?.takeIf { it.eventId == progress.eventId }
                db.update(
                    "media",
                    ContentValues().apply {
                        put("resume_position_ms", resume)
                        put("last_played_at", progress.playedAt)
                    },
                    "id=?",
                    arrayOf(progress.mediaId),
                )
                val updated = existing.copy(
                        resume = resume,
                        lastPlayed = progress.playedAt,
                        progressPosition = progress.positionMs.coerceAtLeast(0L),
                        duration = progress.durationMs.coerceAtLeast(0L),
                        completed = progress.completed,
                        progressUpdatedAt = progress.playedAt,
                        progressEventId = progress.eventId,
                        feedRemoved = progress.removed,
                        feedReconciledAt = 0L,
                    )
                db.persistUserState(progress.mediaId, updated)
                val source = (db.preferredProgressSource(previousSource, remoteSource, progress.eventId)
                    ?: db.captureProgressSource(progress.mediaId))
                    ?.copy(eventId = progress.eventId, playedAt = progress.playedAt)
                if (source != null) {
                    db.persistProgressSource(progress.mediaId, existing.providerId, source)
                    db.sharedProgressPeers(progress.mediaId).filter { it != progress.mediaId }.forEach { peer ->
                        val peerProvider = db.currentWorkIdentity(peer)?.providerId
                        if (peerProvider != null && db.isShareableProgress(peer, source)) {
                            db.projectProgress(peer, peerProvider, updated, source, forceMatchingEvent = matchingAck)
                        }
                    }
                }
                true
            }
        }
    }

    private fun remoteProgressWins(remote: WatchProgress, local: UserState): Boolean = when {
        remote.playedAt > local.progressUpdatedAt -> true
        remote.playedAt < local.progressUpdatedAt -> false
        else -> remote.eventId.isNotBlank() && remote.eventId > local.progressEventId
    }

    private fun MediaEntry.serverProgressMediaId(): String {
        val declared = metadata[SERVER_MEDIA_ID_METADATA].orEmpty()
        if (type != ContentType.EPISODE || ":episode:" in declared) return declared
        val serverProviderId = metadata[SERVER_PROVIDER_ID_METADATA].orEmpty()
        return serverProviderId.takeIf(String::isNotBlank)?.let { "$it:episode:$remoteId" }.orEmpty()
    }

    fun programsForChannels(providerId: Long, channelIds: List<String>, fromAt: Long, toAt: Long): Map<String, List<Program>> {
        if (channelIds.isEmpty()) return emptyMap()
        val output = linkedMapOf<String, MutableList<Program>>()
        channelIds.distinct().chunked(MAX_SQL_BIND_CHANNELS).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = mutableListOf(providerId.toString()).apply { addAll(chunk); add(fromAt.toString()); add(toAt.toString()) }
            val sql = "SELECT * FROM programs WHERE ${ownedProviderPredicate()} AND provider_id=? AND channel_id IN ($placeholders) AND end_at>? AND start_at<? ORDER BY start_at"
            readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    val program = cursor.program()
                    output.getOrPut(program.channelId) { mutableListOf() }.add(program)
                }
            }
        }
        return output
    }

    fun programsForChannel(providerId: Long, channelId: String, fromAt: Long, toAt: Long): List<Program> =
        programsForChannels(providerId, listOf(channelId), fromAt, toAt)[channelId].orEmpty()

    /** One guide row per last-viewed channel, without loading its entire historical schedule. */
    internal fun programsAtViewingTimes(providerId: Long, viewedAtByChannel: Map<String, Long>): Map<String, Program> {
        val output = linkedMapOf<String, Program>()
        viewedAtByChannel.entries.toList().chunked(MAX_CURRENT_NEXT_CHANNELS).forEach { chunk ->
            val sql = chunk.joinToString(" UNION ALL ") {
                """
                    SELECT * FROM (
                        SELECT * FROM programs
                        WHERE ${ownedProviderPredicate()} AND provider_id=? AND channel_id=?
                            AND start_at<=? AND end_at>?
                        ORDER BY start_at DESC, end_at ASC
                        LIMIT 1
                    )
                """.trimIndent()
            }
            val args = chunk.flatMap { (channel, at) ->
                listOf(providerId.toString(), channel, at.toString(), at.toString())
            }
            readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    val programme = cursor.program()
                    output[programme.channelId] = programme
                }
            }
        }
        return output
    }

    fun currentAndNextPrograms(providerId: Long, channelIds: List<String>, now: Long = System.currentTimeMillis()): Map<String, List<Program>> {
        if (channelIds.isEmpty()) return emptyMap()
        val output = linkedMapOf<String, MutableList<Program>>()
        channelIds.distinct().chunked(MAX_CURRENT_NEXT_CHANNELS).forEach { chunk ->
            val sql = chunk.joinToString(" UNION ALL ") {
                """
                    SELECT * FROM (
                        SELECT * FROM programs
                        WHERE ${ownedProviderPredicate()} AND provider_id=? AND channel_id=? AND end_at>?
                        ORDER BY start_at ASC, end_at ASC
                        LIMIT 2
                    )
                """.trimIndent()
            }
            val args = chunk.flatMap { channelId -> listOf(providerId.toString(), channelId, now.toString()) }
            readableDatabase.rawQuery(sql, args.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    val program = cursor.program()
                    output.getOrPut(program.channelId) { mutableListOf() }.add(program)
                }
            }
        }
        return output
    }

    // Recordings are a household DVR: they belong to the account owner, not to one viewer.
    fun saveRecording(recording: Recording, accountNamespace: String = activeProviderOwnerNamespace()): Long {
        check(accountNamespace == activeProviderOwnerNamespace()) { "Recording account changed" }
        val values = recording.values().apply { put("account_namespace", accountNamespace) }
        return if (recording.id == 0L) writableDatabase.insertOrThrow("recordings", null, values)
        else {
            val changed = writableDatabase.update("recordings", values, "id=? AND account_namespace=?", arrayOf(recording.id.toString(), accountNamespace))
            check(changed == 1) { "Recording no longer exists" }
            recording.id
        }
    }

    fun recording(id: Long, accountNamespace: String = activeProviderOwnerNamespace()): Recording? =
        readableDatabase.query("recordings", null, "id=? AND account_namespace=?", arrayOf(id.toString(), accountNamespace), null, null, null)
        .use { cursor -> if (cursor.moveToFirst()) cursor.recording() else null }

    fun recordings(accountNamespace: String = activeProviderOwnerNamespace()): List<Recording> =
        readableDatabase.query("recordings", null, "account_namespace=?", arrayOf(accountNamespace), null, null, "start_at DESC")
        .use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.recording() else null }.toList() }

    fun updateRecording(id: Long, status: RecordingStatus, destination: String = "", bytes: Long = 0, error: String = "", accountNamespace: String = activeProviderOwnerNamespace()) {
        val changed = writableDatabase.update("recordings", ContentValues().apply {
            put("status", status.name)
            if (destination.isNotBlank()) put("destination_uri", destination)
            put("pending_destination_uri", "")
            if (status == RecordingStatus.COMPLETED || status == RecordingStatus.PARTIAL) {
                put("finalization_status", status.name)
            }
            put("bytes_written", bytes)
            put("error", error)
        }, "id=? AND account_namespace=?", arrayOf(id.toString(), accountNamespace))
        check(changed == 1) { "Recording no longer exists" }
    }

    fun transitionRecording(
        id: Long,
        expected: Set<RecordingStatus>,
        status: RecordingStatus,
        destination: String = "",
        pendingDestination: String = "",
        finalizationStatus: RecordingStatus? = null,
        bytes: Long = 0,
        error: String = "",
        preservePendingDestination: Boolean = false,
        attemptPlaybackIntent: RecordingPlaybackIntent? = null,
        attemptStartAt: Long? = null,
        attemptEndAt: Long? = null,
        accountNamespace: String = activeProviderOwnerNamespace(),
    ): Boolean {
        if (expected.isEmpty()) return false
        require(
            finalizationStatus == null ||
                finalizationStatus == RecordingStatus.COMPLETED ||
                finalizationStatus == RecordingStatus.PARTIAL,
        ) { "Recording finalization target must be a playable terminal status" }
        val attemptUpdateIsAbsent = attemptPlaybackIntent == null && attemptStartAt == null && attemptEndAt == null
        val attemptUpdateIsComplete = attemptPlaybackIntent != null && attemptStartAt != null && attemptEndAt != null
        require(attemptUpdateIsAbsent || attemptUpdateIsComplete) {
            "Recording attempt intent and window must be updated together"
        }
        val placeholders = expected.joinToString(",") { "?" }
        val arguments = buildList {
            add(id.toString())
            add(accountNamespace)
            expected.forEach { add(it.name) }
        }.toTypedArray()
        return writableDatabase.update(
            "recordings",
            ContentValues().apply {
                put("status", status.name)
                put("destination_uri", destination)
                if (!preservePendingDestination) put("pending_destination_uri", pendingDestination)
                finalizationStatus?.let { put("finalization_status", it.name) }
                put("bytes_written", bytes.coerceAtLeast(0L))
                put("error", error)
                attemptPlaybackIntent?.let { put("playback_intent", it.name) }
                attemptStartAt?.let { put("start_at", it) }
                attemptEndAt?.let { put("end_at", it) }
            },
            "id=? AND account_namespace=? AND status IN ($placeholders)",
            arguments,
        ) == 1
    }

    fun attachRecordingOutput(id: Long, pendingDestination: String, accountNamespace: String = activeProviderOwnerNamespace()): Boolean {
        if (pendingDestination.isBlank()) return false
        return writableDatabase.update(
            "recordings",
            ContentValues().apply { put("pending_destination_uri", pendingDestination) },
            "id=? AND account_namespace=? AND status=? AND pending_destination_uri=''",
            arrayOf(id.toString(), accountNamespace, RecordingStatus.RECORDING.name),
        ) == 1
    }

    /** Clears only the checkpoint owned by the caller, never a replacement attempt's output. */
    fun clearRecordingOutputCheckpoint(id: Long, pendingDestination: String, accountNamespace: String = activeProviderOwnerNamespace()): Boolean {
        if (pendingDestination.isBlank()) return true
        val changed = writableDatabase.update(
            "recordings",
            ContentValues().apply { put("pending_destination_uri", "") },
            "id=? AND account_namespace=? AND pending_destination_uri=?",
            arrayOf(id.toString(), accountNamespace, pendingDestination),
        )
        if (changed == 1) return true
        return recording(id, accountNamespace)?.pendingDestinationUri != pendingDestination
    }

    fun stats(): Map<String, Long> = buildMap {
        ContentType.entries.forEach { type ->
            readableDatabase.rawQuery("SELECT COUNT(*) FROM media WHERE type=? AND ${ownedProviderPredicate()}", arrayOf(type.name)).use { cursor ->
                put(type.name.lowercase(), if (cursor.moveToFirst()) cursor.getLong(0) else 0)
            }
        }
        readableDatabase.rawQuery("SELECT COUNT(*) FROM programs WHERE ${ownedProviderPredicate()}", null).use { cursor -> put("programs", if (cursor.moveToFirst()) cursor.getLong(0) else 0) }
    }

    private data class UserState(
        val providerId: Long,
        val favorite: Boolean,
        val resume: Long,
        val lastPlayed: Long?,
        val progressPosition: Long = resume,
        val duration: Long = 0L,
        val completed: Boolean = false,
        val progressUpdatedAt: Long = lastPlayed ?: 0L,
        val progressEventId: String = "",
        val feedRemoved: Boolean = false,
        val feedReconciledAt: Long = 0L,
    ) {
        fun isMeaningful(): Boolean = favorite ||
            resume > 0L ||
            lastPlayed != null ||
            progressUpdatedAt > 0L ||
            completed ||
            feedRemoved

        fun progress(mediaId: String): WatchProgress? = progressUpdatedAt.takeIf { it > 0L }?.let {
            WatchProgress(
                mediaId = mediaId,
                positionMs = progressPosition.coerceAtLeast(0L),
                durationMs = duration.coerceAtLeast(0L),
                completed = completed,
                playedAt = it,
                eventId = progressEventId,
                removed = feedRemoved,
            )
        }
    }

    private data class ScopedPersonalizationUserState(
        val mediaId: String,
        val providerId: Long,
        val favorite: Boolean,
        val resume: Long,
        val lastPlayed: Long?,
        val progressPosition: Long,
        val duration: Long,
        val completed: Boolean,
        val progressUpdatedAt: Long,
        val progressEventId: String,
        val feedRemoved: Boolean,
        val feedReconciledAt: Long,
    ) {
        fun mergeInto(
            target: ScopedPersonalizationUserState?,
            observedAt: Long,
        ): ScopedPersonalizationUserState {
            require(observedAt > 0L)
            if (target == null) return normalizedForMigration(observedAt)
            val newest = listOfNotNull(
                takeIf { it.hasValidProgress(observedAt) },
                target.takeIf { it.hasValidProgress(observedAt) },
            ).maxByOrNull { it.progressUpdatedAt }
            val preserveWatched = completed || target.completed
            return target.copy(
                favorite = favorite || target.favorite,
                resume = if (preserveWatched) 0L else newest?.resume ?: 0L,
                lastPlayed = listOfNotNull(
                    lastPlayed.takeIf { it.isValidMigrationTimestamp(observedAt) },
                    target.lastPlayed.takeIf { it.isValidMigrationTimestamp(observedAt) },
                ).maxOrNull(),
                progressPosition = newest?.progressPosition ?: 0L,
                duration = newest?.duration ?: 0L,
                completed = preserveWatched,
                progressUpdatedAt = newest?.progressUpdatedAt ?: 0L,
                progressEventId = newest?.progressEventId.orEmpty(),
                feedRemoved = feedRemoved || target.feedRemoved,
                feedReconciledAt = maxOf(feedReconciledAt, target.feedReconciledAt),
            )
        }

        private fun normalizedForMigration(observedAt: Long): ScopedPersonalizationUserState {
            val validProgress = hasValidProgress(observedAt)
            return copy(
                resume = if (completed || !validProgress) 0L else resume,
                lastPlayed = lastPlayed.takeIf { it.isValidMigrationTimestamp(observedAt) },
                progressPosition = if (validProgress) progressPosition else 0L,
                duration = if (validProgress) duration else 0L,
                progressUpdatedAt = if (validProgress) progressUpdatedAt else 0L,
                progressEventId = if (validProgress) progressEventId else "",
            )
        }

        private fun hasValidProgress(observedAt: Long): Boolean =
            progressUpdatedAt in 1..(observedAt + MAX_FUTURE_CLOCK_SKEW_MS) &&
                progressPosition >= 0L &&
                resume >= 0L &&
                duration >= 0L &&
                (duration == 0L || (progressPosition <= duration && resume <= duration))

        private fun Long?.isValidMigrationTimestamp(observedAt: Long): Boolean =
            this != null && this in 1..(observedAt + MAX_FUTURE_CLOCK_SKEW_MS)

        fun toUserState(): UserState = UserState(
            providerId = providerId,
            favorite = favorite,
            resume = resume,
            lastPlayed = lastPlayed,
            progressPosition = progressPosition,
            duration = duration,
            completed = completed,
            progressUpdatedAt = progressUpdatedAt,
            progressEventId = progressEventId,
            feedRemoved = feedRemoved,
            feedReconciledAt = feedReconciledAt,
        )

        fun values(namespace: String): ContentValues = ContentValues().apply {
            put("account_namespace", namespace)
            put("media_id", mediaId)
            put("provider_id", providerId)
            put("favorite", if (favorite) 1 else 0)
            put("resume_position_ms", resume)
            if (lastPlayed == null) putNull("last_played_at") else put("last_played_at", lastPlayed)
            put("progress_position_ms", progressPosition)
            put("duration_ms", duration)
            put("completed", if (completed) 1 else 0)
            put("progress_updated_at", progressUpdatedAt)
            put("progress_event_id", progressEventId)
            put("feed_removed", if (feedRemoved) 1 else 0)
            put("feed_reconciled_at", feedReconciledAt)
        }
    }

    private fun Cursor.scopedPersonalizationUserState() = ScopedPersonalizationUserState(
        mediaId = string("media_id"),
        providerId = long("provider_id"),
        favorite = int("favorite") != 0,
        resume = long("resume_position_ms"),
        lastPlayed = nullLong("last_played_at"),
        progressPosition = long("progress_position_ms"),
        duration = long("duration_ms"),
        completed = int("completed") != 0,
        progressUpdatedAt = long("progress_updated_at"),
        progressEventId = string("progress_event_id"),
        feedRemoved = int("feed_removed") != 0,
        feedReconciledAt = long("feed_reconciled_at"),
    )

    private fun userStateForProvider(providerId: Long): Map<String, UserState> {
        val result = mutableMapOf<String, UserState>()
        readableDatabase.query(
            "media_user_state",
            USER_STATE_COLUMNS.toTypedArray(),
            "provider_id=? AND ${ownedProviderPredicate()}",
            arrayOf(providerId.toString()),
            null,
            null,
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result[cursor.string("media_id")] = cursor.userState()
            }
        }
        return result
    }

    private fun userStateByMediaId(ids: List<String>): Map<String, UserState> {
        if (ids.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, UserState>()
        ids.distinct().chunked(MAX_SQL_BIND_CHANNELS).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            readableDatabase.query(
                "media_user_state",
                USER_STATE_COLUMNS.toTypedArray(),
                "media_id IN ($placeholders) AND ${ownedProviderPredicate()}",
                chunk.toTypedArray(),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result[cursor.string("media_id")] = cursor.userState()
                }
            }
        }
        return result
    }

    private fun addSearchClausesForGroups(
        clauses: MutableList<String>,
        args: MutableList<String>,
        aliasGroups: List<List<String>>,
    ) {
        aliasGroups.forEach { aliases ->
            val predicates = aliases.flatMap { alias ->
                val value = "%${escapeLike(alias.lowercase(Locale.ROOT))}%"
                val compactAlias = SearchQuery.compact(alias)
                buildList {
                    add("search_text LIKE ? ESCAPE '\\'")
                    args += value
                    if (compactAlias.length >= 2) {
                        add("search_text LIKE ? ESCAPE '\\'")
                        args += "%${escapeLike(compactAlias)}%"
                    }
                }
            }
            clauses += predicates.joinToString(separator = " OR ", prefix = "(", postfix = ")")
        }
    }

    private fun searchCandidateOrder(query: String): String {
        val tokens = SearchQuery.searchTokens(query)
        if (tokens.isEmpty()) return "favorite DESC, name COLLATE NOCASE"
        val normalizedQuery = tokens.joinToString(" ")
        val compactQuery = SearchQuery.compact(normalizedQuery)
        val decoratedTitle = "CASE WHEN INSTR(name, ' - ')>0 " +
            "THEN SUBSTR(name, INSTR(name, ' - ')+3) ELSE name END"
        val lowerNames = listOf("LOWER(name)", "LOWER($decoratedTitle)")
        val compactNames = listOf(compactSearchExpression("name"), compactSearchExpression(decoratedTitle))
        val exactPredicates = buildList {
            if (normalizedQuery.isNotBlank()) {
                lowerNames.forEach { lowerName -> add("$lowerName=${sqliteString(normalizedQuery)}") }
            }
            if (compactQuery.isNotBlank()) {
                compactNames.forEach { compactName -> add("$compactName=${sqliteString(compactQuery)}") }
            }
        }
        val prefixPredicates = buildList {
            if (normalizedQuery.isNotBlank()) {
                lowerNames.forEach { lowerName ->
                    add("$lowerName LIKE ${sqliteString("${escapeLike(normalizedQuery)}%")} ESCAPE '\\'")
                }
            }
            if (compactQuery.isNotBlank()) {
                compactNames.forEach { compactName ->
                    add("$compactName LIKE ${sqliteString("${escapeLike(compactQuery)}%")} ESCAPE '\\'")
                }
            }
        }
        val containsPredicates = buildList {
            if (normalizedQuery.isNotBlank()) {
                lowerNames.forEach { lowerName ->
                    add("$lowerName LIKE ${sqliteString("%${escapeLike(normalizedQuery)}%")} ESCAPE '\\'")
                }
            }
            if (compactQuery.isNotBlank()) {
                compactNames.forEach { compactName ->
                    add("$compactName LIKE ${sqliteString("%${escapeLike(compactQuery)}%")} ESCAPE '\\'")
                }
            }
        }
        val allTokensInName = tokens
            .takeIf(List<String>::isNotEmpty)
            ?.joinToString(separator = " AND ", prefix = "(", postfix = ")") { token ->
                val normalizedToken = escapeLike(token)
                val compactToken = escapeLike(SearchQuery.compact(token))
                (lowerNames.map { lowerName ->
                    "$lowerName LIKE ${sqliteString("%$normalizedToken%")} ESCAPE '\\'"
                } + compactNames.map { compactName ->
                    "$compactName LIKE ${sqliteString("%$compactToken%")} ESCAPE '\\'"
                }).joinToString(separator = " OR ", prefix = "(", postfix = ")")
            }
        val titlePriority = buildString {
            append("CASE ")
            if (normalizedQuery.isNotBlank()) {
                append("WHEN channel_number=${sqliteString(normalizedQuery)} THEN 0 ")
            }
            if (exactPredicates.isNotEmpty()) {
                append("WHEN ")
                append(exactPredicates.joinToString(" OR ", prefix = "(", postfix = ")"))
                append(" THEN 0 ")
            }
            if (prefixPredicates.isNotEmpty()) {
                append("WHEN ")
                append(prefixPredicates.joinToString(" OR ", prefix = "(", postfix = ")"))
                append(" THEN 1 ")
            }
            if (containsPredicates.isNotEmpty()) {
                append("WHEN ")
                append(containsPredicates.joinToString(" OR ", prefix = "(", postfix = ")"))
                append(" THEN 2 ")
            }
            if (allTokensInName != null) {
                append("WHEN $allTokensInName THEN 3 ")
            }
            append("ELSE 4 END")
        }
        return "$titlePriority, favorite DESC, name COLLATE NOCASE"
    }

    private fun compactSearchExpression(column: String): String =
        COMPACT_SEARCH_SEPARATORS.fold("LOWER($column)") { expression, separator ->
            "REPLACE($expression, ${sqliteString(separator)}, '')"
        }

    private fun searchText(entry: MediaEntry, categoryName: String? = null): String = buildSearchText(
        entry.name,
        entry.genre,
        entry.plot,
        entry.cast,
        entry.director,
        entry.remoteId,
        entry.releaseDate,
        entry.channelNumber?.toString().orEmpty(),
        categoryName.orEmpty(),
        entry.metadata[SEARCH_CATEGORY_NAMES_METADATA].orEmpty(),
        *entry.episodeSearchTerms().toTypedArray(),
    )

    private fun MediaEntry.episodeSearchTerms(): List<String> {
        if (type != ContentType.EPISODE) return emptyList()
        val seriesName = metadata["series_name"].orEmpty()
        val seasonNumber = metadata["season_number"]?.toIntOrNull()
        val episodeNumber = metadata["episode_number"]?.toIntOrNull()
        return buildList {
            add(seriesName)
            seasonNumber?.let { season ->
                add("season $season")
                add("s$season")
                add("s${season.paddedSearchNumber()}")
            }
            episodeNumber?.let { episode ->
                add("episode $episode")
                add("e$episode")
                add("e${episode.paddedSearchNumber()}")
            }
            if (seasonNumber != null && episodeNumber != null) {
                add("s${seasonNumber}e${episodeNumber}")
                add("s${seasonNumber.paddedSearchNumber()}e${episodeNumber.paddedSearchNumber()}")
                add("season $seasonNumber episode $episodeNumber")
                if (seriesName.isNotBlank()) add("$seriesName season $seasonNumber episode $episodeNumber")
            }
        }
    }

    private fun Int.paddedSearchNumber(): String = toString().padStart(2, '0')

    private fun buildSearchText(vararg values: String): String = values
        .asSequence()
        .flatMap { value ->
            sequenceOf(
                value.lowercase(Locale.ROOT),
                SearchQuery.normalize(value),
                SearchQuery.compact(value),
            )
        }
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .joinToString(" ")

    private fun backfillSearchText(db: SQLiteDatabase) {
        val source = SEARCH_TEXT_SQL_SOURCE
        db.execSQL("UPDATE media SET search_text=TRIM($source || ' ' || ${compactSearchExpression(source)})")
    }

    private fun rebuildSearchText(db: SQLiteDatabase) {
        val columns = arrayOf("id", "name", "genre", "plot", "cast_names", "director", "remote_id", "release_date", "channel_number")
        db.query("media", columns, null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) {
                db.update(
                    "media",
                    ContentValues(1).apply {
                        put(
                            "search_text",
                            buildSearchText(
                                cursor.string("name"),
                                cursor.string("genre"),
                                cursor.string("plot"),
                                cursor.string("cast_names"),
                                cursor.string("director"),
                                cursor.string("remote_id"),
                                cursor.string("release_date"),
                                cursor.string("channel_number"),
                            ),
                        )
                    },
                    "id=?",
                    arrayOf(cursor.string("id")),
                )
            }
        }
    }

    private fun SQLiteDatabase.userStateFromMedia(id: String): UserState? {
        fun load(): UserState? {
            val durable = userStateById(id)
            return query("media", arrayOf("provider_id", "favorite", "resume_position_ms", "last_played_at", "duration_ms"),
                "id=? AND " + ownedProviderPredicate(), arrayOf(id), null, null, null,
            ).use { if (it.moveToFirst()) it.mediaUserState(durable) else null }
        }
        val cache = currentExactWorkReadCache() ?: return load()
        return cache.read(cache.mediaStates, id, ::load)
    }

    private fun Cursor.mediaUserState(durable: UserState?): UserState {
        val providerId = long("provider_id")
        val favorite = int("favorite") != 0
        val resume = long("resume_position_ms")
        val lastPlayed = nullLong("last_played_at")
        val mediaDuration = nullLong("duration_ms") ?: 0L
        return durable?.copy(providerId = providerId, favorite = favorite, resume = resume, lastPlayed = lastPlayed,
            duration = durable.duration.takeIf { it > 0L } ?: mediaDuration,
        ) ?: UserState(providerId, favorite, resume, lastPlayed,
            progressPosition = resume, duration = mediaDuration, progressUpdatedAt = lastPlayed ?: 0L)
    }

    private fun SQLiteDatabase.mediaByIdInternal(id: String): MediaEntry? = query(
        "media",
        null,
        "id=? AND ${ownedProviderPredicate()}",
        arrayOf(id),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.media() else null }

    private fun SQLiteDatabase.providerType(providerId: Long): ProviderType? = query(
        "providers",
        arrayOf("type"),
        "id=? AND ${ownedProviderPredicate("id")}",
        arrayOf(providerId.toString()),
        null,
        null,
        null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else runCatching { ProviderType.valueOf(cursor.getString(0)) }.getOrNull()
    }

    private fun SQLiteDatabase.userStateById(id: String): UserState? {
        fun load() = query("media_user_state", USER_STATE_COLUMNS.toTypedArray(),
            "media_id=? AND " + ownedProviderPredicate(), arrayOf(id), null, null, null,
        ).use { if (it.moveToFirst()) it.userState() else null }
        val cache = currentExactWorkReadCache() ?: return load()
        return cache.read(cache.userStates, id, ::load)
    }

    private fun MediaEntry.snapshotUserState(existing: UserState?): UserState = existing?.copy(
        providerId = providerId, favorite = favorite, resume = resumePositionMs, lastPlayed = lastPlayedAt,
        duration = existing.duration.takeIf { it > 0L } ?: (durationMs ?: 0L),
    ) ?: UserState(providerId, favorite, resumePositionMs, lastPlayedAt,
        progressPosition = resumePositionMs, duration = durationMs ?: 0L)

    private fun MediaEntry.snapshotUserStateChanged(existing: UserState?): Boolean = snapshotUserState(existing).let {
        it != existing && (existing != null || it.isMeaningful())
    }

    private fun SQLiteDatabase.persistUserState(entry: MediaEntry, existing: UserState? = userStateById(entry.id)) {
        if (entry.snapshotUserStateChanged(existing)) persistUserState(entry.id, entry.snapshotUserState(existing))
    }

    private fun SQLiteDatabase.persistUserState(mediaId: String, state: UserState) {
        currentExactWorkReadCache()?.let { cache ->
            cache.userStates.remove(mediaId)
            cache.mediaStates.remove(mediaId)
        }
        if (!state.isMeaningful()) {
            delete("media_user_state", "media_id=?", arrayOf(mediaId))
            return
        }
        insertWithOnConflict(
            "media_user_state",
            null,
            ContentValues().apply {
                put("media_id", mediaId)
                put("provider_id", state.providerId)
                put("favorite", state.favorite.booleanInt())
                put("resume_position_ms", state.resume.coerceAtLeast(0L))
                put("last_played_at", state.lastPlayed)
                put("progress_position_ms", state.progressPosition.coerceAtLeast(0L))
                put("duration_ms", state.duration.coerceAtLeast(0L))
                put("completed", state.completed.booleanInt())
                put("progress_updated_at", state.progressUpdatedAt.coerceAtLeast(0L))
                put("progress_event_id", state.progressEventId)
                put("feed_removed", state.feedRemoved.booleanInt())
                put("feed_reconciled_at", state.feedReconciledAt.coerceAtLeast(0L))
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        ).also { rowId -> check(rowId != -1L) { "Could not persist media user state" } }
    }

    /** Recheck only existing context-bearing roots at publication, after network staging. */
    private fun SQLiteDatabase.retainCurrentExactWorkContextInStage(
        stage: String,
        providerId: Long,
        categoryNames: Map<Pair<ContentType, String>, String>,
    ) {
        var after = ""
        while (true) {
            val batch = rawQuery(
                "SELECT incoming.* FROM " + stage + " incoming JOIN media current " +
                    "ON current.id=incoming.id AND current.provider_id=incoming.provider_id " +
                    "WHERE incoming.provider_id=? AND incoming.id>? AND incoming.type IN ('MOVIE','SERIES') " +
                    "AND current.metadata_json LIKE ? ORDER BY incoming.id LIMIT " + MAX_SQL_BIND_CHANNELS,
                arrayOf(providerId.toString(), after, "%" + CATALOG_EXACT_WORK_CONTEXT + "%"),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.media()) } }
            if (batch.isEmpty()) return
            val currentRoots = rootSnapshotsById(batch.map(MediaEntry::id))
            batch.forEach { incoming ->
                val retained = retainCurrentExactWorkContext(incoming, currentRoots[incoming.id])
                if (retained != incoming) {
                    update(stage, retained.values(categoryNames[retained.type to retained.categoryRemoteId]),
                        "id=? AND provider_id=?", arrayOf(retained.id, providerId.toString()))
                }
            }
            after = batch.last().id
        }
    }

    private fun SQLiteDatabase.mergeLatestUserStateIntoStage(stage: String) {
        val currentFavorite = "(SELECT favorite FROM media WHERE id = $stage.id)"
        val durableFavorite = "(SELECT favorite FROM media_user_state WHERE media_id = $stage.id)"
        val currentUserHidden = "(SELECT user_hidden FROM media WHERE id = $stage.id)"
        val durableUserHidden = """
            (SELECT hidden
             FROM hidden_channel_preferences
             WHERE provider_id=$stage.provider_id
               AND media_id=$stage.id
               AND account_namespace=CASE
                   WHEN (SELECT type FROM providers WHERE id=$stage.provider_id)='CATALOG_SERVER'
                   THEN (SELECT account_namespace FROM personalization_user_state_active WHERE slot=1)
                   ELSE '$LEGACY_PERSONALIZATION_NAMESPACE'
               END)
        """.trimIndent()
        val currentResume = """
            (SELECT resume_position_ms
             FROM media
             WHERE id = $stage.id
               AND (resume_position_ms > 0 OR last_played_at IS NOT NULL))
        """.trimIndent()
        val durableResume = """
            (SELECT resume_position_ms
             FROM media_user_state
             WHERE media_id = $stage.id)
        """.trimIndent()
        val currentLastPlayed = """
            (SELECT last_played_at
             FROM media
             WHERE id = $stage.id
               AND (resume_position_ms > 0 OR last_played_at IS NOT NULL))
        """.trimIndent()
        val durableLastPlayed = """
            (SELECT last_played_at
             FROM media_user_state
             WHERE media_id = $stage.id)
        """.trimIndent()
        val durableProgressUpdatedAt = """
            COALESCE(
                (SELECT progress_updated_at
                 FROM media_user_state
                 WHERE media_id = $stage.id),
                0
            )
        """.trimIndent()
        val localResume = "COALESCE($currentResume, $durableResume)"
        val localLastPlayed = "COALESCE($currentLastPlayed, $durableLastPlayed)"
        val localWatchStateWins = """
            (
                $durableProgressUpdatedAt > 0
                AND ($stage.last_played_at IS NULL OR $durableProgressUpdatedAt >= $stage.last_played_at)
            ) OR (
                $localLastPlayed IS NOT NULL
                AND ($stage.last_played_at IS NULL OR $localLastPlayed >= $stage.last_played_at)
            ) OR (
                $localLastPlayed IS NULL
                AND $localResume > 0
                AND $stage.last_played_at IS NULL
            )
        """.trimIndent()
        execSQL("""
            UPDATE $stage
            SET favorite = COALESCE($currentFavorite, $durableFavorite, favorite),
                user_hidden = COALESCE($currentUserHidden, $durableUserHidden, user_hidden),
                resume_position_ms = CASE
                    WHEN $localWatchStateWins THEN $localResume
                    ELSE resume_position_ms
                END,
                last_played_at = CASE
                    WHEN $localWatchStateWins THEN $localLastPlayed
                    ELSE last_played_at
                END
        """.trimIndent())
    }

    private fun SQLiteDatabase.persistUserStateFromStage(stage: String) {
        execSQL("""
            UPDATE media_user_state
            SET provider_id=(SELECT provider_id FROM $stage WHERE $stage.id=media_user_state.media_id),
                favorite=(SELECT favorite FROM $stage WHERE $stage.id=media_user_state.media_id),
                resume_position_ms=(SELECT resume_position_ms FROM $stage WHERE $stage.id=media_user_state.media_id),
                last_played_at=(SELECT last_played_at FROM $stage WHERE $stage.id=media_user_state.media_id)
            WHERE EXISTS (
                SELECT 1
                FROM $stage
                WHERE $stage.id = media_user_state.media_id
            )
        """.trimIndent())
        execSQL("""
            INSERT OR IGNORE INTO media_user_state(
                media_id,
                provider_id,
                favorite,
                resume_position_ms,
                last_played_at,
                progress_position_ms,
                duration_ms,
                completed,
                progress_updated_at,
                progress_event_id,
                feed_removed,
                feed_reconciled_at
            )
            SELECT
                id,
                provider_id,
                favorite,
                resume_position_ms,
                last_played_at,
                resume_position_ms,
                COALESCE(duration_ms, 0),
                0,
                COALESCE(last_played_at, 0),
                '',
                0,
                0
            FROM $stage
            WHERE favorite != 0
               OR resume_position_ms > 0
               OR last_played_at IS NOT NULL
        """.trimIndent())
        execSQL("""
            DELETE FROM media_user_state
            WHERE favorite=0
              AND resume_position_ms=0
              AND last_played_at IS NULL
              AND progress_updated_at=0
              AND completed=0
              AND feed_removed=0
              AND EXISTS (
                  SELECT 1
                  FROM $stage
                  WHERE $stage.id=media_user_state.media_id
              )
        """.trimIndent())
    }

    private fun stagingTable(prefix: String, providerId: Long): String =
        "${prefix}_${providerId}_${System.nanoTime()}".replace("-", "_")

    private fun SQLiteDatabase.createStageTable(stage: String, source: String, columns: List<String>) {
        val columnSql = columns.joinToString()
        execSQL("CREATE TEMP TABLE $stage AS SELECT $columnSql FROM $source WHERE 0")
    }

    private fun SQLiteDatabase.insertFromStage(target: String, stage: String, columns: List<String>, replace: Boolean = false) {
        val columnSql = columns.joinToString()
        val conflict = if (replace) " OR REPLACE" else ""
        execSQL("INSERT$conflict INTO $target ($columnSql) SELECT $columnSql FROM $stage")
    }

    private fun SQLiteDatabase.dropStageTable(stage: String) {
        execSQL("DROP TABLE IF EXISTS $stage")
    }

    private fun sqliteString(value: String): String = "'${value.replace("'", "''")}'"
    private fun escapeLike(value: String): String = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    private fun Boolean.booleanInt(): Int = if (this) 1 else 0

    private fun Episode.toMediaEntry(series: MediaEntry): MediaEntry = MediaEntry(
        id = id,
        providerId = providerId,
        remoteId = id.substringAfter("${providerId}:episode:", id),
        type = ContentType.EPISODE,
        categoryRemoteId = series.categoryRemoteId,
        name = name,
        streamUrl = streamUrl,
        logoUrl = imageUrl.ifBlank { series.logoUrl },
        backdropUrl = series.backdropUrl,
        plot = plot,
        genre = series.genre,
        releaseDate = series.releaseDate,
        year = series.year,
        rating = rating,
        durationMs = durationMs,
        addedAt = series.addedAt,
        containerExtension = containerExtension,
        headers = headers,
        metadata = series.metadata.withoutMediaTechnicalMetadata() + mapOf(
            "series_id" to series.id,
            "series_name" to series.name,
            "series_remote_id" to seriesRemoteId,
            "season_number" to seasonNumber.toString(),
            "episode_number" to episodeNumber.toString(),
        ) + metadata,
        observedVideoWidth = observedVideoWidth,
        observedVideoHeight = observedVideoHeight,
        videoTrackObservedAt = videoTrackObservedAt,
        videoTrackVerificationScope = videoTrackVerificationScope,
    )

    private fun ProviderProfile.insertValues(configurationRevision: Long) = editableValues(configurationRevision).apply {
        put("last_sync_at", lastSyncAt)
        put("last_sync_error", lastSyncError)
        put("created_at", createdAt)
    }

    private fun ProviderProfile.editableValues(configurationRevision: Long) = ContentValues().apply {
        put("owner_namespace", ownerNamespace)
        put("configuration_revision", configurationRevision)
        put("name", name); put("type", type.name); put("server_url", serverUrl); put("playlist_url", playlistUrl)
        put("epg_url", epgUrl); put("user_agent", userAgent); put("mac_address", macAddress); put("enabled", enabled.booleanInt())
        put("sync_interval_hours", syncIntervalHours)
    }

    private fun SQLiteDatabase.provider(id: Long): ProviderProfile? = query(
        "providers", null, "id=?", arrayOf(id.toString()), null, null, null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.provider() else null }

    private fun ProviderSecretMutation.values() = ContentValues().apply {
        put("provider_id", providerId)
        put("operation", operation.name)
        targetCiphertext?.let { put("target_ciphertext", it) } ?: putNull("target_ciphertext")
        put("created_at", createdAt)
    }

    private fun Category.values() = ContentValues().apply {
        put("provider_id", providerId); put("remote_id", remoteId); put("name", name)
        put("prefix", prefix); put("description", description); put("type", type.name)
        put("sort_order", sortOrder); put("hidden", hidden.booleanInt()); put("locked", locked.booleanInt())
    }

    private fun MediaEntry.values(categoryName: String? = null) = ContentValues().apply {
        put("id", id); put("provider_id", providerId); put("remote_id", remoteId); put("type", type.name)
        put("category_remote_id", categoryRemoteId); put("name", name); put("stream_url", streamUrl); put("logo_url", logoUrl)
        put("backdrop_url", backdropUrl); put("plot", plot); put("cast_names", cast); put("director", director); put("genre", genre)
        put("release_date", releaseDate); put("year", year); put("rating", rating); put("duration_ms", durationMs); put("added_at", addedAt)
        put("container_extension", containerExtension); put("epg_channel_id", epgChannelId); put("channel_number", channelNumber)
        put("has_catchup", hasCatchup.booleanInt()); put("catchup_source", catchupSource); put("catchup_days", catchupDays)
        put("headers_json", JSONObject(headers).toString()); put("metadata_json", JSONObject(metadata).toString())
        put("series_id", metadata["series_id"].orEmpty())
        put("series_remote_id", metadata["series_remote_id"].orEmpty())
        put("season_number", metadata["season_number"]?.toIntOrNull())
        put("episode_number", metadata["episode_number"]?.toIntOrNull())
        put("episode_available", 1)
        put("favorite", favorite.booleanInt()); put("hidden", hidden.booleanInt()); put("locked", locked.booleanInt())
        put("user_hidden", userHidden.booleanInt())
        put("resume_position_ms", resumePositionMs); put("last_played_at", lastPlayedAt)
        put("search_text", searchText(this@values, categoryName))
    }

    private fun Program.values() = ContentValues().apply {
        put("id", id); put("provider_id", providerId); put("channel_id", channelId); put("title", title); put("description", description)
        put("start_at", startAt); put("end_at", endAt); put("icon_url", iconUrl); put("category", category); put("episode_number", episodeNumber); put("rating", rating)
    }

    private fun Recording.values() = ContentValues().apply {
        put("media_id", mediaId); put("title", title); put("source_uri", sourceUri); put("headers_json", JSONObject(headers).toString())
        put("playback_intent", playbackIntent.name); put("program_json", program?.toJson()?.toString().orEmpty())
        put("pending_destination_uri", pendingDestinationUri); put("finalization_status", finalizationStatus.name)
        put("destination_uri", destinationUri); put("status", status.name); put("start_at", startAt); put("end_at", endAt)
        put("bytes_written", bytesWritten); put("error", error); put("created_at", createdAt)
    }

    private fun Cursor.provider() = ProviderProfile(
        ownerNamespace = string("owner_namespace"),
        id = long("id"), configurationRevision = long("configuration_revision"),
        name = string("name"), type = enumValueOf(string("type")), serverUrl = string("server_url"),
        playlistUrl = string("playlist_url"), epgUrl = string("epg_url"), userAgent = string("user_agent"), macAddress = string("mac_address"),
        enabled = int("enabled") != 0, syncIntervalHours = int("sync_interval_hours"), lastSyncAt = nullLong("last_sync_at"),
        lastSyncError = nullString("last_sync_error"), createdAt = long("created_at"),
    )

    private fun Cursor.providerSecretMutation() = ProviderSecretMutation(
        providerId = long("provider_id"),
        operation = enumValueOf(string("operation")),
        targetCiphertext = nullString("target_ciphertext"),
        createdAt = long("created_at"),
    )

    private fun Cursor.category() = Category(
        id = long("id"), providerId = long("provider_id"), remoteId = string("remote_id"), name = string("name"),
        type = enumValueOf(string("type")), sortOrder = int("sort_order"), hidden = int("hidden") != 0, locked = int("locked") != 0,
        prefix = string("prefix"), description = string("description"),
    )

    private fun Cursor.media() = MediaEntry(
        id = string("id"), providerId = long("provider_id"), remoteId = string("remote_id"), type = enumValueOf(string("type")),
        categoryRemoteId = string("category_remote_id"), name = string("name"), streamUrl = string("stream_url"), logoUrl = string("logo_url"),
        backdropUrl = string("backdrop_url"), plot = string("plot"), cast = string("cast_names"), director = string("director"), genre = string("genre"),
        releaseDate = string("release_date"), year = nullInt("year"), rating = nullDouble("rating"), durationMs = nullLong("duration_ms"),
        addedAt = nullLong("added_at"), containerExtension = string("container_extension"), epgChannelId = string("epg_channel_id"),
        channelNumber = nullInt("channel_number"), hasCatchup = int("has_catchup") != 0, catchupSource = string("catchup_source"), catchupDays = int("catchup_days"),
        headers = jsonMap(string("headers_json")), metadata = jsonMap(string("metadata_json")), favorite = int("favorite") != 0,
        userHidden = int("user_hidden") != 0, hidden = int("hidden") != 0, locked = int("locked") != 0,
        resumePositionMs = long("resume_position_ms"), lastPlayedAt = nullLong("last_played_at"),
    )

    private fun Cursor.program() = Program(
        id = string("id"), providerId = long("provider_id"), channelId = string("channel_id"), title = string("title"),
        description = string("description"), startAt = long("start_at"), endAt = long("end_at"), iconUrl = string("icon_url"),
        category = string("category"), episodeNumber = string("episode_number"), rating = string("rating"),
    )

    private fun Cursor.recording() = Recording(
        accountNamespace = string("account_namespace"),
        id = long("id"), mediaId = string("media_id"), title = string("title"), sourceUri = string("source_uri"),
        headers = jsonMap(string("headers_json")), playbackIntent = enumValueOf(string("playback_intent")), program = programFromJson(string("program_json")),
        pendingDestinationUri = string("pending_destination_uri"), finalizationStatus = enumValueOf(string("finalization_status")),
        destinationUri = string("destination_uri"), status = enumValueOf(string("status")),
        startAt = long("start_at"), endAt = long("end_at"), bytesWritten = long("bytes_written"), error = string("error"), createdAt = long("created_at"),
    )

    private fun Cursor.userState() = UserState(
        providerId = long("provider_id"),
        favorite = int("favorite") != 0,
        resume = long("resume_position_ms"),
        lastPlayed = nullLong("last_played_at"),
        progressPosition = long("progress_position_ms"),
        duration = long("duration_ms"),
        completed = int("completed") != 0,
        progressUpdatedAt = long("progress_updated_at"),
        progressEventId = string("progress_event_id"),
        feedRemoved = int("feed_removed") != 0,
        feedReconciledAt = optionalLong("feed_reconciled_at"),
    )

    private fun Cursor.progressMutation() = PendingProgressMutation(
        id = long("id"),
        providerId = long("provider_id"),
        accountNamespace = string("account_namespace"),
        mediaId = string("media_id"),
        serverMediaId = string("server_media_id"),
        operation = enumValueOf(string("operation")),
        progress = WatchProgress(
            mediaId = string("media_id"),
            positionMs = long("position_ms"),
            durationMs = long("duration_ms"),
            completed = int("completed") != 0,
            playedAt = long("played_at"),
            eventId = string("event_id"),
            removed = string("operation") == ProgressOutboxOperation.DELETE.name,
        ),
        attemptCount = int("attempt_count"),
    )

    private fun Cursor.index(name: String) = getColumnIndexOrThrow(name)
    private fun Cursor.string(name: String) = getString(index(name)) ?: ""
    private fun Cursor.nullString(name: String) = index(name).let { if (isNull(it)) null else getString(it) }
    private fun Cursor.long(name: String) = getLong(index(name))
    private fun Cursor.int(name: String) = getInt(index(name))
    private fun Cursor.nullLong(name: String) = index(name).let { if (isNull(it)) null else getLong(it) }
    private fun Cursor.nullInt(name: String) = index(name).let { if (isNull(it)) null else getInt(it) }
    private fun Cursor.nullDouble(name: String) = index(name).let { if (isNull(it)) null else getDouble(it) }
    private fun Cursor.optionalLong(name: String): Long = getColumnIndex(name).let { if (it < 0 || isNull(it)) 0L else getLong(it) }

    private fun jsonMap(raw: String): Map<String, String> = runCatching {
        val json = JSONObject(raw)
        buildMap { json.keys().forEach { key -> put(key, json.optString(key)) } }
    }.getOrDefault(emptyMap())

    private fun Program.toJson() = JSONObject()
        .put("id", id)
        .put("providerId", providerId)
        .put("channelId", channelId)
        .put("title", title)
        .put("description", description)
        .put("startAt", startAt)
        .put("endAt", endAt)
        .put("iconUrl", iconUrl)
        .put("category", category)
        .put("episodeNumber", episodeNumber)
        .put("rating", rating)

    private fun programFromJson(raw: String): Program? = raw.takeIf(String::isNotBlank)?.let { encoded ->
        runCatching {
            JSONObject(encoded).let { json ->
                Program(
                    id = json.optString("id"),
                    providerId = json.optLong("providerId"),
                    channelId = json.optString("channelId"),
                    title = json.optString("title"),
                    description = json.optString("description"),
                    startAt = json.optLong("startAt"),
                    endAt = json.optLong("endAt"),
                    iconUrl = json.optString("iconUrl"),
                    category = json.optString("category"),
                    episodeNumber = json.optString("episodeNumber"),
                    rating = json.optString("rating"),
                )
            }
        }.getOrNull()
    }

    private inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
        beginTransaction()
        return try {
            val result = block()
            setTransactionSuccessful()
            result
        } finally {
            endTransaction()
        }
    }

    companion object {
        internal const val DATABASE_VERSION = 24
        private const val MAX_SQL_BIND_CHANNELS = 400
        private const val MAX_CURRENT_NEXT_CHANNELS = 120
        private const val WRITE_BATCH_SIZE = 500
        private const val PROGRESS_READ_BATCH_SIZE = 128
        /** Small enough that a later viewer switch waits for one step at most on a Fire Stick. */
        internal const val DEFERRED_PROGRESS_RECONCILE_BATCH = 96
        private const val MAX_QUERY_LIMIT = 50_000
        private const val CATEGORY_LOOKUP_CHUNK_SIZE = 400
        private const val SEARCH_CANDIDATE_MULTIPLIER = 4
        private const val MAX_SEARCH_CANDIDATES = 1_200
        private const val RESUME_COMPLETION_THRESHOLD = 0.92

        /**
         * Continue watching counts a checkpoint at 92% or more as finished, as the catalog server
         * does (`progressCompletionRatio`). The player records completion only at the real end, so
         * an episode stopped in its credits otherwise stayed in the row as "1 min left" while the
         * server, which ranks the same row, had already moved on to the next episode.
         */
        internal fun isFinishedCheckpoint(positionMs: Long, durationMs: Long): Boolean =
            durationMs > 0L && positionMs.toDouble() >= durationMs.toDouble() * RESUME_COMPLETION_THRESHOLD

        private fun finishedCheckpointSql(state: String): String =
            "($state.completed=1 OR ($state.duration_ms>0 AND " +
                "$state.progress_position_ms>=$state.duration_ms*$RESUME_COMPLETION_THRESHOLD))"
        private const val MAX_FUTURE_CLOCK_SKEW_MS = 5 * 60_000L
        private const val SERVER_MEDIA_ID_METADATA = "openiptv:server_id"
        private const val SERVER_PROVIDER_ID_METADATA = "openiptv:server_provider_id"
        private const val REMOTE_FEED_SNAPSHOT_EVENT = "server-feed-snapshot"
        private val CATEGORY_COLUMNS = listOf(
            "provider_id",
            "remote_id",
            "name",
            "prefix",
            "description",
            "type",
            "sort_order",
            "hidden",
            "locked",
        )
        private val USER_STATE_COLUMNS = listOf(
            "media_id",
            "provider_id",
            "favorite",
            "resume_position_ms",
            "last_played_at",
            "progress_position_ms",
            "duration_ms",
            "completed",
            "progress_updated_at",
            "progress_event_id",
            "feed_removed",
            "feed_reconciled_at",
        )
        private val MEDIA_COLUMNS = listOf(
            "id",
            "provider_id",
            "remote_id",
            "type",
            "category_remote_id",
            "name",
            "stream_url",
            "logo_url",
            "backdrop_url",
            "plot",
            "cast_names",
            "director",
            "genre",
            "release_date",
            "year",
            "rating",
            "duration_ms",
            "added_at",
            "container_extension",
            "epg_channel_id",
            "channel_number",
            "has_catchup",
            "catchup_source",
            "catchup_days",
            "headers_json",
            "metadata_json",
            "series_id",
            "series_remote_id",
            "season_number",
            "episode_number",
            "episode_available",
            "favorite",
            "user_hidden",
            "hidden",
            "locked",
            "resume_position_ms",
            "last_played_at",
            "search_text",
        )
        private val PROGRAM_COLUMNS = listOf(
            "id",
            "provider_id",
            "channel_id",
            "title",
            "description",
            "start_at",
            "end_at",
            "icon_url",
            "category",
            "episode_number",
            "rating",
        )
        private val COMPACT_SEARCH_SEPARATORS = listOf(".", "-", " ", "'", "\u2019", "_", ":", "/", "\\", "(", ")", "[", "]")
        private const val SEARCH_TEXT_SQL_SOURCE =
            "LOWER(COALESCE(name, '') || ' ' || COALESCE(genre, '') || ' ' || COALESCE(plot, '') || ' ' || COALESCE(cast_names, '') || ' ' || COALESCE(director, '') || ' ' || COALESCE(remote_id, '') || ' ' || COALESCE(release_date, '') || ' ' || COALESCE(CAST(channel_number AS TEXT), ''))"
    }
}
