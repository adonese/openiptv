package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.MediaEntry

/**
 * Copies the catalog listed keep its order (for a movie: no burned-in subtitles first, then the
 * largest picture). Copies it did not list, such as another provider's, follow in their own order.
 */
internal fun List<MediaEntry>.inCatalogVersionOrder(order: List<String>): List<MediaEntry> {
    if (order.isEmpty() || size < 2) return this
    val rank = HashMap<String, Int>(order.size)
    order.forEachIndexed { index, id -> rank.putIfAbsent(id, index) }
    // sortedBy is stable, so unlisted copies keep their relative order after the listed ones.
    return sortedBy { rank[it.id] ?: Int.MAX_VALUE }
}

/**
 * The last catalog order seen for each movie in this process, so a cached read before the next
 * response lists the copies the same way. It holds ids only, never rows or progress.
 */
internal class MovieVersionOrderMemory(private val capacity: Int = 64) {
    private val orders = object : LinkedHashMap<String, List<String>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean =
            size > capacity
    }

    fun remember(mediaId: String, order: List<String>) {
        synchronized(orders) { orders[mediaId] = order.distinct() }
    }

    fun order(mediaId: String): List<String> = synchronized(orders) { orders[mediaId].orEmpty() }
}
