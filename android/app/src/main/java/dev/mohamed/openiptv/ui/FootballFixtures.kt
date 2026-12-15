package dev.mohamed.openiptv.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.MediaEntry
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object FootballFixturesTestTags {
    const val Screen = "football-fixtures-screen"
    const val Row = "football-fixtures-row"
    const val List = "football-fixtures-list"
    const val LeagueFilters = "football-fixtures-league-filters"
    const val AllMatchesFilter = "football-fixtures-all-filter"
    const val LiveSection = "football-fixtures-live-section"
    const val UpcomingSection = "football-fixtures-upcoming-section"
    const val AwaitingSection = "football-fixtures-awaiting-section"
    const val ResultsFilter = "football-fixtures-results-filter"
    const val LiveUpcomingFilter = "football-fixtures-live-upcoming-filter"
    const val PreviousWindow = "football-fixtures-previous-window"
    const val NextWindow = "football-fixtures-next-window"
    const val Retry = "football-fixtures-retry"
    const val Empty = "football-fixtures-empty"
    fun card(id: String) = "football-fixture-${id.toFixtureTagSegment()}"
    fun channel(fixtureId: String, mediaId: String) =
        "football-fixture-channel-${fixtureId.toFixtureTagSegment()}-${mediaId.toFixtureTagSegment()}"
    fun competitionFilter(key: String) = "football-fixtures-filter-${key.toFixtureTagSegment()}"
}

private fun String.toFixtureTagSegment(): String =
    lowercase().map { character -> if (character.isLetterOrDigit()) character else '-' }
        .joinToString("")
        .trim('-')
        .ifBlank { "empty" }

internal data class FootballFixtureBrowseProjection(
    val shelf: TvBrowseShelf?,
    val fixtureByItemKey: Map<String, FootballFixture>,
)

internal data class FixtureCompetitionGroup(
    val key: String,
    val label: String,
    val priority: Int = Int.MAX_VALUE,
)

internal fun List<FootballFixture>.fixtureCompetitions(): List<FixtureCompetitionGroup> =
    map { fixture ->
        FixtureCompetitionGroup(
            key = fixture.leagueFilterKey(),
            label = fixture.viewerCompetitionLabel(),
            priority = fixture.quickFilterPriority(),
        )
    }
        .sortedWith(
            compareBy<FixtureCompetitionGroup> { it.priority }
                .thenBy { it.label.lowercase(Locale.ROOT) }
                .thenBy { it.key },
        )
        .distinctBy(FixtureCompetitionGroup::key)

internal fun footballFixtureBrowseProjection(
    routeKey: String,
    fixtures: List<FootballFixture>,
    now: Long = System.currentTimeMillis(),
): FootballFixtureBrowseProjection {
    val sourceShelfKey = "football-fixtures"
    val fixtureByItemKey = LinkedHashMap<String, FootballFixture>()
    val items = fixtures.prioritizedFixtures(now).take(FOOTBALL_FIXTURE_PREVIEW_LIMIT).map { fixture ->
        val key = tvBrowseItemKey(routeKey, sourceShelfKey, fixture.stableUiId())
        fixtureByItemKey[key] = fixture
        TvBrowseItem(
            key = key,
            entry = fixture.presentationEntry(now),
            displayTitle = fixture.matchTitle,
            // The broadcaster belongs with the schedule, not alone where a synopsis would be.
            metadata = listOf(fixture.previewScheduleLabel(now), fixture.broadcaster.trim())
                .filter(String::isNotBlank)
                .joinToString(" · "),
            supportingText = fixture.channelSummary(),
            testTag = FootballFixturesTestTags.card(fixture.id),
        )
    }
    return FootballFixtureBrowseProjection(
        shelf = items.takeIf(List<TvBrowseItem>::isNotEmpty)?.let {
            TvBrowseShelf(
                key = tvBrowseShelfKey(routeKey, sourceShelfKey),
                title = "Football fixtures",
                items = it,
                actionLabel = "View all",
                testTag = FootballFixturesTestTags.Row,
                compact = true,
            )
        },
        fixtureByItemKey = fixtureByItemKey,
    )
}

internal fun FootballFixture.presentationEntry(now: Long = System.currentTimeMillis()): MediaEntry = MediaEntry(
    id = stableUiId(),
    providerId = providerId,
    remoteId = id,
    type = ContentType.LIVE,
    name = matchTitle,
    genre = league,
    addedAt = kickoffAt,
    // Fixtures have no artwork. These display facts let the artwork slot draw a scoreboard
    // instead of a meaningless title monogram.
    metadata = buildMap {
        put(FIXTURE_ARTWORK_HOME, homeTeam)
        put(FIXTURE_ARTWORK_AWAY, awayTeam)
        put(FIXTURE_ARTWORK_COMPETITION, viewerCompetitionLabel())
        scoreLabel()?.let { put(FIXTURE_ARTWORK_SCORE, it) }
        put(FIXTURE_ARTWORK_STATE, if (status.inProgress) statusLabel(now) else formatFixtureDate("EEE HH:mm", kickoffAt))
        if (isLiveAt(now)) put(FIXTURE_ARTWORK_LIVE, "true")
    },
)

internal const val FIXTURE_ARTWORK_HOME = "fixture.artwork.home"
internal const val FIXTURE_ARTWORK_AWAY = "fixture.artwork.away"
internal const val FIXTURE_ARTWORK_COMPETITION = "fixture.artwork.competition"
internal const val FIXTURE_ARTWORK_SCORE = "fixture.artwork.score"
internal const val FIXTURE_ARTWORK_STATE = "fixture.artwork.state"
internal const val FIXTURE_ARTWORK_LIVE = "fixture.artwork.live"

private fun FootballFixture.stableUiId(): String = "fixture:$providerId:${id.length}:$id"

/** Selecting a fixture without listed channels still searches for them; the card need not say so. */
private fun FootballFixture.channelSummary(): String? = when (channels.size) {
    0 -> null
    1 -> channels.single().displayName
    else -> "${channels.size} watchable channels"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FootballFixturesRow(
    fixtures: List<FootballFixture>,
    onFixtureClick: (FootballFixture) -> Unit,
    onViewAll: () -> Unit,
    modifier: Modifier = Modifier,
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val now = rememberFootballFixtureNow(nowMillis, active = fixtures.isNotEmpty())
    val sortedFixtures = remember(fixtures, now) {
        fixtures.prioritizedFixtures(now).take(FOOTBALL_FIXTURE_PREVIEW_LIMIT)
    }
    if (sortedFixtures.isEmpty()) return
    val deviceClass = LocalAppDeviceClass.current
    val rowState = rememberLazyListState(cacheWindow = mediaShelfCacheWindow(deviceClass))
    Column(modifier.focusGroup().testTag(FootballFixturesTestTags.Row)) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = utilityScreenHorizontalPadding(deviceClass)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Football fixtures",
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onViewAll) {
                Text("View all")
            }
        }
        LazyRow(
            state = rowState,
            modifier = Modifier.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = mediaShelfPadding(deviceClass),
        ) {
            items(sortedFixtures, key = FootballFixture::stableUiId) { fixture ->
                val entry = fixture.presentationEntry(now)
                MediaCard(
                    entry = entry,
                    onClick = { onFixtureClick(fixture) },
                    displayTitle = fixture.matchTitle,
                    displaySubtitle = fixture.previewScheduleLabel(now),
                    supportingText = fixture.channelSummary(),
                    badgeLabel = if (fixture.isLiveAt(now)) "LIVE" else fixture.statusLabel(now),
                    capabilityBadgeLabel = null,
                    qualityBadgeLabel = null,
                    modifier = Modifier
                        .padding(mediaShelfItemPadding(deviceClass))
                        .width(mediaShelfCardWidth(entry, deviceClass))
                        .testTag(FootballFixturesTestTags.card(fixture.id)),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FootballFixturesScreen(
    state: FootballFixturesState,
    onPreviousWindow: () -> Unit,
    onNextWindow: () -> Unit,
    onRetry: () -> Unit,
    onFixtureClick: (FootballFixture) -> Unit,
    modifier: Modifier = Modifier,
    nowMillis: () -> Long = System::currentTimeMillis,
    /** Drawn above the fixture header, e.g. live sports across channels. */
    leadingContent: (@Composable () -> Unit)? = null,
    /** False when [leadingContent] owns the route's entry focus. */
    filtersTakeContentFocus: Boolean = true,
) {
    val now = rememberFootballFixtureNow(nowMillis)
    var showResults by rememberSaveable(state.loadedProviderId, state.anchorAt) { mutableStateOf(false) }
    val currentFixtures = remember(state.items, now, showResults) {
        if (showResults) state.items.filter { it.status.concluded }.sortedByDescending { it.kickoffAt }
        else state.items.prioritizedFixtures(now, includeAwaiting = true)
    }
    val competitions = remember(currentFixtures) { currentFixtures.fixtureCompetitions() }
    var selectedCompetitionKey by rememberSaveable(state.loadedProviderId, state.anchorAt) {
        mutableStateOf(ALL_COMPETITIONS_KEY)
    }
    LaunchedEffect(state.loading, competitions, selectedCompetitionKey) {
        if (state.loading) return@LaunchedEffect
        if (selectedCompetitionKey != ALL_COMPETITIONS_KEY &&
            competitions.none { it.key == selectedCompetitionKey }
        ) {
            selectedCompetitionKey = ALL_COMPETITIONS_KEY
        }
    }
    val visibleFixtures = remember(currentFixtures, selectedCompetitionKey) {
        currentFixtures.filter { fixture ->
            selectedCompetitionKey == ALL_COMPETITIONS_KEY || fixture.leagueFilterKey() == selectedCompetitionKey
        }
    }
    val deviceClass = LocalAppDeviceClass.current
    val television = deviceClass.isTelevision
    val horizontalPadding = if (television) TvScreenGutter else 16.dp
    val listState = rememberLazyListState()
    // Another week, view or competition starts at its first match, under the controls that chose it.
    var listKey by remember { mutableStateOf<List<Any>?>(null) }
    val currentListKey = listOf(state.windowStartAt, state.windowEndAt, selectedCompetitionKey, showResults)
    LaunchedEffect(currentListKey) {
        if (listKey != null && listKey != currentListKey) listState.scrollToItem(0)
        listKey = currentListKey
    }
    val nextWeekFocusRequester = remember { FocusRequester() }

    // One list: the live strip, the controls and every match scroll together, so the D-pad reaches
    // each match however tall the strip above is.
    Box(modifier.fillMaxSize().testTag(FootballFixturesTestTags.Screen)) {
        CompositionLocalProvider(
            LocalBringIntoViewSpec provides if (television) FixtureListBringIntoViewSpec else LocalBringIntoViewSpec.current,
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().focusGroup().testTag(FootballFixturesTestTags.List),
                contentPadding = PaddingValues(start = horizontalPadding, end = horizontalPadding, top = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                leadingContent?.let { content ->
                    item(key = "leading", contentType = "fixture-leading") { content() }
                }
                item(key = "header", contentType = "fixture-header") {
                    FixtureScreenHeader(
                        state = state,
                        showResults = showResults,
                        nextWeekFocusRequester = nextWeekFocusRequester,
                        onPreviousWindow = onPreviousWindow,
                        onNextWindow = onNextWindow,
                    )
                }
                item(key = "filters", contentType = "fixture-filters") {
                    FixtureFilterRow(
                        showResults = showResults,
                        onShowResults = { showResults = it },
                        competitions = competitions,
                        selectedCompetitionKey = selectedCompetitionKey,
                        onSelectCompetition = { selectedCompetitionKey = it },
                        filtersTakeContentFocus = filtersTakeContentFocus,
                    )
                }
                when {
                    state.loading && state.items.isEmpty() -> item(key = "loading") { FixtureLoading() }
                    state.error != null && state.items.isEmpty() -> item(key = "failure") {
                        FixtureFailure(message = state.error, onRetry = onRetry)
                    }
                    visibleFixtures.isEmpty() -> item(key = "empty") {
                        FixtureEmpty(
                            filtered = currentFixtures.isNotEmpty(),
                            onShowAll = { selectedCompetitionKey = ALL_COMPETITIONS_KEY },
                            onNext = onNextWindow,
                        )
                    }
                    else -> {
                        if (state.loading || state.error != null) {
                            item(key = "refresh-status", contentType = "refresh-status") {
                                InlineRefreshStatus(loading = state.loading, error = state.error, onRetry = onRetry)
                            }
                        }
                        fixtureItems(
                            fixtures = visibleFixtures,
                            now = now,
                            showResults = showResults,
                            stickyDays = !television,
                            onFixtureClick = onFixtureClick,
                        )
                    }
                }
            }
        }
    }
}

/** A focused match sits a third of the way down, so the next ones stay in view; a tall strip stays whole. */
@Suppress("OVERRIDE_DEPRECATION")
private val FixtureListBringIntoViewSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val target = if (size > containerSize * 0.5f) 0f else containerSize * 0.3f
        return offset - target
    }
}

@Composable
private fun FixtureScreenHeader(
    state: FootballFixturesState,
    showResults: Boolean,
    nextWeekFocusRequester: FocusRequester,
    onPreviousWindow: () -> Unit,
    onNextWindow: () -> Unit,
) {
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "Football",
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "${if (showResults) "Results" else "Live and upcoming"}, ${fixtureWindowLabel(state.windowStartAt, state.windowEndAt)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Week paging stays enabled while a week loads so the focused button keeps focus;
        // presses during a load are ignored. There is no earlier week on the first page, so
        // Previous is absent there rather than shown as a dead pill.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.pageIndex > 0) {
                OutlinedButton(
                    onClick = {
                        if (state.loading) return@OutlinedButton
                        if (state.pageIndex == 1) runCatching { nextWeekFocusRequester.requestFocus() }
                        onPreviousWindow()
                    },
                    modifier = Modifier
                        .televisionActionFocusOutline()
                        .testTag(FootballFixturesTestTags.PreviousWindow),
                ) {
                    Text("Previous week")
                }
            }
            OutlinedButton(
                onClick = { if (!state.loading) onNextWindow() },
                modifier = Modifier
                    .focusRequester(nextWeekFocusRequester)
                    .televisionActionFocusOutline()
                    .testTag(FootballFixturesTestTags.NextWindow),
            ) {
                Text("Next week")
            }
        }
    }
}

/** The view toggle, a divider, then the competitions, in the TV chip style of Details seasons. */
@Composable
private fun FixtureFilterRow(
    showResults: Boolean,
    onShowResults: (Boolean) -> Unit,
    competitions: List<FixtureCompetitionGroup>,
    selectedCompetitionKey: String,
    onSelectCompetition: (String) -> Unit,
    filtersTakeContentFocus: Boolean,
) {
    val filterRowState = rememberLazyListState()
    LazyRow(
        state = filterRowState,
        modifier = Modifier
            .fillMaxWidth()
            .focusGroup()
            .horizontalScrollEdgeFade(filterRowState, 32.dp)
            .testTag(FootballFixturesTestTags.LeagueFilters),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = "view:live") {
            FixtureFilterChip(
                selected = !showResults,
                label = "Live and upcoming",
                onClick = { onShowResults(false) },
                modifier = Modifier
                    .contentFocusTarget(enabled = filtersTakeContentFocus)
                    .testTag(FootballFixturesTestTags.LiveUpcomingFilter),
            )
        }
        item(key = "view:results") {
            FixtureFilterChip(
                selected = showResults,
                label = "Results",
                onClick = { onShowResults(true) },
                modifier = Modifier.testTag(FootballFixturesTestTags.ResultsFilter),
            )
        }
        item(key = "view-divider") {
            Box(
                Modifier
                    .padding(horizontal = 6.dp)
                    .width(1.dp)
                    .height(28.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
        item(key = ALL_COMPETITIONS_KEY) {
            FixtureFilterChip(
                selected = selectedCompetitionKey == ALL_COMPETITIONS_KEY,
                label = "All matches",
                onClick = { onSelectCompetition(ALL_COMPETITIONS_KEY) },
                modifier = Modifier.testTag(FootballFixturesTestTags.AllMatchesFilter),
            )
        }
        items(competitions, key = FixtureCompetitionGroup::key) { competition ->
            FixtureFilterChip(
                selected = selectedCompetitionKey == competition.key,
                label = competition.label,
                onClick = { onSelectCompetition(competition.key) },
                modifier = Modifier.testTag(FootballFixturesTestTags.competitionFilter(competition.key)),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun LazyListScope.fixtureItems(
    fixtures: List<FootballFixture>,
    now: Long,
    showResults: Boolean,
    stickyDays: Boolean,
    onFixtureClick: (FootballFixture) -> Unit,
) {
    val awaitingFixtures = if (showResults) emptyList() else fixtures.filter { !it.isVisibleAt(now) }
    val groups = fixtures.filterNot { it in awaitingFixtures }.groupBy(FootballFixture::localDayStartAt).toSortedMap(
        if (showResults) reverseOrder() else naturalOrder(),
    )
    val card: LazyListScope.(List<FootballFixture>) -> Unit = { list ->
        items(list, key = FootballFixture::stableUiId, contentType = { "fixture" }) { fixture ->
            FixtureCard(fixture = fixture, now = now, onFixtureClick = onFixtureClick)
        }
    }
    groups.forEach { (dayStartAt, dayFixtures) ->
        // On TV a pinned day would cover the focused match at the top of the list.
        val dayHeader: @Composable () -> Unit = { FixtureDayHeader(dayStartAt, now) }
        if (stickyDays) {
            stickyHeader(key = "day:$dayStartAt", contentType = "fixture-day") {
                Surface(color = MaterialTheme.colorScheme.background) { dayHeader() }
            }
        } else {
            item(key = "day:$dayStartAt", contentType = "fixture-day") { dayHeader() }
        }

        if (showResults) {
            card(dayFixtures)
            return@forEach
        }
        val liveFixtures = dayFixtures.filter { fixture -> fixture.isLiveAt(now) }
        if (liveFixtures.isNotEmpty()) {
            item(key = "day:$dayStartAt:live", contentType = "fixture-group") {
                FixtureGroupHeader(
                    label = "Live now",
                    count = liveFixtures.size,
                    live = true,
                    modifier = Modifier.testTag(FootballFixturesTestTags.LiveSection),
                )
            }
            card(liveFixtures)
        }
        val upcomingFixtures = dayFixtures.filter { fixture ->
            !fixture.status.concluded && !fixture.status.inProgress && fixture.kickoffAt > now &&
                fixture.status != FootballMatchStatus.SUSPENDED
        }
        if (upcomingFixtures.isNotEmpty()) {
            item(key = "day:$dayStartAt:upcoming", contentType = "fixture-group") {
                FixtureGroupHeader(
                    label = "Up next",
                    count = upcomingFixtures.size,
                    modifier = Modifier.testTag(FootballFixturesTestTags.UpcomingSection),
                )
            }
            card(upcomingFixtures)
        }
    }
    if (awaitingFixtures.isNotEmpty()) {
        item(key = "awaiting-updates", contentType = "fixture-group") {
            FixtureGroupHeader(
                label = "Awaiting updates", count = awaitingFixtures.size,
                modifier = Modifier.testTag(FootballFixturesTestTags.AwaitingSection),
            )
        }
        card(awaitingFixtures)
    }
}

@Composable
private fun FixtureDayHeader(dayStartAt: Long, now: Long) {
    val label = fixtureDayLabel(dayStartAt, now)
    val date = formatFixtureDate("EEEE d MMMM", dayStartAt)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 4.dp)
            .semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (label != date) {
            Text(
                date,
                modifier = Modifier.padding(bottom = 2.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FixtureGroupHeader(
    label: String,
    count: Int,
    modifier: Modifier = Modifier,
    live: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (live) Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(LiveStatusRed))
        Text(
            label,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (live) LiveStatusRed else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            count.toString(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * One match as a scoreboard line: its state, the home side right-aligned against the score and the
 * away side left-aligned from it, then the competition and how many channels show it. OK opens the
 * match centre, where Watch is the first action.
 */
@Composable
private fun FixtureCard(
    fixture: FootballFixture,
    now: Long,
    onFixtureClick: (FootballFixture) -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    val television = deviceClass.isTelevision
    val colors = MaterialTheme.colorScheme
    val live = fixture.isLiveAt(now)
    val homeScore = fixture.homeScore
    val awayScore = fixture.awayScore
    val decided = fixture.status == FootballMatchStatus.FINISHED && homeScore != null && awayScore != null
    val channelLabel = when (fixture.channels.size) {
        0 -> null
        else -> countLabel(fixture.channels.size, "channel")
    }
    FocusSurface(
        onClick = { onFixtureClick(fixture) },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (television) 64.dp else 76.dp)
            .testTag(FootballFixturesTestTags.card(fixture.id)),
        focusScaleOverride = if (television) 1.015f else null,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!television) {
                // A phone row is too narrow for a state column: the state leads the top line.
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FixtureStateCell(fixture, now, live)
                    Text(
                        listOfNotNull(fixture.viewerCompetitionLabel(), channelLabel).joinToString(", "),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (television) {
                    Box(Modifier.width(104.dp)) { FixtureStateCell(fixture, now, live) }
                }
                FixtureTeam(
                    name = fixture.homeTeam,
                    alignEnd = true,
                    dimmed = decided && homeScore!! < awayScore!!,
                    modifier = Modifier.weight(1f),
                )
                FixtureScoreBox(fixture, live)
                FixtureTeam(
                    name = fixture.awayTeam,
                    alignEnd = false,
                    dimmed = decided && awayScore!! < homeScore!!,
                    modifier = Modifier.weight(1f),
                )
                if (television) {
                    Column(
                        modifier = Modifier.width(220.dp),
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            fixture.viewerCompetitionLabel(),
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        channelLabel?.let { label ->
                            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.primary, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FixtureStateCell(fixture: FootballFixture, now: Long, live: Boolean) {
    val colors = MaterialTheme.colorScheme
    when {
        // A match on now leads with its minute; its kickoff time no longer matters.
        live -> LiveBadge(detail = fixture.liveDetail(now), compact = true)
        fixture.status == FootballMatchStatus.FINISHED -> Text(
            "Full-time",
            style = MaterialTheme.typography.labelLarge,
            color = colors.onSurfaceVariant,
        )
        fixture.status.concluded || fixture.status.inProgress || fixture.status == FootballMatchStatus.SUSPENDED ||
            fixture.kickoffAt <= now -> Text(
            fixture.statusLabel(now),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            maxLines = 2,
        )
        else -> Text(
            fixtureTimeLabel(fixture.kickoffAt),
            style = MaterialTheme.typography.titleMedium.merge(TextStyle(fontFeatureSettings = "tnum")),
            fontWeight = FontWeight.Bold,
            color = colors.primary,
        )
    }
}

/** "67'", "HT", "ET"; nothing when the publisher gave no minute. */
private fun FootballFixture.liveDetail(now: Long): String? = when (status) {
    FootballMatchStatus.HALF_TIME -> "HT"
    FootballMatchStatus.EXTRA_TIME -> matchClock.ifBlank { "ET" }
    FootballMatchStatus.PENALTIES -> "Pens"
    else -> matchClock.takeIf(String::isNotBlank) ?: statusLabel(now).takeUnless { it == "In progress" }
}

@Composable
private fun FixtureTeam(name: String, alignEnd: Boolean, dimmed: Boolean, modifier: Modifier = Modifier) {
    Text(
        name,
        modifier = modifier,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = if (dimmed) FontWeight.Medium else FontWeight.SemiBold,
        color = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        textAlign = if (alignEnd) TextAlign.End else TextAlign.Start,
        maxLines = if (LocalAppDeviceClass.current.isTelevision) 1 else 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun FixtureScoreBox(fixture: FootballFixture, live: Boolean) {
    val colors = MaterialTheme.colorScheme
    val score = fixture.scoreLabel()
    Box(
        Modifier
            .widthIn(min = 68.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    score == null -> Color.Transparent
                    live -> LiveStatusRed.copy(alpha = .22f)
                    else -> colors.surfaceContainerHighest
                },
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            score ?: "v",
            style = MaterialTheme.typography.titleMedium.merge(TextStyle(fontFeatureSettings = "tnum")),
            fontWeight = if (score == null) FontWeight.Normal else FontWeight.Bold,
            color = if (score == null) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 1,
        )
    }
}

@Composable
private fun FixtureLoading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator()
            Text("Loading fixtures…")
        }
    }
}

@Composable
private fun FixtureFailure(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Fixtures unavailable", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilledTonalButton(
                onClick = onRetry,
                modifier = Modifier.televisionActionFocusOutline().testTag(FootballFixturesTestTags.Retry),
            ) {
                Text("Retry")
            }
        }
    }
}

@Composable
private fun FixtureEmpty(
    filtered: Boolean,
    onShowAll: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth().padding(vertical = 48.dp).testTag(FootballFixturesTestTags.Empty), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                if (filtered) "No matches in this view" else "No fixtures this week",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                if (filtered) "Choose another competition to see this week's matches."
                else "Browse the following week for more matches.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(
                onClick = if (filtered) onShowAll else onNext,
                modifier = Modifier.televisionActionFocusOutline(),
            ) {
                Text(if (filtered) "All matches" else "Next week")
            }
        }
    }
}

@Composable
internal fun FootballFixtureRefreshEffect(state: AppUiState, viewModel: AppViewModel) {
    val route = state.route
    val enabled = route == AppRoute.Home || route == AppRoute.Sports ||
        (route as? AppRoute.Library)?.type == ContentType.LIVE
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, viewModel, enabled, state.selectedProviderId, state.accountBoundaryEpoch) {
        if (!enabled) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                viewModel.refreshFootballScores()
                delay(60_000L)
            }
        }
    }
}

/** Refresh feed freshness on foreground entry as well as while browsing. */
@Composable
internal fun rememberFootballFixtureNow(
    nowMillis: () -> Long = System::currentTimeMillis,
    active: Boolean = true,
): Long {
    var now by remember(nowMillis) { mutableLongStateOf(nowMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, nowMillis, active) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = nowMillis()
                delay(FOOTBALL_FIXTURE_CLOCK_TICK_MS)
            }
        }
    }
    return now
}

@Composable
internal fun rememberFootballFixtureBrowseProjection(
    routeKey: String,
    fixtures: List<FootballFixture>,
    nowMillis: () -> Long = System::currentTimeMillis,
): FootballFixtureBrowseProjection {
    val now = rememberFootballFixtureNow(nowMillis, active = fixtures.isNotEmpty())
    return remember(routeKey, fixtures, now) { footballFixtureBrowseProjection(routeKey, fixtures, now) }
}

private fun FootballFixture.quickFilterPriority(): Int {
    // Match complete country-qualified names/IDs so Brazil's Serie A and other Premier
    // Leagues keep their own identity and do not inherit the European league's priority.
    val candidates = listOf(leagueId, league).map { value ->
        value.lowercase(Locale.ROOT)
            .replace(NON_COMPETITION_CHARACTER, " ")
            .trim()
            .replace(COMPETITION_STAGE_SUFFIX, "")
    }
    return PRIORITY_COMPETITION_NAMES.indexOfFirst { names -> candidates.any(names::contains) }
        .takeIf { it >= 0 } ?: Int.MAX_VALUE
}

internal fun FootballFixture.isLiveAt(now: Long): Boolean =
    status.inProgress && statusIsFresh(now)

internal fun FootballFixture.statusIsFresh(now: Long): Boolean =
    statusUpdatedAt?.let { now - it in -60_000L..FOOTBALL_SCORE_FRESHNESS_MS } == true

internal fun FootballFixture.isVisibleAt(now: Long): Boolean = when {
    status.concluded || status == FootballMatchStatus.SUSPENDED -> false
    status.inProgress -> isLiveAt(now)
    else -> kickoffAt > now
}

internal fun FootballFixture.scoreLabel(): String? =
    if (homeScore != null && awayScore != null) "$homeScore – $awayScore" else null

internal fun FootballFixture.statusLabel(now: Long): String = when {
    status.inProgress && !statusIsFresh(now) -> "Updates delayed"
    status == FootballMatchStatus.HALF_TIME -> "Half-time"
    status == FootballMatchStatus.EXTRA_TIME -> "Extra time"
    status == FootballMatchStatus.PENALTIES -> "Penalties"
    status == FootballMatchStatus.LIVE -> matchClock.ifBlank { "In progress" }
    status == FootballMatchStatus.FINISHED -> "Full-time"
    status == FootballMatchStatus.POSTPONED -> "Postponed"
    status == FootballMatchStatus.CANCELLED -> "Cancelled"
    status == FootballMatchStatus.SUSPENDED -> "Suspended"
    status == FootballMatchStatus.ABANDONED -> "Abandoned"
    kickoffAt <= now -> "Awaiting update"
    else -> "Kickoff"
}

private fun FootballFixture.competitionLabel(): String = league.trim().ifBlank { "Football" }

internal fun FootballFixture.viewerCompetitionLabel(): String = competitionLabel()
    .replace(" - Group Stage - ", " · ", ignoreCase = true)
    .replaceFirst(Regex("^[^-]+ - "), "")
    .trim()
    .ifBlank { "Football" }

private fun FootballFixture.leagueFilterKey(): String = leagueId.trim().takeIf(String::isNotBlank)
    ?.let { "id:$it" }
    ?: "name:${league.trim().lowercase(Locale.ROOT)}"

private fun List<FootballFixture>.prioritizedFixtures(
    now: Long,
    includeAwaiting: Boolean = false,
): List<FootballFixture> =
    filter { it.isVisibleAt(now) || (includeAwaiting && !it.status.concluded) }.sortedWith(
        compareBy<FootballFixture> { !it.isLiveAt(now) }
            .thenBy(FootballFixture::kickoffAt)
            .thenBy(FootballFixture::id),
    )

private fun FootballFixture.previewScheduleLabel(now: Long): String =
    listOfNotNull(
        if (status.inProgress) statusLabel(now) else formatDateTime(kickoffAt),
        scoreLabel(),
        viewerCompetitionLabel(),
    ).joinToString(" · ")

private fun FootballFixture.localDayStartAt(): Long = Calendar.getInstance().run {
    timeInMillis = kickoffAt
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
    timeInMillis
}

private fun fixtureDayLabel(dayStartAt: Long, now: Long = System.currentTimeMillis()): String {
    val calendar = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val today = calendar.timeInMillis
    calendar.add(Calendar.DAY_OF_YEAR, 1)
    val tomorrow = calendar.timeInMillis
    return when (dayStartAt) {
        today -> "Today"
        tomorrow -> "Tomorrow"
        else -> formatFixtureDate("EEEE, d MMMM", dayStartAt)
    }
}

private fun fixtureTimeLabel(kickoffAt: Long): String = formatFixtureDate("HH:mm", kickoffAt)

private fun fixtureWindowLabel(fromAt: Long, toAt: Long): String {
    if (fromAt <= 0L || toAt <= fromAt) return "Upcoming events"
    return "${formatFixtureDate("d MMM", fromAt)} – ${formatFixtureDate("d MMM", toAt)}"
}

private fun formatFixtureDate(pattern: String, epochMillis: Long): String =
    SimpleDateFormat(pattern, Locale.getDefault()).format(Date(epochMillis))

private val NON_COMPETITION_CHARACTER = Regex("[^a-z0-9]+")
private val COMPETITION_STAGE_SUFFIX = Regex(" (?:league|group|knockout) stage(?: .*)?$")
private val PRIORITY_COMPETITION_NAMES = listOf(
    setOf("premier league", "english premier league", "england premier league", "england english premier league", "epl"),
    setOf("la liga", "laliga", "la liga ea sports", "laliga ea sports", "spanish la liga", "spain la liga", "spain spanish la liga"),
    setOf("serie a", "italian serie a", "italy serie a", "italy italian serie a"),
    setOf("bundesliga", "german bundesliga", "germany bundesliga", "germany german bundesliga"),
    setOf("ligue 1", "french ligue 1", "france ligue 1", "france french ligue 1"),
    setOf("champions league", "uefa champions league", "europe uefa champions league", "ucl"),
    setOf("europa league", "uefa europa league", "europe uefa europa league", "uel"),
    setOf("conference league", "uefa conference league", "europe uefa conference league",
        "europa conference league", "uefa europa conference league", "europe uefa europa conference league"),
)

@Composable
private fun FixtureFilterChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        shape = if (television) RoundedCornerShape(8.dp) else FilterChipDefaults.shape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = modifier.then(
            if (television) Modifier.heightIn(min = 40.dp).televisionActionFocusOutline(radius = 8.dp) else Modifier,
        ),
    )
}

private const val ALL_COMPETITIONS_KEY = "all"
private const val FOOTBALL_FIXTURE_PREVIEW_LIMIT = 30
private const val FOOTBALL_FIXTURE_CLOCK_TICK_MS = 30_000L
// Freshness of the feed, never a guess at how long a football match lasts.
internal const val FOOTBALL_SCORE_FRESHNESS_MS = 5 * 60_000L
