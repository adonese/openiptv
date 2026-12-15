package dev.mohamed.openiptv.domain

import org.json.JSONArray
import org.json.JSONObject

internal const val CATALOG_EXACT_WORK_CONTEXT = "openiptv:exact_work_context"
internal const val LOCAL_EXACT_WORK_ROOT_IDS = "openiptv:local_exact_work_root_ids"
internal const val CATALOG_EXACT_WORK_CONFIGURATION_REVISION = "openiptv:exact_work_configuration_revision"

/** Current catalog denial evidence. Witnesses never change the root's own identity or URLs. */
internal data class CatalogExactWorkContext(
    val revision: Long,
    val rootId: String,
    val providerId: Long,
    val work: ExactMediaWorkIdentity,
    val rootIds: Set<String>,
    val witnesses: Set<ExactMediaWorkIdentity>,
) {
    fun sameFacts(other: CatalogExactWorkContext): Boolean =
        copy(revision = 0L) == other.copy(revision = 0L)

    fun metadataJson(): String = JSONObject().apply {
        put("revision", revision)
        put("root_id", rootId)
        put("provider_id", providerId)
        put("work", work.json())
        put("root_ids", JSONArray(rootIds.sorted()))
        put("witnesses", JSONArray(witnesses.sortedBy { it.json().toString() }.map { it.json() }))
    }.toString()
}

internal fun MediaEntry.catalogExactWorkContext(
    work: ExactMediaWorkIdentity = exactMediaWorkIdentity(),
): CatalogExactWorkContext? {
    if (type !in setOf(ContentType.MOVIE, ContentType.SERIES)) return null
    val raw = metadata[CATALOG_EXACT_WORK_CONTEXT] ?: return null
    return parseCatalogExactWorkContext(raw)?.takeIf {
        it.rootId == id && it.providerId == providerId &&
            compatibleExactMediaWorkSnapshot(it.work, work)
    }
}

/** Full encoded proofs are immutable; independently loaded rows may safely share their parsing. */
internal class CatalogExactWorkContextCache(
    private val maxEntries: Int = 64,
    private val maxRawCharacters: Int = 256 * 1024,
    private val decode: (String) -> CatalogExactWorkContext? = ::decodeCatalogExactWorkContext,
) {
    init {
        require(maxEntries > 0 && maxRawCharacters > 0)
    }

    private val entries = java.util.LinkedHashMap<String, CatalogExactWorkContext>(16, 0.75f, true)
    private var rawCharacters = 0

    fun parse(raw: String): CatalogExactWorkContext? {
        synchronized(entries) { entries[raw]?.let { return it } }
        // JSON decoding must never hold the cache monitor: playback can hit another proof while
        // a background import parses a large one. Invalid and oversized proofs are not retained.
        val parsed = decode(raw) ?: return null
        if (raw.length > maxRawCharacters) return parsed
        return synchronized(entries) {
            entries[raw]?.let { return@synchronized it }
            while (entries.isNotEmpty() &&
                (entries.size >= maxEntries || rawCharacters > maxRawCharacters - raw.length)) {
                val oldest = entries.entries.iterator()
                rawCharacters -= oldest.next().key.length
                oldest.remove()
            }
            entries[raw] = parsed
            rawCharacters += raw.length
            parsed
        }
    }
}

private val catalogExactWorkContextCache = CatalogExactWorkContextCache()

internal fun parseCatalogExactWorkContext(raw: String): CatalogExactWorkContext? =
    catalogExactWorkContextCache.parse(raw)

private fun decodeCatalogExactWorkContext(raw: String): CatalogExactWorkContext? = runCatching {
    val json = JSONObject(raw)
    val revision = json.getLong("revision").takeIf { it > 0L } ?: return null
    val providerId = json.getLong("provider_id").takeIf { it > 0L } ?: return null
    val rootId = json.getString("root_id")
    val work = json.getJSONObject("work").exactWorkIdentity() ?: return null
    val prefix = providerId.toString() + ":" + work.type.name.lowercase() + ":"
    fun validRoot(id: String): Boolean = id.startsWith(prefix) && id.length > prefix.length
    if (!validRoot(rootId)) return null
    val ids = json.getJSONArray("root_ids")
    val rootIds = buildSet {
        repeat(ids.length()) { index ->
            val id = ids.getString(index)
            if (!validRoot(id)) return null
            add(id)
        }
    }
    if (rootId !in rootIds) return null
    val evidence = json.getJSONArray("witnesses")
    val witnesses = buildSet {
        repeat(evidence.length()) { index ->
            add(evidence.getJSONObject(index).exactWorkIdentity() ?: return null)
        }
    }
    if (work !in witnesses || witnesses.any { it.type != work.type }) return null
    CatalogExactWorkContext(revision, rootId, providerId, work, rootIds, witnesses)
}.getOrNull()

internal fun ExactMediaWorkIdentity.json(): JSONObject = JSONObject().apply {
    put("media_type", type.name)
    put("canonical_title", title)
    year?.let { put("year", it) }
    put("external_ids", JSONObject(externalIds))
}

internal fun JSONObject.exactWorkIdentity(): ExactMediaWorkIdentity? {
    val type = runCatching { ContentType.valueOf(getString("media_type").uppercase()) }.getOrNull()
        ?.takeIf { it == ContentType.MOVIE || it == ContentType.SERIES } ?: return null
    val title = normalizeExactWorkTitle(optString("canonical_title"))
    val year = if (has("year") && !isNull("year")) getInt("year").takeIf { it in 1870..2200 } else null
    val ids = optJSONObject("external_ids")
    val externalIds = buildMap {
        listOf("imdb", "tmdb", "tvdb").forEach { namespace ->
            val raw = ids?.optString(namespace).orEmpty()
            normalizeExternalWorkId(namespace, raw)?.let { put(namespace, it) }
        }
    }
    if (title.isBlank() && externalIds.isEmpty()) return null
    return ExactMediaWorkIdentity(type, title, year, externalIds)
}

/** A server's negative list constrains its own profile, never an unrelated local provider. */
internal fun catalogExactWorkPairAllowed(
    firstId: String,
    firstProviderId: Long,
    first: CatalogExactWorkContext?,
    secondId: String,
    secondProviderId: Long,
    second: CatalogExactWorkContext?,
): Boolean {
    if (firstProviderId != secondProviderId) return true
    return (first == null || secondId in first.rootIds) &&
        (second == null || firstId in second.rootIds)
}

/** Local projection only: recomputed from the current owned indexed catalog, never persisted. */
internal fun MediaEntry.withExactWorkRootIds(rootIds: Set<String>): MediaEntry = copy(
    metadata = metadata + (LOCAL_EXACT_WORK_ROOT_IDS to JSONObject().apply {
        put("root_id", id)
        put("work", exactMediaWorkIdentity().json())
        put("root_ids", JSONArray(rootIds.sorted()))
    }.toString()),
)

internal fun MediaEntry.exactWorkRootIds(): Set<String>? = metadata[LOCAL_EXACT_WORK_ROOT_IDS]?.let { raw ->
    runCatching {
        val json = JSONObject(raw)
        val work = json.getJSONObject("work").exactWorkIdentity() ?: return null
        if (json.getString("root_id") != id || !compatibleExactMediaWorkSnapshot(work, exactMediaWorkIdentity())) return null
        val roots = json.getJSONArray("root_ids")
        buildSet { repeat(roots.length()) { add(roots.getString(it)) } }.takeIf { id in it }
    }.getOrNull()
}

internal data class ExactMediaWorkMatchContext(
    val identity: ExactMediaWorkIdentity,
    val catalogContext: CatalogExactWorkContext?,
    val localRootIds: Set<String>?,
)

internal fun MediaEntry.exactMediaWorkMatchContext(): ExactMediaWorkMatchContext {
    val work = exactMediaWorkIdentity()
    return ExactMediaWorkMatchContext(work, catalogExactWorkContext(work)?.copy(revision = 0L), exactWorkRootIds())
}

/**
 * A newer complete context may replace an older peer's denial only when it explicitly names that
 * peer as matching and includes its current identity. An unrelated global epoch cannot erase it.
 */
internal fun effectiveCatalogExactWorkContexts(
    identities: Map<String, ExactMediaWorkIdentity>,
    contexts: Map<String, CatalogExactWorkContext?>,
): Map<String, CatalogExactWorkContext?> {
    val byRoot = mutableMapOf<String, MutableList<CatalogExactWorkContext>>()
    contexts.values.filterNotNull().forEach { context ->
        context.rootIds.forEach { root -> byRoot.getOrPut(root) { mutableListOf() } += context }
    }
    return contexts.mapValues { (rootId, own) ->
        val identity = identities[rootId] ?: return@mapValues own
        val newer = byRoot[rootId].orEmpty().filter { candidate ->
            candidate.revision > (own?.revision ?: 0L) &&
                rootId.startsWith(candidate.providerId.toString() + ":") && identity in candidate.witnesses
        }.maxByOrNull(CatalogExactWorkContext::revision)
        newer?.copy(rootId = rootId, work = identity) ?: own
    }
}
