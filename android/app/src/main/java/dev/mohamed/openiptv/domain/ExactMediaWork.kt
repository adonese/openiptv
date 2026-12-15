package dev.mohamed.openiptv.domain

import java.text.Normalizer
import java.util.Locale

/** Details lists other copies of these types; episodes belong to their series, channels have none. */
internal val VERSIONED_MEDIA_TYPES = setOf(ContentType.SERIES, ContentType.MOVIE)

/** Identity of the work, separate from the provider offer used for playback. */
internal data class ExactMediaWorkIdentity(
    val type: ContentType,
    val title: String,
    val year: Int?,
    val externalIds: Map<String, String> = emptyMap(),
)

internal fun MediaEntry.exactMediaWorkIdentity(
    presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() },
): ExactMediaWorkIdentity {
    val parsed = exactWorkIdentityPresentation(presentation(this))
    return ExactMediaWorkIdentity(
        type = type,
        title = normalizeExactWorkTitle(parsed.canonicalTitle),
        year = parsed.year,
        externalIds = buildMap {
            listOf("imdb", "tmdb", "tvdb").forEach { namespace ->
                val raw = sequenceOf(namespace + "_id", namespace, "external_ids:" + namespace, "external_ids." + namespace)
                    .mapNotNull(metadata::get).firstOrNull { it.isNotBlank() }.orEmpty()
                normalizeExternalWorkId(namespace, raw)?.let { put(namespace, it) }
            }
        },
    )
}

/**
 * A source snapshot may gain facts without changing the work actually watched there. Unlike alias
 * matching, this temporal check rejects known contradictions rather than unrelated cohort ambiguity.
 */
internal fun compatibleExactMediaWorkSnapshot(first: ExactMediaWorkIdentity, second: ExactMediaWorkIdentity): Boolean {
    if (first.type != second.type) return false
    if (first.year != null && second.year != null && first.year != second.year) return false
    val sharedNamespaces = first.externalIds.keys.intersect(second.externalIds.keys)
    if (sharedNamespaces.any { first.externalIds[it] != second.externalIds[it] }) return false
    if (sharedNamespaces.isNotEmpty()) return true
    return first.title.isBlank() || second.title.isBlank() || first.title == second.title
}

internal fun normalizeExactWorkTitle(value: String): String =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

/** Only real ids participate: provider placeholders must not merge unrelated works. */
internal fun normalizeExternalWorkId(namespace: String, value: String): String? {
    val raw = value.trim().lowercase(Locale.ROOT)
    if (raw.isBlank()) return null
    return if (namespace == "imdb") {
        val id = raw.removePrefix("imdb:")
        id.takeIf { Regex("tt[0-9]{7,12}").matches(it) && it.removePrefix("tt").any { digit -> digit != '0' } }
    } else {
        raw.removePrefix(namespace + ":").toLongOrNull()?.takeIf { it > 0L }?.toString()
    }
}

/**
 * External ids are stronger than provider titles, but never override a known remake year or
 * another conflicting namespace. A weak title match cannot bridge incompatible known identities.
 */
internal fun sameExactMediaWork(
    first: ExactMediaWorkIdentity,
    second: ExactMediaWorkIdentity,
    candidates: Collection<ExactMediaWorkIdentity> = listOf(first, second),
): Boolean = ExactMediaWorkIndex(candidates).same(first, second)

/** Title cohorts and their ambiguity summaries are indexed once for a catalog/search snapshot. */
internal class ExactMediaWorkIndex(candidates: Collection<ExactMediaWorkIdentity>) {
    private val cohorts = candidates.groupBy { it.type to it.title }
    private val years = cohorts.mapValues { (_, peers) -> peers.mapNotNull(ExactMediaWorkIdentity::year).toSet() }
    private val ambiguousIds = mutableMapOf<Pair<Pair<ContentType, String>, Int?>, Set<String>>()
    private val externalCohorts = buildMap<Triple<ContentType, String, String>, MutableList<ExactMediaWorkIdentity>> {
        candidates.forEach { work ->
            work.externalIds.forEach { (namespace, id) ->
                getOrPut(Triple(work.type, namespace, id)) { mutableListOf() } += work
            }
        }
    }
    private data class ExternalCohortSummary(val years: Set<Int>, val ambiguousNamespaces: Set<String>)
    private val externalSummaries =
        mutableMapOf<Pair<List<Triple<ContentType, String, String>>, Int?>, ExternalCohortSummary>()

    fun same(first: ExactMediaWorkIdentity, second: ExactMediaWorkIdentity): Boolean {
        if (first.type != second.type || first.type !in setOf(ContentType.MOVIE, ContentType.SERIES)) return false
        if (first.year != null && second.year != null && first.year != second.year) return false
        val sharedNamespaces = first.externalIds.keys.intersect(second.externalIds.keys)
        if (sharedNamespaces.any { first.externalIds[it] != second.externalIds[it] }) return false
        val matchingIds = sharedNamespaces.filter { first.externalIds[it] == second.externalIds[it] }
        if (matchingIds.isNotEmpty()) {
            // Either side's extra namespace can expose a conflicting translated peer. Only
            // expand the two compared identities' keys; this is not a recursive graph traversal.
            val keys = (first.externalIds.toList() + second.externalIds.toList()).distinct()
                .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
                .map { Triple(first.type, it.first, it.second) }
            val knownYear = first.year ?: second.year
            val summary = externalSummaries.getOrPut(keys to knownYear) {
                val peers = keys.flatMap { externalCohorts[it].orEmpty() }.distinct()
                val compatible = peers.filter { knownYear == null || it.year == null || it.year == knownYear }
                ExternalCohortSummary(
                    years = peers.mapNotNull(ExactMediaWorkIdentity::year).toSet(),
                    ambiguousNamespaces = listOf("imdb", "tmdb", "tvdb").filter { namespace ->
                        compatible.mapNotNull { it.externalIds[namespace] }.distinct().size > 1
                    }.toSet(),
                )
            }
            if ((first.year == null || second.year == null) && summary.years.size > 1) return false
            // One common id is not proof when this partially identified offer could bridge
            // conflicting evidence in another namespace, including translated catalog titles.
            return summary.ambiguousNamespaces.none { first.externalIds[it] == null || second.externalIds[it] == null }
        }
        if (first.title.isBlank() || first.title != second.title) return false
        val cohortKey = first.type to first.title
        if ((first.year == null || second.year == null) && years[cohortKey].orEmpty().size > 1) return false
        val knownYear = first.year ?: second.year
        val ambiguous = ambiguousIds.getOrPut(cohortKey to knownYear) {
            val peers = cohorts[cohortKey].orEmpty().filter { knownYear == null || it.year == null || it.year == knownYear }
            listOf("imdb", "tmdb", "tvdb").filter { namespace ->
                peers.mapNotNull { it.externalIds[namespace] }.distinct().size > 1
            }.toSet()
        }
        return ambiguous.none { first.externalIds[it] == null || second.externalIds[it] == null }
    }
}

internal fun exactMediaWorkVersions(
    entry: MediaEntry,
    candidates: List<MediaEntry>,
): List<MediaEntry> {
    val all = (listOf(entry) + candidates).distinctBy(MediaEntry::id)
    val identities = all.associate { it.id to it.exactMediaWorkIdentity() }
    val contexts = effectiveCatalogExactWorkContexts(identities,
        all.associate { it.id to it.catalogExactWorkContext(identities.getValue(it.id)) })
    val index = ExactMediaWorkIndex(identities.values + contexts.values.filterNotNull().flatMap { it.witnesses })
    val selected = identities.getValue(entry.id)
    val authority = all.associate { it.id to it.exactWorkRootIds() }
    return all.filter { it.id != entry.id && index.same(selected, identities.getValue(it.id)) &&
        authority[entry.id]?.contains(it.id) != false && authority[it.id]?.contains(entry.id) != false &&
        catalogExactWorkPairAllowed(entry.id, entry.providerId, contexts[entry.id],
            it.id, it.providerId, contexts[it.id]) }
}

/** Complete-link groups retain input order and cannot gain a conflicting edition transitively. */
internal fun groupedExactMediaCandidates(
    entries: List<MediaEntry>,
    presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() },
): List<List<MediaEntry>> = groupedExactMediaCandidates(entries, presentation, emptyMap())

internal fun groupedExactMediaCandidates(
    entries: List<MediaEntry>,
    presentation: (MediaEntry) -> MediaPresentation,
    allowedRootIds: Map<String, Set<String>>,
): List<List<MediaEntry>> {
    val unique = entries.distinctBy(MediaEntry::id)
    val identities = unique.associate { it.id to it.exactMediaWorkIdentity(presentation) }
    val contexts = effectiveCatalogExactWorkContexts(identities,
        unique.associate { it.id to it.catalogExactWorkContext(identities.getValue(it.id)) })
    val authority = unique.mapNotNull { entry ->
        val supplied = listOfNotNull(entry.exactWorkRootIds(), allowedRootIds[entry.id])
        if (supplied.isEmpty()) null else entry.id to supplied.reduce { a, b -> a.intersect(b) }
    }.toMap()
    val index = ExactMediaWorkIndex(identities.values + contexts.values.filterNotNull().flatMap { it.witnesses })
    val groups = mutableListOf<MutableList<MediaEntry>>()
    val buckets = mutableMapOf<String, MutableSet<Int>>()
    unique.forEach { entry ->
        val identity = identities.getValue(entry.id)
        val keys = when (entry.type) {
            ContentType.MOVIE, ContentType.SERIES -> buildList {
                if (identity.title.isNotBlank()) add(entry.type.name + ":title:" + identity.title)
                identity.externalIds.forEach { (namespace, id) ->
                    add(entry.type.name + ":id:" + namespace + ":" + id)
                }
            }
            ContentType.LIVE -> listOf("LIVE:" + identity.title + ":" + identity.year)
            ContentType.EPISODE -> listOf("EPISODE:" + entry.id)
        }
        val possibleGroups = keys.flatMap { buckets[it].orEmpty() }.distinct().sorted()
        val groupNumber = possibleGroups.firstOrNull { candidate ->
            groups[candidate].all { other ->
                val otherIdentity = identities.getValue(other.id)
                when (entry.type) {
                    ContentType.MOVIE, ContentType.SERIES ->
                        (authority[entry.id]?.contains(other.id) != false) &&
                            (authority[other.id]?.contains(entry.id) != false) &&
                            catalogExactWorkPairAllowed(entry.id, entry.providerId, contexts[entry.id],
                                other.id, other.providerId, contexts[other.id]) &&
                            index.same(identity, otherIdentity)
                    ContentType.LIVE -> other.type == ContentType.LIVE &&
                        identity.title.isNotBlank() && identity.title == otherIdentity.title &&
                        identity.year == otherIdentity.year
                    ContentType.EPISODE -> entry.id == other.id
                }
            }
        } ?: groups.size.also { groups += mutableListOf<MediaEntry>() }
        groups[groupNumber] += entry
        keys.forEach { buckets.getOrPut(it) { mutableSetOf() } += groupNumber }
    }
    return groups
}
