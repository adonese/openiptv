package dev.mohamed.openiptv.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.network.stablePersonalizationEventId
import org.json.JSONArray
import org.json.JSONObject

data class RecommendationAttribution(
    val scope: PersonalizationScope,
    val itemId: String,
    val deliveryId: String,
    val canonicalWorkId: String,
    val offerId: String?,
    val playableMediaId: String,
    val snapshotId: String,
    val feedRevision: String,
    val algorithmVersion: String,
    val sectionId: String,
    val rowIndex: Int,
    val rank: Int,
)

enum class PersonalizationInteractionType {
    RECOMMENDATION_EXPOSURE,
    DETAILS_OPEN,
    SEARCH_SELECTION,
    PLAYBACK_START,
    QUALIFIED_PLAY,
    PLAYBACK_FAILURE,
    FAVORITE,
    LOVED_IT,
    LIKED_IT,
    NOT_MY_THING,
    CLEAR_RATING,
    MORE_LIKE_THIS,
    NOT_INTERESTED,
    UNDO_FEEDBACK,
    REMOVE_CONTINUE_WATCHING,
    ALREADY_WATCHED,
    PROGRESS,
    COMPLETION,
}

data class PersonalizationInteractionEvent(
    val scope: PersonalizationScope,
    val eventId: String,
    val installationId: String,
    val sessionId: String,
    val canonicalWorkId: String,
    val playableMediaId: String? = null,
    val deliveryId: String? = null,
    val snapshotId: String? = null,
    val feedRevision: String? = null,
    val algorithmVersion: String? = null,
    val sectionId: String? = null,
    val rank: Int? = null,
    val type: PersonalizationInteractionType,
    val occurredAt: Long,
    /** Small, credential-free diagnostic values such as an error code or playback phase. */
    val context: Map<String, String> = emptyMap(),
)

enum class InteractionEnqueueResult { INSERTED, ALREADY_PRESENT }

class PersonalizationEventConflictException(val eventId: String) :
    IllegalStateException("Personalization event '$eventId' was reused with a different payload")

data class PendingPersonalizationInteraction(
    val id: Long,
    val event: PersonalizationInteractionEvent,
    val payloadHash: String,
    val attemptCount: Int,
)

data class PersonalizationSyncKey(val scope: PersonalizationScope)

internal enum class AccountFavoriteOperation { PUT, DELETE }

internal data class AccountFavoriteMutation(
    val scope: PersonalizationScope,
    val mediaId: String,
    val serverMediaId: String,
    val operation: AccountFavoriteOperation,
    val eventId: String,
    val installationId: String,
    val sessionId: String,
    val eventAt: Long,
)

internal data class PendingAccountFavoriteMutation(
    val id: Long,
    val mutation: AccountFavoriteMutation,
    val attemptCount: Int,
)

data class PersonalizationScopeMigrationResult(
    val snapshotCopied: Boolean,
    val interactionsQueued: Int,
    val hasPendingInteractions: Boolean,
)

/** Explicit taste is separate from favorites and inferred watch history. Labels are present tense: a series is usually rated mid-way. */
enum class ContentRating(val label: String, val interactionType: PersonalizationInteractionType) {
    LOVED_IT("Love this", PersonalizationInteractionType.LOVED_IT),
    LIKED_IT("I like this", PersonalizationInteractionType.LIKED_IT),
    NOT_MY_THING("Not for me", PersonalizationInteractionType.NOT_MY_THING),
}

enum class RecommendationFeedbackType {
    LOVED_IT,
    LIKED_IT,
    NOT_MY_THING,
    CLEAR_RATING,
    MORE_LIKE_THIS,
    NOT_INTERESTED,
    UNDO_FEEDBACK,
    ALREADY_WATCHED,
}

data class RecommendationFeedback(
    val event: PersonalizationInteractionEvent,
    /** Required for [RecommendationFeedbackType.UNDO_FEEDBACK]. */
    val undoesEventId: String? = null,
)

data class StoredRecommendationFeedback(
    val eventId: String,
    val canonicalWorkId: String,
    val deliveryId: String?,
    val type: RecommendationFeedbackType,
    val undoesEventId: String?,
    val occurredAt: Long,
    val payloadHash: String,
)

data class RecommendationSuppression(
    val scope: PersonalizationScope,
    val canonicalWorkId: String,
    val sourceEventId: String,
    val deliveryId: String?,
    val suppressedAt: Long,
)

internal fun SQLiteDatabase.createPersonalizationPersistenceTables() = personalizationSchemaTransaction {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS personalization_profiles(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER NOT NULL,
            PRIMARY KEY(provider_id, profile_id),
            FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS personalization_profile_selection(
            provider_id INTEGER PRIMARY KEY,
            profile_id TEXT NOT NULL,
            selected_at INTEGER NOT NULL,
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES personalization_profiles(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS recommendation_snapshots(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            snapshot_id TEXT NOT NULL,
            feed_revision TEXT NOT NULL,
            algorithm_version TEXT NOT NULL,
            generated_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            stored_at INTEGER NOT NULL,
            PRIMARY KEY(provider_id, profile_id),
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES personalization_profiles(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS recommendation_sections(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            section_id TEXT NOT NULL,
            title TEXT NOT NULL,
            position INTEGER NOT NULL,
            next_cursor TEXT NOT NULL DEFAULT '',
            semantic_json TEXT NOT NULL DEFAULT '',
            PRIMARY KEY(provider_id, profile_id, section_id),
            UNIQUE(provider_id, profile_id, position),
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES recommendation_snapshots(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS recommendation_items(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            section_id TEXT NOT NULL,
            item_id TEXT NOT NULL,
            delivery_id TEXT NOT NULL,
            canonical_work_id TEXT NOT NULL,
            offer_id TEXT NOT NULL DEFAULT '',
            playable_media_id TEXT NOT NULL,
            position INTEGER NOT NULL,
            rank INTEGER NOT NULL,
            reason_code TEXT NOT NULL,
            reason_parameters_json TEXT NOT NULL DEFAULT '{}',
            allowed_actions_json TEXT NOT NULL DEFAULT '[]',
            source_section_id TEXT NOT NULL DEFAULT '',
            source_row_index INTEGER,
            PRIMARY KEY(provider_id, profile_id, section_id, item_id),
            UNIQUE(provider_id, profile_id, section_id, position),
            FOREIGN KEY(provider_id, profile_id, section_id)
                REFERENCES recommendation_sections(provider_id, profile_id, section_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    createRecommendationDeliveryIndex()
    execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS recommendation_items_work " +
            "ON recommendation_items(provider_id, profile_id, section_id, canonical_work_id)",
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS recommendation_feedback(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            event_id TEXT NOT NULL,
            canonical_work_id TEXT NOT NULL,
            delivery_id TEXT,
            feedback_type TEXT NOT NULL,
            undoes_event_id TEXT,
            occurred_at INTEGER NOT NULL,
            payload_hash TEXT NOT NULL,
            UNIQUE(provider_id, profile_id, event_id),
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES personalization_profiles(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS recommendation_feedback_work_time " +
            "ON recommendation_feedback(provider_id, profile_id, canonical_work_id, occurred_at, id)",
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS recommendation_suppressions(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            canonical_work_id TEXT NOT NULL,
            source_event_id TEXT NOT NULL,
            delivery_id TEXT,
            suppressed_at INTEGER NOT NULL,
            PRIMARY KEY(provider_id, profile_id, canonical_work_id),
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES personalization_profiles(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS personalization_interaction_outbox(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            event_id TEXT NOT NULL,
            installation_id TEXT NOT NULL,
            session_id TEXT NOT NULL,
            canonical_work_id TEXT NOT NULL,
            playable_media_id TEXT,
            delivery_id TEXT,
            snapshot_id TEXT,
            feed_revision TEXT,
            algorithm_version TEXT,
            section_id TEXT,
            rank INTEGER,
            event_type TEXT NOT NULL,
            occurred_at INTEGER NOT NULL,
            context_json TEXT NOT NULL DEFAULT '{}',
            payload_hash TEXT NOT NULL,
            state TEXT NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING', 'ACKNOWLEDGED')),
            attempt_count INTEGER NOT NULL DEFAULT 0,
            last_attempt_at INTEGER,
            acknowledged_at INTEGER,
            created_at INTEGER NOT NULL,
            UNIQUE(provider_id, profile_id, event_id),
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES personalization_profiles(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS personalization_outbox_pending " +
            "ON personalization_interaction_outbox(provider_id, profile_id, state, id)",
    )
    createAccountFavoriteOutboxTable()
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS personalization_sync_schedule(
            provider_id INTEGER NOT NULL,
            profile_id TEXT NOT NULL,
            scheduled_at INTEGER NOT NULL,
            PRIMARY KEY(provider_id, profile_id),
            FOREIGN KEY(provider_id, profile_id)
                REFERENCES personalization_profiles(provider_id, profile_id) ON DELETE CASCADE
        )
        """.trimIndent(),
    )
}

internal fun SQLiteDatabase.createAccountFavoriteOutboxTable() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS account_favorite_outbox(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            provider_id INTEGER NOT NULL,
            account_namespace TEXT NOT NULL,
            media_id TEXT NOT NULL,
            server_media_id TEXT NOT NULL,
            operation TEXT NOT NULL CHECK(operation IN ('PUT','DELETE')),
            event_id TEXT NOT NULL,
            installation_id TEXT NOT NULL,
            session_id TEXT NOT NULL,
            event_at INTEGER NOT NULL,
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
        "CREATE INDEX IF NOT EXISTS account_favorite_outbox_pending " +
            "ON account_favorite_outbox(provider_id,account_namespace,id)",
    )
}

fun IptvDatabase.activePersonalizationScope(providerId: Long): PersonalizationScope {
    require(providerId > 0L) { "Provider id must be positive" }
    requireOwnedProvider(providerId)
    val profileId = readableDatabase.query(
        "personalization_profile_selection",
        arrayOf("profile_id"),
        "provider_id=?",
        arrayOf(providerId.toString()),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    val initialProfile = activePersonalizationUserStateNamespace().takeIf { it.isAccountPersonalizationNamespace() }
        ?: DEFAULT_PERSONALIZATION_PROFILE_ID
    return PersonalizationScope(providerId, profileId ?: initialProfile).also {
        requireActivePersonalizationProvider(it)
    }
}

fun IptvDatabase.selectPersonalizationProfile(
    scope: PersonalizationScope,
    selectedAt: Long = System.currentTimeMillis(),
) {
    scope.validate()
    require(selectedAt >= 0L) { "Profile selection time cannot be negative" }
    writableDatabase.personalizationTransaction {
        requireActivePersonalizationProvider(scope)
        ensurePersonalizationProfile(scope, selectedAt)
        insertWithOnConflict(
            "personalization_profile_selection",
            null,
            ContentValues().apply {
                put("provider_id", scope.providerId)
                put("profile_id", scope.profileId)
                put("selected_at", selectedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        ).requireInserted("Personalization profile selection")
    }
}

/**
 * Atomically replaces one profile's last complete snapshot. If any section or item write fails,
 * SQLite rolls the transaction back and the previous complete snapshot remains readable.
 */
fun IptvDatabase.replaceRecommendationSnapshot(
    snapshot: CachedRecommendationSnapshot,
    storedAt: Long = System.currentTimeMillis(),
) {
    snapshot.validate()
    require(storedAt >= 0L) { "Snapshot storage time cannot be negative" }
    val db = writableDatabase
    db.personalizationTransaction {
        requireActivePersonalizationProvider(snapshot.scope)
        ensurePersonalizationProfile(snapshot.scope, storedAt)
        db.delete(
            "recommendation_snapshots",
            "provider_id=? AND profile_id=?",
            snapshot.scope.args(),
        )
        db.insertOrThrow(
            "recommendation_snapshots",
            null,
            ContentValues().apply {
                putScope(snapshot.scope)
                put("snapshot_id", snapshot.snapshotId)
                put("feed_revision", snapshot.feedRevision)
                put("algorithm_version", snapshot.algorithmVersion)
                put("generated_at", snapshot.generatedAt)
                put("expires_at", snapshot.expiresAt)
                put("stored_at", storedAt)
            },
        )
        snapshot.sections.forEachIndexed { sectionPosition, section ->
            db.insertOrThrow(
                "recommendation_sections",
                null,
                ContentValues().apply {
                    putScope(snapshot.scope)
                    put("section_id", section.sectionId)
                    put("title", section.title)
                    put("position", sectionPosition)
                    put("next_cursor", section.nextCursor.orEmpty())
                    put("semantic_json", section.semantic.toRecommendationCacheJson())
                },
            )
            section.items.forEachIndexed { itemPosition, item ->
                db.insertOrThrow(
                    "recommendation_items",
                    null,
                    ContentValues().apply {
                        putScope(snapshot.scope)
                        put("section_id", section.sectionId)
                        put("item_id", item.itemId)
                        put("delivery_id", item.deliveryId)
                        put("canonical_work_id", item.canonicalWorkId)
                        put("offer_id", item.offerId)
                        put("playable_media_id", item.playableMediaId)
                        put("position", itemPosition)
                        put("rank", item.rank)
                        put("source_section_id", item.sourceSectionId)
                        item.sourceRowIndex?.let { put("source_row_index", it) } ?: putNull("source_row_index")
                        put("reason_code", item.reasonCode.name)
                        put("reason_parameters_json", item.reasonParameters.encodeStringMap())
                        put("allowed_actions_json", item.allowedActions.map { it.name }.sorted().encodeStringList())
                    },
                )
            }
        }
        db.insertWithOnConflict(
            "personalization_profile_selection",
            null,
            ContentValues().apply {
                putScope(snapshot.scope)
                put("selected_at", storedAt)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        check(
            db.rawQuery(
                "SELECT 1 FROM personalization_profile_selection WHERE provider_id=? LIMIT 1",
                arrayOf(snapshot.scope.providerId.toString()),
            ).use(Cursor::moveToFirst),
        ) { "Personalization profile selection could not be persisted" }
    }
}

fun IptvDatabase.lastCompleteRecommendationSnapshot(
    scope: PersonalizationScope,
    now: Long = System.currentTimeMillis(),
): StoredRecommendationSnapshot? {
    scope.validate()
    return readCompleteRecommendationSnapshot(scope, now)
}

// Only explicit first-account adoption reads old local rows from an already-owned provider.
private fun IptvDatabase.readCompleteRecommendationSnapshot(
    scope: PersonalizationScope,
    now: Long,
    validateActiveOwner: Boolean = true,
): StoredRecommendationSnapshot? {
    require(now >= 0L) { "Snapshot read time cannot be negative" }
    // A nonexclusive Android transaction still reserves SQLite's writer. Read the complete
    // header/section/item snapshot with one statement so cached Home can use WAL during sync.
    repeat(3) {
        if (validateActiveOwner) requireActivePersonalizationProvider(scope)
        var snapshotChanged = false
        val result = readableDatabase.rawQuery(
            """
                SELECT snapshot.snapshot_id, snapshot.feed_revision, snapshot.algorithm_version,
                       snapshot.generated_at, snapshot.expires_at, snapshot.stored_at,
                       (SELECT COUNT(*) FROM recommendation_sections WHERE provider_id=? AND profile_id=?)
                           AS cached_section_count,
                       (SELECT COUNT(*) FROM recommendation_items WHERE provider_id=? AND profile_id=?)
                           AS cached_item_count,
                       section.section_id AS cached_section_id, section.title,
                       section.next_cursor, section.semantic_json, item.*
                FROM recommendation_snapshots AS snapshot
                LEFT JOIN recommendation_sections AS section
                  ON section.provider_id=snapshot.provider_id AND section.profile_id=snapshot.profile_id
                LEFT JOIN recommendation_items AS item
                  ON item.provider_id=section.provider_id AND item.profile_id=section.profile_id
                  AND item.section_id=section.section_id
                WHERE snapshot.provider_id=? AND snapshot.profile_id=?
                ORDER BY section.position, item.position
            """.trimIndent(),
            scope.args() + scope.args() + scope.args(),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val header = cursor.recommendationSnapshotHeader()
            val sections = linkedMapOf<String, CachedRecommendationSection>()
            val itemsBySection = linkedMapOf<String, MutableList<CachedRecommendationItem>>()
            do {
                // Android can execute the statement again to refill a large CursorWindow.
                // A concurrent replacement must not splice that new snapshot into old rows.
                if (cursor.recommendationSnapshotHeader() != header) {
                    snapshotChanged = true
                    return@use null
                }
                val sectionId = cursor.nullString("cached_section_id") ?: continue
                if (sectionId !in sections) {
                    sections[sectionId] = CachedRecommendationSection(
                        sectionId = sectionId,
                        title = cursor.string("title"),
                        items = emptyList(),
                        nextCursor = cursor.string("next_cursor").takeIf(String::isNotBlank),
                        semantic = cursor.string("semantic_json").recommendationCacheSemanticOrNull(),
                    )
                }
                if (cursor.nullString("item_id") != null) {
                    itemsBySection.getOrPut(sectionId) { mutableListOf() }.add(cursor.recommendationItem())
                }
            } while (cursor.moveToNext())
            // A replacement that shrinks the result can end iteration before a new header appears.
            if (sections.size != header.sectionCount || itemsBySection.values.sumOf { it.size } != header.itemCount) {
                snapshotChanged = true
                return@use null
            }
            StoredRecommendationSnapshot(
                snapshot = CachedRecommendationSnapshot(
                    scope = scope,
                    snapshotId = header.snapshotId,
                    feedRevision = header.feedRevision,
                    algorithmVersion = header.algorithmVersion,
                    generatedAt = header.generatedAt,
                    expiresAt = header.expiresAt,
                    sections = sections.map { (id, section) -> section.copy(items = itemsBySection[id].orEmpty()) },
                ),
                storedAt = header.storedAt,
                stale = now >= header.expiresAt,
            )
        }
        if (validateActiveOwner) requireActivePersonalizationProvider(scope)
        if (!snapshotChanged) return result
    }
    // Cached recommendations are optional; continuous replacements must not delay local resume.
    return null
}

fun IptvDatabase.activeLastCompleteRecommendationSnapshot(
    providerId: Long,
    now: Long = System.currentTimeMillis(),
): StoredRecommendationSnapshot? = lastCompleteRecommendationSnapshot(activePersonalizationScope(providerId), now)

/**
 * Idempotently seeds the first signed-in account from device-local personalization state.
 *
 * Local rows remain intact for local-only use. Account rows receive deterministic event ids, so a
 * process death after the database commit but before the encrypted account checkpoint is harmless.
 * The newest complete snapshot wins and every copied interaction is pending until the account API
 * acknowledges it.
 */
fun IptvDatabase.mergeLocalPersonalizationIntoAccount(
    providerId: Long,
    accountNamespace: String,
    observedAt: Long = System.currentTimeMillis(),
): PersonalizationScopeMigrationResult {
    require(providerId > 0L)
    require(accountNamespace.isAccountPersonalizationNamespace())
    require(observedAt >= 0L)
    val target = PersonalizationScope(providerId, accountNamespace)
    requireActivePersonalizationProvider(target)
    val localScopes = listOf(
        PersonalizationScope(providerId, DEFAULT_PERSONALIZATION_PROFILE_ID),
        PersonalizationScope(providerId, dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE),
    ).distinct()

    val targetSnapshot = lastCompleteRecommendationSnapshot(target, observedAt)
    val sourceSnapshot = localScopes
        .mapNotNull { readCompleteRecommendationSnapshot(it, observedAt, validateActiveOwner = false) }
        .maxWithOrNull(compareBy<StoredRecommendationSnapshot> { it.snapshot.generatedAt }.thenBy { it.storedAt })
    val shouldCopySnapshot = sourceSnapshot != null && (
        targetSnapshot == null ||
            sourceSnapshot.snapshot.generatedAt > targetSnapshot.snapshot.generatedAt ||
            sourceSnapshot.snapshot.generatedAt == targetSnapshot.snapshot.generatedAt &&
            sourceSnapshot.storedAt > targetSnapshot.storedAt
        )
    if (shouldCopySnapshot) {
        checkNotNull(sourceSnapshot)
        replaceRecommendationSnapshot(
            sourceSnapshot.snapshot.copy(scope = target),
            storedAt = sourceSnapshot.storedAt,
        )
    }

    val db = writableDatabase
    var queued = 0
    db.personalizationTransaction {
        requireActivePersonalizationProvider(target)
        ensurePersonalizationProfile(target, observedAt)
        db.insertWithOnConflict(
            "personalization_profile_selection",
            null,
            ContentValues().apply {
                putScope(target)
                put("selected_at", observedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        ).requireInserted("Personalization profile selection")

        localScopes.forEach { source ->
            val migratedEventIds = linkedMapOf<String, String>()
            db.query(
                "personalization_interaction_outbox",
                null,
                "provider_id=? AND profile_id=?",
                source.args(),
                null,
                null,
                "id ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val original = cursor.pendingInteraction().event
                    val migratedId = migratedPersonalizationEventId(
                        accountNamespace,
                        source.profileId,
                        original.eventId,
                    )
                    migratedEventIds[original.eventId] = migratedId
                    val migrated = original.copy(scope = target, eventId = migratedId)
                    if (db.insertInteraction(migrated, observedAt) == InteractionEnqueueResult.INSERTED) {
                        queued += 1
                    }
                }
            }

            db.query(
                "recommendation_feedback",
                null,
                "provider_id=? AND profile_id=?",
                source.args(),
                null,
                null,
                "occurred_at ASC,id ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val originalEventId = cursor.string("event_id")
                    val migratedEventId = migratedEventIds[originalEventId]
                        ?: migratedPersonalizationEventId(accountNamespace, source.profileId, originalEventId)
                    val migratedUndoId = cursor.nullString("undoes_event_id")?.let { originalUndoId ->
                        migratedEventIds[originalUndoId]
                            ?: migratedPersonalizationEventId(accountNamespace, source.profileId, originalUndoId)
                    }
                    val migratedHash = db.query(
                        "personalization_interaction_outbox",
                        arrayOf("payload_hash"),
                        "provider_id=? AND profile_id=? AND event_id=?",
                        target.args(migratedEventId),
                        null,
                        null,
                        null,
                    ).use { hashCursor ->
                        if (hashCursor.moveToFirst()) hashCursor.getString(0) else cursor.string("payload_hash")
                    }
                    db.insertWithOnConflict(
                        "recommendation_feedback",
                        null,
                        ContentValues().apply {
                            putScope(target)
                            put("event_id", migratedEventId)
                            put("canonical_work_id", cursor.string("canonical_work_id"))
                            putNullable("delivery_id", cursor.nullString("delivery_id"))
                            put("feedback_type", cursor.string("feedback_type"))
                            putNullable("undoes_event_id", migratedUndoId)
                            put("occurred_at", cursor.long("occurred_at"))
                            put("payload_hash", migratedHash)
                        },
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
            }

            db.query(
                "recommendation_suppressions",
                null,
                "provider_id=? AND profile_id=?",
                source.args(),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val workId = cursor.string("canonical_work_id")
                    val suppressedAt = cursor.long("suppressed_at")
                    val targetSuppressedAt = db.query(
                        "recommendation_suppressions",
                        arrayOf("suppressed_at"),
                        "provider_id=? AND profile_id=? AND canonical_work_id=?",
                        target.args(workId),
                        null,
                        null,
                        null,
                    ).use { targetCursor ->
                        if (targetCursor.moveToFirst()) targetCursor.getLong(0) else null
                    }
                    if (targetSuppressedAt == null || suppressedAt >= targetSuppressedAt) {
                        val originalSourceId = cursor.string("source_event_id")
                        db.insertWithOnConflict(
                            "recommendation_suppressions",
                            null,
                            ContentValues().apply {
                                putScope(target)
                                put("canonical_work_id", workId)
                                put(
                                    "source_event_id",
                                    migratedEventIds[originalSourceId]
                                        ?: migratedPersonalizationEventId(
                                            accountNamespace,
                                            source.profileId,
                                            originalSourceId,
                                        ),
                                )
                                putNullable("delivery_id", cursor.nullString("delivery_id"))
                                put("suppressed_at", suppressedAt)
                            },
                            SQLiteDatabase.CONFLICT_REPLACE,
                        ).requireInserted("Recommendation suppression")
                    }
                }
            }
        }
    }
    val hasPending = pendingPersonalizationInteractions(target, limit = 1).isNotEmpty()
    return PersonalizationScopeMigrationResult(shouldCopySnapshot, queued, hasPending)
}

internal fun migratedPersonalizationEventId(
    accountNamespace: String,
    sourceProfileId: String,
    sourceEventId: String,
): String = stablePersonalizationEventId(
    "migrated",
    accountNamespace,
    sourceProfileId,
    sourceEventId,
)

fun IptvDatabase.recommendationAttributionForMedia(
    scope: PersonalizationScope,
    playableMediaId: String,
): RecommendationAttribution? {
    scope.validate()
    requireActivePersonalizationProvider(scope)
    playableMediaId.validateSafeIdentifier("Playable media id", MAX_ID_LENGTH)
    return readableDatabase.rawQuery(
        """
        SELECT i.item_id,i.delivery_id,i.canonical_work_id,i.offer_id,i.playable_media_id,
               h.snapshot_id,h.feed_revision,h.algorithm_version,
               COALESCE(NULLIF(i.source_section_id,''),i.section_id),
               COALESCE(i.source_row_index,s.position),i.rank
        FROM recommendation_items i
        JOIN recommendation_sections s
          ON s.provider_id=i.provider_id AND s.profile_id=i.profile_id AND s.section_id=i.section_id
        JOIN recommendation_snapshots h
          ON h.provider_id=i.provider_id AND h.profile_id=i.profile_id
        WHERE i.provider_id=? AND i.profile_id=? AND i.playable_media_id=? AND ${ownedProviderPredicate("i.provider_id")}
        ORDER BY s.position ASC,i.position ASC
        LIMIT 1
        """.trimIndent(),
        scope.args(playableMediaId),
    ).use { cursor ->
        if (!cursor.moveToFirst()) return null
        RecommendationAttribution(
            scope = scope,
            itemId = cursor.getString(0),
            deliveryId = cursor.getString(1),
            canonicalWorkId = cursor.getString(2),
            offerId = cursor.getString(3).takeIf(String::isNotBlank),
            playableMediaId = cursor.getString(4),
            snapshotId = cursor.getString(5),
            feedRevision = cursor.getString(6),
            algorithmVersion = cursor.getString(7),
            sectionId = cursor.getString(8),
            rowIndex = cursor.getInt(9),
            rank = cursor.getInt(10),
        )
    }
}

fun IptvDatabase.enqueuePersonalizationInteraction(
    event: PersonalizationInteractionEvent,
    createdAt: Long = System.currentTimeMillis(),
): InteractionEnqueueResult {
    event.validate()
    require(createdAt >= 0L) { "Event creation time cannot be negative" }
    return writableDatabase.personalizationTransaction {
        requireCapturedPersonalizationProvider(event.scope)
        ensurePersonalizationProfile(event.scope, createdAt)
        insertInteraction(event, createdAt)
    }
}

/**
 * Persists explicit feedback and its upload event together. Recommendation suppression never
 * updates media progress or the progress outbox.
 */
fun IptvDatabase.recordRecommendationFeedback(
    feedback: RecommendationFeedback,
    createdAt: Long = System.currentTimeMillis(),
): InteractionEnqueueResult {
    val feedbackType = feedback.event.type.toFeedbackType()
    val undoEventId = feedback.undoesEventId?.trim()?.takeIf(String::isNotEmpty)
    if (feedbackType == RecommendationFeedbackType.UNDO_FEEDBACK) {
        requireNotNull(undoEventId) { "Undo feedback must identify the event it reverses" }
        undoEventId.validateSafeIdentifier("Undo event id", MAX_ID_LENGTH)
    } else {
        require(undoEventId == null) { "Only undo feedback can identify a reversed event" }
    }
    val event = if (undoEventId == null) {
        feedback.event
    } else {
        feedback.event.copy(context = feedback.event.context + (UNDO_EVENT_CONTEXT_KEY to undoEventId))
    }
    event.validate()
    require(createdAt >= 0L) { "Feedback creation time cannot be negative" }
    val db = writableDatabase
    return db.personalizationTransaction {
        requireCapturedPersonalizationProvider(event.scope)
        ensurePersonalizationProfile(event.scope, createdAt)
        if (undoEventId != null) {
            val target = db.query(
                "recommendation_feedback",
                arrayOf("canonical_work_id", "feedback_type", "occurred_at"),
                "provider_id=? AND profile_id=? AND event_id=?",
                event.scope.args(undoEventId),
                null,
                null,
                null,
            ).use { cursor ->
                if (!cursor.moveToFirst()) null else UndoTarget(
                    canonicalWorkId = cursor.getString(0),
                    type = RecommendationFeedbackType.valueOf(cursor.getString(1)),
                    occurredAt = cursor.getLong(2),
                )
            }
            requireNotNull(target) { "Undo feedback must reference a locally persisted feedback event" }
            require(target.type == RecommendationFeedbackType.NOT_INTERESTED) {
                "Only Not interested feedback can be undone"
            }
            require(target.canonicalWorkId == event.canonicalWorkId) {
                "Undo feedback must target the same canonical work"
            }
            require(event.occurredAt >= target.occurredAt) {
                "Undo feedback cannot predate the feedback it reverses"
            }
        }
        val payloadHash = event.payloadHash()
        val enqueueResult = insertInteraction(event, createdAt, payloadHash)
        val existingFeedbackHash = db.query(
            "recommendation_feedback",
            arrayOf("payload_hash"),
            "provider_id=? AND profile_id=? AND event_id=?",
            event.scope.args(event.eventId),
            null,
            null,
            null,
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        when {
            existingFeedbackHash == null -> db.insertOrThrow(
                "recommendation_feedback",
                null,
                ContentValues().apply {
                    putScope(event.scope)
                    put("event_id", event.eventId)
                    put("canonical_work_id", event.canonicalWorkId)
                    putNullable("delivery_id", event.deliveryId)
                    put("feedback_type", feedbackType.name)
                    putNullable("undoes_event_id", undoEventId)
                    put("occurred_at", event.occurredAt)
                    put("payload_hash", payloadHash)
                },
            )
            existingFeedbackHash != payloadHash -> throw PersonalizationEventConflictException(event.eventId)
        }
        when (feedbackType) {
            RecommendationFeedbackType.NOT_INTERESTED -> db.applySuppression(event)
            RecommendationFeedbackType.UNDO_FEEDBACK -> db.delete(
                "recommendation_suppressions",
                "provider_id=? AND profile_id=? AND canonical_work_id=? AND source_event_id=?",
                event.scope.args(event.canonicalWorkId, checkNotNull(undoEventId)),
            )
            RecommendationFeedbackType.LOVED_IT,
            RecommendationFeedbackType.LIKED_IT,
            RecommendationFeedbackType.NOT_MY_THING,
            RecommendationFeedbackType.CLEAR_RATING,
            RecommendationFeedbackType.MORE_LIKE_THIS,
            RecommendationFeedbackType.ALREADY_WATCHED,
            -> Unit
        }
        enqueueResult
    }
}

fun IptvDatabase.recommendationFeedbackHistory(
    scope: PersonalizationScope,
    canonicalWorkId: String? = null,
): List<StoredRecommendationFeedback> {
    scope.validate()
    requireActivePersonalizationProvider(scope)
    canonicalWorkId?.validateSafeIdentifier("Canonical work id", MAX_ID_LENGTH)
    val selection = buildString {
        append("provider_id=? AND profile_id=? AND ${ownedProviderPredicate()}")
        if (canonicalWorkId != null) append(" AND canonical_work_id=?")
    }
    val args = if (canonicalWorkId == null) scope.args() else scope.args(canonicalWorkId)
    return readableDatabase.query(
        "recommendation_feedback",
        null,
        selection,
        args,
        null,
        null,
        "occurred_at ASC, id ASC",
    ).use { cursor ->
        generateSequence {
            if (!cursor.moveToNext()) return@generateSequence null
            StoredRecommendationFeedback(
                eventId = cursor.string("event_id"),
                canonicalWorkId = cursor.string("canonical_work_id"),
                deliveryId = cursor.nullString("delivery_id"),
                type = RecommendationFeedbackType.valueOf(cursor.string("feedback_type")),
                undoesEventId = cursor.nullString("undoes_event_id"),
                occurredAt = cursor.long("occurred_at"),
                payloadHash = cursor.string("payload_hash"),
            )
        }.toList()
    }
}

/** The same alias projection drives the button and local cached-feed suppression. */
fun IptvDatabase.contentRating(scope: PersonalizationScope, serverMediaId: String): ContentRating? {
    serverMediaId.validateSafeIdentifier("Playable media id", MAX_ID_LENGTH)
    val type = contentRatingOverrides(scope)["media:$serverMediaId"]
    return ContentRating.entries.firstOrNull { it.name == type?.name }
}

/** Loaded once per cached feed, so each recommendation needs only an in-memory lookup. */
fun IptvDatabase.contentRatingOverrides(scope: PersonalizationScope): Map<String, RecommendationFeedbackType> {
    scope.validate()
    requireActivePersonalizationProvider(scope)
    return readableDatabase.rawQuery(
        """
        SELECT feedback.canonical_work_id,event.playable_media_id,feedback.feedback_type,
               feedback.occurred_at,feedback.event_id,feedback.undoes_event_id
        FROM recommendation_feedback AS feedback
        JOIN personalization_interaction_outbox AS event
          ON event.provider_id=feedback.provider_id AND event.profile_id=feedback.profile_id
         AND event.event_id=feedback.event_id
        WHERE feedback.provider_id=? AND feedback.profile_id=?
        """.trimIndent(), scope.args(),
    ).use { cursor ->
        val signals = buildList {
            while (cursor.moveToNext()) add(ContentRatingSignal(
                cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(),
                RecommendationFeedbackType.valueOf(cursor.getString(2)), cursor.getLong(3),
                cursor.getString(4), cursor.getString(5),
            ))
        }
        resolveContentRatingOverrides(signals)
    }
}

fun IptvDatabase.recommendationSuppression(
    scope: PersonalizationScope,
    canonicalWorkId: String,
): RecommendationSuppression? {
    scope.validate()
    requireActivePersonalizationProvider(scope)
    canonicalWorkId.validateSafeIdentifier("Canonical work id", MAX_ID_LENGTH)
    return readableDatabase.query(
        "recommendation_suppressions",
        null,
        "provider_id=? AND profile_id=? AND canonical_work_id=? AND ${ownedProviderPredicate()}",
        scope.args(canonicalWorkId),
        null,
        null,
        null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) return null
        RecommendationSuppression(
            scope = scope,
            canonicalWorkId = cursor.string("canonical_work_id"),
            sourceEventId = cursor.string("source_event_id"),
            deliveryId = cursor.nullString("delivery_id"),
            suppressedAt = cursor.long("suppressed_at"),
        )
    }
}

/** Keep 30 days of acknowledged delivery receipts; never remove pending events or explicit feedback. */
fun IptvDatabase.pruneAcknowledgedPersonalizationInteractions(
    scope: PersonalizationScope,
    now: Long = System.currentTimeMillis(),
): Int {
    scope.validate()
    requireCapturedPersonalizationProvider(scope)
    val cutoff = (now - 30L * 24 * 60 * 60 * 1_000).coerceAtLeast(0L)
    return writableDatabase.delete(
        "personalization_interaction_outbox",
        "id IN (SELECT event.id FROM personalization_interaction_outbox AS event " +
            "WHERE event.provider_id=? AND event.profile_id=? AND event.state='ACKNOWLEDGED' " +
            "AND event.acknowledged_at<? AND NOT EXISTS (SELECT 1 FROM recommendation_feedback AS feedback " +
            "WHERE feedback.provider_id=event.provider_id AND feedback.profile_id=event.profile_id " +
            "AND feedback.event_id=event.event_id) ORDER BY event.id LIMIT 500)",
        scope.args(cutoff.toString()),
    )
}

fun IptvDatabase.pendingPersonalizationInteractions(
    scope: PersonalizationScope,
    limit: Int = 100,
    excludeEventIds: Set<String> = emptySet(),
): List<PendingPersonalizationInteraction> {
    scope.validate()
    requireCapturedPersonalizationProvider(scope)
    return readableDatabase.query(
        "personalization_interaction_outbox",
        null,
        "provider_id=? AND profile_id=? AND state='PENDING'" + accountSyncExcludedEventsClause(excludeEventIds),
        scope.args() + excludeEventIds,
        null,
        null,
        "id ASC",
        limit.coerceIn(1, 500).toString(),
    ).use { cursor ->
        generateSequence { if (cursor.moveToNext()) cursor.pendingInteraction() else null }.toList()
    }
}

fun IptvDatabase.acknowledgePersonalizationInteraction(
    interaction: PendingPersonalizationInteraction,
    acknowledgedAt: Long = System.currentTimeMillis(),
): Boolean {
    requireCapturedPersonalizationProvider(interaction.event.scope)
    require(acknowledgedAt >= 0L) { "Acknowledgement time cannot be negative" }
    return writableDatabase.update(
        "personalization_interaction_outbox",
        ContentValues().apply {
            put("state", OUTBOX_ACKNOWLEDGED)
            put("acknowledged_at", acknowledgedAt)
        },
        "id=? AND provider_id=? AND profile_id=? AND event_id=? AND payload_hash=? AND state='PENDING'",
        arrayOf(
            interaction.id.toString(),
            interaction.event.scope.providerId.toString(),
            interaction.event.scope.profileId,
            interaction.event.eventId,
            interaction.payloadHash,
        ),
    ) == 1
}

fun IptvDatabase.recordPersonalizationInteractionAttempt(
    interaction: PendingPersonalizationInteraction,
    attemptedAt: Long = System.currentTimeMillis(),
) {
    requireCapturedPersonalizationProvider(interaction.event.scope)
    require(attemptedAt >= 0L) { "Attempt time cannot be negative" }
    writableDatabase.execSQL(
        "UPDATE personalization_interaction_outbox " +
            "SET attempt_count=attempt_count+1,last_attempt_at=? " +
            "WHERE id=? AND provider_id=? AND profile_id=? AND event_id=? AND payload_hash=? AND state='PENDING'",
        arrayOf<Any>(attemptedAt, interaction.id, interaction.event.scope.providerId, interaction.event.scope.profileId, interaction.event.eventId, interaction.payloadHash),
    )
}

/** Replaces only the pending mutation for this account/media; rapid toggles converge on latest. */
internal fun SQLiteDatabase.replaceAccountFavoriteMutation(
    mutation: AccountFavoriteMutation,
    createdAt: Long = System.currentTimeMillis(),
) {
    mutation.validate()
    requireCapturedPersonalizationProvider(mutation.scope)
    require(createdAt >= 0L)
    delete(
        "account_favorite_outbox",
        "provider_id=? AND account_namespace=? AND media_id=?",
        arrayOf(mutation.scope.providerId.toString(), mutation.scope.profileId, mutation.mediaId),
    )
    insertOrThrow(
        "account_favorite_outbox",
        null,
        ContentValues().apply {
            put("provider_id", mutation.scope.providerId)
            put("account_namespace", mutation.scope.profileId)
            put("media_id", mutation.mediaId)
            put("server_media_id", mutation.serverMediaId)
            put("operation", mutation.operation.name)
            put("event_id", mutation.eventId)
            put("installation_id", mutation.installationId)
            put("session_id", mutation.sessionId)
            put("event_at", mutation.eventAt)
            put("created_at", createdAt)
        },
    )
}

internal fun IptvDatabase.pendingAccountFavoriteMutations(
    scope: PersonalizationScope,
    limit: Int = 100,
    excludeEventIds: Set<String> = emptySet(),
    prioritizeUnattempted: Boolean = false,
): List<PendingAccountFavoriteMutation> {
    scope.validate()
    requireCapturedPersonalizationProvider(scope)
    require(scope.profileId.isAccountPersonalizationNamespace())
    return readableDatabase.query(
        "account_favorite_outbox",
        null,
        "provider_id=? AND account_namespace=?" + accountSyncExcludedEventsClause(excludeEventIds),
        scope.args() + excludeEventIds,
        null,
        null,
        if (prioritizeUnattempted) "attempt_count ASC, id ASC" else "id ASC",
        limit.coerceIn(1, 500).toString(),
    ).use { cursor ->
        generateSequence {
            if (!cursor.moveToNext()) return@generateSequence null
            PendingAccountFavoriteMutation(
                id = cursor.long("id"),
                mutation = AccountFavoriteMutation(
                    scope = scope,
                    mediaId = cursor.string("media_id"),
                    serverMediaId = cursor.string("server_media_id"),
                    operation = AccountFavoriteOperation.valueOf(cursor.string("operation")),
                    eventId = cursor.string("event_id"),
                    installationId = cursor.string("installation_id"),
                    sessionId = cursor.string("session_id"),
                    eventAt = cursor.long("event_at"),
                ).also { it.validate() },
                attemptCount = cursor.int("attempt_count"),
            )
        }.toList()
    }
}

internal fun IptvDatabase.recordAccountFavoriteAttempt(
    pending: PendingAccountFavoriteMutation,
    attemptedAt: Long = System.currentTimeMillis(),
) {
    requireCapturedPersonalizationProvider(pending.mutation.scope)
    require(attemptedAt >= 0L)
    writableDatabase.execSQL(
        "UPDATE account_favorite_outbox SET attempt_count=attempt_count+1,last_attempt_at=? " +
            "WHERE id=? AND provider_id=? AND account_namespace=? AND event_id=?",
        arrayOf<Any>(
            attemptedAt,
            pending.id,
            pending.mutation.scope.providerId,
            pending.mutation.scope.profileId,
            pending.mutation.eventId,
        ),
    )
}

internal fun IptvDatabase.acknowledgeAccountFavoriteMutation(
    pending: PendingAccountFavoriteMutation,
): Boolean {
    requireCapturedPersonalizationProvider(pending.mutation.scope)
    return writableDatabase.delete(
        "account_favorite_outbox",
        "id=? AND provider_id=? AND account_namespace=? AND event_id=?",
        arrayOf(
            pending.id.toString(),
            pending.mutation.scope.providerId.toString(),
            pending.mutation.scope.profileId,
            pending.mutation.eventId,
        ),
    ) == 1
}

/** Seeds every currently-favorited catalog item without deleting or relabelling local state. */
internal fun IptvDatabase.queueCurrentFavoritesForAccount(
    providerId: Long,
    accountNamespace: String,
    installationId: String,
    sessionId: String,
    observedAt: Long = System.currentTimeMillis(),
    managedServerProviderId: Long? = null,
): Int {
    require(providerId > 0L && accountNamespace.isAccountPersonalizationNamespace())
    require(installationId.isNotBlank() && sessionId.isNotBlank() && observedAt >= 0L)
    val scope = PersonalizationScope(providerId, accountNamespace)
    val db = writableDatabase
    return db.personalizationTransaction {
        requireActivePersonalizationProvider(scope)
        ensurePersonalizationProfile(scope, observedAt)
        var queued = 0
        db.rawQuery(
            """
                SELECT media_user_state.media_id,media.metadata_json,media.id
                FROM media_user_state LEFT JOIN media ON media.id=media_user_state.media_id
                WHERE media_user_state.provider_id=? AND media_user_state.favorite!=0
                ORDER BY media_user_state.media_id
            """.trimIndent(),
            arrayOf(providerId.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val mediaId = cursor.getString(0)
                val serverMediaId = if (cursor.isNull(2)) {
                    uncachedAccountServerMediaId(
                        mediaId, providerId, managedServerProviderId,
                        dev.mohamed.openiptv.domain.ContentType.entries.toSet(),
                    )
                } else {
                    cursor.getString(1).serverMediaIdFromMetadata()
                } ?: continue
                val alreadyPending = db.rawQuery(
                    "SELECT 1 FROM account_favorite_outbox " +
                        "WHERE provider_id=? AND account_namespace=? AND media_id=? LIMIT 1",
                    arrayOf(providerId.toString(), accountNamespace, mediaId),
                ).use(Cursor::moveToFirst)
                if (alreadyPending) continue
                db.replaceAccountFavoriteMutation(
                    AccountFavoriteMutation(
                        scope = scope,
                        mediaId = mediaId,
                        serverMediaId = serverMediaId,
                        operation = AccountFavoriteOperation.PUT,
                        eventId = stablePersonalizationEventId(
                            "favorite-migrated",
                            accountNamespace,
                            providerId.toString(),
                            mediaId,
                            serverMediaId,
                        ),
                        installationId = installationId,
                        sessionId = sessionId,
                        eventAt = observedAt,
                    ),
                    createdAt = observedAt,
                )
                queued += 1
            }
        }
        queued
    }
}

/**
 * Applies the canonical account snapshot while preserving any newer local mutation still pending.
 * A capped response is additive only because absence cannot prove a remote removal.
 */
internal fun IptvDatabase.mergeRemoteAccountFavorites(
    providerId: Long,
    accountNamespace: String,
    serverMediaIds: Set<String>,
    complete: Boolean,
    expectedConfigurationRevision: Long,
    /**
     * Local rows that can carry [serverMediaIds] (the response's own media), when they cover every
     * id. Then only those rows and current favorites are read, not every row of the provider:
     * reading and parsing each row's metadata held the account and the database for 6-11 s on a
     * Fire TV to change a handful of favorites. Null reads every row.
     */
    candidateMediaIds: Set<String>? = null,
): Int {
    require(providerId > 0L && accountNamespace.isAccountPersonalizationNamespace())
    serverMediaIds.forEach { require(it.isValidFavoriteServerMediaId()) }
    val db = writableDatabase
    return db.personalizationTransaction {
        requireActivePersonalizationProvider(PersonalizationScope(providerId, accountNamespace))
        requireActivePersonalizationNamespace(providerId, accountNamespace)
        // Metadata admission releases the account monitor before this merge. Recheck the
        // captured source revision under this transaction so an intervening provider edit wins.
        requireProviderConfigurationRevision(providerId, expectedConfigurationRevision)
        val pendingLocalIds = db.rawQuery(
            "SELECT media_id FROM account_favorite_outbox WHERE provider_id=? AND account_namespace=?",
            arrayOf(providerId.toString(), accountNamespace),
        ).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        var changed = 0
        val visited: MutableSet<String>? = if (candidateMediaIds != null) hashSetOf() else null
        // Rows are applied as they are read; the full scan must never hold the provider in memory.
        fun mergeRows(selection: String, args: Array<String>) =
            db.query("media", arrayOf("id", "metadata_json", "favorite"), selection, args, null, null, "id ASC")
                .use { cursor ->
                    while (cursor.moveToNext()) {
                        val mediaId = cursor.getString(0)
                        if (visited?.add(mediaId) == false || mediaId in pendingLocalIds) continue
                        val serverMediaId = cursor.getString(1)?.serverMediaIdFromMetadata() ?: continue
                        val current = cursor.getInt(2) != 0
                        val desired = when {
                            serverMediaId in serverMediaIds -> true
                            complete -> false
                            else -> current
                        }
                        if (desired == current) continue
                        val favorite = if (desired) 1 else 0
                        db.execSQL("UPDATE media SET favorite=? WHERE id=?", arrayOf<Any>(favorite, mediaId))
                        db.execSQL(
                            "UPDATE media_user_state SET favorite=? WHERE media_id=?",
                            arrayOf<Any>(favorite, mediaId),
                        )
                        changed += 1
                    }
                }
        if (candidateMediaIds == null) {
            mergeRows("provider_id=?", arrayOf(providerId.toString()))
        } else {
            mergeRows("provider_id=? AND favorite=1", arrayOf(providerId.toString()))
            candidateMediaIds.chunked(FAVORITE_CANDIDATE_CHUNK).forEach { chunk ->
                mergeRows(
                    "provider_id=? AND id IN (" + chunk.joinToString(",") { "?" } + ")",
                    (listOf(providerId.toString()) + chunk).toTypedArray(),
                )
            }
        }
        changed
    }
}

/** Clears stale WorkManager claims and returns every scope that still has pending work. */
fun IptvDatabase.recoverPersonalizationSyncSchedules(
    now: Long = System.currentTimeMillis(),
): List<PersonalizationSyncKey> {
    require(now >= 0L) { "Recovery time cannot be negative" }
    val db = writableDatabase
    return db.personalizationTransaction {
        db.delete("personalization_sync_schedule", null, null)
        db.rawQuery(
            "SELECT pending.provider_id,pending.profile_id FROM (" +
            "SELECT provider_id,profile_id FROM personalization_interaction_outbox WHERE state='PENDING' " +
                "UNION SELECT provider_id,account_namespace FROM account_favorite_outbox " +
                "UNION SELECT provider_id,account_namespace FROM hidden_channel_outbox " +
                "UNION SELECT outbox.provider_id,outbox.account_namespace " +
                "FROM subtitle_preference_outbox AS outbox " +
                "JOIN providers ON providers.id=outbox.provider_id " +
                "LEFT JOIN subtitle_preference_sync_state AS sync_state " +
                "ON sync_state.provider_id=outbox.provider_id " +
                "AND sync_state.account_namespace=outbox.account_namespace " +
                "AND sync_state.configuration_revision=providers.configuration_revision " +
                "WHERE sync_state.provider_id IS NULL OR sync_state.unavailable_until<=? " +
                ") AS pending WHERE ${personalizationProviderOwnerPredicate("pending.provider_id", "pending.profile_id")} " +
                "ORDER BY pending.provider_id,pending.profile_id",
            arrayOf(now.toString()),
        ).use { cursor ->
            generateSequence {
                if (!cursor.moveToNext()) return@generateSequence null
                PersonalizationSyncKey(PersonalizationScope(cursor.getLong(0), cursor.getString(1)))
            }.toList()
        }
    }
}

fun IptvDatabase.claimPersonalizationSyncSchedule(
    scope: PersonalizationScope,
    replace: Boolean = false,
    scheduledAt: Long = System.currentTimeMillis(),
): Boolean {
    scope.validate()
    requireCapturedPersonalizationProvider(scope)
    require(scheduledAt >= 0L) { "Schedule time cannot be negative" }
    val db = writableDatabase
    return db.personalizationTransaction {
        ensurePersonalizationProfile(scope, scheduledAt)
        if (replace) db.delete(
            "personalization_sync_schedule",
            "provider_id=? AND profile_id=?",
            scope.args(),
        )
        db.insertWithOnConflict(
            "personalization_sync_schedule",
            null,
            ContentValues().apply {
                putScope(scope)
                put("scheduled_at", scheduledAt)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }
}

fun IptvDatabase.completePersonalizationSyncSchedule(
    scope: PersonalizationScope,
    scheduledAt: Long = System.currentTimeMillis(),
): Boolean {
    scope.validate()
    requireCapturedPersonalizationProvider(scope)
    require(scheduledAt >= 0L) { "Schedule time cannot be negative" }
    val db = writableDatabase
    return db.personalizationTransaction {
        db.delete(
            "personalization_sync_schedule",
            "provider_id=? AND profile_id=?",
            scope.args(),
        )
        val hasPending = db.rawQuery(
            "SELECT 1 FROM personalization_interaction_outbox " +
                "WHERE provider_id=? AND profile_id=? AND state='PENDING' " +
                "UNION ALL SELECT 1 FROM account_favorite_outbox " +
                "WHERE provider_id=? AND account_namespace=? " +
                "UNION ALL SELECT 1 FROM hidden_channel_outbox " +
                "WHERE provider_id=? AND account_namespace=? " +
            "UNION ALL SELECT 1 FROM subtitle_preference_outbox " +
                "WHERE provider_id=? AND account_namespace=? " +
                "AND NOT EXISTS (" +
                "SELECT 1 FROM subtitle_preference_sync_state AS sync_state " +
                "JOIN providers ON providers.id=sync_state.provider_id " +
                "WHERE sync_state.provider_id=subtitle_preference_outbox.provider_id " +
                "AND sync_state.account_namespace=subtitle_preference_outbox.account_namespace " +
                "AND sync_state.configuration_revision=providers.configuration_revision " +
                "AND sync_state.unavailable_until>?" +
                ") LIMIT 1",
            arrayOf(
                scope.providerId.toString(),
                scope.profileId,
                scope.providerId.toString(),
                scope.profileId,
                scope.providerId.toString(),
                scope.profileId,
                scope.providerId.toString(),
                scope.profileId,
                scheduledAt.toString(),
            ),
        ).use(Cursor::moveToFirst)
        hasPending && db.insertWithOnConflict(
            "personalization_sync_schedule",
            null,
            ContentValues().apply {
                putScope(scope)
                put("scheduled_at", scheduledAt)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }
}

private fun SQLiteDatabase.ensurePersonalizationProfile(scope: PersonalizationScope, observedAt: Long) {
    requireCapturedPersonalizationProvider(scope)
    insertWithOnConflict(
        "personalization_profiles",
        null,
        ContentValues().apply {
            putScope(scope)
            put("created_at", observedAt)
            put("last_seen_at", observedAt)
        },
        SQLiteDatabase.CONFLICT_IGNORE,
    )
    execSQL(
        "UPDATE personalization_profiles SET last_seen_at=MAX(last_seen_at,?) " +
            "WHERE provider_id=? AND profile_id=?",
        arrayOf<Any>(observedAt, scope.providerId, scope.profileId),
    )
}

private fun SQLiteDatabase.insertInteraction(
    event: PersonalizationInteractionEvent,
    createdAt: Long,
    payloadHash: String = event.payloadHash(),
): InteractionEnqueueResult {
    requireCapturedPersonalizationProvider(event.scope)
    val existingHash = query(
        "personalization_interaction_outbox",
        arrayOf("payload_hash"),
        "provider_id=? AND profile_id=? AND event_id=?",
        event.scope.args(event.eventId),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    if (existingHash != null) {
        if (existingHash != payloadHash) throw PersonalizationEventConflictException(event.eventId)
        return InteractionEnqueueResult.ALREADY_PRESENT
    }
    insertOrThrow(
        "personalization_interaction_outbox",
        null,
        ContentValues().apply {
            putScope(event.scope)
            put("event_id", event.eventId)
            put("installation_id", event.installationId)
            put("session_id", event.sessionId)
            put("canonical_work_id", event.canonicalWorkId)
            putNullable("playable_media_id", event.playableMediaId)
            putNullable("delivery_id", event.deliveryId)
            putNullable("snapshot_id", event.snapshotId)
            putNullable("feed_revision", event.feedRevision)
            putNullable("algorithm_version", event.algorithmVersion)
            putNullable("section_id", event.sectionId)
            event.rank?.let { put("rank", it) } ?: putNull("rank")
            put("event_type", event.type.name)
            put("occurred_at", event.occurredAt)
            put("context_json", event.context.encodeStringMap())
            put("payload_hash", payloadHash)
            put("state", OUTBOX_PENDING)
            put("created_at", createdAt)
        },
    )
    return InteractionEnqueueResult.INSERTED
}

private fun SQLiteDatabase.applySuppression(event: PersonalizationInteractionEvent) {
    val existing = query(
        "recommendation_suppressions",
        arrayOf("suppressed_at"),
        "provider_id=? AND profile_id=? AND canonical_work_id=?",
        event.scope.args(event.canonicalWorkId),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
    if (existing != null && existing > event.occurredAt) return
    insertWithOnConflict(
        "recommendation_suppressions",
        null,
        ContentValues().apply {
            putScope(event.scope)
            put("canonical_work_id", event.canonicalWorkId)
            put("source_event_id", event.eventId)
            putNullable("delivery_id", event.deliveryId)
            put("suppressed_at", event.occurredAt)
        },
        SQLiteDatabase.CONFLICT_REPLACE,
    ).requireInserted("Recommendation suppression")
}

private fun Cursor.recommendationItem(): CachedRecommendationItem = CachedRecommendationItem(
    itemId = string("item_id"),
    deliveryId = string("delivery_id"),
    canonicalWorkId = string("canonical_work_id"),
    offerId = string("offer_id"),
    playableMediaId = string("playable_media_id"),
    rank = int("rank"),
    reasonCode = RecommendationReasonCode.valueOf(string("reason_code")),
    reasonParameters = string("reason_parameters_json").decodeStringMap(),
    allowedActions = string("allowed_actions_json").decodeStringList()
        .mapTo(linkedSetOf(), RecommendationAction::valueOf),
    sourceSectionId = string("source_section_id"),
    sourceRowIndex = nullInt("source_row_index"),
)

private fun Cursor.pendingInteraction(): PendingPersonalizationInteraction {
    val scope = PersonalizationScope(long("provider_id"), string("profile_id"))
    return PendingPersonalizationInteraction(
        id = long("id"),
        event = PersonalizationInteractionEvent(
            scope = scope,
            eventId = string("event_id"),
            installationId = string("installation_id"),
            sessionId = string("session_id"),
            canonicalWorkId = string("canonical_work_id"),
            playableMediaId = nullString("playable_media_id"),
            deliveryId = nullString("delivery_id"),
            snapshotId = nullString("snapshot_id"),
            feedRevision = nullString("feed_revision"),
            algorithmVersion = nullString("algorithm_version"),
            sectionId = nullString("section_id"),
            rank = nullInt("rank"),
            type = PersonalizationInteractionType.valueOf(string("event_type")),
            occurredAt = long("occurred_at"),
            context = string("context_json").decodeStringMap(),
        ),
        payloadHash = string("payload_hash"),
        attemptCount = int("attempt_count"),
    )
}

private fun PersonalizationScope.validate() {
    require(providerId > 0L) { "Provider id must be positive" }
    profileId.validateSafeIdentifier("Profile id", MAX_ID_LENGTH)
}

private fun CachedRecommendationSnapshot.validate() {
    scope.validate()
    snapshotId.validateSafeIdentifier("Snapshot id", MAX_ID_LENGTH)
    feedRevision.validateSafeIdentifier("Feed revision", MAX_ID_LENGTH)
    algorithmVersion.validateSafeIdentifier("Algorithm version", MAX_ID_LENGTH)
    require(generatedAt >= 0L) { "Snapshot generation time cannot be negative" }
    require(expiresAt > generatedAt) { "Snapshot expiry must be after generation" }
    require(sections.size <= MAX_SECTIONS) { "Snapshot has too many sections" }
    val sectionIds = mutableSetOf<String>()
    sections.forEach { section ->
        // A work can appear in a primary, genre and locale shelf. Only duplicates *within*
        // one shelf violate the wire contract (and the section-scoped unique index).
        val itemIds = mutableSetOf<String>()
        val canonicalWorkIds = mutableSetOf<String>()
        section.sectionId.validateSafeIdentifier("Section id", MAX_ID_LENGTH)
        require(sectionIds.add(section.sectionId)) { "Snapshot contains duplicate section '${section.sectionId}'" }
        section.title.validateSafeText("Section title", MAX_TITLE_LENGTH)
        section.nextCursor?.validateSafeIdentifier("Recommendation cursor", 2048)
        section.semantic?.let {
            it.dimension.validateSafeIdentifier("Semantic dimension", MAX_ID_LENGTH)
            it.value.validateSafeText("Semantic value", MAX_TITLE_LENGTH)
        }
        require(section.items.size <= MAX_ITEMS_PER_SECTION) { "Recommendation section has too many items" }
        section.items.forEach { item ->
            item.itemId.validateSafeIdentifier("Recommendation item id", MAX_ID_LENGTH)
            require(itemIds.add(item.itemId)) { "Snapshot contains duplicate item '${item.itemId}'" }
            item.deliveryId.validateSafeIdentifier("Delivery id", MAX_ID_LENGTH)
            item.canonicalWorkId.validateSafeIdentifier("Canonical work id", MAX_ID_LENGTH)
            item.offerId.takeIf(String::isNotBlank)?.validateSafeIdentifier("Offer id", MAX_ID_LENGTH)
            require(canonicalWorkIds.add(item.canonicalWorkId)) {
                "Snapshot contains duplicate canonical work '${item.canonicalWorkId}'"
            }
            item.playableMediaId.validateSafeIdentifier("Playable media id", MAX_ID_LENGTH)
            item.sourceSectionId.takeIf(String::isNotBlank)?.validateSafeIdentifier("Source section", MAX_ID_LENGTH)
            require(item.sourceRowIndex == null || item.sourceRowIndex >= 0)
            require(item.rank >= 0) { "Recommendation rank cannot be negative" }
            item.reasonParameters.validateSafeMap("Reason parameters")
        }
    }
}

private fun PersonalizationInteractionEvent.validate() {
    scope.validate()
    eventId.validateSafeIdentifier("Event id", MAX_ID_LENGTH)
    installationId.validateSafeIdentifier("Installation id", MAX_ID_LENGTH)
    sessionId.validateSafeIdentifier("Session id", MAX_ID_LENGTH)
    if (canonicalWorkId.isBlank()) {
        require(!playableMediaId.isNullOrBlank()) {
            "Content interactions require a canonical work or playable media target"
        }
    } else {
        canonicalWorkId.validateSafeIdentifier("Canonical work id", MAX_ID_LENGTH)
    }
    playableMediaId?.validateSafeIdentifier("Playable media id", MAX_ID_LENGTH)
    deliveryId?.validateSafeIdentifier("Delivery id", MAX_ID_LENGTH)
    snapshotId?.validateSafeIdentifier("Snapshot id", MAX_ID_LENGTH)
    feedRevision?.validateSafeIdentifier("Feed revision", MAX_ID_LENGTH)
    algorithmVersion?.validateSafeIdentifier("Algorithm version", MAX_ID_LENGTH)
    sectionId?.validateSafeIdentifier("Section id", MAX_ID_LENGTH)
    require(rank == null || rank >= 0) { "Interaction rank cannot be negative" }
    require(occurredAt >= 0L) { "Interaction time cannot be negative" }
    context.validateSafeMap("Interaction context")
}

private fun Map<String, String>.validateSafeMap(label: String) {
    require(size <= MAX_CONTEXT_ENTRIES) { "$label has too many values" }
    forEach { (key, value) ->
        key.validateSafeMapKey(label)
        value.validateSafeText("$label value", MAX_CONTEXT_VALUE_LENGTH)
    }
}

private fun String.validateSafeMapKey(label: String) {
    validateSafeIdentifier("$label key", MAX_CONTEXT_KEY_LENGTH)
    val normalized = lowercase(Locale.US).replace('-', '_')
    require(BLOCKED_PAYLOAD_KEY_PARTS.none { it in normalized }) {
        "$label cannot contain credentials, headers, tokens, or URLs"
    }
}

private fun String.validateSafeIdentifier(label: String, maxLength: Int) {
    require(isNotBlank()) { "$label cannot be blank" }
    require(length <= maxLength) { "$label is too long" }
    require(none(Char::isISOControl)) { "$label contains control characters" }
    require(!containsSensitivePayload()) { "$label cannot contain a URL or authorization value" }
}

private fun String.validateSafeText(label: String, maxLength: Int) {
    require(length <= maxLength) { "$label is too long" }
    require(none { it == '\u0000' }) { "$label contains a null character" }
    require(!containsSensitivePayload()) { "$label cannot contain a URL or authorization value" }
}

private fun String.containsSensitivePayload(): Boolean {
    val normalized = trim().lowercase(Locale.US)
    return "://" in normalized ||
        normalized.startsWith("www.") ||
        AUTHORIZATION_VALUE.containsMatchIn(trim()) ||
        SENSITIVE_ASSIGNMENT.containsMatchIn(trim())
}

private fun PersonalizationInteractionEvent.payloadHash(): String {
    val canonical = buildString {
        appendHashField(scope.providerId.toString())
        appendHashField(scope.profileId)
        appendHashField(eventId)
        appendHashField(installationId)
        appendHashField(sessionId)
        appendHashField(canonicalWorkId)
        appendHashField(playableMediaId.orEmpty())
        appendHashField(deliveryId.orEmpty())
        appendHashField(snapshotId.orEmpty())
        appendHashField(feedRevision.orEmpty())
        appendHashField(algorithmVersion.orEmpty())
        appendHashField(sectionId.orEmpty())
        appendHashField(rank?.toString().orEmpty())
        appendHashField(type.name)
        appendHashField(occurredAt.toString())
        context.toSortedMap().forEach { (key, value) ->
            appendHashField(key)
            appendHashField(value)
        }
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(Locale.US, byte.toInt() and 0xff) }
}

private fun StringBuilder.appendHashField(value: String) {
    append(value.length).append(':').append(value).append('|')
}

private fun PersonalizationInteractionType.toFeedbackType(): RecommendationFeedbackType = when (this) {
    PersonalizationInteractionType.LOVED_IT -> RecommendationFeedbackType.LOVED_IT
    PersonalizationInteractionType.LIKED_IT -> RecommendationFeedbackType.LIKED_IT
    PersonalizationInteractionType.NOT_MY_THING -> RecommendationFeedbackType.NOT_MY_THING
    PersonalizationInteractionType.CLEAR_RATING -> RecommendationFeedbackType.CLEAR_RATING
    PersonalizationInteractionType.MORE_LIKE_THIS -> RecommendationFeedbackType.MORE_LIKE_THIS
    PersonalizationInteractionType.NOT_INTERESTED -> RecommendationFeedbackType.NOT_INTERESTED
    PersonalizationInteractionType.UNDO_FEEDBACK -> RecommendationFeedbackType.UNDO_FEEDBACK
    PersonalizationInteractionType.ALREADY_WATCHED -> RecommendationFeedbackType.ALREADY_WATCHED
    else -> throw IllegalArgumentException("$this is not an explicit recommendation feedback event")
}

private fun Map<String, String>.encodeStringMap(): String = JSONObject().also { json ->
    toSortedMap().forEach { (key, value) -> json.put(key, value) }
}.toString()

private fun String.decodeStringMap(): Map<String, String> = runCatching {
    val json = JSONObject(this)
    buildMap { json.keys().forEach { key -> put(key, json.getString(key)) } }
}.getOrDefault(emptyMap())

private fun List<String>.encodeStringList(): String = JSONArray().also { json -> forEach(json::put) }.toString()

private fun String.decodeStringList(): List<String> = runCatching {
    val json = JSONArray(this)
    List(json.length()) { index -> json.getString(index) }
}.getOrDefault(emptyList())

private fun AccountFavoriteMutation.validate() {
    scope.validate()
    require(scope.profileId.isAccountPersonalizationNamespace())
    require(mediaId.isNotBlank() && mediaId.length <= MAX_ID_LENGTH)
    require(serverMediaId.isValidFavoriteServerMediaId())
    require(eventId.isNotBlank() && eventId.length <= 128)
    require(installationId.isNotBlank() && installationId.length <= 128)
    require(sessionId.isNotBlank() && sessionId.length <= 128)
    require(eventAt >= 0L)
}

private fun String.isValidFavoriteServerMediaId(): Boolean =
    isNotBlank() && length <= MAX_ID_LENGTH && '/' !in this && '\\' !in this &&
        none { it.code < 0x20 || it.code == 0x7f }

private fun String.serverMediaIdFromMetadata(): String? = runCatching {
    JSONObject(this).optString("openiptv:server_id").trim()
        .takeIf(String::isValidFavoriteServerMediaId)
}.getOrNull()

private inline fun <T> SQLiteDatabase.personalizationTransaction(block: SQLiteDatabase.() -> T): T {
    beginTransaction()
    return try {
        val result = block()
        setTransactionSuccessful()
        result
    } finally {
        endTransaction()
    }
}

/** onUpgrade already owns a transaction; direct callers still receive an atomic schema install. */
private inline fun <T> SQLiteDatabase.personalizationSchemaTransaction(block: SQLiteDatabase.() -> T): T {
    if (inTransaction()) return block()
    return personalizationTransaction(block)
}

internal fun SQLiteDatabase.createRecommendationDeliveryIndex() {
    // One server delivery identifies the complete snapshot; item_id disambiguates cards within it.
    execSQL(
        "CREATE INDEX IF NOT EXISTS recommendation_items_delivery " +
            "ON recommendation_items(provider_id, profile_id, delivery_id, item_id)",
    )
}

internal fun SQLiteDatabase.upgradeRecommendationDeliveryIndex() {
    execSQL("DROP INDEX IF EXISTS recommendation_items_delivery")
    createRecommendationDeliveryIndex()
}

/** Removes the v12 global event-id constraints without losing durable attempts or feedback. */
internal fun SQLiteDatabase.upgradeAccountScopedPersonalizationEvents() {
    val hasOutbox = hasPersonalizationTable("personalization_interaction_outbox")
    val hasFeedback = hasPersonalizationTable("recommendation_feedback")
    if (!hasOutbox && !hasFeedback) return
    execSQL("DROP INDEX IF EXISTS personalization_outbox_pending")
    execSQL("DROP INDEX IF EXISTS recommendation_feedback_work_time")
    if (hasOutbox) {
        execSQL("ALTER TABLE personalization_interaction_outbox RENAME TO personalization_interaction_outbox_v12")
    }
    if (hasFeedback) {
        execSQL("ALTER TABLE recommendation_feedback RENAME TO recommendation_feedback_v12")
    }
    createPersonalizationPersistenceTables()
    if (hasOutbox) {
        execSQL(
            """
            INSERT INTO personalization_interaction_outbox(
                id,provider_id,profile_id,event_id,installation_id,session_id,canonical_work_id,
                playable_media_id,delivery_id,snapshot_id,feed_revision,algorithm_version,section_id,
                rank,event_type,occurred_at,context_json,payload_hash,state,attempt_count,last_attempt_at,
                acknowledged_at,created_at
            )
            SELECT id,provider_id,profile_id,event_id,installation_id,session_id,canonical_work_id,
                   playable_media_id,delivery_id,snapshot_id,feed_revision,algorithm_version,section_id,
                   rank,event_type,occurred_at,context_json,payload_hash,state,attempt_count,last_attempt_at,
                   acknowledged_at,created_at
            FROM personalization_interaction_outbox_v12
            """.trimIndent(),
        )
        execSQL("DROP TABLE personalization_interaction_outbox_v12")
    }
    if (hasFeedback) {
        execSQL(
            """
            INSERT INTO recommendation_feedback(
                id,provider_id,profile_id,event_id,canonical_work_id,delivery_id,feedback_type,
                undoes_event_id,occurred_at,payload_hash
            )
            SELECT id,provider_id,profile_id,event_id,canonical_work_id,delivery_id,feedback_type,
                   undoes_event_id,occurred_at,payload_hash
            FROM recommendation_feedback_v12
            """.trimIndent(),
        )
        execSQL("DROP TABLE recommendation_feedback_v12")
    }
}

/** Keeps a pre-account `default` cache visible in the local-only legacy namespace offline. */
internal fun SQLiteDatabase.seedLegacyRecommendationCacheFromDefault() {
    if (
        !hasPersonalizationTable("recommendation_snapshots") ||
        !hasPersonalizationTable("personalization_profiles")
    ) return
    execSQL("DROP TABLE IF EXISTS legacy_snapshot_seed")
    execSQL(
        """
        CREATE TEMP TABLE legacy_snapshot_seed AS
        SELECT source.provider_id
        FROM recommendation_snapshots source
        WHERE source.profile_id=?
          AND NOT EXISTS(
              SELECT 1 FROM recommendation_snapshots target
              WHERE target.provider_id=source.provider_id AND target.profile_id=?
          )
        """.trimIndent(),
        arrayOf(DEFAULT_PERSONALIZATION_PROFILE_ID, dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE),
    )
    execSQL(
        """
        INSERT OR IGNORE INTO personalization_profiles(provider_id,profile_id,created_at,last_seen_at)
        SELECT source.provider_id,?,source.created_at,source.last_seen_at
        FROM personalization_profiles source
        JOIN legacy_snapshot_seed seed ON seed.provider_id=source.provider_id
        WHERE source.profile_id=?
        """.trimIndent(),
        arrayOf(dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, DEFAULT_PERSONALIZATION_PROFILE_ID),
    )
    execSQL(
        """
        INSERT INTO recommendation_snapshots(
            provider_id,profile_id,snapshot_id,feed_revision,algorithm_version,
            generated_at,expires_at,stored_at
        )
        SELECT source.provider_id,?,source.snapshot_id,source.feed_revision,source.algorithm_version,
               source.generated_at,source.expires_at,source.stored_at
        FROM recommendation_snapshots source
        JOIN legacy_snapshot_seed seed ON seed.provider_id=source.provider_id
        WHERE source.profile_id=?
        """.trimIndent(),
        arrayOf(dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, DEFAULT_PERSONALIZATION_PROFILE_ID),
    )
    execSQL(
        """
        INSERT INTO recommendation_sections(provider_id,profile_id,section_id,title,position)
        SELECT source.provider_id,?,source.section_id,source.title,source.position
        FROM recommendation_sections source
        JOIN legacy_snapshot_seed seed ON seed.provider_id=source.provider_id
        WHERE source.profile_id=?
        """.trimIndent(),
        arrayOf(dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, DEFAULT_PERSONALIZATION_PROFILE_ID),
    )
    execSQL(
        """
        INSERT INTO recommendation_items(
            provider_id,profile_id,section_id,item_id,delivery_id,canonical_work_id,offer_id,
            playable_media_id,position,rank,reason_code,reason_parameters_json,allowed_actions_json
        )
        SELECT source.provider_id,?,source.section_id,source.item_id,source.delivery_id,
               source.canonical_work_id,source.offer_id,source.playable_media_id,source.position,
               source.rank,source.reason_code,source.reason_parameters_json,source.allowed_actions_json
        FROM recommendation_items source
        JOIN legacy_snapshot_seed seed ON seed.provider_id=source.provider_id
        WHERE source.profile_id=?
        """.trimIndent(),
        arrayOf(dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE, DEFAULT_PERSONALIZATION_PROFILE_ID),
    )
    if (hasPersonalizationTable("recommendation_feedback")) {
        execSQL(
            """
            INSERT OR IGNORE INTO recommendation_feedback(
                provider_id,profile_id,event_id,canonical_work_id,delivery_id,feedback_type,
                undoes_event_id,occurred_at,payload_hash
            )
            SELECT source.provider_id,?,source.event_id,source.canonical_work_id,source.delivery_id,
                   source.feedback_type,source.undoes_event_id,source.occurred_at,source.payload_hash
            FROM recommendation_feedback source
            JOIN legacy_snapshot_seed seed ON seed.provider_id=source.provider_id
            WHERE source.profile_id=?
            """.trimIndent(),
            arrayOf(
                dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE,
                DEFAULT_PERSONALIZATION_PROFILE_ID,
            ),
        )
    }
    if (hasPersonalizationTable("recommendation_suppressions")) {
        execSQL(
            """
            INSERT OR REPLACE INTO recommendation_suppressions(
                provider_id,profile_id,canonical_work_id,source_event_id,delivery_id,suppressed_at
            )
            SELECT source.provider_id,?,source.canonical_work_id,source.source_event_id,
                   source.delivery_id,source.suppressed_at
            FROM recommendation_suppressions source
            JOIN legacy_snapshot_seed seed ON seed.provider_id=source.provider_id
            WHERE source.profile_id=?
            """.trimIndent(),
            arrayOf(
                dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE,
                DEFAULT_PERSONALIZATION_PROFILE_ID,
            ),
        )
    }
    execSQL(
        """
        UPDATE personalization_profile_selection
        SET profile_id=?,selected_at=MAX(selected_at,(
            SELECT last_seen_at FROM personalization_profiles
            WHERE provider_id=personalization_profile_selection.provider_id AND profile_id=?
        ))
        WHERE profile_id=? AND provider_id IN (SELECT provider_id FROM legacy_snapshot_seed)
        """.trimIndent(),
        arrayOf(
            dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE,
            dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE,
            DEFAULT_PERSONALIZATION_PROFILE_ID,
        ),
    )
    execSQL("DROP TABLE legacy_snapshot_seed")
}

private fun SQLiteDatabase.hasPersonalizationTable(name: String): Boolean = rawQuery(
    "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
    arrayOf(name),
).use(Cursor::moveToFirst)

private fun ContentValues.putScope(scope: PersonalizationScope) {
    put("provider_id", scope.providerId)
    put("profile_id", scope.profileId)
}

private fun ContentValues.putNullable(key: String, value: String?) {
    if (value == null) putNull(key) else put(key, value)
}

private fun PersonalizationScope.args(vararg tail: String): Array<String> =
    arrayOf(providerId.toString(), profileId, *tail)

private fun Long.requireInserted(label: String) {
    check(this != -1L) { "$label could not be persisted" }
}

private fun Cursor.column(name: String): Int = getColumnIndexOrThrow(name)
private fun Cursor.string(name: String): String = getString(column(name)) ?: ""
private fun Cursor.nullString(name: String): String? = column(name).let { if (isNull(it)) null else getString(it) }
private fun Cursor.long(name: String): Long = getLong(column(name))
private fun Cursor.int(name: String): Int = getInt(column(name))
private fun Cursor.nullInt(name: String): Int? = column(name).let { if (isNull(it)) null else getInt(it) }

private fun Cursor.recommendationSnapshotHeader() = SnapshotHeader(
    snapshotId = string("snapshot_id"),
    feedRevision = string("feed_revision"),
    algorithmVersion = string("algorithm_version"),
    generatedAt = long("generated_at"),
    expiresAt = long("expires_at"),
    storedAt = long("stored_at"),
    sectionCount = int("cached_section_count"),
    itemCount = int("cached_item_count"),
)

private data class SnapshotHeader(
    val snapshotId: String,
    val feedRevision: String,
    val algorithmVersion: String,
    val generatedAt: Long,
    val expiresAt: Long,
    val storedAt: Long,
    val sectionCount: Int,
    val itemCount: Int,
)

private data class UndoTarget(
    val canonicalWorkId: String,
    val type: RecommendationFeedbackType,
    val occurredAt: Long,
)

private const val OUTBOX_PENDING = "PENDING"
private const val OUTBOX_ACKNOWLEDGED = "ACKNOWLEDGED"
private const val UNDO_EVENT_CONTEXT_KEY = "undo_event_id"
private const val MAX_ID_LENGTH = 512
private const val MAX_TITLE_LENGTH = 500
private const val MAX_CONTEXT_ENTRIES = 32
private const val MAX_CONTEXT_KEY_LENGTH = 64
private const val MAX_CONTEXT_VALUE_LENGTH = 1_000
private const val MAX_SECTIONS = 48
private const val MAX_ITEMS_PER_SECTION = 100
private val BLOCKED_PAYLOAD_KEY_PARTS = setOf(
    "authorization",
    "auth_header",
    "bearer",
    "cookie",
    "credential",
    "header",
    "password",
    "secret",
    "stream_url",
    "token",
    "uri",
    "url",
)
private val AUTHORIZATION_VALUE = Regex("(?i)\\b(?:bearer|basic)\\s+[a-z0-9+/=_-]{12,}")
private val SENSITIVE_ASSIGNMENT = Regex(
    "(?i)\\b(?:authorization|access[_-]?token|cookie|password|secret|stream[_-]?(?:url|uri)|token)" +
        "\\s*[\"']?\\s*[:=]",
)

private const val FAVORITE_CANDIDATE_CHUNK = 400
