package dev.mohamed.openiptv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.domain.TMDB_EPISODE_METADATA_SOURCE
import dev.mohamed.openiptv.domain.externalMetadataSource
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import kotlinx.coroutines.launch

/** Journey key of the Resume/Play action: returning from the player lands there again. */
internal const val SERIES_DETAILS_PRIMARY_FOCUS_KEY = "details-action:primary"

/**
 * Every line of a title block starts at the layout's start edge, while each string keeps its own
 * reading direction ([direction], by default its first strong letter): Arabic reads RTL from the
 * left edge of an English page, English LTR from the right edge of a mirrored one. TextAlign.Start
 * would follow each string's direction instead and leave a ragged edge between lines.
 */
@Composable
@ReadOnlyComposable
internal fun TextStyle.atLayoutStart(direction: TextDirection = TextDirection.Content): TextStyle = copy(
    textDirection = direction,
    textAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left,
)

/** Episode codes, counts and ranges never reorder, whatever the layout direction. */
internal fun TextStyle.leftToRight(): TextStyle = copy(textDirection = TextDirection.Ltr)

/** The type sizes series and movie Details share, so their start columns read alike. */
internal object DetailsTextStyles {
    val title: TextStyle
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp, lineHeight = 32.sp)
    val primaryAction: TextStyle
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.typography.labelLarge.copy(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
    /** Secondary action labels and the caption naming the focused action, as the thumbs' label. */
    val secondaryAction: TextStyle
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val synopsis: TextStyle
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp)
    /** The next episode's line and a movie's time left. */
    val progress: TextStyle
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal)
}

private val remoteDirectionKeys = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)

/** Remembers focus facts without making focus moves observable state. */
private class SeriesDetailsFocusMemory {
    var lastAction: FocusRequester? = null
    /** The focused row, read only by Rewind/Fast-forward paging. */
    var focusedEpisodeId: String? = null
    /**
     * Set by Up/Down inside the season list. Only such a move selects the newly focused season or
     * range; focus that lands there any other way (window focus returning, a restore) does not.
     */
    var railMoveArmed: Boolean = false
}

/** One entry of a Details More menu (series and movies). */
internal class DetailsMoreAction(
    val label: String,
    val icon: ImageVector,
    val tag: String,
    val spokenLabel: String = label,
    val enabled: Boolean = true,
    /** False when the action opens a dialog or panel, whose dismissal returns focus to More. */
    val returnsFocus: Boolean,
    val onClick: () -> Unit,
)

/**
 * TV series Details as a split view, after Netflix's title page and episode list. The start
 * column describes the series: its art, title, facts, synopsis, the next episode on Resume or
 * Play, and Start over, My list, Rate and More (other versions, refresh and About). It does
 * not follow focus through the list. A season list, left out for a short single season, sits
 * beside a vertical episode list.
 *
 * Focus: Details opens on Resume; Down reaches the secondary actions. The end direction moves
 * actions → selected season (or the list itself when there is no season list) → the list at its
 * next-up episode → the row's ⋮; the start direction walks back. Back from the seasons or
 * episodes returns to Resume first.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvSeriesDetails(
    entry: MediaEntry,
    series: SeriesDetails?,
    seriesLoading: Boolean,
    seriesError: String?,
    onRetrySeries: () -> Unit,
    onPlayEpisode: (Episode) -> Unit,
    onPlayEpisodeFromStart: (Episode) -> Unit,
    onToggleFavorite: () -> Unit,
    onMarkEpisodeWatched: (Episode) -> Unit,
    onMarkEpisodeUnwatched: (Episode) -> Unit,
    requestInitialActionFocus: Boolean,
    versions: List<MediaEntry>,
    versionsLoading: Boolean,
    versionsError: String?,
    versionProviderLabels: Map<Long, String>,
    onOpenVersion: (MediaEntry) -> Unit,
    onRetryVersions: () -> Unit,
    contentRating: ContentRating?,
    ratingSaving: Boolean,
    onContentRating: ((ContentRating?) -> Unit)?,
    /** The series' Skip filler switch: Resume and Play pass over skippable filler and recaps. */
    skipFiller: Boolean = false,
    /** Null leaves the switch out. */
    onSkipFillerChange: ((Boolean) -> Unit)? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    val tier = seriesDetailsTextTier(fontScale)
    val layoutDirection = LocalLayoutDirection.current
    val endDirection = if (layoutDirection == LayoutDirection.Ltr) FocusDirection.Right else FocusDirection.Left
    val startDirection = if (layoutDirection == LayoutDirection.Ltr) FocusDirection.Left else FocusDirection.Right
    val presentation = remember(entry) { entry.mediaPresentation() }
    val seriesTitle = presentation.displayTitle
    val seasons = remember(series) {
        series?.seasons?.filterValues(List<Episode>::isNotEmpty)?.toSortedMap().orEmpty()
    }
    val orderedSeasons = remember(seasons) { seasons.keys.toList() }
    val episodesById = remember(seasons) { seasons.values.flatten().associateBy(Episode::id) }
    val preferred = remember(series, skipFiller) { series?.preferredEpisode(skipFiller) }
    val hasEpisodes = seasons.isNotEmpty()
    val usesTmdb = remember(episodesById) {
        episodesById.values.any { it.externalMetadataSource == TMDB_EPISODE_METADATA_SOURCE }
    }
    // Offered only when some episode of this copy is one the switch would pass over.
    val skipFillerLine = remember(episodesById) { skipFillerSummary(episodesById.values) }
    val skipFillerSwitch = onSkipFillerChange?.let { onChange ->
        skipFillerLine?.let { line -> SkipFillerSwitch(skipFiller, line, onChange) }
    }
    // The header names the series' quality once; rows only name a quality that differs from it.
    val seriesQuality = remember(series, entry) {
        (series?.mediaTechnicalInfo() ?: entry.mediaTechnicalInfo())?.qualityBadgeLabel
    }

    // A null selection follows the next-up episode; the first remote move pins the user's choice.
    var selectedSeason by rememberSaveable(entry.id) { mutableStateOf<Int?>(null) }
    var selectedRange by rememberSaveable(entry.id) { mutableStateOf<Int?>(null) }
    val displayedSeason = selectedSeason?.takeIf(seasons::containsKey)
        ?: preferred?.seasonNumber?.takeIf(seasons::containsKey)
        ?: orderedSeasons.firstOrNull()
    val seasonEpisodes = displayedSeason?.let(seasons::get).orEmpty()
    val ranges = remember(displayedSeason, seasonEpisodes) { seasonRanges(displayedSeason ?: 0, seasonEpisodes) }
    val seasonNextUp = remember(seasonEpisodes, preferred?.id) { seriesDetailsNextUpIndex(seasonEpisodes, preferred?.id) }
    val displayedRange = selectedRange?.let(ranges::getOrNull)
        ?: ranges.firstOrNull { seasonNextUp in it }
        ?: ranges.firstOrNull()
    val listEpisodes = remember(seasonEpisodes, displayedRange) {
        displayedRange?.let { seasonEpisodes.subList(it.start, it.endExclusive) } ?: seasonEpisodes
    }
    val listNextUp = remember(listEpisodes, preferred?.id) { seriesDetailsNextUpIndex(listEpisodes, preferred?.id) }
    // While a partial list loads, a lone season may still gain siblings, so it keeps its list.
    // Once a complete list confirms the single season, later refreshes do not bring it back.
    var loneSeasonConfirmed by remember(entry.id) { mutableStateOf(false) }
    val seasonsConfirmed = !seriesLoading || loneSeasonConfirmed
    LaunchedEffect(seasonsConfirmed, orderedSeasons.size) {
        if (seasonsConfirmed && orderedSeasons.size == 1) loneSeasonConfirmed = true
    }
    val railItems = remember(orderedSeasons, displayedSeason, ranges, seasonsConfirmed) {
        seriesDetailsRailItems(orderedSeasons, displayedSeason, ranges, seasonsConfirmed)
    }
    val showRail = railItems.isNotEmpty()
    val railListsSeasons = railItems.any { it is SeasonRailItem.Season }
    val selectedRailKey = displayedRange?.railKey ?: displayedSeason?.let(::seriesDetailsSeasonKey)
    val selectedRailIndex = railItems.indexOfFirst { it.key == selectedRailKey }

    val scope = rememberCoroutineScope()
    val railState = rememberLazyListState()
    val listState = rememberLazyListState()
    val navigator = remember(entry.id, railState, listState, scope) {
        DetailsLazyFocusNavigator(scope, railState, listState)
    }
    DisposableEffect(navigator) { onDispose(navigator::cancel) }
    val primaryRequester = remember(entry.id) { FocusRequester() }
    val moreRequester = remember(entry.id) { FocusRequester() }
    val retryRequester = remember(entry.id) { FocusRequester() }
    val focusMemory = remember(entry.id) { SeriesDetailsFocusMemory() }
    var railFocused by remember(entry.id) { mutableStateOf(false) }
    var listFocused by remember(entry.id) { mutableStateOf(false) }

    fun focusListNextUp(): Boolean {
        val index = listNextUp.takeIf { it in listEpisodes.indices } ?: return false
        navigator.focusRow(listEpisodes[index].id, index)
        return true
    }
    fun focusRetryWhenNothingIsListed() {
        if (seriesError != null || (!seriesLoading && !hasEpisodes)) navigator.focus(retryRequester)
    }
    fun focusSelectedRail() {
        when {
            !showRail -> if (!focusListNextUp()) focusRetryWhenNothingIsListed()
            selectedRailKey == null || selectedRailIndex < 0 -> focusRetryWhenNothingIsListed()
            else -> navigator.focusRail(selectedRailKey, selectedRailIndex)
        }
    }
    fun focusLastAction() = navigator.focus(focusMemory.lastAction ?: primaryRequester)
    fun pageList(direction: Int) {
        val index = listEpisodes.indexOfFirst { it.id == focusMemory.focusedEpisodeId }.takeIf { it >= 0 } ?: return
        val page = (listState.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)
        val target = (index + direction * page).coerceIn(0, listEpisodes.lastIndex)
        if (target != index) navigator.focusRow(listEpisodes[target].id, target)
    }
    fun pinSelection() {
        if (selectedSeason != displayedSeason) selectedSeason = displayedSeason
        if (selectedRange != displayedRange?.index) selectedRange = displayedRange?.index
    }

    // Journey restoration: the shell asks for the last focused target after the player or
    // another version's Details. Select its season and range and compose its row first.
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val pendingJourneyFocus = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    val restoringJourneyFocus = pendingJourneyFocus != null
    var journeyRestoreObserved by rememberSaveable(entry.id) { mutableStateOf(restoringJourneyFocus) }
    LaunchedEffect(restoringJourneyFocus) { if (restoringJourneyFocus) journeyRestoreObserved = true }
    val pendingEpisodeId = pendingJourneyFocus?.takeIf { it.startsWith("episode:") }?.removePrefix("episode:")
    LaunchedEffect(pendingEpisodeId, seasons) {
        val id = pendingEpisodeId ?: return@LaunchedEffect
        val season = series?.seasonForEpisodeFocusKey(pendingJourneyFocus)?.takeIf(seasons::containsKey)
            ?: return@LaunchedEffect
        val seasonList = seasons.getValue(season)
        val position = seasonList.indexOfFirst { it.id == id }
        val range = seasonRanges(season, seasonList).firstOrNull { position in it }
        selectedSeason = season
        selectedRange = range?.index
        withFrameNanos { }
        listState.scrollToItem((position - (range?.start ?: 0) - 1).coerceAtLeast(0))
    }
    var versionsPanelOpen by rememberSaveable(entry.id) { mutableStateOf(false) }
    LaunchedEffect(pendingJourneyFocus, versions) {
        if (pendingJourneyFocus?.startsWith(SERIES_VERSION_FOCUS_PREFIX) == true &&
            versions.any { seriesVersionFocusKey(it.id) == pendingJourneyFocus }
        ) versionsPanelOpen = true
    }
    val availableJourneyTargets = remember(episodesById, versions, preferred) {
        buildSet {
            if (preferred != null) add(SERIES_DETAILS_PRIMARY_FOCUS_KEY)
            episodesById.keys.forEach { add("episode:$it") }
            versions.forEach { add(seriesVersionFocusKey(it.id)) }
        }
    }
    LaunchedEffect(seriesLoading, versionsLoading, pendingJourneyFocus, availableJourneyTargets, journeyRouteKey) {
        val routeKey = journeyRouteKey ?: return@LaunchedEffect
        if (shouldDiscardDetailsJourneyFocus(pendingJourneyFocus, availableJourneyTargets, seriesLoading, versionsLoading)) {
            journeyState?.fallbackFocusRestore(routeKey, null)
            // The remembered row is gone; Resume is still a meaningful place to land.
            navigator.focus(primaryRequester)
        }
    }

    // A season or range change shows its next-up episode near the top of the list.
    var homeSignal by remember(entry.id) { mutableIntStateOf(0) }
    val listKey = "$displayedSeason:${displayedRange?.index}"
    LaunchedEffect(listKey, homeSignal) {
        if (pendingEpisodeId != null && pendingEpisodeId in episodesById) return@LaunchedEffect
        if (listNextUp >= 0) listState.scrollToItem((listNextUp - 1).coerceAtLeast(0))
    }

    val requestActionFocus = shouldRequestDetailsInitialActionFocus(
        requested = requestInitialActionFocus,
        restoringJourneyFocus = restoringJourneyFocus,
        journeyRestoreObserved = journeyRestoreObserved,
        seriesStillLoading = seriesLoading,
        playableEpisodeAvailable = preferred != null,
    )
    var initialActionFocusHandled by remember(entry.id) { mutableStateOf(false) }
    LaunchedEffect(entry.id, requestActionFocus) {
        if (!requestActionFocus || initialActionFocusHandled) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { primaryRequester.requestFocus() }.getOrDefault(false)) {
                initialActionFocusHandled = true
                return@LaunchedEffect
            }
        }
    }

    // Back from the seasons or episodes returns to Resume and the next-up position first.
    BackHandler(enabled = railFocused || listFocused) {
        navigator.cancel()
        selectedSeason = null
        selectedRange = null
        homeSignal++
        navigator.focus(primaryRequester)
    }

    // More's dialogs and the versions panel return focus to More when they close.
    var aboutOpen by rememberSaveable(entry.id) { mutableStateOf(false) }
    if (versionsPanelOpen) {
        SeriesVersionsPanel(
            source = entry,
            versions = versions,
            loading = versionsLoading,
            error = versionsError,
            providerLabels = versionProviderLabels,
            onOpenVersion = onOpenVersion,
            onRetry = onRetryVersions,
            onDismiss = {
                versionsPanelOpen = false
                navigator.focus(moreRequester)
            },
        )
    }
    if (aboutOpen) {
        TitleAboutDialog(
            title = seriesTitle,
            plot = entry.plot,
            emptyPlot = "No description is available for this series.",
            facts = remember(entry) { entry.aboutFacts() },
            dialogTag = DetailsTestTags.SeriesAboutDialog,
            textTag = DetailsTestTags.SeriesAboutText,
            closeTag = DetailsTestTags.SeriesAboutClose,
            onDismiss = {
                aboutOpen = false
                navigator.focus(moreRequester)
            },
        ) {
            if (usesTmdb) {
                Text(
                    "Some episode titles, descriptions and images come from TMDB. $TMDB_ATTRIBUTION_NOTICE",
                    modifier = Modifier.testTag(DetailsTestTags.SeriesAboutTmdbCredit),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    // Rate sits in the action row and opens the thumbs where it is.
    val rating = onContentRating?.takeIf {
        !entry.metadata[CatalogServerProviderClient.METADATA_SERVER_ID].isNullOrBlank()
    }?.let { rate -> DetailsRating("Rate this series", contentRating, ratingSaving, rate) }
    val moreActions = buildList {
        if (versions.isNotEmpty()) {
            add(DetailsMoreAction(
                label = "Other versions · ${versions.size}",
                icon = Icons.Rounded.Layers,
                tag = DetailsTestTags.OtherVersionsAction,
                spokenLabel = "Other versions, ${versions.size}",
                returnsFocus = false,
            ) { versionsPanelOpen = true })
        }
        add(DetailsMoreAction(
            label = if (seriesLoading) "Updating episodes…" else "Refresh episodes",
            icon = Icons.Rounded.Refresh,
            tag = DetailsTestTags.RefreshEpisodes,
            enabled = !seriesLoading,
            returnsFocus = true,
        ) { onRetrySeries() })
        add(DetailsMoreAction(
            label = "About this series",
            icon = Icons.Rounded.Info,
            tag = DetailsTestTags.SeriesAboutAction,
            returnsFocus = false,
        ) { aboutOpen = true })
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                // A newer remote move wins over a section link still waiting for its frame. The
                // parent preview runs before this key can schedule its own replacement move.
                if (event.type == KeyEventType.KeyDown && event.key in remoteDirectionKeys) navigator.cancel()
                false
            }
            .detailsPlayKey(preferred?.let { episode -> { onPlayEpisode(episode) } })
            .testTag(DetailsTestTags.SeriesSplitView),
    ) {
        val horizontalPadding = TvScreenGutter
        val gap = 20.dp
        val available = maxWidth - horizontalPadding * 2
        val leftWidth = minOf(if (tier == SeriesDetailsTextTier.Regular) 330.dp else 300.dp, available * .36f)
        val railWidth = minOf(120.dp * fontScale.coerceIn(1f, 1.4f), available * .2f)
        val listWidth = available - leftWidth - gap - (if (showRail) railWidth + gap else 0.dp)
        val stillWidth = when {
            tier == SeriesDetailsTextTier.Regular && listWidth >= 340.dp -> 112.dp
            listWidth >= 280.dp -> 88.dp
            else -> 0.dp
        }
        val columnHeight = maxHeight - 22.dp
        // Large text can make the start column scroll; Resume brings the art and title back.
        val infoScroll = rememberScrollState()
        Row(Modifier.fillMaxSize().padding(start = horizontalPadding, end = horizontalPadding, top = 22.dp)) {
            Column(
                Modifier
                    .width(leftWidth)
                    .fillMaxHeight()
                    .focusProperties {
                        // Only remote directions are redirected; programmatic moves proceed.
                        onExit = {
                            when (requestedFocusDirection) {
                                endDirection -> {
                                    cancelFocusChange()
                                    focusSelectedRail()
                                }
                                startDirection, FocusDirection.Up, FocusDirection.Down -> cancelFocusChange()
                                else -> Unit
                            }
                        }
                    }
                    .focusGroup()
                    .verticalScroll(infoScroll)
                    .heightIn(min = columnHeight)
                    .testTag(DetailsTestTags.SeriesInfoColumn),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    if (tier.artWidth > 0.dp) {
                        SeriesDetailsArtwork(
                            entry = entry,
                            title = seriesTitle,
                            modifier = Modifier
                                .width(minOf(tier.artWidth, leftWidth))
                                .aspectRatio(16f / 9f),
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    SeriesTitleBlock(entry, seriesTitle, seriesQuality, tier)
                }
                SeriesDetailsActions(
                    entry = entry,
                    preferred = preferred,
                    seriesTitle = seriesTitle,
                    tier = tier,
                    primaryRequester = primaryRequester,
                    moreRequester = moreRequester,
                    focusMemory = focusMemory,
                    moreActions = moreActions,
                    rating = rating,
                    skipFiller = skipFillerSwitch,
                    onPlayEpisode = onPlayEpisode,
                    onPlayEpisodeFromStart = onPlayEpisodeFromStart,
                    onToggleFavorite = onToggleFavorite,
                    onPrimaryFocused = { scope.launch { infoScroll.animateScrollTo(0) } },
                    modifier = Modifier.padding(top = 12.dp, bottom = if (tier == SeriesDetailsTextTier.Regular) 22.dp else 12.dp),
                )
            }
            Spacer(Modifier.width(gap))
            if (showRail) {
                SeasonRail(
                    items = railItems,
                    heading = if (railListsSeasons) "Seasons" else "Episodes",
                    nestedRanges = railListsSeasons,
                    displayedSeason = displayedSeason,
                    selectedRailKey = selectedRailKey,
                    railState = railState,
                    navigator = navigator,
                    focusMemory = focusMemory,
                    onSelect = { item ->
                        when (item) {
                            is SeasonRailItem.Season -> {
                                if (item.season != displayedSeason) selectedRange = null
                                selectedSeason = item.season
                            }
                            is SeasonRailItem.Range -> {
                                selectedSeason = item.season
                                selectedRange = item.range.index
                            }
                        }
                    },
                    modifier = Modifier
                        .width(railWidth)
                        .fillMaxHeight()
                        .onFocusChanged { state ->
                            railFocused = state.hasFocus
                            if (!state.hasFocus) focusMemory.railMoveArmed = false
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown &&
                                (event.key == Key.DirectionUp || event.key == Key.DirectionDown)
                            ) focusMemory.railMoveArmed = true
                            false
                        }
                        .focusProperties {
                            onExit = {
                                when (requestedFocusDirection) {
                                    endDirection -> {
                                        cancelFocusChange()
                                        focusListNextUp()
                                    }
                                    startDirection -> {
                                        cancelFocusChange()
                                        focusLastAction()
                                    }
                                    FocusDirection.Up, FocusDirection.Down -> cancelFocusChange()
                                    else -> Unit
                                }
                            }
                        }
                        .focusGroup(),
                )
                Spacer(Modifier.width(gap))
            }
            SeriesEpisodeListZone(
                entry = entry,
                seriesTitle = seriesTitle,
                seriesQuality = seriesQuality,
                nextUpId = preferred?.id,
                displayedSeason = displayedSeason,
                displayedRange = displayedRange,
                seasonEpisodes = seasonEpisodes,
                listEpisodes = listEpisodes,
                hasEpisodes = hasEpisodes,
                seriesLoading = seriesLoading,
                seriesError = seriesError,
                onRetrySeries = onRetrySeries,
                retryRequester = retryRequester,
                tier = tier,
                stillWidth = stillWidth,
                listState = listState,
                navigator = navigator,
                onPlayEpisode = onPlayEpisode,
                onMarkEpisodeWatched = onMarkEpisodeWatched,
                onMarkEpisodeUnwatched = onMarkEpisodeUnwatched,
                onEpisodeFocused = { episode ->
                    focusMemory.focusedEpisodeId = episode.id
                    pinSelection()
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onFocusChanged { state ->
                        listFocused = state.hasFocus
                        if (!state.hasFocus) focusMemory.focusedEpisodeId = null
                    }
                    .focusProperties {
                        onExit = {
                            when (requestedFocusDirection) {
                                startDirection -> {
                                    cancelFocusChange()
                                    if (showRail) focusSelectedRail() else focusLastAction()
                                }
                                endDirection, FocusDirection.Up, FocusDirection.Down -> cancelFocusChange()
                                else -> Unit
                            }
                        }
                    }
                    .focusGroup()
                    .onPreviewKeyEvent { event ->
                        val direction = when (event.key) {
                            Key.MediaFastForward, Key.PageDown -> 1
                            Key.MediaRewind, Key.PageUp -> -1
                            else -> return@onPreviewKeyEvent false
                        }
                        if (event.type == KeyEventType.KeyDown) pageList(direction)
                        true
                    },
            )
        }
    }
}

/** The tag the movie and series rating actions share. */
internal const val SERIES_RATING_ACTION_TAG = "content-rating-action"

/** The series' own art: its backdrop, or its poster on a wash of its colors, as on Browse. */
@Composable
private fun SeriesDetailsArtwork(entry: MediaEntry, title: String, modifier: Modifier = Modifier) {
    TvBrowseArtwork(
        entry = entry,
        featured = true,
        modifier = modifier.clip(RoundedCornerShape(12.dp)).testTag(DetailsTestTags.HeroArtwork),
        displayTitle = title,
    )
}

/** Title, one line of facts with the quality and subtitle chips, and the series synopsis. */
@Composable
private fun SeriesTitleBlock(entry: MediaEntry, seriesTitle: String, quality: String?, tier: SeriesDetailsTextTier) {
    val facts = remember(entry) { entry.seriesFactsLine() }
    val subtitles = remember(entry) { entry.subtitleChipLabel() }
    DetailsTitle(seriesTitle, maxLines = tier.titleLines)
    if (facts.isNotBlank() || quality != null || subtitles != null) {
        Row(
            Modifier.fillMaxWidth().padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (facts.isNotBlank()) DetailsFacts(facts, Modifier.weight(1f, fill = false))
            quality?.let { DetailsChip(it, Modifier.testTag(DetailsTestTags.HeroQualityBadge)) }
            subtitles?.let { DetailsChip(it, Modifier.testTag(DetailsTestTags.HeroSubtitleBadge)) }
        }
    }
    if (entry.plot.isNotBlank() && tier.synopsisLines > 0) DetailsSynopsis(entry.plot, tier.synopsisLines)
}

/** The title at the head of a series or movie start column. */
@Composable
internal fun DetailsTitle(title: String, maxLines: Int) {
    Text(
        title,
        modifier = Modifier.fillMaxWidth().semantics { heading() }.testTag(DetailsTestTags.HeroTitle),
        style = DetailsTextStyles.title.atLayoutStart(),
        fontWeight = FontWeight.Bold,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** The one facts line under a Details title (year · genres …). */
@Composable
internal fun DetailsFacts(facts: String, modifier: Modifier = Modifier) {
    Text(
        facts,
        modifier = modifier.testTag(DetailsTestTags.HeroMetadata),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium.atLayoutStart(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** The synopsis under a Details title, the same for series and movies. */
@Composable
internal fun DetailsSynopsis(plot: String, maxLines: Int) {
    Text(
        plot,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag(DetailsTestTags.HeroSynopsis),
        style = DetailsTextStyles.synopsis.atLayoutStart(),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun DetailsChip(label: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .72f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .38f)),
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall.leftToRight(),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/**
 * The next episode under Resume or Play: a progress bar once it is started, then its title and
 * its running or remaining time ("Dave · 45 min left"). Resume already names its code. With
 * large text the title takes its own one or two lines above the bar and the time.
 */
@Composable
private fun SeriesNextEpisodeLine(episode: Episode, seriesTitle: String, tier: SeriesDetailsTextTier) {
    val title = remember(episode, seriesTitle) { episode.detailsTitle(seriesTitle) }
    val time = remember(episode) { episode.detailsTimeLabel() }
    val fraction = episode.progressFraction()
    if (title.isBlank() && time == null) return
    val style = DetailsTextStyles.progress
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp).testTag(DetailsTestTags.SeriesNextEpisode)
    val bar: @Composable () -> Unit = { if (fraction != null) MediaProgressBar(fraction, Modifier.width(56.dp).height(4.dp)) }
    val timeText: @Composable () -> Unit = { if (time != null) Text(time, style = style.leftToRight(), color = color, maxLines = 1) }
    if (tier.titleLines > 1) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (title.isNotBlank()) {
                Text(
                    title,
                    modifier = Modifier.fillMaxWidth(),
                    style = style.atLayoutStart(),
                    color = color,
                    maxLines = tier.titleLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (fraction != null || time != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    bar()
                    timeText()
                }
            }
        }
        return
    }
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        bar()
        if (title.isNotBlank()) {
            Text(
                title,
                modifier = Modifier.weight(1f, fill = false),
                style = style.atLayoutStart(),
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (title.isNotBlank() && time != null) {
            Text("·", style = style, color = MaterialTheme.colorScheme.outline)
        }
        timeText()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeriesDetailsActions(
    entry: MediaEntry,
    preferred: Episode?,
    seriesTitle: String,
    tier: SeriesDetailsTextTier,
    primaryRequester: FocusRequester,
    moreRequester: FocusRequester,
    focusMemory: SeriesDetailsFocusMemory,
    moreActions: List<DetailsMoreAction>,
    rating: DetailsRating?,
    skipFiller: SkipFillerSwitch?,
    onPlayEpisode: (Episode) -> Unit,
    onPlayEpisodeFromStart: (Episode) -> Unit,
    onToggleFavorite: () -> Unit,
    onPrimaryFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val startOverRequester = remember(entry.id) { FocusRequester() }
    val favoriteRequester = remember(entry.id) { FocusRequester() }
    val skipFillerRequester = remember(entry.id) { FocusRequester() }
    var moreOpen by remember(entry.id) { mutableStateOf(false) }
    var restoreMoreFocus by remember(entry.id) { mutableStateOf(false) }
    RouteModalActiveEffect(moreOpen)
    LaunchedEffect(moreOpen, restoreMoreFocus) {
        if (moreOpen || !restoreMoreFocus) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { moreRequester.requestFocus() }.getOrDefault(false)) {
                restoreMoreFocus = false
                return@LaunchedEffect
            }
        }
        restoreMoreFocus = false
    }
    fun Modifier.action(requester: FocusRequester): Modifier = focusRequester(requester)
        .onFocusChanged { if (it.isFocused) focusMemory.lastAction = requester }
    var focusedCaption by remember(entry.id) { mutableStateOf<DetailsActionCaption?>(null) }
    fun Modifier.caption(action: DetailsActionCaption): Modifier = onFocusChanged {
        if (it.isFocused) focusedCaption = action else if (focusedCaption == action) focusedCaption = null
    }
    val secondaryModifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
    val secondaryPadding = PaddingValues(horizontal = 12.dp)
    val labelStyle = DetailsTextStyles.secondaryAction
    val startOverShown = preferred?.hasMeaningfulResumePosition() == true
    // The full-width Resume would otherwise go Down to the action nearest its centre.
    val firstSecondaryRequester = if (startOverShown) startOverRequester else favoriteRequester
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (preferred != null) {
            Button(
                onClick = { onPlayEpisode(preferred) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .televisionActionFocusOutline()
                    .focusProperties { down = firstSecondaryRequester }
                    .contentFocusTarget(targetRequester = primaryRequester)
                    .browseJourneyFocusTarget(SERIES_DETAILS_PRIMARY_FOCUS_KEY)
                    .action(primaryRequester)
                    .onFocusChanged { if (it.isFocused) onPrimaryFocused() }
                    .testTag(DetailsTestTags.SeriesContinueAction),
                shape = RoundedCornerShape(24.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, null, Modifier.size(24.dp))
                Text(
                    preferred.primaryActionLabel(),
                    Modifier.padding(start = 8.dp),
                    style = DetailsTextStyles.primaryAction,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SeriesNextEpisodeLine(preferred, seriesTitle, tier)
        }
        // The caption sits close under the row it names, as the thumbs' label does.
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Large text wraps the labelled actions onto another line rather than dropping labels.
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (startOverShown) {
                    DetailsSecondaryAction(
                        label = "Start over",
                        icon = { Icon(Icons.Rounded.Replay, null, Modifier.size(20.dp)) },
                        iconOnly = false,
                        onClick = { preferred?.let(onPlayEpisodeFromStart) },
                        padding = secondaryPadding,
                        labelStyle = labelStyle,
                        modifier = secondaryModifier
                            .action(startOverRequester)
                            .caption(DetailsActionCaption.StartOver)
                            .testTag(DetailsTestTags.StartOverAction),
                    )
                }
                DetailsSecondaryAction(
                    // The ✓ shows the state; the label stays the same width either way. With Start
                    // over and Rate also in the start column, the glyph alone keeps one line; the
                    // caption below names it.
                    label = MY_LIST_LABEL,
                    spokenLabel = myListSpokenLabel(entry.favorite),
                    icon = { MyListIcon(entry.favorite) },
                    iconOnly = startOverShown && rating != null,
                    onClick = onToggleFavorite,
                    padding = secondaryPadding,
                    labelStyle = labelStyle,
                    modifier = secondaryModifier
                        .then(
                            if (preferred == null) Modifier.contentFocusTarget(targetRequester = primaryRequester) else Modifier,
                        )
                        .action(if (preferred == null) primaryRequester else favoriteRequester)
                        .caption(DetailsActionCaption.MyList)
                        .testTag(DetailsTestTags.FavoriteAction),
                )
                rating?.let { details ->
                    DetailsRateAction(details) { open, focus ->
                        DetailsSecondaryAction(
                            label = details.rating?.label ?: "Rate",
                            spokenLabel = detailsRatingSpokenLabel(details),
                            icon = { RatingStateIcon(details.rating) },
                            iconOnly = true,
                            onClick = open,
                            padding = secondaryPadding,
                            labelStyle = labelStyle,
                            modifier = secondaryModifier
                                .action(focus)
                                .caption(DetailsActionCaption.Rate)
                                .testTag(SERIES_RATING_ACTION_TAG),
                        )
                    }
                }
                Box {
                    DetailsSecondaryAction(
                        label = "More",
                        spokenLabel = "More options",
                        icon = { Icon(Icons.Rounded.MoreHoriz, null, Modifier.size(22.dp)) },
                        // The overflow glyph keeps Start over, My list, Rate and More on one line in
                        // the start column of a 1080p TV; a labelled More would wrap below them.
                        iconOnly = true,
                        onClick = { moreOpen = true },
                        padding = secondaryPadding,
                        labelStyle = labelStyle,
                        modifier = secondaryModifier
                            .action(moreRequester)
                            .caption(DetailsActionCaption.More)
                            .testTag(DetailsTestTags.SeriesMoreAction),
                    )
                    DetailsMoreMenu(
                        expanded = moreOpen,
                        actions = moreActions,
                        onDismiss = { returnFocus ->
                            moreOpen = false
                            restoreMoreFocus = returnFocus
                        },
                    )
                }
            }
            DetailsActionCaptionLine(detailsActionCaption(focusedCaption, entry.favorite, rating))
        }
        // One press Down from the actions; the line under it says how many episodes it passes over.
        skipFiller?.let { toggle ->
            ToggleSetting(
                title = "Skip filler",
                description = toggle.line,
                checked = toggle.on,
                switchModifier = Modifier
                    .action(skipFillerRequester)
                    .testTag(DetailsTestTags.SkipFiller),
                onChecked = toggle.onChange,
            )
        }
    }
}

/** Details' Skip filler switch: its state, the line under it and what turning it does. */
internal class SkipFillerSwitch(val on: Boolean, val line: String, val onChange: (Boolean) -> Unit)

/** The tag of the line naming the focused Details action. */
internal const val DETAILS_ACTION_CAPTION_TAG = "details-action-caption"

/**
 * The line under a Details action row naming the focused action, as the thumbs name the focused
 * thumb. It keeps its one-line height while empty, so moving focus never shifts the column.
 */
@Composable
internal fun DetailsActionCaptionLine(caption: String, modifier: Modifier = Modifier) {
    Text(
        caption,
        modifier = modifier.fillMaxWidth().padding(horizontal = 6.dp).testTag(DETAILS_ACTION_CAPTION_TAG),
        style = DetailsTextStyles.secondaryAction.atLayoutStart(),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** The actions most visits never need: other versions, refresh, trailer and About. */
@Composable
internal fun DetailsMoreMenu(
    expanded: Boolean,
    actions: List<DetailsMoreAction>,
    onDismiss: (returnFocus: Boolean) -> Unit,
    menuTag: String = DetailsTestTags.SeriesMoreMenu,
) {
    val firstRequester = remember { FocusRequester() }
    val firstEnabled = actions.indexOfFirst(DetailsMoreAction::enabled)
    LaunchedEffect(expanded) {
        if (!expanded || firstEnabled < 0) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { firstRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = { onDismiss(true) },
        modifier = Modifier
            .consumeTvModalEscapingKeys(onBack = { onDismiss(true) })
            .testTag(menuTag),
    ) {
        actions.forEachIndexed { index, action ->
            AppMenuItem(
                text = { Text(action.label) },
                leadingIcon = { Icon(action.icon, contentDescription = null) },
                enabled = action.enabled,
                onClick = {
                    onDismiss(action.returnsFocus)
                    action.onClick()
                },
                modifier = Modifier
                    .then(if (index == firstEnabled) Modifier.focusRequester(firstRequester) else Modifier)
                    .semantics { contentDescription = action.spokenLabel }
                    .testTag(action.tag),
            )
        }
    }
}

/** The favourites toggle reads "My list" on TV; its icon (+ or ✓) shows whether the title is on it. */
internal const val MY_LIST_LABEL = "My list"

internal fun myListSpokenLabel(onList: Boolean): String = if (onList) "On My list" else "Add to My list"

@Composable
internal fun MyListIcon(onList: Boolean) {
    Icon(if (onList) Icons.Rounded.Check else Icons.Rounded.Add, null, Modifier.size(20.dp))
}

@Composable
internal fun DetailsSecondaryAction(
    label: String,
    icon: @Composable () -> Unit,
    iconOnly: Boolean,
    onClick: () -> Unit,
    padding: PaddingValues,
    labelStyle: TextStyle,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    spokenLabel: String = label,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .then(if (iconOnly) Modifier.widthIn(min = 48.dp) else Modifier)
            .semantics { contentDescription = spokenLabel },
        shape = RoundedCornerShape(24.dp),
        contentPadding = padding,
    ) {
        icon()
        if (!iconOnly) {
            Text(label, Modifier.padding(start = 6.dp), style = labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SeasonRail(
    items: List<SeasonRailItem>,
    heading: String,
    nestedRanges: Boolean,
    displayedSeason: Int?,
    selectedRailKey: String?,
    railState: LazyListState,
    navigator: DetailsLazyFocusNavigator,
    focusMemory: SeriesDetailsFocusMemory,
    onSelect: (SeasonRailItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(
            heading,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp).semantics { heading() },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.outline,
            maxLines = 1,
        )
        LazyColumn(
            state = railState,
            modifier = Modifier.fillMaxSize().testTag(DetailsTestTags.SeasonSelector),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(top = 2.dp, bottom = 24.dp),
        ) {
            items(items, key = SeasonRailItem::key, contentType = { it::class }) { item ->
                val selected = when (item) {
                    is SeasonRailItem.Season -> item.season == displayedSeason
                    is SeasonRailItem.Range -> item.key == selectedRailKey
                }
                SeasonRailEntry(item, selected, nested = nestedRanges && item is SeasonRailItem.Range, navigator, focusMemory, onSelect)
            }
        }
    }
}

@Composable
private fun SeasonRailEntry(
    item: SeasonRailItem,
    selected: Boolean,
    nested: Boolean,
    navigator: DetailsLazyFocusNavigator,
    focusMemory: SeriesDetailsFocusMemory,
    onSelect: (SeasonRailItem) -> Unit,
) {
    val requester = remember(item.key) { FocusRequester() }
    DisposableEffect(item.key, navigator) {
        navigator.registerRail(item.key, requester)
        onDispose { navigator.unregisterRail(item.key, requester) }
    }
    val colors = MaterialTheme.colorScheme
    val container = when {
        selected && !nested -> colors.primaryContainer
        selected -> colors.surfaceContainerHighest
        else -> Color.Transparent
    }
    val content = if (selected && !nested) colors.onPrimaryContainer else if (selected) colors.onSurface else colors.onSurfaceVariant
    Surface(
        selected = selected,
        onClick = { onSelect(item) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (nested) 12.dp else 0.dp)
            .heightIn(min = if (nested) 40.dp else 48.dp)
            .focusRequester(requester)
            .onFocusChanged {
                // Up/Down in the list switch the season or range with the list in place.
                if (it.isFocused && focusMemory.railMoveArmed) {
                    focusMemory.railMoveArmed = false
                    onSelect(item)
                }
            }
            .televisionActionFocusOutline(radius = 12.dp)
            .testTag(
                when (item) {
                    is SeasonRailItem.Season -> DetailsTestTags.seasonOption(item.season)
                    is SeasonRailItem.Range -> DetailsTestTags.seasonRange(item.season, item.range.index)
                },
            ),
        shape = RoundedCornerShape(12.dp),
        color = container,
        contentColor = content,
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (nested) {
                Box(Modifier.width(3.dp).height(18.dp).background(if (selected) colors.primary else Color.Transparent))
            }
            Text(
                when (item) {
                    is SeasonRailItem.Season -> seriesDetailsSeasonLabel(item.season)
                    is SeasonRailItem.Range -> item.range.label
                },
                modifier = Modifier.weight(1f),
                style = (if (nested) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall).leftToRight(),
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SeriesEpisodeListZone(
    entry: MediaEntry,
    seriesTitle: String,
    seriesQuality: String?,
    nextUpId: String?,
    displayedSeason: Int?,
    displayedRange: SeasonRange?,
    seasonEpisodes: List<Episode>,
    listEpisodes: List<Episode>,
    hasEpisodes: Boolean,
    seriesLoading: Boolean,
    seriesError: String?,
    onRetrySeries: () -> Unit,
    retryRequester: FocusRequester,
    tier: SeriesDetailsTextTier,
    stillWidth: Dp,
    listState: LazyListState,
    navigator: DetailsLazyFocusNavigator,
    onPlayEpisode: (Episode) -> Unit,
    onMarkEpisodeWatched: (Episode) -> Unit,
    onMarkEpisodeUnwatched: (Episode) -> Unit,
    onEpisodeFocused: (Episode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        if (hasEpisodes && displayedSeason != null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    listOfNotNull(seriesDetailsSeasonLabel(displayedSeason), displayedRange?.label).joinToString(" · "),
                    modifier = Modifier.semantics { heading() }.testTag(DetailsTestTags.EpisodeListTitle),
                    style = MaterialTheme.typography.titleMedium.leftToRight(),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    "${seasonEpisodes.size} " + if (seasonEpisodes.size == 1) "episode" else "episodes",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium.leftToRight(),
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (seriesLoading) {
                    Row(
                        Modifier.testTag(DetailsTestTags.SeriesLoading),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text("Updating episodes…", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
        when {
            hasEpisodes -> {
                if (seriesError != null) {
                    SeriesStatusCard(
                        title = "Couldn’t update episodes",
                        message = seriesError,
                        onRetry = onRetrySeries,
                        retryRequester = retryRequester,
                        modifier = Modifier.padding(bottom = 8.dp).testTag(DetailsTestTags.SeriesError),
                        error = true,
                    )
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().testTag(DetailsTestTags.EpisodeList),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(bottom = 32.dp),
                ) {
                    items(listEpisodes, key = Episode::id, contentType = { "series-details-episode" }) { episode ->
                        TvSeriesEpisodeRow(
                            episode = episode,
                            series = entry,
                            seriesTitle = seriesTitle,
                            seriesQuality = seriesQuality,
                            isNextUp = episode.id == nextUpId,
                            tier = tier,
                            stillWidth = stillWidth,
                            navigator = navigator,
                            onPlay = onPlayEpisode,
                            onMarkWatched = onMarkEpisodeWatched,
                            onMarkUnwatched = onMarkEpisodeUnwatched,
                            onFocused = onEpisodeFocused,
                        )
                    }
                }
            }
            seriesLoading -> Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag(DetailsTestTags.SeriesLoading),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text("Loading episodes…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            seriesError != null -> SeriesStatusCard(
                title = "Episodes unavailable",
                message = seriesError,
                onRetry = onRetrySeries,
                retryRequester = retryRequester,
                modifier = Modifier.testTag(DetailsTestTags.SeriesError),
                error = true,
            )
            else -> SeriesStatusCard(
                title = "No episodes available",
                message = "The provider did not return a separate episode list for this series.",
                onRetry = onRetrySeries,
                retryRequester = retryRequester,
                modifier = Modifier.testTag(DetailsTestTags.SeriesEmpty),
                error = false,
            )
        }
    }
}

@Composable
private fun SeriesStatusCard(
    title: String,
    message: String,
    onRetry: () -> Unit,
    retryRequester: FocusRequester,
    modifier: Modifier = Modifier,
    error: Boolean,
) {
    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        colors = if (error) {
            CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = .35f))
        } else CardDefaults.outlinedCardColors(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (error) Icon(Icons.Rounded.Error, null, tint = MaterialTheme.colorScheme.error)
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            FilledTonalButton(
                onClick = onRetry,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .televisionActionFocusOutline()
                    .focusRequester(retryRequester)
                    .testTag(DetailsTestTags.SeriesRetry),
            ) {
                Icon(Icons.Rounded.Refresh, null)
                Text("Retry", Modifier.padding(start = 8.dp))
            }
        }
    }
}

/**
 * One episode: still, title, its time (and a quality that differs from the series), and up to
 * two description lines. OK plays in one press; the end direction reaches the ⋮ options (About
 * this episode, Mark watched or unwatched) at the card's end, shown only while the row has focus.
 */
@Composable
private fun TvSeriesEpisodeRow(
    episode: Episode,
    series: MediaEntry,
    seriesTitle: String,
    seriesQuality: String?,
    isNextUp: Boolean,
    tier: SeriesDetailsTextTier,
    stillWidth: Dp,
    navigator: DetailsLazyFocusNavigator,
    onPlay: (Episode) -> Unit,
    onMarkWatched: (Episode) -> Unit,
    onMarkUnwatched: (Episode) -> Unit,
    onFocused: (Episode) -> Unit,
) {
    val watched = episode.isWatched()
    var menuExpanded by remember(episode.id) { mutableStateOf(false) }
    var aboutVisible by remember(episode.id) { mutableStateOf(false) }
    // Read only while drawing, so focus moving through the list redraws the ⋮ without recomposing.
    val rowHasFocus = remember(episode.id) { mutableStateOf(false) }
    // Closing the options returns the remote to whichever control opened them.
    var openedFromOptions by remember(episode.id) { mutableStateOf(false) }
    var restoreFocus by remember(episode.id) { mutableStateOf(false) }
    val rowFocusRequester = remember(episode.id) { FocusRequester() }
    val optionsFocusRequester = remember(episode.id) { FocusRequester() }
    DisposableEffect(episode.id, navigator) {
        navigator.registerRow(episode.id, rowFocusRequester)
        onDispose { navigator.unregisterRow(episode.id, rowFocusRequester) }
    }
    RouteModalActiveEffect(menuExpanded || aboutVisible)
    LaunchedEffect(menuExpanded, aboutVisible, restoreFocus) {
        if (menuExpanded || aboutVisible || !restoreFocus) return@LaunchedEffect
        val requester = if (openedFromOptions) optionsFocusRequester else rowFocusRequester
        repeat(3) {
            withFrameNanos { }
            if (runCatching { requester.requestFocus() }.getOrDefault(false)) {
                restoreFocus = false
                return@LaunchedEffect
            }
        }
        restoreFocus = false
    }
    fun openMenu(fromOptions: Boolean) {
        openedFromOptions = fromOptions
        menuExpanded = true
    }
    val title = remember(episode, seriesTitle) { episode.rowTitle(seriesTitle) }
    // "E32 · ليلة العاصفة" reads in its own title's direction, not the episode code's.
    val rightToLeftTitle = remember(episode, seriesTitle) { episode.detailsTitle(seriesTitle).startsRightToLeft() }
    val facts = remember(episode, seriesQuality) { episode.detailsRowFacts(seriesQuality) }
    val fillerBadge = episode.fillerBadgeLabel()
    val stillUrl = remember(episode, series) { episode.detailsStillUrl(series, EpisodeStillSize.Row) }
    val englishTag = remember(episode, seriesTitle) { episode.showsEnglishDescriptionTag(seriesTitle) }
    // Only the series' next episode is called out; other started episodes keep a quiet time.
    val highlightTime = isNextUp && episode.hasMeaningfulResumePosition()
    val watchedActionLabel = if (watched) "Mark unwatched" else "Mark watched"
    // The card spans the whole row; the ⋮ sits inside its end rather than in a column beside it.
    Box(Modifier.fillMaxWidth().onFocusChanged { rowHasFocus.value = it.hasFocus }) {
        FocusSurface(
            onClick = { onPlay(episode) },
            // A held OK stays a shortcut to the same options as the ⋮ button.
            onLongClick = { openMenu(fromOptions = false) },
            // Completion changes the available action, not the episode's interaction target.
            retainFocusTarget = true,
            onFocusChanged = { focused -> if (focused) onFocused(episode) },
            focusScaleOverride = 1f,
            animateFocus = false,
            focusedElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(rowFocusRequester)
                // The ⋮ lies inside the card, where a directional search does not look for it.
                .focusProperties { end = optionsFocusRequester }
                .browseJourneyFocusTarget("episode:${episode.id}")
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction("About this episode") {
                            aboutVisible = true
                            true
                        },
                        CustomAccessibilityAction(watchedActionLabel) {
                            if (watched) onMarkUnwatched(episode) else onMarkWatched(episode)
                            true
                        },
                    )
                }
                .testTag(DetailsTestTags.EpisodeRow),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = EpisodeOptionsWidth + 4.dp, top = 8.dp, bottom = 8.dp)
                    .testTag(DetailsTestTags.episodeRow(episode.id)),
                verticalAlignment = Alignment.Top,
            ) {
                if (stillWidth > 0.dp) {
                    Box(Modifier.width(stillWidth).aspectRatio(16f / 9f)) {
                        SeriesEpisodeStill(
                            episode = episode,
                            series = series,
                            stillUrl = stillUrl,
                            // The title beside the still already gives the number.
                            label = "",
                            modifier = Modifier.matchParentSize(),
                        )
                        episode.progressFraction()?.let { fraction ->
                            MediaProgressBar(
                                progress = fraction,
                                modifier = Modifier.fillMaxWidth().height(4.dp).align(Alignment.BottomCenter),
                            )
                        }
                        if (watched) {
                            Icon(
                                Icons.Rounded.CheckCircle,
                                contentDescription = "Watched",
                                tint = Color.White,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(18.dp)
                                    .background(Color.Black.copy(alpha = .45f), RoundedCornerShape(9.dp))
                                    .testTag(DetailsTestTags.EpisodeWatchedBadge),
                            )
                        }
                    }
                }
                Column(
                    Modifier.weight(1f).padding(start = if (stillWidth > 0.dp) 14.dp else 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        title,
                        modifier = Modifier.fillMaxWidth().testTag(DetailsTestTags.EpisodeTitle),
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, lineHeight = 22.sp)
                            .atLayoutStart(if (rightToLeftTitle) TextDirection.Rtl else TextDirection.Ltr),
                        fontWeight = FontWeight.SemiBold,
                        color = if (watched) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (facts.isNotBlank() || fillerBadge != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            fillerBadge?.let { DetailsChip(it, Modifier.testTag(DetailsTestTags.EpisodeFillerBadge)) }
                            if (facts.isNotBlank()) {
                                Box(Modifier.weight(1f, fill = false).testTag(DetailsTestTags.EpisodeTechnicalInfo)) {
                                    Text(
                                        facts,
                                        modifier = Modifier.testTag(DetailsTestTags.episodeTechnicalInfo(episode.id)),
                                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp)
                                            .atLayoutStart(),
                                        fontWeight = if (highlightTime) FontWeight.SemiBold else null,
                                        color = if (highlightTime) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    if (episode.plot.isNotBlank() && tier.rowDescriptionLines > 0) {
                        EpisodeDescription(
                            text = episode.plot,
                            englishTag = englishTag,
                            maxLines = tier.rowDescriptionLines,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 2.dp)) {
            IconButton(
                onClick = { openMenu(fromOptions = true) },
                modifier = Modifier
                    .size(EpisodeOptionsWidth)
                    .graphicsLayer { alpha = if (rowHasFocus.value || menuExpanded) 1f else 0f }
                    .televisionActionFocusOutline()
                    .focusRequester(optionsFocusRequester)
                    .focusProperties { start = rowFocusRequester }
                    .testTag(DetailsTestTags.episodeOptions(episode.id)),
            ) {
                Icon(Icons.Rounded.MoreVert, contentDescription = "Options for $title")
            }
            EpisodeActionsMenu(
                episode = episode,
                expanded = menuExpanded,
                onDismiss = {
                    menuExpanded = false
                    restoreFocus = true
                },
                onAbout = { aboutVisible = true },
                onMarkWatched = { onMarkWatched(episode) },
                onMarkUnwatched = { onMarkUnwatched(episode) },
            )
        }
    }
    if (aboutVisible) {
        EpisodeAboutDialog(
            episode = episode,
            title = title,
            onDismiss = {
                aboutVisible = false
                restoreFocus = true
            },
        )
    }
}

/** The ⋮ at the end of an episode card; the row's text stops short of it. */
private val EpisodeOptionsWidth = 48.dp

@Composable
private fun EpisodeDescription(text: String, englishTag: Boolean, maxLines: Int, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        if (englishTag) {
            Text(
                "EN",
                modifier = Modifier
                    .padding(top = 2.dp, end = 6.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp)
                    .testTag(DetailsTestTags.EpisodeLanguageTag),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text,
            modifier = Modifier.weight(1f).testTag(DetailsTestTags.EpisodeDescription),
            style = DetailsTextStyles.synopsis.atLayoutStart(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A title's full synopsis and its labelled facts ([aboutFacts]), each said once, in the reading
 * dialog the episode About also uses. Series and movie About share it; [footer] adds credits.
 */
@Composable
internal fun TitleAboutDialog(
    title: String,
    plot: String,
    emptyPlot: String,
    facts: List<Pair<String, String>>,
    dialogTag: String,
    textTag: String,
    closeTag: String,
    onDismiss: () -> Unit,
    footer: @Composable () -> Unit = {},
) {
    DetailsReadingDialog(
        title = title,
        dialogTag = dialogTag,
        textTag = textTag,
        closeTag = closeTag,
        onDismiss = onDismiss,
    ) {
        Text(
            plot.ifBlank { emptyPlot },
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodyLarge.atLayoutStart(),
            color = if (plot.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
        facts.forEach { (label, value) -> AboutFact(label, value) }
        footer()
    }
}

/** One labelled fact of an About dialog: "Runtime" over "46m". */
@Composable
internal fun AboutFact(label: String, value: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, modifier = Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge.atLayoutStart())
    }
}

/** TMDB's required attribution wording, also shown in Settings › About. */
internal const val TMDB_ATTRIBUTION_NOTICE = "This product uses the TMDB API but is not endorsed or certified by TMDB."
