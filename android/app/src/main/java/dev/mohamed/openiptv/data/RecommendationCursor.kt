package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.PersonalizedFeed
import java.net.URLDecoder
import java.net.URLEncoder

internal data class RecommendationCursorOwner(
    val providerId: Long,
    val configurationRevision: Long,
    val serverCursor: String,
)

// java.net codecs are available on minSdk 23; java.util.Base64 is not available until API 26.
private const val RECOMMENDATION_CURSOR_PREFIX = "oprec1."

internal fun encodeRecommendationCursor(owner: RecommendationCursorOwner): String {
    require(owner.providerId > 0 && owner.configurationRevision >= 0 && owner.serverCursor.isNotBlank())
    require(owner.serverCursor.length <= 2048)
    return "$RECOMMENDATION_CURSOR_PREFIX${owner.providerId}.${owner.configurationRevision}." +
        URLEncoder.encode(owner.serverCursor, "UTF-8")
}

/** Returns null only for legacy, unwrapped cursors, not malformed owned cursors. */
internal fun decodeRecommendationCursor(cursor: String): RecommendationCursorOwner? {
    if (!cursor.startsWith(RECOMMENDATION_CURSOR_PREFIX)) return null
    require(cursor.length <= 20_000) { "Recommendation cursor is too large" }
    val fields = cursor.removePrefix(RECOMMENDATION_CURSOR_PREFIX).split('.', limit = 3)
    require(fields.size == 3) { "Malformed recommendation cursor" }
    val provider = fields[0].toLongOrNull()
    val revision = fields[1].toLongOrNull()
    require(provider != null && provider > 0 && revision != null && revision >= 0)
    val raw = URLDecoder.decode(fields[2], "UTF-8")
    require(raw.isNotBlank() && raw.length <= 2048)
    return RecommendationCursorOwner(provider, revision, raw)
}

internal fun PersonalizedFeed.withRecommendationCursorOwner(providerId: Long, revision: Long): PersonalizedFeed =
    copy(sections = sections.map { section ->
        section.copy(nextCursor = section.nextCursor?.let { cursor ->
            encodeRecommendationCursor(RecommendationCursorOwner(providerId, revision, cursor))
        })
    })

private const val RECOMMENDATION_CURSOR_BATCH_PREFIX = "oprecm1."

internal fun recommendationCursorOwners(cursor: String): List<RecommendationCursorOwner>? {
    if (!cursor.startsWith(RECOMMENDATION_CURSOR_BATCH_PREFIX)) {
        return decodeRecommendationCursor(cursor)?.let(::listOf)
    }
    require(cursor.length <= 1_000_000) { "Recommendation cursor batch is too large" }
    val encoded = URLDecoder.decode(cursor.removePrefix(RECOMMENDATION_CURSOR_BATCH_PREFIX), "UTF-8").split('\n')
    require(encoded.size in 1..32)
    val owners = encoded.map { requireNotNull(decodeRecommendationCursor(it)) }
    require(owners.map { it.providerId }.distinct().size == owners.size)
    return owners
}

/** One section can have an independent cursor from each catalog server. */
internal fun mergeRecommendationCursors(cursors: List<String>): String? {
    val unique = cursors.distinct()
    if (unique.size <= 1) return unique.singleOrNull()
    val owners = unique.flatMap { recommendationCursorOwners(it) ?: return null }
    require(owners.map { it.providerId }.distinct().size == owners.size && owners.size <= 32)
    return RECOMMENDATION_CURSOR_BATCH_PREFIX + URLEncoder.encode(owners.joinToString("\n", transform = ::encodeRecommendationCursor), "UTF-8")
}
