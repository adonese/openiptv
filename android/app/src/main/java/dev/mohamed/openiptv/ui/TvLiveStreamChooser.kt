package dev.mohamed.openiptv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.technicalInfoDetailLabel
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.playback.DiscoveryPreviewState
import dev.mohamed.openiptv.playback.PreviewVideoQuality

internal data class LiveStreamOffer(val entry: MediaEntry, val streamLabel: String?)

/** Raw source IDs own rows. Quality updates and later batches cannot reorder existing offers. */
internal fun liveStreamOffers(entries: List<MediaEntry>, previousOrder: List<String> = emptyList()): List<LiveStreamOffer> {
    val distinct = entries.filter(MediaEntry::isLive).distinctBy(MediaEntry::id)
    val byId = distinct.associateBy(MediaEntry::id)
    val ordered = (previousOrder.filter(byId::containsKey) + distinct.map(MediaEntry::id)).distinct().map(byId::getValue)
    val counts = ordered.groupingBy { it.providerId to it.name }.eachCount()
    val ordinals = mutableMapOf<Pair<Long, String>, Int>()
    return ordered.map { entry ->
        val bucket = entry.providerId to entry.name
        val ordinal = (ordinals[bucket] ?: 0) + 1
        ordinals[bucket] = ordinal
        LiveStreamOffer(entry, counts.getValue(bucket).takeIf { it > 1 }?.let { "Stream $ordinal/$it" })
    }
}

internal object LiveStreamChooserTags {
    const val Preview = "live-stream-preview"
    const val Watch = "live-stream-watch"
    const val Retry = "live-stream-retry"
    const val EditSearch = "live-stream-edit-search"
    const val SearchRetry = "live-stream-search-retry"
    const val Loading = "live-stream-loading"
    const val Empty = "live-stream-empty"
    const val Incomplete = "live-stream-incomplete"
    fun row(id: String) = "live-stream-row:$id"
}

@Composable
internal fun TvLiveStreamChooser(
    state: AppUiState,
    providerName: String?,
    providerLabels: Map<Long, String>,
    onSearchQueryChange: (String) -> Unit,
    onRetrySearch: () -> Unit,
    onEntryClick: (MediaEntry) -> Unit,
    onSelectType: (ContentType?) -> Unit,
    resolvePreviewPlayback: suspend (String) -> PlaybackSpec,
    onPreviewQualityObserved: (PlaybackSpec, PreviewVideoQuality) -> Unit,
    modifier: Modifier = Modifier,
) {
    val resetKey = "${state.accountBoundaryEpoch}:${state.selectedProviderId}:${state.searchLiveFixtureIntent}:${state.searchQuery}"
    var selectionOwner by rememberSaveable { mutableStateOf(resetKey) }
    var priorOrder by rememberSaveable(resetKey) { mutableStateOf(emptyList<String>()) }
    val offers = remember(state.searchResults, priorOrder, selectionOwner, resetKey) { liveStreamOffers(state.searchResults, priorOrder.takeIf { selectionOwner == resetKey }.orEmpty()) }
    val ids = offers.map { it.entry.id }
    SideEffect { if (priorOrder != ids) priorOrder = ids }
    var selectedId by rememberSaveable(resetKey) { mutableStateOf<String?>(null) }
    var initialFocusHandled by rememberSaveable(resetKey) { mutableStateOf(false) }
    val selected = offers.firstOrNull { selectionOwner == resetKey && it.entry.id == selectedId } ?: offers.firstOrNull()
    val rowRequesters = remember(resetKey) { mutableMapOf<String, FocusRequester>() }
    val selectedRowRequester = remember(resetKey, selected?.entry?.id) {
        selected?.entry?.id?.let { rowRequesters.getOrPut(it) { FocusRequester() } }
    }
    val watchRequester = remember(resetKey) { FocusRequester() }
    val headerRequester = remember(resetKey) { FocusRequester() }
    val editRequester = remember(resetKey) { FocusRequester() }
    val retryRequester = remember(resetKey) { FocusRequester() }
    val incomplete = !state.searchLoading && (state.searchError != null || !state.searchResultsComplete)
    val recoveryRequester = if (incomplete) retryRequester else editRequester
    // Recovery opens the same query editor, preserving its draft, suggestions and Back behavior.
    var editingFieldKey by remember { mutableStateOf<String?>(null) }
    val fieldEditor = LocalTvFieldEditorController.current ?: remember(editingFieldKey) {
        TvFieldEditorController(
            activeFieldKey = editingFieldKey,
            openField = { editingFieldKey = it },
            closeField = { editingFieldKey = null },
        )
    }
    val listState = key(resetKey) { rememberLazyListState() }
    val journey = LocalBrowseJourneyState.current
    val journeyRoute = LocalBrowseJourneyRouteKey.current
    val pendingRestore = journeyRoute?.let { journey?.pendingFocusRestore(it) }
    val preview = rememberDiscoveryPreviewCoordinator(
        mode = state.settings.previewMode,
        resolvePlayback = resolvePreviewPlayback,
        onQualityObserved = onPreviewQualityObserved,
    )
    val previewState by preview.state.collectAsStateWithLifecycle()
    var comparisonHasFocus by remember { mutableStateOf(false) }
    // Metadata cannot restart dwell, and query/navigation focus must silence the preview.
    LaunchedEffect(selected?.entry?.id, comparisonHasFocus) {
        preview.focus(selected?.entry.takeIf { comparisonHasFocus })
    }
    ReconcileBrowseFocusShelvesEffect(
        shelves = listOf(
            BrowseFocusShelf("live-stream-header", listOf("search-header")),
            BrowseFocusShelf("live-stream-offers", ids.map(LiveStreamChooserTags::row)),
            BrowseFocusShelf("live-stream-recovery", if (offers.isEmpty()) {
                listOfNotNull(LiveStreamChooserTags.SearchRetry.takeIf { incomplete }, LiveStreamChooserTags.EditSearch)
            } else emptyList()),
        ),
        resolveMissingTarget = !state.searchLoading,
    )
    RestoreBrowseShelfFocusEffect(listState, ids.map(LiveStreamChooserTags::row))
    var recoveryHasFocus by remember(resetKey) { mutableStateOf(false) }
    // Capture ownership before removing the empty pane. Its focus-loss callback runs during
    // removal, while normal journey reconciliation deliberately waits for search completion.
    val recoveryOwnedFocus = recoveryHasFocus
    LaunchedEffect(resetKey, ids.isNotEmpty(), pendingRestore) {
        // Saveable restoration does not validate rememberSaveable inputs on a fresh composition.
        // A new fixture/query must not inherit another chooser's handled-entry intent.
        if (selectionOwner != resetKey) {
            selectionOwner = resetKey
            selectedId = null
            initialFocusHandled = false
        }
        if (pendingRestore != null) { initialFocusHandled = true; return@LaunchedEffect }
        if (ids.isNotEmpty() && fieldEditor.activeFieldKey != null) {
            // First fixture results must not pull focus out of the query editor.
            initialFocusHandled = true
            return@LaunchedEffect
        }
        if (ids.isNotEmpty() && recoveryOwnedFocus) {
            recoveryHasFocus = false
            initialFocusHandled = true
            headerRequester.requestFocus()
            return@LaunchedEffect
        }
        if (initialFocusHandled || ids.isEmpty()) return@LaunchedEffect
        initialFocusHandled = true
        if (state.searchLiveFixtureIntent != null) {
            withFrameNanos { }
            rowRequesters[ids.first()]?.requestFocus()
        }
    }
    val watch: (MediaEntry) -> Unit = { entry ->
        selectedId = entry.id
        if (journey != null && journeyRoute != null) {
            journey.retainFocusForDeparture(journeyRoute, LiveStreamChooserTags.row(entry.id))
        }
        onEntryClick(entry)
    }
    Column(modifier.fillMaxSize().padding(horizontal = TvScreenGutter, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CompositionLocalProvider(LocalTvFieldEditorController provides fieldEditor) {
                SearchTextField(
                    value = state.searchQuery, onValueChange = onSearchQueryChange,
                    label = providerName?.let { "Search $it" } ?: "Search all providers",
                    modifier = Modifier.weight(1f).focusRequester(headerRequester)
                        .browseJourneyFocusTarget("search-header")
                        .contentFocusTarget()
                        .returnFocusToTelevisionNavigation(selectedRowRequester ?: recoveryRequester),
                    testTag = SearchTestTags.GlobalQuery,
                    searchType = ContentType.LIVE,
                )
            }
            if (state.searchLiveFixtureIntent == null) {
                TvSearchTypeSelector(ContentType.LIVE, searchResultTypeOrder, onSelect = onSelectType)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Live streams", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            if (offers.isNotEmpty()) {
                Text(
                    when {
                        // A count while the search runs reads as final; say it is still looking.
                        state.searchLoading -> "Finding streams…"
                        incomplete -> "${countLabel(offers.size, "stream")} found"
                        else -> countLabel(offers.size, "stream")
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (offers.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.searchLoading) CircularProgressIndicator(Modifier.size(32.dp))
                    Text(
                        when {
                            state.searchLoading -> "Finding live streams…"
                            incomplete -> "Couldn't complete live stream search"
                            else -> "No live streams found"
                        },
                        modifier = Modifier.testTag(when {
                            state.searchLoading -> LiveStreamChooserTags.Loading
                            incomplete -> LiveStreamChooserTags.Incomplete
                            else -> LiveStreamChooserTags.Empty
                        }),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (!state.searchLoading) Text(
                        if (incomplete) "Retry the search or edit your search terms." else "Try a broader search, such as a team or channel name.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.onFocusChanged { recoveryHasFocus = it.hasFocus }.focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (incomplete) Button(
                            onClick = { headerRequester.requestFocus(); onRetrySearch() },
                            modifier = Modifier.heightIn(min = 48.dp).focusRequester(retryRequester).televisionActionFocusOutline()
                                .focusProperties { up = headerRequester; right = editRequester }
                                .browseJourneyFocusTarget(LiveStreamChooserTags.SearchRetry)
                                .testTag(LiveStreamChooserTags.SearchRetry),
                        ) { Text("Retry") }
                        OutlinedButton(
                            onClick = {
                                headerRequester.requestFocus()
                                fieldEditor.openField(SearchTestTags.GlobalQuery)
                            },
                            modifier = Modifier.heightIn(min = 48.dp).focusRequester(editRequester).televisionActionFocusOutline()
                                .focusProperties { up = headerRequester; if (incomplete) left = retryRequester }
                                .browseJourneyFocusTarget(LiveStreamChooserTags.EditSearch)
                                .testTag(LiveStreamChooserTags.EditSearch),
                        ) { Text("Edit search") }
                    }
                }
            }
            return@Column
        }
        if (state.searchLoading || incomplete) {
            TvInlineRefreshStatus(
                loading = state.searchLoading,
                error = if (incomplete) "Some search results could not be loaded" else null,
                onRetry = { headerRequester.requestFocus(); onRetrySearch() },
                modifier = Modifier.focusProperties { up = headerRequester; selectedRowRequester?.let { down = it } },
            )
        }
        Row(Modifier.fillMaxWidth().weight(1f).onFocusChanged {
            comparisonHasFocus = it.hasFocus
            if (!it.hasFocus) preview.focus(null)
        }.focusGroup(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(.42f).fillMaxHeight().testTag(SearchTestTags.ResultsList),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(offers, key = { it.entry.id }) { offer ->
                    val entry = offer.entry
                    val requester = remember(resetKey, entry.id) {
                        rowRequesters.getOrPut(entry.id) { FocusRequester() }
                    }
                    var focused by remember(entry.id) { mutableStateOf(false) }
                    OutlinedButton(
                        onClick = { watch(entry) },
                        modifier = Modifier.fillMaxWidth().height(56.dp)
                            .focusRequester(requester)
                            .televisionActionFocusOutline()
                            .focusProperties { right = watchRequester }
                            .browseJourneyFocusTarget(LiveStreamChooserTags.row(entry.id))
                            .onFocusChanged { focused = it.isFocused; if (it.isFocused) { selectedId = entry.id; preview.focus(entry) } }
                            .testTag(LiveStreamChooserTags.row(entry.id)),
                        shape = MaterialTheme.shapes.medium,
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (focused) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            contentColor = if (focused) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                            Text(listOfNotNull(providerLabels[entry.providerId], offer.streamLabel, entry.technicalInfoDetailLabel()).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(.58f).fillMaxHeight()) {
                // Reserve stable text/action geometry so a late quality label cannot resize video.
                val previewWidth = minOf(maxWidth, (maxHeight - 188.dp).coerceAtLeast(64.dp) * (16f / 9f))
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.width(previewWidth).aspectRatio(16f / 9f).align(Alignment.CenterHorizontally).background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.medium)
                        .testTag(LiveStreamChooserTags.Preview), contentAlignment = Alignment.Center) {
                        Text(selected?.entry?.name ?: "Choose a stream", Modifier.padding(20.dp), maxLines = 2)
                        DiscoveryPreviewSurface(preview, Modifier.matchParentSize(), showQualityBadge = true)
                    }
                    Text(selected?.entry?.name.orEmpty(), modifier = Modifier.height(56.dp), style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(selected?.entry?.let { providerLabels[it.providerId] }, selected?.streamLabel,
                        selected?.entry?.technicalInfoDetailLabel()).joinToString(" · "),
                        modifier = Modifier.height(40.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(when (previewState) {
                        is DiscoveryPreviewState.Playing -> "Live preview"
                        is DiscoveryPreviewState.Loading -> "Loading preview…"
                        is DiscoveryPreviewState.Dwelling -> "Preview starting…"
                        is DiscoveryPreviewState.Failed -> "Preview unavailable · You can still watch this stream"
                        is DiscoveryPreviewState.Finished -> "Preview finished"
                        else -> "Select a stream to watch"
                    }, modifier = Modifier.height(20.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.height(48.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = { selected?.entry?.let(watch) }, enabled = selected != null,
                            modifier = Modifier.focusRequester(watchRequester).televisionActionFocusOutline().focusProperties {
                                left = selected?.entry?.id?.let(rowRequesters::get) ?: FocusRequester.Default
                            }.testTag(LiveStreamChooserTags.Watch),
                        ) { Text("Watch") }
                        if (previewState is DiscoveryPreviewState.Failed || previewState is DiscoveryPreviewState.Finished) {
                            OutlinedButton(onClick = { preview.retryFocusedPreview() }, modifier = Modifier.televisionActionFocusOutline().focusProperties {
                                left = selected?.entry?.id?.let(rowRequesters::get) ?: FocusRequester.Default
                            }.testTag(LiveStreamChooserTags.Retry)) { Text("Retry preview") }
                        }
                    }
                }
            }
        }
    }
}
