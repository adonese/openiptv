package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType

/** A provider-scoped, opaque category taxonomy value. */
data class LibraryCategoryPrefix(
    val providerId: Long,
    val value: String,
)

internal data class LibraryCategoryPrefixOption(
    val selection: LibraryCategoryPrefix,
    val label: String,
)

private data class LibraryCategoryIdentity(
    val providerId: Long,
    val remoteId: String,
)

internal fun libraryCategoryPrefixOptions(
    categories: List<Category>,
    providerLabels: Map<Long, String> = emptyMap(),
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
): List<LibraryCategoryPrefixOption> {
    val representatives = LinkedHashMap<LibraryCategoryPrefix, Category>()
    categories.forEach { category ->
        if (category.prefix.isBlank()) return@forEach
        val selection = LibraryCategoryPrefix(
            providerId = canonicalProviderIds[category.providerId] ?: category.providerId,
            value = category.prefix,
        )
        val current = representatives[selection]
        if (current == null || current.providerId != selection.providerId && category.providerId == selection.providerId) {
            representatives[selection] = category
        }
    }
    val providerOrder = representatives.keys.map(LibraryCategoryPrefix::providerId).distinct()
    val providerPosition = providerOrder.withIndex().associate { (index, providerId) -> providerId to index + 1 }
    val labelsByProvider = representatives.entries
        .groupBy({ it.key.providerId }, { it.value })
        .mapValues { (providerId, matchingCategories) ->
            providerLabels[providerId]
                ?.trim()
                ?.takeIf(String::isNotBlank)
                ?: matchingCategories.firstNotNullOfOrNull { category ->
                    providerLabels[category.providerId]?.trim()?.takeIf(String::isNotBlank)
                }
        }
    val duplicateProviderLabels = labelsByProvider.values
        .filterNotNull()
        .groupingBy(String::lowercase)
        .eachCount()
    val showProvider = providerOrder.size > 1
    return representatives.map { (selection, category) ->
        val providerLabel = labelsByProvider[selection.providerId]
        val sourceLabel = when {
            providerLabel == null -> "Source ${providerPosition.getValue(selection.providerId)}"
            duplicateProviderLabels[providerLabel.lowercase()] == 1 -> providerLabel
            else -> "$providerLabel · Source ${providerPosition.getValue(selection.providerId)}"
        }
        LibraryCategoryPrefixOption(
            selection = selection,
            label = if (showProvider) "${category.prefix.viewerCollectionLabel()} · $sourceLabel"
                else category.prefix.viewerCollectionLabel(),
        )
    }
}

internal fun LibraryState.filteredByCategoryPrefix(
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
): LibraryState {
    val selection = categoryPrefix
    if (type != ContentType.LIVE || selection == null || filter.query.isNotBlank()) return this
    val matchingCategories = categories.filter { category ->
        category.matchesCategoryPrefix(selection, canonicalProviderIds)
    }
    val matchingCategoryIds = matchingCategories.mapTo(mutableSetOf()) { category ->
        LibraryCategoryIdentity(category.providerId, category.remoteId)
    }
    return copy(
        categories = matchingCategories,
        items = items.filter { entry ->
            LibraryCategoryIdentity(entry.providerId, entry.categoryRemoteId) in matchingCategoryIds
        },
    )
}

internal fun Category.matchesCategoryPrefix(
    selection: LibraryCategoryPrefix,
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
): Boolean =
    (canonicalProviderIds[providerId] ?: providerId) ==
        (canonicalProviderIds[selection.providerId] ?: selection.providerId) && prefix == selection.value

/**
 * The Live TV country saved for [providerId], restored before the first Live TV or guide load.
 * It is kept under the provider's own id as well as its catalog's canonical id, so a restart
 * that has not yet read every provider's credentials (and so knows no aliases) still finds it.
 * All providers together use the last choice made.
 */
internal fun AppSettings.savedLiveCategoryPrefix(
    providerId: Long?,
    canonicalProviderIds: Map<Long, Long>,
): LibraryCategoryPrefix? {
    if (providerId != null) {
        val canonical = canonicalProviderIds[providerId] ?: providerId
        val saved = liveCategoryPrefixes[providerId] ?: liveCategoryPrefixes[canonical]
        if (saved != null) return LibraryCategoryPrefix(canonical, saved)
    }
    val savedProviderId = liveCategoryPrefixProviderId ?: return null
    if (liveCategoryPrefix.isBlank()) return null
    if (providerId != null && providerId != savedProviderId && canonicalProviderIds[providerId] != savedProviderId) return null
    return LibraryCategoryPrefix(savedProviderId, liveCategoryPrefix)
}

/**
 * Saves the viewer's choice for the provider being browsed; All countries clears it, also under
 * the catalog id the [previous] choice was saved with.
 */
internal fun AppSettings.withLiveCategoryPrefix(
    browsingProviderId: Long?,
    selection: LibraryCategoryPrefix?,
    previous: LibraryCategoryPrefix? = null,
): AppSettings {
    val keys = listOfNotNull(browsingProviderId, selection?.providerId, previous?.providerId)
    val prefixes = if (selection == null) {
        liveCategoryPrefixes - keys.toSet()
    } else {
        liveCategoryPrefixes + keys.associateWith { selection.value }
    }
    return copy(
        liveCategoryPrefix = selection?.value.orEmpty(),
        liveCategoryPrefixProviderId = selection?.providerId,
        liveCategoryPrefixes = prefixes,
    )
}

internal fun LibraryState.selectCategoryPrefix(
    selection: LibraryCategoryPrefix?,
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
): LibraryState {
    if (type != ContentType.LIVE || categoryPrefix == selection) return this
    val selectedCategory = categories.firstOrNull { category ->
        category.remoteId == filter.categoryRemoteId && category.providerId == filter.categoryProviderId
    }
    val selectedCategoryMatches = filter.categoryRemoteId == null ||
        selection == null ||
        selectedCategory?.matchesCategoryPrefix(selection, canonicalProviderIds) == true
    return copy(
        categoryPrefix = selection,
        filter = if (selectedCategoryMatches) {
            filter
        } else {
            filter.copy(categoryRemoteId = null, categoryProviderId = null)
        }.copy(categoryPrefix = selection?.value),
    )
}
