package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.ContentRating
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.data.PreviewMode
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentation
import dev.mohamed.openiptv.domain.MediaPresentationCache
import dev.mohamed.openiptv.domain.NativeTitleParser
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.PreviewVideoQuality
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.SportsEvent
import dev.mohamed.openiptv.domain.mediaPresentation

internal data class TvHomeBrowseAdapter(
    val shelves: List<TvBrowseShelf>,
    val continuationByItemKey: Map<String, FeedItem>,
    val directPlayItemKeys: Set<String>,
    val libraryTypeByShelfKey: Map<String, ContentType>,
    val fixtureByItemKey: Map<String, FootballFixture>,
    val sportsShelfKey: String?,
    val sportsEventByItemKey: Map<String, SportsEvent> = emptyMap(),
)

private val EmptyTvHomeBrowseAdapter = TvHomeBrowseAdapter(
    shelves = emptyList(),
    continuationByItemKey = emptyMap(),
    directPlayItemKeys = emptySet(),
    libraryTypeByShelfKey = emptyMap(),
    fixtureByItemKey = emptyMap(),
    sportsShelfKey = null,
)

private val EmptySportsEventBrowseProjection = SportsEventBrowseProjection(shelf = null, eventByItemKey = emptyMap())

private data class TvSearchBrowseProjection(
    val shelves: List<TvBrowseShelf> = emptyList(),
    /** The provider editions each card opens, keyed by the card's media id. */
    val editionsById: Map<String, List<MediaEntry>> = emptyMap(),
    val resultCount: Int = 0,
    /** The query these results answer, and the result list they were prepared from. */
    val query: String = "",
    val source: List<MediaEntry> = emptyList(),
    /** The year/versions (or now-playing) line under each card, keyed by item key. */
    val captions: Map<String, String> = emptyMap(),
)

private val TvBrowseEmptyBodyModifier = Modifier
    .fillMaxWidth()
    .heightIn(min = 220.dp, max = 280.dp)

internal fun tvHomeBrowseAdapter(
    routeKey: String,
    continuationSections: List<dev.mohamed.openiptv.domain.FeedSection>,
    rows: List<HomeRow>,
    programs: Map<String, List<Program>>,
    fixtures: List<FootballFixture> = emptyList(),
    presentationCache: MediaPresentationCache? = null,
    fixtureProjection: FootballFixtureBrowseProjection = footballFixtureBrowseProjection(routeKey, fixtures),
    sportsProjection: SportsEventBrowseProjection = EmptySportsEventBrowseProjection,
): TvHomeBrowseAdapter {
    val entries = rows.flatMap(HomeRow::items) + continuationSections.flatMap { section ->
        section.items.flatMap { item -> listOfNotNull(item.media, item.parentSeries) }
    }
    val presentations = presentationCache?.presentations(entries)
        ?.let { entries.zip(it).toMap() }.orEmpty()
    fun presentation(entry: MediaEntry) = presentations[entry] ?: entry.mediaPresentation()
    val recommendationShelves = tvPrimaryPersonalizedShelves(continuationSections) { item ->
        item.feedIdentityKeys(presentation(item.parentSeries ?: item.media).displayTitle)
    }
    val continuationByItemKey = LinkedHashMap<String, FeedItem>()
    val directPlayItemKeys = linkedSetOf<String>()
    val libraryTypeByShelfKey = LinkedHashMap<String, ContentType>()
    val shelves = buildList {
        // Football follows Continue watching, so what the viewer was watching stays first.
        var fixturesIndex = 0
        recommendationShelves.forEach { shelf ->
            val sourceShelfKey = tvBrowseStableKey("home-feed", shelf.sectionId)
            val items = shelf.entries.map { railEntry ->
                val feedItem = railEntry.item
                val key = tvBrowseItemKey(routeKey, sourceShelfKey, feedItem.tvPersonalizedFocusKey())
                continuationByItemKey[key] = feedItem
                val title = presentation(feedItem.parentSeries?.takeIf { it.name.isNotBlank() } ?: feedItem.media)
                    .displayTitle
                val entry = feedItem.continuationDiscoveryEntry(seriesTitle = title)
                TvBrowseItem(
                    key = key,
                    entry = entry,
                    displayTitle = title,
                    metadata = feedItem.continuationContext(presentation(feedItem.media), seriesTitle = title),
                    supportingText = feedItem.continuationSupportingText(),
                    progress = entry.continuationCardProgress(),
                    progressTestTag = entry.continuationCardProgress()?.let {
                        TvDiscoveryTestTags.ResumeProgress
                    },
                    testTag = HomeTestTags.continuationCard(feedItem.id),
                )
            }
            if (items.isNotEmpty()) {
                add(
                    TvBrowseShelf(
                        key = tvBrowseShelfKey(routeKey, sourceShelfKey),
                        title = shelf.title,
                        items = items,
                        testTag = HomeTestTags.continuationRow(shelf.sectionId),
                        revealWhenAdded = shelf.sectionId == CONTINUE_WATCHING_SECTION_ID,
                    ),
                )
                if (shelf.sectionId == CONTINUE_WATCHING_SECTION_ID) fixturesIndex = size
            }
        }
        // Live and major sports replace the fixture list on Home: one sports row, each card
        // watchable. The full fixture list stays on the Sports tab.
        (sportsProjection.shelf ?: fixtureProjection.shelf)?.let { add(fixturesIndex, it) }
        tvHomeRowSourceKeys(rows).zip(rows).forEach { (sourceShelfKey, row) ->
            val items = row.items.map { entry ->
                tvBrowseMediaItem(
                    routeKey = routeKey,
                    sourceShelfKey = sourceShelfKey,
                    entry = entry,
                    programs = programs[entry.id].orEmpty(),
                    presentation = presentation(entry),
                ).also { browseItem ->
                    if (rowOpensPlayer(row, entry)) directPlayItemKeys += browseItem.key
                }
            }
            if (items.isNotEmpty()) {
                val shelfKey = tvBrowseShelfKey(routeKey, sourceShelfKey)
                row.type?.let { type -> libraryTypeByShelfKey[shelfKey] = type }
                add(
                    TvBrowseShelf(
                        key = shelfKey,
                        title = tvHomeRowTitle(row.title),
                        items = items,
                        actionLabel = row.type?.let { "View all" },
                        compact = row.type == ContentType.LIVE || items.size <= 2,
                    ),
                )
            }
        }
    }
    return TvHomeBrowseAdapter(
        shelves = shelves,
        continuationByItemKey = continuationByItemKey,
        directPlayItemKeys = directPlayItemKeys,
        libraryTypeByShelfKey = libraryTypeByShelfKey,
        fixtureByItemKey = if (sportsProjection.shelf != null) emptyMap() else fixtureProjection.fixtureByItemKey,
        sportsShelfKey = (sportsProjection.shelf ?: fixtureProjection.shelf)?.key,
        sportsEventByItemKey = sportsProjection.eventByItemKey,
    )
}

/** TV calls favourites "My list"; the shared Home row keeps its phone title (and its stable key). */
internal fun tvHomeRowTitle(title: String): String =
    if (title == "Favorite channels") "My list · Live TV" else title

internal fun tvHomeRowSourceKeys(rows: List<HomeRow>): List<String> {
    val occurrences = mutableMapOf<String, Int>()
    return rows.map { row ->
        val base = tvBrowseStableKey(
            "home-row",
            row.title,
            row.type?.name.orEmpty(),
            row.directPlay.toString(),
        )
        val occurrence = occurrences[base] ?: 0
        occurrences[base] = occurrence + 1
        tvBrowseStableKey("home-row-instance", base, occurrence.toString())
    }
}

/**
 * TV Search results as one shelf per type, like Home. The best match's type comes first and each
 * shelf keeps the server's ranking. A film or series and its provider editions (other languages,
 * subtitles or qualities) share one card, which opens the editions; each live source keeps its own.
 */
internal fun tvSearchBrowseShelves(
    routeKey: String,
    entries: List<MediaEntry>,
    programs: Map<String, List<Program>>,
    query: String,
    filterKey: String = "all",
    providerLabels: Map<Long, String> = emptyMap(),
    presentation: (MediaEntry) -> MediaPresentation = { it.mediaPresentation() },
    groups: List<SearchResultGroup> = tvSearchResultGroups(entries, presentation),
): List<TvBrowseShelf> {
    val queryKey = query.trim().lowercase()
    return groups.groupBy { group -> group.primary.type }.map { (type, typeGroups) ->
        val sourceShelfKey = tvBrowseStableKey("search-results", queryKey, filterKey, type.name.lowercase())
        TvBrowseShelf(
            key = tvBrowseShelfKey(routeKey, sourceShelfKey),
            title = type.displayName(),
            items = typeGroups.map { group ->
                tvSearchBrowseItem(routeKey, sourceShelfKey, group, programs[group.primary.id].orEmpty(), providerLabels, presentation)
            },
            testTag = SearchTestTags.resultRow(type),
        )
    }
}

private fun tvSearchBrowseItem(
    routeKey: String,
    sourceShelfKey: String,
    group: SearchResultGroup,
    programs: List<Program>,
    providerLabels: Map<Long, String>,
    presentation: (MediaEntry) -> MediaPresentation,
): TvBrowseItem {
    val entry = group.primary
    val providerLabel = providerLabels[entry.providerId]?.takeIf(String::isNotBlank)
    val item = tvBrowseMediaItem(
        routeKey = routeKey,
        sourceShelfKey = sourceShelfKey,
        entry = entry,
        programs = programs,
        metadataPrefix = providerLabel,
        // Like every card: a quality badge only when it stands out (4K and above).
        presentation = presentation(entry),
    )
    if (entry.isLive) return item
    // The shelf already names the type. Say only what tells this title and its editions apart.
    val versions = "${group.editions.size} versions".takeIf { group.editions.size > 1 }
    return item.copy(
        metadata = (listOfNotNull(providerLabel) + searchEditionFacts(entry, group.editions, presentation)).joinToString(" · "),
        supportingText = listOfNotNull(versions, item.supportingText?.takeIf(String::isNotBlank))
            .joinToString(" · ")
            .ifBlank { null },
    )
}

@Composable
internal fun TvHomeBrowse(
    state: AppUiState,
    viewModel: AppViewModel,
    modifier: Modifier = Modifier,
) {
    val routeKey = remember(state.selectedProviderId) {
        "home:${state.selectedProviderId ?: "all"}"
    }
    val presentationCache = remember(state.accountBoundaryEpoch, routeKey) {
        MediaPresentationCache(parseBatch = NativeTitleParser::parseBatch)
    }
    val fixtureProjection = rememberFootballFixtureBrowseProjection(routeKey, state.footballFixtures.items)
    val sportsNow = rememberFootballFixtureNow(active = state.sportsEvents.items.isNotEmpty())
    val sportsProjection = remember(routeKey, state.sportsEvents.items, state.sportsReminders, sportsNow) {
        sportsEventBrowseProjection(routeKey, state.sportsEvents.items, state.sportsReminders, sportsNow)
    }
    val preparation by rememberPreparedTvBrowseProjection(
        state.accountBoundaryEpoch to routeKey,
        EmptyTvHomeBrowseAdapter,
        routeKey,
        state.continuationFeed.sections,
        state.homeRows,
        state.homePrograms,
        fixtureProjection,
        sportsProjection,
    ) {
        tvHomeBrowseAdapter(
            routeKey = routeKey,
            continuationSections = state.continuationFeed.sections,
            rows = state.homeRows,
            programs = state.homePrograms,
            fixtures = state.footballFixtures.items,
            presentationCache = presentationCache,
            fixtureProjection = fixtureProjection,
            sportsProjection = sportsProjection,
        )
    }
    val adapter = preparation.projection
    val previewCoordinator = rememberDiscoveryPreviewCoordinator(
        mode = state.settings.previewMode,
        resolvePlayback = viewModel::resolveDiscoveryPreviewPlayback,
        onQualityObserved = viewModel::recordPreviewVideoQuality,
    )
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    var menuItem by remember { mutableStateOf<FeedItem?>(null) }
    var sportsMenuEvent by remember { mutableStateOf<SportsEvent?>(null) }
    RouteModalActiveEffect(menuItem != null)
    fun preserveFocusForMutation() {
        if (journeyRouteKey != null) journeyState?.requestFocusRestore(journeyRouteKey)
    }
    val hasShelves = adapter.shelves.isNotEmpty()
    // A viewer switch keeps its avatar up until this boundary's Home has drawn shelves.
    LaunchedEffect(state.accountBoundaryEpoch, hasShelves) {
        if (hasShelves) HomeShelvesSignal.rendered(state.accountBoundaryEpoch)
    }
    // One message, never two failures joined: both are already worded for viewers
    // (userFacingErrorMessage), and one Retry reloads the rows and the fixtures together.
    val homeError = state.rowScreenError ?: state.footballFixtures.error
    val chromeStatus = if (hasShelves && homeError != null) {
        TvBrowseStatus(
            kind = TvBrowseStatusKind.ERROR,
            message = homeError,
            onRetry = viewModel::retryRowScreen,
        )
    } else {
        null
    }
    val emptyContent: @Composable () -> Unit = when {
        state.busy || preparation.preparing -> ({
            ContentFocusLoadingPane("Building your home screen", TvBrowseEmptyBodyModifier)
        })
        state.rowScreenError != null -> ({
            ContentFocusEmptyState("Home failed", state.rowScreenError, TvBrowseEmptyBodyModifier) { focusModifier ->
                FilledTonalButton(onClick = viewModel::retryRowScreen, modifier = focusModifier) {
                    Text("Retry")
                }
            }
        })
        state.continuationFeed.loading -> ({
            ContentFocusLoadingPane("Loading your home screen", TvBrowseEmptyBodyModifier)
        })
        state.continuationFeed.error != null -> ({
            ContentFocusEmptyState(
                "Home feed failed",
                state.continuationFeed.error,
                TvBrowseEmptyBodyModifier,
            ) { focusModifier ->
                FilledTonalButton(onClick = viewModel::retryContinuationFeed, modifier = focusModifier) {
                    Text("Retry")
                }
            }
        })
        state.footballFixtures.loading -> ({
            ContentFocusLoadingPane("Loading football fixtures", TvBrowseEmptyBodyModifier)
        })
        state.footballFixtures.error != null -> ({
            ContentFocusEmptyState(
                "Football fixtures failed",
                state.footballFixtures.error,
                TvBrowseEmptyBodyModifier,
            ) { focusModifier ->
                FilledTonalButton(onClick = viewModel::retryRowScreen, modifier = focusModifier) {
                    Text("Retry")
                }
            }
        })
        else -> ({
            ContentFocusEmptyState(
                "No content yet",
                "Your provider is connected but its catalog is still empty.",
                TvBrowseEmptyBodyModifier,
            ) { focusModifier ->
                FilledTonalButton(
                    onClick = { viewModel.navigateRoot(AppRoute.Providers) },
                    modifier = focusModifier.testTag(HomeTestTags.EmptyProviderStatus),
                ) {
                    Text("Provider status")
                }
            }
        })
    }
    TvBrowseRenderer(
        routeKey = routeKey,
        resetKey = tvBrowseStableKey("reset", routeKey, state.accountBoundaryEpoch.toString()),
        shelves = adapter.shelves,
        contentPreparing = preparation.preparing,
        contentLoading = state.rowScreenError == null && state.continuationFeed.error == null &&
            state.footballFixtures.error == null &&
            (state.busy || state.continuationFeed.loading || state.footballFixtures.loading),
        previewCoordinator = previewCoordinator,
        status = chromeStatus,
        // Saved picks stay on screen quietly when a refresh fails; the next visit retries.
        footerContent = emptyList(),
        emptyContent = emptyContent,
        onItemClick = { browseItem ->
            val feedItem = adapter.continuationByItemKey[browseItem.key]
            val fixture = adapter.fixtureByItemKey[browseItem.key]
            val sportsEvent = adapter.sportsEventByItemKey[browseItem.key]
            when {
                sportsEvent != null -> viewModel.openSportsEvent(sportsEvent)
                fixture != null -> viewModel.openFootballFixture(fixture)
                feedItem != null && feedItem.primaryAction() == ContinuationPrimaryAction.DETAILS ->
                    viewModel.requestOpenFeedItemDetails(feedItem)
                feedItem != null -> viewModel.requestPlayFeedItem(feedItem)
                browseItem.key in adapter.directPlayItemKeys -> viewModel.requestPlay(browseItem.entry.id)
                else -> viewModel.openDetails(browseItem.entry.id)
            }
        },
        onItemLongClick = { browseItem ->
            adapter.sportsEventByItemKey[browseItem.key]?.let { sportsMenuEvent = it }
                ?: run { menuItem = adapter.continuationByItemKey[browseItem.key] }
        },
        hasLongClick = { browseItem ->
            browseItem.key in adapter.continuationByItemKey || browseItem.key in adapter.sportsEventByItemKey
        },
        customActions = { browseItem ->
            adapter.continuationByItemKey[browseItem.key]
                ?.let { feedItem ->
                    continuationBrowseAccessibilityActions(
                        item = feedItem,
                        viewModel = viewModel,
                        preserveFocusForMutation = ::preserveFocusForMutation,
                    )
                }
                .orEmpty()
        },
        onVisibleItemsChange = { visibleItems ->
            visibleItems.forEach { browseItem ->
                adapter.continuationByItemKey[browseItem.key]
                    ?.let(viewModel::recordRecommendationExposure)
            }
        },
        onShelfAction = { shelf ->
            if (shelf.key == adapter.sportsShelfKey) {
                viewModel.navigateRoot(AppRoute.Sports)
            } else adapter.libraryTypeByShelfKey[shelf.key]?.let { type ->
                viewModel.navigateRoot(AppRoute.Library(type))
            }
        },
        resolveMissingFocusTarget = !state.busy && !preparation.preparing &&
            !state.continuationFeed.loading && !state.footballFixtures.loading,
        modifier = modifier,
    )
    sportsMenuEvent?.let { event ->
        SportsEventActionsDialog(
            event = event,
            reminded = event.id in state.sportsReminders,
            onWatch = viewModel::watchSportsEventChannel,
            onToggleReminder = { viewModel.toggleSportsReminder(event) },
            onDismiss = { sportsMenuEvent = null },
            onMatchDetails = { viewModel.openSportsEventMatch(event) },
        )
    }
    menuItem?.let { item ->
        ContinuationActionsMenu(
            item = item,
            expanded = true,
            onDismiss = { menuItem = null },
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
            onBeforeHide = ::preserveFocusForMutation,
        )
    }
}

@Composable
internal fun TvHomeRowsBrowse(
    title: String,
    rows: List<HomeRow>,
    programs: Map<String, List<Program>>,
    loading: Boolean,
    error: String?,
    previewMode: PreviewMode,
    onRetry: () -> Unit,
    viewModel: AppViewModel,
    resetKey: Any? = title,
    modifier: Modifier = Modifier,
    accountBoundaryEpoch: Long = 0L,
) {
    val routeKey = remember(title) { "rows:${title.lowercase()}" }
    val presentationCache = remember(accountBoundaryEpoch, routeKey) {
        MediaPresentationCache(parseBatch = NativeTitleParser::parseBatch)
    }
    val preparation by rememberPreparedTvBrowseProjection(
        Triple(accountBoundaryEpoch, routeKey, resetKey),
        EmptyTvHomeBrowseAdapter,
        routeKey, rows, programs,
    ) {
        tvHomeBrowseAdapter(routeKey, emptyList(), rows, programs, presentationCache = presentationCache)
    }
    val adapter = preparation.projection
    val previewCoordinator = rememberDiscoveryPreviewCoordinator(
        mode = previewMode,
        resolvePlayback = viewModel::resolveDiscoveryPreviewPlayback,
        onQualityObserved = viewModel::recordPreviewVideoQuality,
    )
    val hasShelves = adapter.shelves.isNotEmpty()
    val chromeStatus = if (hasShelves) {
        tvBrowseRefreshStatus(loading, error, "Refreshing ${title.lowercase()}…", onRetry)
    } else null
    val browseResetKey = remember(accountBoundaryEpoch, routeKey, resetKey) {
        tvBrowseStableKey("reset", routeKey, accountBoundaryEpoch.toString(), resetKey.toString())
    }
    val emptyContent: @Composable () -> Unit = when {
        loading || preparation.preparing -> ({
            ContentFocusLoadingPane("Loading ${title.lowercase()}", TvBrowseEmptyBodyModifier)
        })
        error != null -> ({
            ContentFocusEmptyState("$title failed", error, TvBrowseEmptyBodyModifier) { focusModifier ->
                FilledTonalButton(onClick = onRetry, modifier = focusModifier) { Text("Retry") }
            }
        })
        else -> ({
            ContentFocusEmptyState(
                title,
                "Nothing has been added here yet.",
                TvBrowseEmptyBodyModifier,
            )
        })
    }
    TvBrowseRenderer(
        routeKey = routeKey,
        resetKey = browseResetKey,
        shelves = adapter.shelves,
        contentPreparing = preparation.preparing,
        contentLoading = loading && error == null,
        previewCoordinator = previewCoordinator,
        status = chromeStatus,
        emptyContent = emptyContent,
        onItemClick = { browseItem ->
            if (browseItem.key in adapter.directPlayItemKeys) {
                viewModel.requestPlay(browseItem.entry.id)
            } else {
                viewModel.openDetails(browseItem.entry.id)
            }
        },
        onShelfAction = { shelf ->
            adapter.libraryTypeByShelfKey[shelf.key]?.let { type ->
                viewModel.navigateRoot(AppRoute.Library(type))
            }
        },
        resolveMissingFocusTarget = !loading && !preparation.preparing,
        modifier = modifier,
    )
}

/**
 * TV Search: an on-screen keyboard beside results that follow every key press. A big match from
 * Sports keeps its dedicated live-stream chooser.
 */
@Composable
internal fun TvSearchBrowse(
    state: AppUiState,
    providerName: String?,
    providerLabels: Map<Long, String> = emptyMap(),
    onSearchQueryChange: (String) -> Unit,
    onRetrySearch: () -> Unit,
    onEntryClick: (MediaEntry) -> Unit,
    onOpenEditions: (List<MediaEntry>) -> Unit = {},
    resolvePreviewPlayback: suspend (String) -> PlaybackSpec,
    onPreviewQualityObserved: (PlaybackSpec, PreviewVideoQuality) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    /** Each key press. It searches without saving every prefix to the recent searches. */
    onTypeQuery: (String) -> Unit = onSearchQueryChange,
    /** The query as it stands now, between frames; see [TvSearchScreen]. */
    readQuery: () -> String = { state.searchQuery },
) {
    // TV Search has no type filter. Only a big match from Sports narrows it to live streams.
    val liveOnly = state.searchLiveFixtureIntent != null
    SearchAssistanceQueryEffect(state.searchQuery, ContentType.LIVE.takeIf { liveOnly }, state.accountBoundaryEpoch)
    TvSearchBrowseContent(state, providerName, providerLabels, onSearchQueryChange, onTypeQuery, readQuery, onRetrySearch, onEntryClick,
        onOpenEditions, resolvePreviewPlayback, onPreviewQualityObserved, modifier, liveOnly)
}

@Composable
private fun TvSearchBrowseContent(
    state: AppUiState,
    providerName: String?,
    providerLabels: Map<Long, String>,
    onSearchQueryChange: (String) -> Unit,
    onTypeQuery: (String) -> Unit,
    readQuery: () -> String,
    onRetrySearch: () -> Unit,
    onEntryClick: (MediaEntry) -> Unit,
    onOpenEditions: (List<MediaEntry>) -> Unit,
    resolvePreviewPlayback: suspend (String) -> PlaybackSpec,
    onPreviewQualityObserved: (PlaybackSpec, PreviewVideoQuality) -> Unit,
    modifier: Modifier,
    liveOnly: Boolean,
) {
    if (liveOnly) {
        TvLiveStreamChooser(
            state = state,
            providerName = providerName,
            providerLabels = providerLabels,
            onSearchQueryChange = onSearchQueryChange,
            onRetrySearch = onRetrySearch,
            onEntryClick = onEntryClick,
            // Its type selector shows only without a fixture, which never reaches it from here.
            onSelectType = {},
            resolvePreviewPlayback = resolvePreviewPlayback,
            onPreviewQualityObserved = onPreviewQualityObserved,
            // The search screen below applies the shell inset itself; this chooser does not.
            modifier = modifier.padding(top = LocalTvShellContentTopInset.current),
        )
        return
    }
    val routeKey = remember(state.selectedProviderId) {
        "search:${state.selectedProviderId ?: "all"}"
    }
    val presentationCache = remember(state.accountBoundaryEpoch, routeKey) {
        MediaPresentationCache(parseBatch = NativeTitleParser::parseBatch)
    }
    // A provider's name tells results apart only while Search spans several providers.
    val resultProviderLabels = providerLabels.takeIf { state.selectedProviderId == null && it.size > 1 }.orEmpty()
    val preparation by rememberPreparedTvBrowseProjection(
        Triple(state.accountBoundaryEpoch, routeKey, state.searchQuery),
        TvSearchBrowseProjection(),
        routeKey,
        state.searchResults,
        state.searchPrograms,
        state.searchQuery,
        resultProviderLabels,
    ) {
        // Keep the server order and every distinct source, including identical provider versions.
        val results = state.searchResults.distinctBy(MediaEntry::id)
        val prepared = presentationCache.presentations(results)
        val presentationsById = results.mapIndexed { index, entry -> entry.id to prepared[index] }.toMap()
        val presentation: (MediaEntry) -> MediaPresentation = { entry -> presentationsById.getValue(entry.id) }
        val groups = tvSearchResultGroups(results, presentation)
        val editionsById = groups.associate { group -> group.primary.id to group.editions }
        val shelves = tvSearchBrowseShelves(
            routeKey = routeKey,
            entries = results,
            programs = state.searchPrograms,
            query = state.searchQuery,
            providerLabels = resultProviderLabels,
            presentation = presentation,
            groups = groups,
        )
        TvSearchBrowseProjection(
            shelves = shelves,
            editionsById = editionsById,
            resultCount = groups.size,
            query = state.searchQuery,
            source = state.searchResults,
            captions = shelves.flatMap(TvBrowseShelf::items).associate { item ->
                item.key to tvSearchCardCaption(
                    item,
                    editionCount = editionsById[item.entry.id]?.size ?: 1,
                    year = item.entry.cardYearLabel(presentation(item.entry)),
                )
            },
        )
    }
    val projection = preparation.projection
    // New results reach the screen one frame before their preparation starts. Until the shown
    // projection was built from them, they are still being prepared, not an empty answer.
    val current = projection.query == state.searchQuery &&
        (projection.source === state.searchResults || projection.source == state.searchResults)
    TvSearchScreen(
        query = state.searchQuery,
        results = TvSearchResults(projection.query, projection.shelves, projection.captions),
        preparing = preparation.preparing || !current,
        loading = state.searchLoading && state.searchError == null,
        error = state.searchError,
        onTypeQuery = onTypeQuery,
        onSubmitQuery = onSearchQueryChange,
        onRetry = onRetrySearch,
        onItemClick = { item ->
            val editions = projection.editionsById[item.entry.id].orEmpty()
            if (editions.size > 1) onOpenEditions(editions) else onEntryClick(item.entry)
        },
        modifier = modifier,
        scopeKey = state.accountBoundaryEpoch to routeKey,
        readQuery = readQuery,
    )
}

private fun continuationBrowseAccessibilityActions(
    item: FeedItem,
    viewModel: AppViewModel,
    preserveFocusForMutation: () -> Unit,
): List<CustomAccessibilityAction> = continuationAccessibilityActions(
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
