package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.ContentRating
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.Category
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.LibraryFilter
import dev.mohamed.openiptv.domain.LiveChannelGroup
import dev.mohamed.openiptv.domain.LiveChannels
import dev.mohamed.openiptv.domain.KidsLivePolicy
import dev.mohamed.openiptv.domain.LiveRecommendations
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentation
import dev.mohamed.openiptv.domain.MediaPresentationCache
import dev.mohamed.openiptv.domain.NativeTitleParser
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.SortMode
import dev.mohamed.openiptv.domain.isLiveOffAir
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal object TvLibraryBrowseTestTags {
    const val Chrome = "tv-library-chrome"
    const val ChromeStatus = "tv-library-chrome-status"
    const val CategorySelector = "tv-library-category-selector"
    const val More = "tv-library-more"
    const val Multiview = "tv-library-multiview"
    const val RecommendationStatus = "tv-library-recommendation-status"
    const val RecommendationRetry = "tv-library-recommendation-retry"
}

internal fun tvLibraryChromeHeight(fontScale: Float = 1f): Dp =
    maxOf(52.dp, 4.dp + 48.dp * fontScale)

/** Only loading is worth a line; a paging count ("200 loaded") is not, and Load more says there is more. */
internal fun tvLibraryVisibleStatusLabel(
    itemCount: Int,
    loading: Boolean,
): String? = when {
    loading && itemCount == 0 -> "Loading…"
    loading -> "Updating…"
    else -> null
}

data class TvLibraryCategoryKey(
    val providerId: Long,
    val remoteId: String,
)

private data class TvLibraryCategoryTitleKey(
    val providerId: Long,
    val identity: String,
    val normalizedTitle: String,
)

private data class TvLibraryControlCategoryKey(
    val providerId: Long,
    val remoteId: String,
    val normalizedTitle: String,
)

internal data class TvLibraryBrowseShelf(
    val key: String,
    val title: String,
    val entries: List<MediaEntry>,
    /** Provider categories projected into this shelf; empty for search, filter and "Other" shelves. */
    val categoryKeys: List<TvLibraryCategoryKey> = emptyList(),
    /** Live TV: every copy of a channel shown once, keyed by the shown entry's id (best first). */
    val versions: Map<String, List<MediaEntry>> = emptyMap(),
)

/** One card per live channel: drops divider rows and empty event slots, merges copies of a channel. */
private fun liveBrowseShelf(
    shelf: TvLibraryBrowseShelf,
    collapse: Boolean,
    onScreen: Set<String>,
    collectionOf: (MediaEntry) -> String,
): TvLibraryBrowseShelf {
    if (!collapse) return shelf
    val groups = LiveChannels.collapse(
        shelf.entries.filterNot { LiveChannels.isPlaceholder(it.name) },
        onScreen,
        collectionOf = collectionOf,
    )
    return shelf.copy(
        entries = groups.map(LiveChannelGroup::best),
        versions = groups.filter { it.versions.size > 1 }.associate { it.best.id to it.versions },
    )
}

/**
 * The catalog loads one sorted page for every category, so a category whose titles mostly sort
 * past that page shows one or two cards. Such a shelf is filled from its own category once seen.
 */
internal const val TV_LIBRARY_CATEGORY_SHELF_FILL_THRESHOLD = 12
internal const val TV_LIBRARY_CATEGORY_SHELF_FILL_SIZE = 24
internal const val TV_LIBRARY_CATEGORY_FILLS_PER_SHELF = 8

internal fun TvLibraryBrowseShelf.needsCategoryFill(
    catalogHasMore: Boolean,
    filled: Set<TvLibraryCategoryKey>,
): Boolean = catalogHasMore && categoryKeys.isNotEmpty() &&
    entries.size < TV_LIBRARY_CATEGORY_SHELF_FILL_THRESHOLD &&
    categoryKeys.any { it !in filled }

/**
 * One card per favorited title: a show saved from two provider copies (a 4K and an HD category,
 * say) is the same title to the viewer. The first saved copy keeps the card.
 */
internal fun List<Pair<MediaEntry, MediaPresentation>>.distinctFavoriteWorks(): List<Pair<MediaEntry, MediaPresentation>> {
    data class Seen(val type: ContentType, val title: String, val year: Int?)
    val seen = mutableListOf<Seen>()
    return filter { (entry, presentation) ->
        val title = presentation.canonicalTitle.ifBlank { presentation.displayTitle }.trim().lowercase()
        if (title.isBlank()) return@filter true
        val year = entry.year ?: presentation.year
        // A copy without a year is still the same title; two different years are two shows.
        val duplicate = seen.any { it.type == entry.type && it.title == title && (it.year == null || year == null || it.year == year) }
        if (!duplicate) seen += Seen(entry.type, title, year)
        !duplicate
    }
}

/** One row of the TV Movies or Series tab, which shows recommendation rows only. */
internal sealed interface TvRecommendationRow {
    data class Recommendations(
        val sectionId: String,
        val title: String,
        val entries: List<TvPersonalizedRailEntry>,
    ) : TvRecommendationRow

    data object Favorites : TvRecommendationRow
}

internal const val TV_RECOMMENDATION_ROW_LIMIT = 20

/**
 * Orders the Movies or Series tab like a streaming home: Continue watching, then the server's named
 * rows in their order (each at most [rowLimit] cards, no work twice), with the viewer's list after
 * the first personal rows ("Because you watched ...", "Top picks for you").
 */
internal fun tvRecommendationRows(
    continuation: List<TvPersonalizedRailEntry>,
    sections: List<FeedSection>,
    hasFavorites: Boolean,
    rowLimit: Int = TV_RECOMMENDATION_ROW_LIMIT,
    identityKeys: (FeedItem) -> List<String> = FeedItem::feedIdentityKeys,
): List<TvRecommendationRow> {
    val shown = HashSet<String>()
    val continuationRow = continuation.take(rowLimit).also { entries ->
        entries.forEach { shown += identityKeys(it.item) }
    }
    val recommendationRows = sections
        .filter { it.id != CONTINUE_WATCHING_SECTION_ID }
        .mapNotNull { section ->
            val entries = section.items.asSequence()
                .filter { item ->
                    val keys = identityKeys(item)
                    keys.none(shown::contains).also { fresh -> if (fresh) shown += keys }
                }
                .take(rowLimit)
                .map { item -> TvPersonalizedRailEntry(section.id, section.title, item) }
                .toList()
            entries.takeIf { it.isNotEmpty() }?.let {
                TvRecommendationRow.Recommendations(section.id, section.title.ifBlank { "Picked for you" }, it)
            }
        }
    // The list follows the rows built from the viewer's own taste, ahead of discovery rows.
    val personalCount = recommendationRows.indexOfFirst { row -> row.sectionId == "your_genres" }
        .takeIf { it >= 0 }?.plus(1)
        ?: recommendationRows.indexOfLast { row -> row.sectionId.startsWith("because_you_watched") }.plus(1)
    return buildList {
        if (continuationRow.isNotEmpty()) {
            add(TvRecommendationRow.Recommendations(CONTINUE_WATCHING_SECTION_ID, "Continue watching", continuationRow))
        }
        addAll(recommendationRows.take(personalCount))
        if (hasFavorites) add(TvRecommendationRow.Favorites)
        addAll(recommendationRows.drop(personalCount))
    }
}

private data class TvLibraryBrowseProjection(
    val shelves: List<TvBrowseShelf> = emptyList(),
    val catalogShelves: List<TvLibraryBrowseShelf> = emptyList(),
    val sourceItems: List<MediaEntry> = emptyList(),
    val primaryPersonalizedCount: Int = 0,
    val personalizedByBrowseKey: Map<String, TvPersonalizedRailEntry> = emptyMap(),
    val primaryPersonalizedIndexByBrowseKey: Map<String, Int> = emptyMap(),
    val hideableChannelByBrowseKey: Map<String, MediaEntry> = emptyMap(),
    val liveVersionsByBrowseKey: Map<String, List<MediaEntry>> = emptyMap(),
    val catalogShelfByBrowseKey: Map<String, TvLibraryBrowseShelf> = emptyMap(),
    val fixtures: FootballFixtureBrowseProjection = FootballFixtureBrowseProjection(null, emptyMap()),
    val leadingShelf: TvLibraryLeadingShelf? = null,
    /**
     * Copies shown as merged live-channel cards, per surface: Live for you and the category rows
     * pick their copy independently. The next projection keeps these as the cards.
     */
    val livePickEntryIds: Set<String> = emptySet(),
    val liveCatalogEntryIds: Set<String> = emptySet(),
)

private data class TvLibraryLoadMoreFocusSnapshot(
    val entryIds: Set<String>,
    val cursor: String,
    val fallbackItemKey: String?,
)

private enum class TvLibraryLeadingShelf { PERSONALIZED, FAVORITES, LIVE_PICKS, FIXTURES, CATALOG }

internal fun tvLibraryCategoryShelfKey(providerId: Long, remoteId: String): String =
    "shelf:category:real:$providerId:${remoteId.length}:$remoteId"

internal fun tvLibraryCategoryTitleShelfKey(providerId: Long, title: String): String =
    tvBrowseStableKey("library-category-title", providerId.toString(), title.trim().lowercase())

internal fun tvLibraryCategoryGroupShelfKey(providerId: Long, groupId: String): String =
    tvBrowseStableKey("library-category-group", providerId.toString(), groupId)

internal fun tvLibraryOtherShelfKey(providerId: Long, type: ContentType): String =
    "shelf:category:synthetic-other:$providerId:${type.name.lowercase()}"

internal fun shouldShowTvLibraryPersonalizedShelf(
    type: ContentType,
    filter: LibraryFilter,
): Boolean =
    (type == ContentType.MOVIE || type == ContentType.SERIES) &&
        filter.providerId == null &&
        filter.query.isBlank() &&
        filter.categoryRemoteId == null

internal fun liveLibraryRecommendations(
    state: LibraryState,
    now: Long,
    onScreen: Set<String> = emptySet(),
    kidsViewer: Boolean = false,
): List<MediaEntry> {
    // Personal shelves stay above the chosen collection: favorites and picks span every country.
    if (state.type != ContentType.LIVE || state.filter.query.isNotBlank() ||
        state.filter.categoryRemoteId != null ||
        state.filter.favoritesOnly || state.filter.showHidden) return emptyList()
    // A pick found to have no event on leaves on the next visit, never from under the remote.
    fun shown(entry: MediaEntry) = !entry.isLiveOffAir(now) || entry.id in onScreen
    val picks = if (kidsViewer) {
        // Kids picks come only from the Kids policy. An empty result stays empty rather than
        // falling back to the general favorites/catalog ranking below.
        val kidsCategories = KidsLivePolicy.categoryKeys(state.categories)
        state.liveRecommendationItems.filter {
            KidsLivePolicy.eligible(it, kidsCategories) && LiveRecommendations.eligible(it, includeLocked = false) &&
                shown(it) && (state.filter.providerId == null || it.providerId == state.filter.providerId)
        }.take(30)
    } else if (state.liveRecommendationItems.isNotEmpty()) {
        state.liveRecommendationItems.filter {
            LiveRecommendations.eligible(it, includeLocked = true) && shown(it) &&
                (state.filter.providerId == null || it.providerId == state.filter.providerId)
        }.take(30)
    } else {
        val candidates = (state.favoriteItems + state.items)
            .filter { (state.filter.providerId == null || it.providerId == state.filter.providerId) && shown(it) }
        // EPG enriches the visible cards without reshuffling a row under the remote's focus.
        // Home can use cached programme timing when it builds a fresh recommendation row.
        LiveRecommendations.rank(candidates, now = now, includeOffAir = true)
    }
    val prefixes = state.categories.associate { (it.providerId to it.remoteId) to it.prefix }
    return LiveChannels.collapse(picks, onScreen, now) { prefixes[it.providerId to it.categoryRemoteId].orEmpty() }
        .map(LiveChannelGroup::best)
}

internal fun shouldShowLibraryFavoritesShelf(state: LibraryState): Boolean =
    state.favoriteItems.isNotEmpty() &&
        state.filter.query.isBlank() &&
        state.filter.categoryRemoteId == null

/** The phone library's favorites row title; TV calls every favorites row [MY_LIST_LABEL]. */
internal fun libraryFavoriteShelfTitle(type: ContentType): String = when (type) {
    ContentType.LIVE -> "Favorite channels"
    ContentType.MOVIE -> "Favorite movies"
    ContentType.SERIES -> "Favorite series"
    ContentType.EPISODE -> "Favorite episodes"
}

internal fun tvLibraryBrowseStatus(
    libraryLoading: Boolean,
    libraryError: String?,
    onRetryLibrary: () -> Unit,
): TvBrowseStatus? = when {
    libraryError != null -> TvBrowseStatus(
        kind = TvBrowseStatusKind.ERROR,
        message = libraryError.ifBlank { "Library refresh failed" },
        onRetry = onRetryLibrary,
    )
    libraryLoading -> TvBrowseStatus(
        kind = TvBrowseStatusKind.LOADING,
        message = "Refreshing library…",
    )
    else -> null
}

private fun TvPersonalizedRailEntry.tvBrowseItem(
    routeKey: String,
    sourceShelfKey: String,
    presentation: MediaPresentation,
    entry: MediaEntry,
    episodePresentation: MediaPresentation? = null,
    /** A named row ("Because you watched Lost") already says why; its cards carry no reason. */
    showReason: Boolean = true,
): TvBrowseItem {
    val progressLabel = if (!showReason && item.continuationType == FeedContinuationType.START) {
        ""
    } else {
        if (showReason) item.continuationSupportingText() else item.continuationProgressLabel()
    }
    return TvBrowseItem(
        key = tvBrowseItemKey(routeKey, sourceShelfKey, focusKey),
        entry = entry,
        displayTitle = presentation.displayTitle,
        metadata = if (item.episode != null) {
            item.continuationContext(
                presentation = episodePresentation,
                seriesTitle = presentation.displayTitle,
            )
        } else entry.cardSubtitle(program = null, presentation = presentation),
        supportingText = progressLabel,
        progress = entry.continuationCardProgress(),
        progressTestTag = TvDiscoveryTestTags.ResumeProgress,
        testTag = TvPersonalizedRailTestTags.card(item.id),
    )
}

/**
 * Projects one already-published library snapshot into category shelves. It never starts a load.
 * An entry belongs to exactly one matching provider/category-title shelf, or to its provider's
 * deterministic Other shelf when the snapshot has no representable category. Providers sometimes
 * publish multiple remote category IDs with the same visible name; those IDs are projected into
 * one shelf so the UI never renders visually duplicated rows.
 */
internal fun tvLibraryBrowseShelves(
    type: ContentType,
    entries: List<MediaEntry>,
    categories: List<Category>,
    query: String,
    selectedCategoryRemoteId: String?,
    selectedCategoryProviderId: Long?,
    selectedProviderId: Long? = null,
    providerLabels: Map<Long, String> = emptyMap(),
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
    categoryFills: Map<TvLibraryCategoryKey, List<MediaEntry>> = emptyMap(),
    collapseLiveVariants: Boolean = false,
    /** Live copies already shown as cards; they keep their card while other data changes. */
    liveCardsOnScreen: Set<String> = emptySet(),
): List<TvLibraryBrowseShelf> {
    if (entries.isEmpty()) return emptyList()
    val collapse = collapseLiveVariants && type == ContentType.LIVE
    val prefixByCategory = categories.associate { TvLibraryCategoryKey(it.providerId, it.remoteId) to it.prefix }
    val collectionOf = { entry: MediaEntry ->
        prefixByCategory[TvLibraryCategoryKey(entry.providerId, entry.categoryRemoteId)].orEmpty()
    }
    val normalizedQuery = query.trim()
    if (normalizedQuery.isNotEmpty()) {
        return listOf(
            TvLibraryBrowseShelf(
                key = "search:${type.name.lowercase()}:${normalizedQuery.lowercase()}",
                title = "Search results",
                entries = entries.distinctForTvCatalogProjection(canonicalProviderIds),
            ),
        )
    }
    if (selectedCategoryRemoteId != null) {
        val selectedCategory = categories.firstOrNull { category ->
            category.remoteId == selectedCategoryRemoteId &&
                (selectedCategoryProviderId == null || category.providerId == selectedCategoryProviderId)
        }
        return listOf(
            liveBrowseShelf(TvLibraryBrowseShelf(
                key = (selectedCategory?.providerId ?: selectedCategoryProviderId)?.let { providerId ->
                    tvLibraryCategoryShelfKey(providerId, selectedCategoryRemoteId)
                } ?: "shelf:category:selected:any:${selectedCategoryRemoteId.length}:$selectedCategoryRemoteId",
                title = selectedCategory?.libraryControlLabel() ?: "Selected category",
                entries = entries.distinctForTvCatalogProjection(canonicalProviderIds),
            ), collapse, liveCardsOnScreen, collectionOf),
        )
    }
    if (selectedProviderId != null) {
        return listOf(
            TvLibraryBrowseShelf(
                key = "results:provider:$selectedProviderId:${type.name.lowercase()}",
                title = type.tvLibraryPluralLabel(),
                entries = entries.distinctForTvCatalogProjection(canonicalProviderIds),
            ),
        )
    }

    val visibleCategories = categories.distinctBy { category ->
        TvLibraryCategoryKey(category.providerId, category.remoteId)
    }.filterNot { category -> collapse && LiveChannels.isLowTierCategory(category.name) }
    // Low-bandwidth and time-shifted copies stay reachable through search, not as browse rows.
    val lowTierCategories = if (collapse) {
        categories.filter { LiveChannels.isLowTierCategory(it.name) }
            .mapTo(HashSet()) { TvLibraryCategoryKey(it.providerId, it.remoteId) }
    } else emptySet()
    val categoryByKey = visibleCategories.associateBy { category ->
        TvLibraryCategoryKey(category.providerId, category.remoteId)
    }
    val grouped = LinkedHashMap<TvLibraryCategoryKey, MutableList<MediaEntry>>()
    val unmatchedByProvider = LinkedHashMap<Long, MutableList<MediaEntry>>()
    entries.distinctBy(MediaEntry::id).forEach { entry ->
        val key = TvLibraryCategoryKey(entry.providerId, entry.categoryRemoteId)
        if (key in lowTierCategories) return@forEach
        if (entry.categoryRemoteId.isBlank() || key !in categoryByKey) {
            val canonicalProviderId = canonicalProviderIds[entry.providerId] ?: entry.providerId
            unmatchedByProvider.getOrPut(canonicalProviderId) { mutableListOf() } += entry
        } else {
            grouped.getOrPut(key) { mutableListOf() } += entry
        }
    }
    // Category fills only extend a category that the loaded page already shows; the page order
    // stays first so a fill can never move a card the viewer has seen.
    categoryFills.forEach { (key, fill) ->
        val shown = grouped[key] ?: return@forEach
        val shownIds = shown.mapTo(HashSet(), MediaEntry::id)
        fill.forEach { entry ->
            if (entry.categoryRemoteId == key.remoteId && entry.providerId == key.providerId && shownIds.add(entry.id)) {
                shown += entry
            }
        }
    }
    val providerOrder = (
        visibleCategories.map { category -> canonicalProviderIds[category.providerId] ?: category.providerId } +
            entries.map { entry -> canonicalProviderIds[entry.providerId] ?: entry.providerId }
        )
        .distinct()
        .withIndex()
        .associate { (index, providerId) -> providerId to (index + 1) }
    val visibleProviderLabels = providerOrder.keys.associateWith { providerId ->
        providerLabels[providerId]
            ?.trim()
            ?.takeIf(String::isNotBlank)
    }
    val providerLabelCounts = visibleProviderLabels.values
        .filterNotNull()
        .groupingBy { label -> label.lowercase() }
        .eachCount()
    fun providerSuffix(providerId: Long): String = visibleProviderLabels[providerId]
        ?.trim()
        ?.takeIf(String::isNotBlank)
        ?.let { label ->
            if (providerLabelCounts[label.lowercase()] == 1) {
                label
            } else {
                "$label · Source ${providerOrder.getValue(providerId)}"
            }
        }
        ?: "Source ${providerOrder.getValue(providerId)}"
    val categoryGroups = LinkedHashMap<TvLibraryCategoryTitleKey, MutableList<Category>>()
    visibleCategories.sortedWith(
        compareBy<Category> { category ->
            if (type == ContentType.LIVE) category.groupSortOrder ?: category.sortOrder else category.sortOrder
        }.thenBy(Category::sortOrder),
    ).forEach { category ->
        val groupedLiveCategory = type == ContentType.LIVE && category.groupId.isNotBlank()
        val title = if (groupedLiveCategory) {
            category.groupName.viewerCollectionLabel().ifBlank { category.libraryControlLabel() }
        } else {
            category.libraryControlLabel()
        }
        val normalizedTitle = title.trim().lowercase().ifBlank { "untitled category" }
        val rawNameIdentity = category.name.trim().lowercase().ifBlank { "untitled category" }
        val canonicalProviderId = canonicalProviderIds[category.providerId] ?: category.providerId
        categoryGroups.getOrPut(
            TvLibraryCategoryTitleKey(
                providerId = canonicalProviderId,
                identity = if (groupedLiveCategory) "group:${category.groupId}" else "title:$rawNameIdentity",
                normalizedTitle = normalizedTitle,
            ),
        ) { mutableListOf() } += category
    }
    val populatedCategoryGroups = LinkedHashMap<TvLibraryCategoryTitleKey, List<Category>>()
    categoryGroups.forEach { (titleKey, matchingCategories) ->
        val hasEntries = matchingCategories.any { category ->
            grouped[TvLibraryCategoryKey(category.providerId, category.remoteId)]
                .orEmpty()
                .isNotEmpty()
        }
        if (hasEntries) populatedCategoryGroups[titleKey] = matchingCategories
    }
    val categoryTitleCounts = populatedCategoryGroups.keys.groupingBy { categoryKey ->
        categoryKey.normalizedTitle
    }.eachCount()
    return buildList {
        populatedCategoryGroups.forEach { (titleKey, matchingCategories) ->
            val category = matchingCategories.firstOrNull { candidate ->
                candidate.providerId == titleKey.providerId
            } ?: matchingCategories.first()
            val categoryEntries = matchingCategories
                .flatMap { matchingCategory ->
                    grouped[
                        TvLibraryCategoryKey(
                            matchingCategory.providerId,
                            matchingCategory.remoteId,
                        )
                    ].orEmpty()
                }
                .distinctBy { entry -> entry.type to entry.remoteId }
            val groupedLiveCategory = type == ContentType.LIVE && category.groupId.isNotBlank()
            val baseTitle = if (groupedLiveCategory) {
                category.groupName.viewerCollectionLabel().ifBlank { category.libraryControlLabel() }
            } else {
                category.libraryControlLabel()
            }
            val title = if (categoryTitleCounts[titleKey.normalizedTitle] == 1) {
                baseTitle
            } else {
                "$baseTitle · ${providerSuffix(titleKey.providerId)}"
            }
            add(
                liveBrowseShelf(TvLibraryBrowseShelf(
                    key = if (groupedLiveCategory) {
                        tvLibraryCategoryGroupShelfKey(titleKey.providerId, category.groupId)
                    } else {
                        tvLibraryCategoryTitleShelfKey(titleKey.providerId, category.name)
                    },
                    title = title,
                    entries = categoryEntries,
                    categoryKeys = matchingCategories.map { matching ->
                        TvLibraryCategoryKey(matching.providerId, matching.remoteId)
                    },
                ), collapse, liveCardsOnScreen, collectionOf),
            )
        }
        unmatchedByProvider.forEach { (providerId, unmatched) ->
            val baseTitle = "Other ${type.tvLibraryPluralLabel()}"
            add(
                liveBrowseShelf(TvLibraryBrowseShelf(
                    key = tvLibraryOtherShelfKey(providerId, type),
                    title = if (unmatchedByProvider.size == 1) {
                        baseTitle
                    } else {
                        "$baseTitle · ${providerSuffix(providerId)}"
                    },
                    entries = unmatched.distinctBy { entry -> entry.type to entry.remoteId },
                ), collapse, liveCardsOnScreen, collectionOf),
            )
        }
    }.filter { shelf -> !collapse || shelf.entries.isNotEmpty() }
}

private fun List<MediaEntry>.distinctForTvCatalogProjection(
    canonicalProviderIds: Map<Long, Long>,
): List<MediaEntry> = distinctBy { entry ->
    Triple(
        canonicalProviderIds[entry.providerId] ?: entry.providerId,
        entry.type,
        entry.remoteId,
    )
}

@Composable
internal fun TvLibraryBrowse(
    state: LibraryState,
    footballFixtures: List<FootballFixture>,
    footballFixturesLoading: Boolean,
    footballFixturesError: String?,
    personalizedSections: List<FeedSection>,
    personalizedLoading: Boolean,
    personalizedError: String?,
    personalizedHasMore: Boolean,
    personalizedLoadingMore: Boolean,
    showPersonalizedShelf: Boolean,
    previewCoordinator: DiscoveryPreviewCoordinator,
    onSortChange: (SortMode) -> Unit,
    onSelectCategory: (Category?) -> Unit,
    categoryPrefixOptions: List<LibraryCategoryPrefixOption>,
    selectedCategoryPrefix: LibraryCategoryPrefix?,
    onSelectCategoryPrefix: (LibraryCategoryPrefix?) -> Unit,
    onRetryLibrary: () -> Unit,
    onRetryPersonalized: () -> Unit,
    onLoadMorePersonalized: () -> Unit,
    onOpenEntry: (MediaEntry) -> Unit,
    /** Null on an account that plays one stream: Multiview could only fail. */
    onOpenMultiView: (() -> Unit)?,
    onLoadMore: () -> Unit,
    viewModel: AppViewModel,
    onShowHiddenChannelsChange: (Boolean) -> Unit = {},
    providerLabels: Map<Long, String> = emptyMap(),
    canonicalProviderIds: Map<Long, Long> = emptyMap(),
    modifier: Modifier = Modifier,
    accountBoundaryEpoch: Long = 0L,
    kidsViewer: Boolean = false,
    /**
     * Movies or Series rows from the server's browse layout. With it, the tab shows recommendation
     * rows only (no provider categories, no paging footer); null keeps the catalog layout.
     */
    browseFeed: BrowseFeedState? = null,
    onEnsureBrowseFeed: () -> Unit = {},
) {
    // A provider without the browse layout (direct providers, older servers) keeps its catalog.
    val recommendationsOnly = state.type in TV_RECOMMENDATION_ROW_TYPES && browseFeed?.supported == true
    val browse = browseFeed ?: BrowseFeedState(supported = false)
    if (recommendationsOnly) {
        val currentEnsureBrowseFeed by rememberUpdatedState(onEnsureBrowseFeed)
        LaunchedEffect(accountBoundaryEpoch, state.type, state.filter.providerId) { currentEnsureBrowseFeed() }
    }
    // The shared feed's merged rows stand in only when the server has no browse layout, or its
    // first load failed; otherwise the tab waits for its own rows rather than swapping rows later.
    val browseRowsMode = recommendationsOnly && browse.supported &&
        (browse.published || browse.error == null)
    val browseRowSections = if (browseRowsMode) browse.sections else emptyList()
    val showFavoritesShelf = shouldShowLibraryFavoritesShelf(state)
    val favoriteEntries = if (showFavoritesShelf) state.favoriteItems else emptyList()
    val routeKey = remember(state.type) { "library:${state.type.name.lowercase()}" }
    // Only title presentation is reused. Cards still resolve current EPG, resume state, artwork
    // and stable focus keys whenever the source projection changes.
    val presentationCache = remember(routeKey, accountBoundaryEpoch) {
        MediaPresentationCache(parseBatch = NativeTitleParser::parseBatch)
    }
    val favoriteSourceShelfKey = remember(state.type) {
        "favorites:${state.type.name.lowercase()}"
    }
    val favoriteShelfKey = remember(routeKey, favoriteSourceShelfKey) {
        tvBrowseShelfKey(routeKey, favoriteSourceShelfKey)
    }
    // Whichever content painted first stays first through later independent loads. Inserting
    // a newly available rail above the focused one caused a full-card vertical navigation jump.
    var settledLeadingShelfName by key(accountBoundaryEpoch, routeKey, state.filter.providerId) {
        rememberSaveable { mutableStateOf<String?>(null) }
    }
    val settledLeadingShelf = settledLeadingShelfName?.let(TvLibraryLeadingShelf::valueOf)
    val liveFixtureProjection = rememberFootballFixtureBrowseProjection(routeKey, footballFixtures)
    val categoryFills = state.currentCategoryFills()
    val preparation by rememberPreparedTvBrowseProjection(
        Triple(accountBoundaryEpoch, routeKey, state.filter to state.categoryPrefix),
        TvLibraryBrowseProjection(),
        routeKey,
        favoriteEntries,
        state.liveRecommendationItems,
        kidsViewer,
        favoriteSourceShelfKey,
        favoriteShelfKey,
        state.items,
        state.categories,
        providerLabels,
        canonicalProviderIds,
        personalizedSections,
        showPersonalizedShelf,
        state.programs,
        liveFixtureProjection,
        settledLeadingShelf,
        categoryFills.entries,
        browseRowSections,
        browseRowsMode,
    ) { onScreen ->
        val livePicks = liveLibraryRecommendations(state, System.currentTimeMillis(), onScreen.livePickEntryIds, kidsViewer)
        val livePicksSourceKey = "live-picks"
        val liveShelf = livePicks.takeIf { it.isNotEmpty() }?.let { entries ->
            val presentations = presentationCache.presentations(entries)
            TvBrowseShelf(
                key = tvBrowseShelfKey(routeKey, livePicksSourceKey),
                title = "Live for you",
                compact = true,
                items = entries.mapIndexed { index, entry ->
                    tvBrowseMediaItem(
                        routeKey = routeKey, sourceShelfKey = livePicksSourceKey,
                        entry = entry, programs = state.programs[entry.id].orEmpty(),
                        presentation = presentations[index],
                    ).copy(testTag = "live-pick:" + entry.id)
                },
            )
        }
        val catalogShelves = if (recommendationsOnly) emptyList() else tvLibraryBrowseShelves(
            type = state.type,
            entries = state.items,
            categories = state.categories,
            query = state.filter.query,
            selectedCategoryRemoteId = state.filter.categoryRemoteId,
            selectedCategoryProviderId = state.filter.categoryProviderId,
            selectedProviderId = state.filter.providerId,
            providerLabels = providerLabels,
            canonicalProviderIds = canonicalProviderIds,
            categoryFills = categoryFills.entries,
            collapseLiveVariants = !state.filter.showHidden,
            liveCardsOnScreen = onScreen.liveCatalogEntryIds,
        )
        currentCoroutineContext().ensureActive()
        val feedEntries = (personalizedSections + browseRowSections).flatMap { section ->
            section.items.flatMap { item -> listOfNotNull(item.media, item.parentSeries) }
        }
        val feedPresentations = feedEntries.zip(presentationCache.presentations(feedEntries)).toMap()
        val identities = HashMap<FeedItem, List<String>>()
        val identityKeys: (FeedItem) -> List<String> = { item ->
            identities.getOrPut(item) {
                item.feedIdentityKeys(feedPresentations.getValue(item.parentSeries ?: item.media).displayTitle)
            }
        }
        val primaryPersonalizedShelves = tvPrimaryPersonalizedShelves(
            personalizedSections,
            identityKeys = identityKeys,
        )
        currentCoroutineContext().ensureActive()
        // Only a ranked shelf that survives deduplication can settle the first painted row.
        val hasPersonalizedEntries = primaryPersonalizedShelves.any { it.entries.isNotEmpty() }
        val seriesHasContinuation = primaryPersonalizedShelves.any { shelf ->
            shelf.sectionId == CONTINUE_WATCHING_SECTION_ID && shelf.entries.isNotEmpty()
        }
        val leadingShelf = settledLeadingShelf ?: when {
            state.type == ContentType.SERIES && showPersonalizedShelf && seriesHasContinuation ->
                TvLibraryLeadingShelf.PERSONALIZED
            state.type == ContentType.SERIES && favoriteEntries.isNotEmpty() -> TvLibraryLeadingShelf.FAVORITES
            state.type == ContentType.SERIES && catalogShelves.isNotEmpty() -> TvLibraryLeadingShelf.CATALOG
            showPersonalizedShelf && hasPersonalizedEntries -> TvLibraryLeadingShelf.PERSONALIZED
            favoriteEntries.isNotEmpty() -> TvLibraryLeadingShelf.FAVORITES
            liveShelf != null -> TvLibraryLeadingShelf.LIVE_PICKS
            liveFixtureProjection.shelf?.items?.isNotEmpty() == true -> TvLibraryLeadingShelf.FIXTURES
            catalogShelves.isNotEmpty() -> TvLibraryLeadingShelf.CATALOG
            else -> null
        }
        val personalized = if (showPersonalizedShelf) {
            primaryPersonalizedShelves.map { shelf ->
                currentCoroutineContext().ensureActive()
                val sourceShelfKey = "personalized:${shelf.sectionId}"
                val discoveryEntries = shelf.entries.map { railEntry ->
                    val item = railEntry.item
                    val titleEntry = item.parentSeries?.takeIf { it.name.isNotBlank() } ?: item.media
                    item.continuationDiscoveryEntry(seriesTitle = feedPresentations.getValue(titleEntry).displayTitle)
                }
                val presentations = presentationCache.presentations(discoveryEntries)
                TvBrowseShelf(
                    key = tvBrowseShelfKey(routeKey, sourceShelfKey),
                    title = if (state.type == ContentType.SERIES) {
                        when (shelf.sectionId) {
                            CONTINUE_WATCHING_SECTION_ID -> "Continue series"
                            "picks_for_you" -> "Series for you"
                            else -> shelf.title
                        }
                    } else shelf.title,
                    items = shelf.entries.mapIndexed { index, entry ->
                        entry.tvBrowseItem(
                            routeKey, sourceShelfKey, presentations[index], discoveryEntries[index],
                            episodePresentation = feedPresentations.getValue(entry.item.media),
                        )
                    },
                    revealWhenAdded = shelf.sectionId == CONTINUE_WATCHING_SECTION_ID,
                )
            }
        } else emptyList()
        val favorite = favoriteEntries.takeIf { it.isNotEmpty() }?.let { favorites ->
            val (entries, presentations) = favorites
                .zip(presentationCache.presentations(favorites))
                .let { pairs -> if (state.type == ContentType.LIVE) pairs else pairs.distinctFavoriteWorks() }
                .unzip()
            TvBrowseShelf(
                key = favoriteShelfKey,
                // TV names favourites "My list" everywhere; the tab already says what they are.
                title = MY_LIST_LABEL,
                items = entries.mapIndexed { index, entry ->
                    tvBrowseMediaItem(
                        routeKey = routeKey,
                        sourceShelfKey = favoriteSourceShelfKey,
                        entry = entry,
                        programs = state.programs[entry.id].orEmpty(),
                        presentation = presentations[index],
                    )
                },
                compact = state.type == ContentType.LIVE,
            )
        }
        val catalog = catalogShelves.map { shelf ->
            currentCoroutineContext().ensureActive()
            val presentations = presentationCache.presentations(shelf.entries)
            TvBrowseShelf(
                key = tvBrowseShelfKey(routeKey, shelf.key),
                title = shelf.title,
                items = shelf.entries.mapIndexed { index, entry ->
                    tvBrowseMediaItem(
                        routeKey = routeKey,
                        sourceShelfKey = shelf.key,
                        entry = entry,
                        programs = state.programs[entry.id].orEmpty(),
                        presentation = presentations[index],
                    )
                },
                compact = state.type == ContentType.LIVE,
            )
        }
        val browseRows = if (browseRowsMode) {
            tvRecommendationRows(
                // The shared feed reflects local playback; until it loads, the stored browse rows'
                // own Continue watching keeps it the first row instead of appearing later above.
                continuation = primaryPersonalizedShelves
                    .firstOrNull { it.sectionId == CONTINUE_WATCHING_SECTION_ID }?.entries
                    ?.takeIf(List<TvPersonalizedRailEntry>::isNotEmpty)
                    ?: browseRowSections.firstOrNull { it.id == CONTINUE_WATCHING_SECTION_ID }?.let { section ->
                        section.items.map { item -> TvPersonalizedRailEntry(section.id, section.title, item) }
                    }.orEmpty(),
                sections = browseRowSections,
                hasFavorites = favorite != null,
                identityKeys = identityKeys,
            )
        } else null
        val browseRowShelves = browseRows?.mapNotNull { row ->
            currentCoroutineContext().ensureActive()
            when (row) {
                TvRecommendationRow.Favorites -> favorite
                is TvRecommendationRow.Recommendations -> {
                    val sourceShelfKey = "personalized:${row.sectionId}"
                    val discoveryEntries = row.entries.map { railEntry ->
                        val item = railEntry.item
                        val titleEntry = item.parentSeries?.takeIf { it.name.isNotBlank() } ?: item.media
                        item.continuationDiscoveryEntry(seriesTitle = feedPresentations.getValue(titleEntry).displayTitle)
                    }
                    val presentations = presentationCache.presentations(discoveryEntries)
                    TvBrowseShelf(
                        key = tvBrowseShelfKey(routeKey, sourceShelfKey),
                        title = row.title,
                        items = row.entries.mapIndexed { index, entry ->
                            entry.tvBrowseItem(
                                routeKey, sourceShelfKey, presentations[index], discoveryEntries[index],
                                episodePresentation = feedPresentations.getValue(entry.item.media),
                                showReason = false,
                            )
                        },
                        revealWhenAdded = row.sectionId == CONTINUE_WATCHING_SECTION_ID,
                    )
                }
            }
        }
        val shelves = browseRowShelves ?: buildList {
            when (leadingShelf) {
                TvLibraryLeadingShelf.CATALOG -> {
                    // Keep the first painted row in place, not the entire catalog ahead of
                    // personal shelves. A large provider can have dozens of category rows;
                    // appending history/favorites after all of them makes them undiscoverable.
                    catalog.firstOrNull()?.let(::add)
                    addAll(personalized)
                    favorite?.let(::add)
                    liveShelf?.let(::add)
                    liveFixtureProjection.shelf?.let(::add)
                    addAll(catalog.drop(1))
                }
                TvLibraryLeadingShelf.FAVORITES -> {
                    favorite?.let(::add)
                    addAll(personalized)
                    liveShelf?.let(::add)
                    liveFixtureProjection.shelf?.let(::add)
                    addAll(catalog)
                }
                TvLibraryLeadingShelf.LIVE_PICKS -> {
                    liveShelf?.let(::add)
                    favorite?.let(::add)
                    addAll(personalized)
                    liveFixtureProjection.shelf?.let(::add)
                    addAll(catalog)
                }
                TvLibraryLeadingShelf.FIXTURES -> {
                    liveFixtureProjection.shelf?.let(::add)
                    addAll(personalized)
                    favorite?.let(::add)
                    liveShelf?.let(::add)
                    addAll(catalog)
                }
                else -> {
                    addAll(personalized)
                    favorite?.let(::add)
                    liveShelf?.let(::add)
                    liveFixtureProjection.shelf?.let(::add)
                    addAll(catalog)
                }
            }
        }
        val personalizedByBrowseKey = buildMap {
            browseRows?.forEach { row ->
                if (row !is TvRecommendationRow.Recommendations) return@forEach
                row.entries.forEach { personalized ->
                    put(tvBrowseItemKey(routeKey, "personalized:${row.sectionId}", personalized.focusKey), personalized)
                }
            }
            if (browseRows == null) primaryPersonalizedShelves.forEach { shelf ->
                val sourceShelfKey = "personalized:${shelf.sectionId}"
                shelf.entries.forEach { personalized ->
                    put(tvBrowseItemKey(routeKey, sourceShelfKey, personalized.focusKey), personalized)
                }
            }
        }
        val primaryPersonalizedIndexByBrowseKey = buildMap {
            var index = 0
            // Browse rows are complete; only the shared feed's merged rows page on focus.
            if (browseRows == null) primaryPersonalizedShelves.forEach { shelf ->
                val sourceShelfKey = "personalized:${shelf.sectionId}"
                shelf.entries.forEach { personalized ->
                    put(tvBrowseItemKey(routeKey, sourceShelfKey, personalized.focusKey), index++)
                }
            }
        }
        val hideableChannelByBrowseKey = buildMap {
            livePicks.forEach { entry ->
                put(tvBrowseItemKey(routeKey, livePicksSourceKey, entry.id), entry)
            }
            favoriteEntries.filter(MediaEntry::isLive).forEach { entry ->
                put(tvBrowseItemKey(routeKey, favoriteSourceShelfKey, entry.id), entry)
            }
            catalogShelves.forEach { shelf ->
                shelf.entries.filter(MediaEntry::isLive).forEach { entry ->
                    put(tvBrowseItemKey(routeKey, shelf.key, entry.id), entry)
                }
            }
        }
        val liveVersionsByBrowseKey = buildMap {
            catalogShelves.forEach { shelf ->
                shelf.versions.forEach { (entryId, versions) ->
                    put(tvBrowseItemKey(routeKey, shelf.key, entryId), versions)
                }
            }
        }
        val catalogShelfByBrowseKey = buildMap {
            catalogShelves.forEach { shelf ->
                if (shelf.categoryKeys.isEmpty()) return@forEach
                shelf.entries.forEach { entry -> put(tvBrowseItemKey(routeKey, shelf.key, entry.id), shelf) }
            }
        }
        TvLibraryBrowseProjection(
            shelves = shelves,
            catalogShelves = catalogShelves,
            catalogShelfByBrowseKey = catalogShelfByBrowseKey,
            sourceItems = state.items,
            primaryPersonalizedCount = primaryPersonalizedShelves.sumOf { it.entries.size },
            personalizedByBrowseKey = personalizedByBrowseKey,
            primaryPersonalizedIndexByBrowseKey = primaryPersonalizedIndexByBrowseKey,
            hideableChannelByBrowseKey = hideableChannelByBrowseKey,
            liveVersionsByBrowseKey = liveVersionsByBrowseKey,
            fixtures = liveFixtureProjection,
            leadingShelf = leadingShelf,
            livePickEntryIds = livePicks.mapTo(HashSet(), MediaEntry::id),
            liveCatalogEntryIds = if (state.type == ContentType.LIVE) {
                catalogShelves.flatMapTo(HashSet()) { shelf -> shelf.entries.map(MediaEntry::id) }
            } else emptySet(),
        )
    }
    val projection = preparation.projection
    LaunchedEffect(projection.leadingShelf) {
        if (settledLeadingShelfName == null) {
            settledLeadingShelfName = projection.leadingShelf?.name
        }
    }
    val shelfPreparation = TvBrowseShelfPreparation(projection.shelves, preparation.preparing)
    val catalogShelves = projection.catalogShelves
    val personalizedByBrowseKey = projection.personalizedByBrowseKey
    val hasPersonalizedEntries = personalizedByBrowseKey.isNotEmpty()
    val primaryPersonalizedIndexByBrowseKey = projection.primaryPersonalizedIndexByBrowseKey
    val hideableChannelByBrowseKey = projection.hideableChannelByBrowseKey
    val liveVersionsByBrowseKey = projection.liveVersionsByBrowseKey
    val fixtureProjection = projection.fixtures
    val browseRowsFirstLoad = browseRowsMode && !browse.published
    val contentLoading = state.error == null &&
        (state.loading || showPersonalizedShelf && personalizedLoading && personalizedError == null ||
            browseRowsFirstLoad)
    val arrangement = key(accountBoundaryEpoch, routeKey, state.filter, state.categoryPrefix) {
        rememberSaveable(saver = TvLibraryArrangement.Saver) { TvLibraryArrangement() }
    }
    val awaitingInitialContent = (shelfPreparation.preparing || contentLoading) &&
        shelfPreparation.shelves.isEmpty()
    val browseShelves = remember(arrangement, shelfPreparation.shelves, awaitingInitialContent, browseRowsMode) {
        when {
            // Search must always preserve the server's current relevance order.
            state.type == ContentType.LIVE || state.filter.query.isNotBlank() -> shelfPreparation.shelves
            // A remount's pending empty placeholder must not erase the saved stabilized ordering.
            awaitingInitialContent -> emptyList()
            else -> arrangement.update(shelfPreparation.shelves, keepFirstPainted = !browseRowsMode)
        }
    }
    val hasVisibleShelves = browseShelves.any { it.items.isNotEmpty() }
    val fixtureByBrowseKey = fixtureProjection.fixtureByItemKey
    val deviceClass = LocalAppDeviceClass.current
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val loadMoreFocusKey = remember(routeKey) {
        tvBrowseStableKey("focus", routeKey, "load-more")
    }
    val currentLoadMoreFocusPending by rememberUpdatedState(
        state.loadingMore || preparation.preparing || projection.sourceItems != state.items,
    )
    var loadMoreFocusSnapshot by remember(routeKey) {
        mutableStateOf<TvLibraryLoadMoreFocusSnapshot?>(null)
    }
    var menuEntry by remember { mutableStateOf<TvPersonalizedRailEntry?>(null) }
    var hiddenChannelMenuEntry by remember { mutableStateOf<MediaEntry?>(null) }
    var hiddenChannelMenuVersions by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    RouteModalActiveEffect(menuEntry != null || hiddenChannelMenuEntry != null)
    fun preserveFocusForMutation() {
        if (deviceClass.isTelevision && journeyRouteKey != null) {
            journeyState?.requestFocusRestore(journeyRouteKey)
        }
    }

    LaunchedEffect(
        state.loading,
        state.loadingMore,
        state.loadMoreError,
        state.nextCursor,
        state.items,
        preparation.preparing,
        projection.sourceItems,
        loadMoreFocusSnapshot,
        journeyRouteKey,
    ) {
        val snapshot = loadMoreFocusSnapshot ?: return@LaunchedEffect
        if (state.loading || state.loadingMore) return@LaunchedEffect
        // The repository may finish before the new rows are ready. Restoring the footer
        // against the retained old rows lets the later projection push it offscreen.
        if (preparation.preparing || projection.sourceItems != state.items) return@LaunchedEffect
        val requestFinished = state.items.any { entry -> entry.id !in snapshot.entryIds } ||
            state.loadMoreError != null ||
            state.nextCursor != snapshot.cursor
        if (!requestFinished) return@LaunchedEffect
        if (deviceClass.isTelevision && journeyRouteKey != null) {
            val targetKey = if (state.nextCursor != null) {
                loadMoreFocusKey
            } else {
                snapshot.fallbackItemKey
            }
            targetKey?.let { focusKey ->
                journeyState?.fallbackFocusRestore(journeyRouteKey, focusKey)
            }
        }
        loadMoreFocusSnapshot = null
    }

    val browseStatus = tvLibraryBrowseStatus(
        // Once a usable rail is visible, keep refresh state in the compact header instead of
        // presenting a persistent bottom overlay that makes the whole route look blocked.
        libraryLoading = shelfPreparation.preparing && !hasVisibleShelves ||
            state.loading && state.items.isEmpty() && favoriteEntries.isEmpty() &&
            !hasPersonalizedEntries ||
            footballFixturesLoading && footballFixtures.isEmpty() && catalogShelves.isNotEmpty(),
        // A first-load failure owns the empty content area and its retry focus. The overlay is
        // reserved for stale-while-visible refresh failures so the same error is never announced
        // or rendered twice.
        libraryError = state.error.takeIf { state.loadedRequest != null || hasVisibleShelves }
            ?: footballFixturesError,
        onRetryLibrary = onRetryLibrary,
    )
    val controlCategories = remember(state.categories, canonicalProviderIds) {
        tvLibraryControlCategories(state.categories, canonicalProviderIds)
    }
    val passiveStatus = if (state.type != ContentType.LIVE && !recommendationsOnly) {
        tvLibraryVisibleStatusLabel(
            itemCount = state.items.size,
            loading = state.loading,
        )
    } else {
        null
    }
    val footerContent = buildList {
        passiveStatus?.let { status ->
            add(
                TvBrowseSupplement(
                    key = tvBrowseStableKey("supplement", routeKey, "library-status"),
                    contentType = "library-status",
                ) {
                    Text(
                        status,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = TvScreenGutter, vertical = 2.dp)
                            .semantics {
                                stateDescription = "${state.type.tvLibraryPluralLabel()}, $status"
                            }
                            .testTag(TvLibraryBrowseTestTags.ChromeStatus),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                },
            )
        }
        // Saved picks stay on screen quietly when a refresh fails; the next visit retries.
        if (state.nextCursor != null && !recommendationsOnly) {
            add(
                TvBrowseSupplement(
                    key = tvBrowseStableKey("supplement", routeKey, "load-more"),
                    contentType = "load-more",
                    focusKey = loadMoreFocusKey,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // A disabled Compose button immediately gives up TV focus. Keep this
                        // footer focusable while its request is in flight and ignore repeat
                        // activation until the current page finishes.
                        FilledTonalButton(
                            onClick = {
                                if (!state.loadingMore) {
                                    val fallbackItemKey = catalogShelves.lastOrNull()?.let { shelf ->
                                        val entry = shelf.entries.getOrNull(1) ?: shelf.entries.firstOrNull()
                                        entry?.let { tvBrowseItemKey(routeKey, shelf.key, it.id) }
                                    }
                                    loadMoreFocusSnapshot = TvLibraryLoadMoreFocusSnapshot(
                                        entryIds = state.items.mapTo(mutableSetOf(), MediaEntry::id),
                                        cursor = state.nextCursor,
                                        fallbackItemKey = fallbackItemKey,
                                    )
                                    onLoadMore()
                                }
                            },
                            modifier = Modifier
                                .onFocusChanged { focusState ->
                                    if (!focusState.isFocused && currentLoadMoreFocusPending) {
                                        loadMoreFocusSnapshot = null
                                    }
                                }
                                .browseJourneyFocusTarget(loadMoreFocusKey)
                                .testTag(LibraryScreenTestTags.LoadMore),
                        ) {
                            if (state.loadingMore) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Text("Loading…", Modifier.padding(start = 8.dp))
                            } else {
                                Text(if (state.loadMoreError == null) "Load more" else "Try again")
                            }
                        }
                        state.loadMoreError?.let { message ->
                            Text(message, color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
            )
        }
    }
    val emptyContent: (@Composable () -> Unit)? = when {
        shelfPreparation.preparing -> null
        state.error != null && state.loadedRequest == null && !hasVisibleShelves -> ({
            ContentFocusEmptyState(
                title = "Library failed",
                body = state.error,
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
            ) { focusModifier ->
                FilledTonalButton(
                    onClick = onRetryLibrary,
                    modifier = focusModifier.testTag(LibraryScreenTestTags.Retry),
                ) {
                    Text("Retry")
                }
            }
        })
        state.loading -> null
        browseRowsFirstLoad -> null
        recommendationsOnly && browse.supported && browse.error != null && !hasVisibleShelves -> ({
            ContentFocusEmptyState(
                title = "Recommendations unavailable",
                body = browse.error,
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
            ) { focusModifier ->
                FilledTonalButton(
                    onClick = onEnsureBrowseFeed,
                    modifier = focusModifier.testTag(TvLibraryBrowseTestTags.RecommendationRetry),
                ) { Text("Retry") }
            }
        })
        showPersonalizedShelf && personalizedError != null && !hasVisibleShelves -> ({
            ContentFocusEmptyState(
                title = "Recommendations unavailable",
                body = personalizedError,
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
            ) { focusModifier ->
                FilledTonalButton(
                    onClick = onRetryPersonalized,
                    modifier = focusModifier.testTag(TvLibraryBrowseTestTags.RecommendationRetry),
                ) { Text("Retry") }
            }
        })
        else -> ({
            EmptyState(
                title = if (showPersonalizedShelf && personalizedLoading) "Loading your picks" else "No results",
                body = when {
                    showPersonalizedShelf && personalizedLoading -> "You can keep browsing while recommendations load."
                    recommendationsOnly -> "Search in the top bar finds any ${state.type.tvSearchNoun()}."
                    else -> "Choose another category or use Search in the top bar."
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
            )
        })
    }
    TvBrowseRenderer(
        routeKey = routeKey,
        resetKey = tvBrowseStableKey(
            "reset", routeKey, accountBoundaryEpoch.toString(), state.filter.toString(),
            state.categoryPrefix?.let { prefix ->
                "${prefix.providerId}:${prefix.value.length}:${prefix.value}"
            }.orEmpty(),
        ),
        shelves = browseShelves,
        contentPreparing = preparation.preparing,
        contentLoading = contentLoading,
        previewCoordinator = previewCoordinator,
        header = if (state.type == ContentType.LIVE) {
            { _, firstCardFocusRequester ->
                TvLibraryBrowseChrome(
                    type = state.type,
                    itemCount = state.items.size,
                    // While the route shows "Refreshing library…", the header does not repeat it.
                    loading = state.loading && browseStatus?.kind != TvBrowseStatusKind.LOADING,
                    hasMore = state.nextCursor != null,
                    sortMode = state.filter.sortMode,
                    categories = controlCategories,
                    selectedCategoryRemoteId = state.filter.categoryRemoteId,
                    selectedCategoryProviderId = state.filter.categoryProviderId?.let { providerId ->
                        canonicalProviderIds[providerId] ?: providerId
                    },
                    categoryPrefixOptions = categoryPrefixOptions,
                    selectedCategoryPrefix = selectedCategoryPrefix,
                    onSortChange = onSortChange,
                    onSelectCategory = onSelectCategory,
                    onSelectCategoryPrefix = onSelectCategoryPrefix,
                    showHiddenChannels = state.filter.showHidden,
                    onShowHiddenChannelsChange = onShowHiddenChannelsChange,
                    onOpenMultiView = onOpenMultiView,
                    firstCardFocusRequester = firstCardFocusRequester,
                )
            }
        } else {
            null
        },
        status = browseStatus,
        leadingContent = emptyList(),
        footerContent = footerContent,
        emptyContent = emptyContent,
        onShelfAction = { shelf ->
            if (shelf.key == fixtureProjection.shelf?.key) {
                viewModel.navigateRoot(AppRoute.Sports)
            }
        },
        onItemClick = { item ->
            val fixture = fixtureByBrowseKey[item.key]
            if (fixture != null) {
                viewModel.openFootballFixture(fixture)
                return@TvBrowseRenderer
            }
            val personalized = personalizedByBrowseKey[item.key]
            if (personalized == null) {
                onOpenEntry(item.entry)
            } else {
                when (personalized.item.primaryAction()) {
                    ContinuationPrimaryAction.DETAILS -> viewModel.requestOpenFeedItemDetails(personalized.item)
                    ContinuationPrimaryAction.PLAY -> viewModel.requestPlayFeedItem(personalized.item)
                }
            }
        },
        onItemLongClick = { item ->
            val personalized = personalizedByBrowseKey[item.key]
            menuEntry = personalized
            hiddenChannelMenuEntry = if (personalized == null) hideableChannelByBrowseKey[item.key] else null
            hiddenChannelMenuVersions = liveVersionsByBrowseKey[item.key].orEmpty()
        },
        hasLongClick = { item ->
            item.key in personalizedByBrowseKey || item.key in hideableChannelByBrowseKey
        },
        customActions = { browseItem ->
            personalizedByBrowseKey[browseItem.key]?.let { personalized ->
                val item = personalized.item
                continuationAccessibilityActions(
                    item = item,
                    onViewDetails = { viewModel.requestOpenFeedItemDetails(item) },
                    onStartOver = { viewModel.requestStartOverFeedItem(item) },
                    onMarkWatched = {
                        preserveFocusForMutation()
                        viewModel.markFeedItemWatched(item)
                    },
                    onRemove = {
                        preserveFocusForMutation()
                        viewModel.removeFeedItem(item)
                    },
                    onRate = { rating ->
                        if (rating == ContentRating.NOT_MY_THING && item.isRecommendation()) preserveFocusForMutation()
                        viewModel.feedItemRatings.rate(item, rating)
                    },
                )
            } ?: hideableChannelByBrowseKey[browseItem.key]?.let { entry ->
                listOf(
                    hiddenChannelAccessibilityAction(entry) { hidden ->
                        preserveFocusForMutation()
                        viewModel.setChannelHidden(entry.id, hidden)
                    },
                )
            }.orEmpty()
        },
        onVisibleItemsChange = { visibleItems ->
            val shelf = visibleItems.firstNotNullOfOrNull { projection.catalogShelfByBrowseKey[it.key] }
            if (shelf != null && shelf.needsCategoryFill(state.categoryShelvesPartial, categoryFills.requested)) {
                viewModel.fillLibraryCategories(shelf.categoryKeys)
            }
        },
        onFocusedItemChange = { browseItem, focused ->
            if (focused) {
                arrangement.focusedItemKey = browseItem.key
                personalizedByBrowseKey[browseItem.key]?.let { personalized ->
                    viewModel.recordRecommendationExposure(personalized.item)
                }
                val personalizedIndex = primaryPersonalizedIndexByBrowseKey[browseItem.key] ?: -1
                if (
                    personalizedHasMore &&
                    !personalizedLoadingMore &&
                    personalizedIndex >= (projection.primaryPersonalizedCount - 2).coerceAtLeast(0)
                ) {
                    onLoadMorePersonalized()
                }
            }
        },
        cardOwnsContentFocus = state.type != ContentType.LIVE,
        resolveMissingFocusTarget = !shelfPreparation.preparing && !state.loading &&
            (!showPersonalizedShelf || !personalizedLoading) && !browseRowsFirstLoad,
        modifier = modifier,
    )
    menuEntry?.let { personalized ->
        val item = personalized.item
        ContinuationActionsMenu(
            item = item,
            expanded = true,
            onDismiss = { menuEntry = null },
            onViewDetails = { viewModel.requestOpenFeedItemDetails(item) },
            onStartOver = { viewModel.requestStartOverFeedItem(item) },
            onMarkWatched = {
                preserveFocusForMutation()
                viewModel.markFeedItemWatched(item)
            },
            onRemove = {
                preserveFocusForMutation()
                viewModel.removeFeedItem(item)
            },
            ratings = viewModel.feedItemRatings,
            onBeforeHide = { preserveFocusForMutation() },
        )
    }
    hiddenChannelMenuEntry?.let { entry ->
        HiddenChannelActionsMenu(
            entry = entry,
            expanded = true,
            onDismiss = { hiddenChannelMenuEntry = null },
            onHiddenChange = { hidden ->
                preserveFocusForMutation()
                viewModel.setChannelHidden(entry.id, hidden)
            },
            otherVersions = hiddenChannelMenuVersions.filter { it.id != entry.id },
            onPlayVersion = onOpenEntry,
            modifier = Modifier.testTag(LibraryScreenTestTags.hiddenChannelMenu(entry.id)),
        )
    }
}


@Composable
internal fun TvLibraryBrowseChrome(
    type: ContentType,
    itemCount: Int,
    loading: Boolean,
    hasMore: Boolean,
    sortMode: SortMode,
    categories: List<Category>,
    selectedCategoryRemoteId: String?,
    selectedCategoryProviderId: Long?,
    onSortChange: (SortMode) -> Unit,
    onSelectCategory: (Category?) -> Unit,
    categoryPrefixOptions: List<LibraryCategoryPrefixOption> = emptyList(),
    selectedCategoryPrefix: LibraryCategoryPrefix? = null,
    onSelectCategoryPrefix: (LibraryCategoryPrefix?) -> Unit = {},
    showHiddenChannels: Boolean = false,
    onShowHiddenChannelsChange: (Boolean) -> Unit = {},
    onOpenMultiView: (() -> Unit)? = {},
    firstCardFocusRequester: FocusRequester? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    val chromeHeight = tvLibraryChromeHeight(fontScale)
    val visibleStatus = tvLibraryVisibleStatusLabel(itemCount, loading)
    val accessibilityStatus = visibleStatus
        ?: listOfNotNull(countLabel(itemCount, "item"), "more to load".takeIf { hasMore }).joinToString(", ")
    val routeControlFocus = Modifier.returnFocusToTelevisionNavigation(firstCardFocusRequester)
    val contentFocusSignal = LocalContentFocusSignal.current
    val firstControlFocusRequester = remember { FocusRequester() }
    var handledContentFocusSignal by remember { mutableIntStateOf(contentFocusSignal) }
    LaunchedEffect(contentFocusSignal) {
        val signalChanged = contentFocusSignal != handledContentFocusSignal
        handledContentFocusSignal = contentFocusSignal
        if (signalChanged && contentFocusSignal > 0) {
            // A cached library can publish its categories while this request is in flight. Keep
            // one requester alive across that chrome change so a single Down press cannot be lost.
            repeat(12) {
                withFrameNanos { }
                if (runCatching { firstControlFocusRequester.requestFocus() }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
            }
        }
    }
    val firstControlFocus = Modifier.focusRequester(firstControlFocusRequester)
    if (type == ContentType.LIVE) {
        TvLiveBrowseChrome(
            loading = loading,
            itemCount = itemCount,
            sortMode = sortMode,
            categories = categories,
            selectedCategoryRemoteId = selectedCategoryRemoteId,
            selectedCategoryProviderId = selectedCategoryProviderId,
            onSortChange = onSortChange,
            onSelectCategory = onSelectCategory,
            categoryPrefixOptions = categoryPrefixOptions,
            selectedCategoryPrefix = selectedCategoryPrefix,
            onSelectCategoryPrefix = onSelectCategoryPrefix,
            showHiddenChannels = showHiddenChannels,
            onShowHiddenChannelsChange = onShowHiddenChannelsChange,
            onOpenMultiView = onOpenMultiView,
            routeControlFocus = routeControlFocus,
            firstControlFocus = firstControlFocus,
        )
        return
    }
    val categoryOwnsContentFocus = categories.isNotEmpty()
    val sortOwnsContentFocus = categories.isEmpty()
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background.copy(alpha = .48f),
                        MaterialTheme.colorScheme.background.copy(alpha = .12f),
                    ),
                ),
            )
            .semantics {
                stateDescription = "${type.tvLibraryPluralLabel()}, $accessibilityStatus"
            }
            .testTag(TvLibraryBrowseTestTags.Chrome),
        color = Color.Transparent,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = chromeHeight)
                .padding(horizontal = TvScreenGutter, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            visibleStatus?.let { status ->
                Text(
                    status,
                    modifier = Modifier.testTag(TvLibraryBrowseTestTags.ChromeStatus),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
            if (categories.isNotEmpty()) {
                LibraryCategoryRow(
                    categories = categories,
                    selectedCategoryRemoteId = selectedCategoryRemoteId,
                    selectedCategoryProviderId = selectedCategoryProviderId,
                    onSelectCategory = onSelectCategory,
                    modifier = Modifier.weight(1f),
                    firstItemModifier = if (categoryOwnsContentFocus) firstControlFocus else Modifier,
                    itemFocusModifier = routeControlFocus,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            SortSelector(
                sortMode,
                onSortChange,
                compact = true,
                focusModifier = routeControlFocus.televisionActionFocusOutline().heightIn(min = 48.dp).then(
                    if (sortOwnsContentFocus) firstControlFocus else Modifier,
                ),
            )
        }
    }
}

/**
 * Live TV leads with channels: one quiet row holds the two filters a viewer changes (country and
 * category) and a single More button for the rarely used actions (Multiview, sort, hidden
 * channels). Counts and the old chip rail are gone; each category already has its own shelf.
 */
@Composable
private fun TvLiveBrowseChrome(
    loading: Boolean,
    itemCount: Int,
    sortMode: SortMode,
    categories: List<Category>,
    selectedCategoryRemoteId: String?,
    selectedCategoryProviderId: Long?,
    onSortChange: (SortMode) -> Unit,
    onSelectCategory: (Category?) -> Unit,
    categoryPrefixOptions: List<LibraryCategoryPrefixOption>,
    selectedCategoryPrefix: LibraryCategoryPrefix?,
    onSelectCategoryPrefix: (LibraryCategoryPrefix?) -> Unit,
    showHiddenChannels: Boolean,
    onShowHiddenChannelsChange: (Boolean) -> Unit,
    onOpenMultiView: (() -> Unit)?,
    routeControlFocus: Modifier,
    firstControlFocus: Modifier,
) {
    val fontScale = LocalDensity.current.fontScale
    val showPrefix = categoryPrefixOptions.isNotEmpty() || selectedCategoryPrefix != null
    val showCategories = categories.isNotEmpty()
    val controlWidth = 260.dp * fontScale.coerceAtLeast(1f)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                stateDescription = if (loading) "Live TV, loading" else "Live TV, ${countLabel(itemCount, "channel")}"
            }
            .testTag(TvLibraryBrowseTestTags.Chrome),
        color = Color.Transparent,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = tvLibraryChromeHeight(fontScale))
                .padding(horizontal = TvScreenGutter, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showPrefix) {
                LibraryCategoryPrefixSelector(
                    options = categoryPrefixOptions,
                    selected = selectedCategoryPrefix,
                    onSelect = onSelectCategoryPrefix,
                    allLabel = "All countries",
                    selectedLabel = { it },
                    modifier = routeControlFocus.then(firstControlFocus)
                        .widthIn(max = controlWidth).heightIn(min = 48.dp),
                )
            }
            if (showCategories) {
                TvLiveCategorySelector(
                    categories = categories,
                    selectedCategoryRemoteId = selectedCategoryRemoteId,
                    selectedCategoryProviderId = selectedCategoryProviderId,
                    onSelectCategory = onSelectCategory,
                    modifier = routeControlFocus.then(if (showPrefix) Modifier else firstControlFocus)
                        .widthIn(max = controlWidth).heightIn(min = 48.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            TvLiveMoreMenu(
                sortMode = sortMode,
                onSortChange = onSortChange,
                showHiddenChannels = showHiddenChannels,
                onShowHiddenChannelsChange = onShowHiddenChannelsChange,
                onOpenMultiView = onOpenMultiView,
                modifier = routeControlFocus
                    .then(if (showPrefix || showCategories) Modifier else firstControlFocus)
                    .heightIn(min = 48.dp),
            )
        }
    }
}

@Composable
private fun TvLiveCategorySelector(
    categories: List<Category>,
    selectedCategoryRemoteId: String?,
    selectedCategoryProviderId: Long?,
    onSelectCategory: (Category?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    val selected = categories.firstOrNull { category ->
        category.remoteId == selectedCategoryRemoteId &&
            (selectedCategoryProviderId == null || selectedCategoryProviderId == category.providerId)
    }
    val label = selected?.libraryControlLabel() ?: "All categories"
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = modifier
                .televisionActionFocusOutline()
                .semantics {
                    contentDescription = "Category"
                    stateDescription = label
                }
                .testTag(TvLibraryBrowseTestTags.CategorySelector),
        ) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .heightIn(max = 520.dp)
                .consumeTvModalEscapingKeys(onBack = { expanded = false }),
        ) {
            AppMenuItem(
                text = { Text("All categories") },
                onClick = {
                    expanded = false
                    onSelectCategory(null)
                },
                trailingIcon = if (selected == null) ({ Icon(Icons.Rounded.Check, null) }) else null,
                modifier = Modifier.testTag(LibraryCategoryRowTestTags.All),
            )
            categories.forEach { category ->
                AppMenuItem(
                    text = { Text(category.libraryControlLabel(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        expanded = false
                        onSelectCategory(category)
                    },
                    leadingIcon = if (category.locked) ({ Icon(Icons.Rounded.Lock, null, Modifier.size(16.dp)) }) else null,
                    trailingIcon = if (category == selected) ({ Icon(Icons.Rounded.Check, null) }) else null,
                    modifier = Modifier.testTag(LibraryCategoryRowTestTags.category(category.providerId, category.remoteId)),
                )
            }
        }
    }
}

@Composable
private fun TvLiveMoreMenu(
    sortMode: SortMode,
    onSortChange: (SortMode) -> Unit,
    showHiddenChannels: Boolean,
    onShowHiddenChannelsChange: (Boolean) -> Unit,
    onOpenMultiView: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = modifier
                .televisionActionFocusOutline()
                .semantics { contentDescription = "More Live TV options" }
                .testTag(TvLibraryBrowseTestTags.More),
        ) {
            Icon(Icons.Rounded.MoreHoriz, contentDescription = null, modifier = Modifier.size(22.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .heightIn(max = 520.dp)
                .consumeTvModalEscapingKeys(onBack = { expanded = false }),
        ) {
            if (onOpenMultiView != null) {
                AppMenuItem(
                    text = { Text("Multiview") },
                    onClick = {
                        expanded = false
                        onOpenMultiView()
                    },
                    leadingIcon = { Icon(Icons.Rounded.GridView, null, Modifier.size(20.dp)) },
                    modifier = Modifier.testTag(TvLibraryBrowseTestTags.Multiview),
                )
            }
            AppMenuItem(
                text = { Text(if (showHiddenChannels) "Hide hidden channels" else "Show hidden channels") },
                onClick = {
                    expanded = false
                    onShowHiddenChannelsChange(!showHiddenChannels)
                },
                leadingIcon = {
                    Icon(
                        if (showHiddenChannels) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        null,
                        Modifier.size(20.dp),
                    )
                },
                modifier = Modifier
                    .semantics {
                        selected = showHiddenChannels
                        stateDescription = if (showHiddenChannels) "On" else "Off"
                    }
                    .testTag(LibraryScreenTestTags.ShowHiddenChannels),
            )
            HorizontalDivider()
            Text(
                "Sort channels",
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SortMode.entries.forEach { sort ->
                AppMenuItem(
                    text = { Text(sort.label) },
                    onClick = {
                        expanded = false
                        onSortChange(sort)
                    },
                    trailingIcon = if (sort == sortMode) ({ Icon(Icons.Rounded.Check, null) }) else null,
                    modifier = Modifier.testTag(SortSelectorTestTags.option(sort)),
                )
            }
        }
    }
}

internal fun tvLibraryControlCategories(
    categories: List<Category>,
    canonicalProviderIds: Map<Long, Long>,
): List<Category> = categories
    .groupBy { category ->
        TvLibraryControlCategoryKey(
            providerId = canonicalProviderIds[category.providerId] ?: category.providerId,
            remoteId = category.remoteId,
            normalizedTitle = category.name.trim().lowercase(),
        )
    }
    .map { (key, matchingCategories) ->
        matchingCategories.firstOrNull { category -> category.providerId == key.providerId }
            ?: matchingCategories.first()
    }

internal fun shouldShowTvLibraryPersonalizedError(
    showPersonalizedShelf: Boolean,
    personalizedEntriesEmpty: Boolean,
    personalizedError: String?,
): Boolean = showPersonalizedShelf && personalizedEntriesEmpty && personalizedError != null

private fun ContentType.tvSearchNoun(): String = when (this) {
    ContentType.LIVE -> "channel"
    ContentType.MOVIE -> "movie"
    ContentType.SERIES -> "series"
    ContentType.EPISODE -> "episode"
}

private fun ContentType.tvLibraryPluralLabel(): String = when (this) {
    ContentType.LIVE -> "Live TV"
    ContentType.MOVIE -> "Movies"
    ContentType.SERIES -> "Series"
    ContentType.EPISODE -> "Episodes"
}
