package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.MediaEntry

/**
 * Keeps a bounded All Providers page useful when an early provider has more rows than the page
 * can hold. Items remain grouped in configured-provider order, while every non-empty provider gets
 * a share whenever the page is large enough to represent it.
 */
internal fun balancedProviderOrderItems(
    items: List<MediaEntry>,
    providerOrder: List<Long>,
    limit: Int,
): List<MediaEntry> {
    if (limit <= 0 || items.isEmpty()) return emptyList()

    val itemsByProvider = items.groupBy(MediaEntry::providerId)
    val counts = balancedProviderItemCounts(
        itemCountsByProvider = itemsByProvider.mapValues { (_, providerItems) -> providerItems.size },
        providerOrder = providerOrder,
        limit = limit,
    )
    return providerOrder.flatMap { providerId ->
        itemsByProvider[providerId].orEmpty().take(counts[providerId] ?: 0)
    }
}

internal fun balancedProviderItemCounts(
    itemCountsByProvider: Map<Long, Int>,
    providerOrder: List<Long>,
    limit: Int,
): Map<Long, Int> {
    if (limit <= 0 || itemCountsByProvider.isEmpty()) return emptyMap()

    val orderedProviders = providerOrder.mapNotNull { providerId ->
        itemCountsByProvider[providerId]
            ?.takeIf { it > 0 }
            ?.let { itemCount -> providerId to itemCount }
    }
    if (orderedProviders.isEmpty()) return emptyMap()

    val retainedCounts = IntArray(orderedProviders.size)
    val evenShare = limit / orderedProviders.size
    val remainder = limit % orderedProviders.size
    orderedProviders.forEachIndexed { index, (_, itemCount) ->
        retainedCounts[index] = minOf(itemCount, evenShare + if (index < remainder) 1 else 0)
    }

    var unused = limit - retainedCounts.sum()
    orderedProviders.forEachIndexed { index, (_, itemCount) ->
        if (unused == 0) return@forEachIndexed
        val additional = minOf(itemCount - retainedCounts[index], unused)
        retainedCounts[index] += additional
        unused -= additional
    }

    return orderedProviders.mapIndexed { index, (providerId, _) ->
        providerId to retainedCounts[index]
    }.toMap()
}

/**
 * Returns the candidate slice to retain when [incomingProviderId] is folded after all earlier
 * configured providers. A provider's allocation at this point is an upper bound on the allocation
 * it can need after later providers are added, so retaining this slice is sufficient for the final
 * balancing pass without keeping every provider's full page.
 */
internal fun providerOrderCandidateItemCount(
    retainedItemCountsByProvider: Map<Long, Int>,
    incomingProviderId: Long,
    incomingItemCount: Int,
    providerOrder: List<Long>,
    limit: Int,
): Int {
    if (incomingItemCount <= 0 || limit <= 0) return 0
    val candidateCounts = retainedItemCountsByProvider.toMutableMap()
    candidateCounts[incomingProviderId] = incomingItemCount
    return balancedProviderItemCounts(candidateCounts, providerOrder, limit)[incomingProviderId] ?: 0
}
