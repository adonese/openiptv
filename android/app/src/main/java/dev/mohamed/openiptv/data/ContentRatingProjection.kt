package dev.mohamed.openiptv.data

/** Alias edges survive attribution cache eviction; the newest choice wins for the whole work. */
internal data class ContentRatingSignal(
    val canonicalWorkId: String,
    val mediaId: String,
    val type: RecommendationFeedbackType,
    val occurredAt: Long,
    val eventId: String,
    val undoesEventId: String? = null,
)

internal fun resolveContentRatingOverrides(signals: List<ContentRatingSignal>): Map<String, RecommendationFeedbackType> {
    val parents = mutableMapOf<String, String>()
    fun root(key: String): String {
        val parent = parents.getOrPut(key) { key }
        if (parent == key) return key
        return root(parent).also { parents[key] = it }
    }
    fun keys(signal: ContentRatingSignal) = listOfNotNull(
        signal.canonicalWorkId.takeIf(String::isNotBlank)?.let { "work:$it" },
        signal.mediaId.takeIf(String::isNotBlank)?.let { "media:$it" },
    )
    signals.forEach { signal ->
        val keys = keys(signal)
        keys.firstOrNull()?.let { first -> keys.drop(1).forEach { parents[root(it)] = root(first) } }
    }
    val undone = signals.filter { it.type == RecommendationFeedbackType.UNDO_FEEDBACK }
        .mapNotNullTo(hashSetOf()) { it.undoesEventId }
    val winners = mutableMapOf<String, RecommendationFeedbackType>()
    signals.sortedWith(compareByDescending<ContentRatingSignal> { it.occurredAt }.thenByDescending { it.eventId })
        .filter { it.type != RecommendationFeedbackType.UNDO_FEEDBACK &&
            it.type != RecommendationFeedbackType.ALREADY_WATCHED && it.eventId !in undone }
        .forEach { signal -> keys(signal).firstOrNull()?.let { winners.getOrPut(root(it)) { signal.type } } }
    return parents.keys.associateWith { winners[root(it)] }.mapNotNull { (key, type) -> type?.let { key to it } }.toMap()
}
