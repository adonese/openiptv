package dev.mohamed.openiptv.provider

/** Rejects a broken continuation before its page can enter a catalog snapshot or transaction. */
internal class CatalogPageTraversal(initialGeneration: Long? = null) {
    var catalogGeneration: Long? = initialGeneration
        private set
    private val seenCursors = hashSetOf<String>()
    private var consecutiveEmptyPages = 0

    fun accept(nextCursor: String, generation: Long?, itemCount: Int) {
        if (catalogGeneration != null && generation != null && generation != catalogGeneration) {
            throw ProviderException("Server catalog changed while paging")
        }
        if (nextCursor.isNotBlank() && !seenCursors.add(nextCursor)) {
            throw ProviderException("Server catalog repeated a pagination cursor")
        }
        consecutiveEmptyPages = if (itemCount == 0) consecutiveEmptyPages + 1 else 0
        if (nextCursor.isNotBlank() && consecutiveEmptyPages >= MAX_EMPTY_PAGES) {
            throw ProviderException("Server catalog pagination returned no usable entries")
        }
        catalogGeneration = catalogGeneration ?: generation
    }

    private companion object {
        // Empty terminal pages are valid. A changing cursor with no usable media must not keep
        // a refresh alive indefinitely; normal catalog responses advance through actual rows.
        const val MAX_EMPTY_PAGES = 8
    }
}
