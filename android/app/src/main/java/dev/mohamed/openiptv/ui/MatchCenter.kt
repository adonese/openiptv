package dev.mohamed.openiptv.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SportsSoccer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mohamed.openiptv.domain.FootballFixture
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import dev.mohamed.openiptv.domain.FootballMatchDetails
import dev.mohamed.openiptv.domain.FootballMatchEvent
import dev.mohamed.openiptv.domain.FootballMatchEventType
import dev.mohamed.openiptv.domain.FootballMatchPlayer
import dev.mohamed.openiptv.domain.FootballMatchStat
import dev.mohamed.openiptv.domain.FootballMatchStatus
import dev.mohamed.openiptv.domain.FootballMatchTeam
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The match centre open over the current screen. [fixture] paints the header at once; [details]
 * arrive from the catalog and refresh while the match is played.
 */
data class MatchCenterState(
    val fixture: FootballFixture,
    /** Channels to watch it on, best first: a sports guide's channels, then the fixture's own. */
    val channels: List<FootballFixtureChannel> = fixture.channels,
    /** False when opened from a broadcast whose start is not the kickoff. */
    val kickoffKnown: Boolean = true,
    val details: FootballMatchDetails? = null,
    val loading: Boolean = true,
    val error: String? = null,
    /** The catalog has no match centre for this fixture. */
    val unavailable: Boolean = false,
)

internal enum class MatchCenterSection(val label: String) {
    Stats("Stats"),
    Timeline("Timeline"),
    Lineups("Line-ups"),
}

internal object MatchCenterTestTags {
    const val Screen = "match-center"
    const val Scoreboard = "match-center-scoreboard"
    const val Watch = "match-center-watch"
    const val FindChannels = "match-center-find-channels"
    const val Close = "match-center-close"
    const val Retry = "match-center-retry"
    const val Message = "match-center-message"
    const val Attribution = "match-center-attribution"
    fun section(section: MatchCenterSection) = "match-center-section-${section.name.lowercase(Locale.ROOT)}"
    fun channel(mediaId: String) = "match-center-channel-${mediaId.filter(Char::isLetterOrDigit)}"
    fun stat(key: String) = "match-center-stat-$key"
}

internal fun MatchCenterState.sections(): List<MatchCenterSection> {
    val details = details ?: return emptyList()
    return buildList {
        if (details.stats.isNotEmpty()) add(MatchCenterSection.Stats)
        if (details.events.isNotEmpty()) add(MatchCenterSection.Timeline)
        if (details.hasLineups) add(MatchCenterSection.Lineups)
    }
}

/** The publisher's state once known; the fixture list's until then. */
internal fun MatchCenterState.status(): FootballMatchStatus =
    details?.status?.takeUnless { it == FootballMatchStatus.UNKNOWN } ?: fixture.status

internal fun MatchCenterState.homeScore(): Int? = details?.homeScore ?: fixture.homeScore

internal fun MatchCenterState.awayScore(): Int? = details?.awayScore ?: fixture.awayScore

internal fun MatchCenterState.clock(): String = details?.matchClock?.takeIf(String::isNotBlank) ?: fixture.matchClock

/** A played match is live while its data is fresh; an old copy says so instead of claiming live. */
internal fun MatchCenterState.isLiveAt(now: Long): Boolean {
    if (!status().inProgress) return false
    val updatedAt = details?.updatedAt ?: return fixture.isLiveAt(now)
    return now - updatedAt in -60_000L..FOOTBALL_SCORE_FRESHNESS_MS
}

internal fun MatchCenterState.refreshIntervalMs(): Long =
    if (status().inProgress) MATCH_CENTER_LIVE_REFRESH_MS else MATCH_CENTER_IDLE_REFRESH_MS

internal const val MATCH_CENTER_LIVE_REFRESH_MS = 30_000L
internal const val MATCH_CENTER_IDLE_REFRESH_MS = 5 * 60_000L

/** "Szoboszlai 10', 45'+2 pen" — one line per scorer, in the order they first scored. */
internal fun FootballMatchDetails.scorerLines(home: Boolean): List<String> =
    events.filter { it.home == home && it.type.isGoal }
        .groupBy(FootballMatchEvent::player)
        .map { (player, goals) ->
            player + " " + goals.joinToString(", ") { goal ->
                goal.timeLabel + when (goal.type) {
                    FootballMatchEventType.PENALTY_GOAL -> " pen"
                    FootballMatchEventType.OWN_GOAL -> " og"
                    else -> ""
                }
            }
        }

internal fun FootballMatchStat.display(value: Double): String = when {
    unit == "%" -> "${value.roundToInt()}%"
    decimals > 0 -> String.format(Locale.getDefault(), "%.${decimals}f", value)
    else -> value.roundToInt().toString()
}

/** The home side's part of the bar; an even split when neither side has any. */
internal fun FootballMatchStat.homeShare(): Float {
    val total = home + away
    return if (total <= 0.0) 0.5f else (home / total).toFloat().coerceIn(0f, 1f)
}

/** Fewer fouls or cards is not "winning" the row, so neither side is emphasised there. */
private val NEUTRAL_STATS = setOf("fouls", "offsides", "yellow_cards", "red_cards")

private val YellowCardColor = Color(0xFFF2C94C)
private val CardShape = RoundedCornerShape(2.dp)

@Composable
internal fun MatchCenterHost(state: AppUiState, viewModel: AppViewModel) {
    val center = state.matchCenter ?: return
    if (state.route == AppRoute.Player) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val interval = center.refreshIntervalMs()
    LaunchedEffect(center.fixture.providerId, center.fixture.id, interval, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(interval)
                viewModel.refreshMatchCenter()
            }
        }
    }
    RouteModalActiveEffect()
    Dialog(
        onDismissRequest = viewModel::closeMatchCenter,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        MatchCenterScreen(
            center = center,
            onWatch = viewModel::watchFromMatchCenter,
            onFindChannels = viewModel::findChannelsFromMatchCenter,
            onRetry = viewModel::retryMatchCenter,
            onClose = viewModel::closeMatchCenter,
            modifier = Modifier.consumeTvModalEscapingKeys(onBack = viewModel::closeMatchCenter),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MatchCenterScreen(
    center: MatchCenterState,
    onWatch: (FootballFixtureChannel) -> Unit,
    onFindChannels: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val now = rememberFootballFixtureNow(nowMillis)
    val sections = center.sections()
    var selected by rememberSaveable(center.fixture.id) { mutableStateOf<MatchCenterSection?>(null) }
    // Stats lead once there are any; before kickoff the line-ups do.
    val section = selected?.takeIf { it in sections } ?: sections.firstOrNull()
    val primaryAction = remember { FocusRequester() }
    LaunchedEffect(center.fixture.id) {
        repeat(3) {
            withFrameNanos { }
            if (runCatching { primaryAction.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    val horizontal = if (television) TvScreenGutter else 16.dp
    val listState = rememberLazyListState()
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides if (television) MatchCenterBringIntoViewSpec else LocalBringIntoViewSpec.current,
    ) {
        Column(
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(top = if (television) 28.dp else 8.dp)
                .testTag(MatchCenterTestTags.Screen),
        ) {
            val header: @Composable () -> Unit = {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = horizontal),
                    verticalArrangement = Arrangement.spacedBy(if (television) 14.dp else 12.dp),
                ) {
                    MatchCenterTopLine(center, now, television, onClose)
                    MatchScoreboard(center, now, television)
                    MatchWatchActions(center, primaryAction, onWatch, onFindChannels)
                    if (sections.size > 1) {
                        MatchSectionTabs(sections, section, onSelect = { selected = it })
                    }
                }
            }
            if (television) {
                // The score stays on screen while the viewer reads down the stats.
                header()
                Spacer(Modifier.height(8.dp))
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f).focusGroup(),
                contentPadding = PaddingValues(start = horizontal, end = horizontal, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (!television) item(key = "header", contentType = "header") { header() }
                when {
                    center.details == null && center.loading -> item(key = "loading") { MatchCenterLoading() }
                    center.details == null && center.error != null -> item(key = "error") {
                        MatchCenterMessage(center.error, actionLabel = "Retry", onAction = onRetry)
                    }
                    center.details == null || center.unavailable -> item(key = "unavailable") {
                        MatchCenterMessage("Stats, timeline and line-ups aren't available for this match.")
                    }
                    section == null -> item(key = "empty") {
                        MatchCenterMessage(
                            if (center.status() == FootballMatchStatus.SCHEDULED || center.status() == FootballMatchStatus.UNKNOWN) {
                                "Line-ups usually appear about an hour before kickoff, and stats once the match starts."
                            } else {
                                "No stats for this match yet."
                            },
                        )
                    }
                    else -> {
                        if (sections.size == 1) {
                            item(key = "single-heading") { MatchSectionHeading(section.label) }
                        }
                        when (section) {
                            MatchCenterSection.Stats -> statsItems(center.details)
                            MatchCenterSection.Timeline -> timelineItems(center, now)
                            MatchCenterSection.Lineups -> lineupItems(center.details)
                        }
                    }
                }
                center.details?.let { details ->
                    item(key = "attribution") { MatchAttribution(details) }
                }
            }
        }
    }
}

/** Keeps the focused row a third of the way down, so the rows after it stay in view. */
@Suppress("OVERRIDE_DEPRECATION")
private val MatchCenterBringIntoViewSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val target = containerSize * 0.34f
        return when {
            offset + size > containerSize || offset < 0f -> offset - target
            else -> 0f
        }
    }
}

@Composable
private fun MatchCenterTopLine(center: MatchCenterState, now: Long, television: Boolean, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!television) {
            IconButton(onClick = onClose, modifier = Modifier.testTag(MatchCenterTestTags.Close)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Close")
            }
        }
        Text(
            center.fixture.viewerCompetitionLabel(),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val status = center.status()
        when {
            center.isLiveAt(now) -> LiveBadge(detail = center.clock().takeUnless { it == "HT" } ?: "Half-time")
            else -> Text(
                matchCenterStatusText(center, status, now),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (status == FootballMatchStatus.SCHEDULED || status == FootballMatchStatus.UNKNOWN) colors.primary else colors.onSurface,
            )
        }
    }
}

private fun matchCenterStatusText(center: MatchCenterState, status: FootballMatchStatus, now: Long): String = when {
    status.inProgress -> "Updates delayed"
    status == FootballMatchStatus.FINISHED -> "Full-time"
    status == FootballMatchStatus.POSTPONED -> "Postponed"
    status == FootballMatchStatus.CANCELLED -> "Cancelled"
    status == FootballMatchStatus.SUSPENDED -> "Suspended"
    status == FootballMatchStatus.ABANDONED -> "Abandoned"
    !center.kickoffKnown -> ""
    else -> "Kickoff ${matchDayLabel(center.fixture.kickoffAt, now)} ${formatMatchTime(center.fixture.kickoffAt)}"
}

private fun matchDayLabel(epochMillis: Long, now: Long): String {
    val day = Calendar.getInstance().apply { timeInMillis = epochMillis }
    val today = Calendar.getInstance().apply { timeInMillis = now }
    val sameYear = day.get(Calendar.YEAR) == today.get(Calendar.YEAR)
    return when {
        sameYear && day.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR) -> "today"
        sameYear && day.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR) + 1 -> "tomorrow"
        else -> SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(epochMillis))
    }
}

private fun formatMatchTime(epochMillis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMillis))

/**
 * The page's one big moment: both names and the score in tabular figures, each side's scorers and
 * dismissals beneath its name, and the half-time score under the result.
 */
@Composable
private fun MatchScoreboard(center: MatchCenterState, now: Long, television: Boolean) {
    val colors = MaterialTheme.colorScheme
    val details = center.details
    val homeName = details?.home?.name?.takeIf(String::isNotBlank) ?: center.fixture.homeTeam
    val awayName = details?.away?.name?.takeIf(String::isNotBlank) ?: center.fixture.awayTeam
    val homeScore = center.homeScore()
    val awayScore = center.awayScore()
    val scored = homeScore != null && awayScore != null
    val finished = center.status() == FootballMatchStatus.FINISHED
    val nameStyle = if (television) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge
    val scoreStyle = (if (television) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall)
        .merge(TextStyle(fontFeatureSettings = "tnum"))
    val description = if (scored) "$homeName $homeScore, $awayName $awayScore" else "$homeName versus $awayName"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainer)
            .padding(horizontal = if (television) 28.dp else 12.dp, vertical = if (television) 18.dp else 14.dp)
            .semantics(mergeDescendants = true) { contentDescription = description }
            .testTag(MatchCenterTestTags.Scoreboard),
        verticalAlignment = Alignment.Top,
    ) {
        MatchSide(
            name = homeName,
            lines = details?.scorerLines(home = true).orEmpty(),
            dismissals = details?.events.orEmpty().filter { it.home && it.type.isDismissal },
            alignEnd = true,
            dimmed = finished && scored && homeScore!! < awayScore!!,
            nameStyle = nameStyle,
            modifier = Modifier.weight(1f),
        )
        Column(
            modifier = Modifier.widthIn(min = if (television) 180.dp else 104.dp).padding(horizontal = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                if (scored) "$homeScore – $awayScore" else if (center.kickoffKnown && !center.status().concluded) formatMatchTime(center.fixture.kickoffAt) else "v",
                style = scoreStyle,
                fontWeight = FontWeight.Bold,
                color = if (scored) colors.onSurface else colors.primary,
                maxLines = 1,
            )
            val halfTime = details?.halfTime
            if (halfTime != null && center.status() != FootballMatchStatus.HALF_TIME) {
                Text(
                    "Half-time ${halfTime.home}–${halfTime.away}",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        MatchSide(
            name = awayName,
            lines = details?.scorerLines(home = false).orEmpty(),
            dismissals = details?.events.orEmpty().filter { !it.home && it.type.isDismissal },
            alignEnd = false,
            dimmed = finished && scored && awayScore!! < homeScore!!,
            nameStyle = nameStyle,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MatchSide(
    name: String,
    lines: List<String>,
    dismissals: List<FootballMatchEvent>,
    alignEnd: Boolean,
    dimmed: Boolean,
    nameStyle: TextStyle,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val alignment = if (alignEnd) Alignment.End else Alignment.Start
    val textAlign = if (alignEnd) TextAlign.End else TextAlign.Start
    Column(modifier, horizontalAlignment = alignment, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            name,
            style = nameStyle,
            fontWeight = FontWeight.SemiBold,
            color = if (dimmed) colors.onSurfaceVariant else colors.onSurface,
            textAlign = textAlign,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        // Three scorers fit; a rout says how many more rather than pushing the page down.
        lines.take(3).forEach { line ->
            Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = textAlign, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (lines.size > 3) {
            Text("and ${lines.size - 3} more", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        dismissals.forEach { event ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!alignEnd) CardGlyph(event.type)
                Text("${event.player} ${event.timeLabel}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1)
                if (alignEnd) CardGlyph(event.type)
            }
        }
    }
}

@Composable
private fun MatchWatchActions(
    center: MatchCenterState,
    primaryAction: FocusRequester,
    onWatch: (FootballFixtureChannel) -> Unit,
    onFindChannels: () -> Unit,
) {
    val channels = center.channels.take(MATCH_CENTER_CHANNEL_BUTTONS)
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).focusGroup().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        channels.forEachIndexed { index, channel ->
            if (index == 0) {
                Button(
                    onClick = { onWatch(channel) },
                    modifier = Modifier
                        .focusRequester(primaryAction)
                        .televisionActionFocusOutline()
                        .testTag(MatchCenterTestTags.Watch),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Text("Watch on ${channel.prettyName()}", Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                OutlinedButton(
                    onClick = { onWatch(channel) },
                    modifier = Modifier.televisionActionFocusOutline().testTag(MatchCenterTestTags.channel(channel.localMediaId)),
                ) {
                    Text(channel.prettyName(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        val findModifier = Modifier.televisionActionFocusOutline().testTag(MatchCenterTestTags.FindChannels)
        if (channels.isEmpty()) {
            Button(onClick = onFindChannels, modifier = Modifier.focusRequester(primaryAction).then(findModifier)) {
                Icon(Icons.Rounded.Search, contentDescription = null)
                Text("Find channels", Modifier.padding(start = 8.dp))
            }
        } else {
            FilledTonalButton(onClick = onFindChannels, modifier = findModifier) {
                Icon(Icons.Rounded.Search, contentDescription = null)
                Text("More channels", Modifier.padding(start = 8.dp))
            }
        }
    }
}

private const val MATCH_CENTER_CHANNEL_BUTTONS = 4

@Composable
private fun MatchSectionTabs(
    sections: List<MatchCenterSection>,
    selected: MatchCenterSection?,
    onSelect: (MatchCenterSection) -> Unit,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    Row(
        Modifier.focusGroup().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        sections.forEach { section ->
            val isSelected = section == selected
            MatchTab(
                label = section.label,
                selected = isSelected,
                onClick = { onSelect(section) },
                // On TV the tab focus rests on is the one shown, as the app's top tabs behave.
                onFocused = { if (television) onSelect(section) },
                modifier = Modifier.testTag(MatchCenterTestTags.section(section)),
            )
        }
    }
}

@Composable
private fun MatchTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    androidx.compose.material3.Surface(
        onClick = onClick,
        selected = selected,
        shape = shape,
        color = if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
        modifier = modifier
            .heightIn(min = 40.dp)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .border(if (focused) TelevisionFocusBorderWidth else 0.dp, if (focused) tvFocusRingColor() else Color.Transparent, shape),
    ) {
        Box(Modifier.padding(horizontal = 18.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
        }
    }
}

@Composable
private fun MatchSectionHeading(label: String) {
    Text(
        label,
        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

/**
 * A row that takes TV focus so the D-pad can read down a long list; its focus is a quiet panel,
 * not the white ring, because the row does nothing when pressed.
 */
@Composable
private fun Modifier.matchRowFocus(): Modifier {
    if (!LocalAppDeviceClass.current.isTelevision) return this
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .focusable()
        .clip(RoundedCornerShape(10.dp))
        .background(if (focused) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
}

private fun LazyListScope.statsItems(details: FootballMatchDetails) {
    item(key = "stats-teams", contentType = "stats-teams") {
        StatTeamsRow(details.home, details.away)
    }
    items(details.stats, key = { "stat:${it.key}" }, contentType = { "stat" }) { stat ->
        MatchStatRow(stat)
    }
}

@Composable
private fun StatTeamsRow(home: FootballMatchTeam, away: FootballMatchTeam) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TeamKey(home.displayShort(), colors.primary, Modifier.weight(1f), alignEnd = false)
        TeamKey(away.displayShort(), colors.secondary, Modifier.weight(1f), alignEnd = true)
    }
}

private fun FootballMatchTeam.displayShort(): String = shortName.ifBlank { name }

@Composable
private fun TeamKey(name: String, color: Color, modifier: Modifier, alignEnd: Boolean) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp, if (alignEnd) Alignment.End else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!alignEnd) Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(color))
        Text(name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (alignEnd) Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(color))
    }
}

/** Both numbers, the label between them, and one bar split at the home side's share. */
@Composable
private fun MatchStatRow(stat: FootballMatchStat) {
    val colors = MaterialTheme.colorScheme
    val neutral = stat.key in NEUTRAL_STATS
    val homeLeads = !neutral && stat.home > stat.away
    val awayLeads = !neutral && stat.away > stat.home
    val numberStyle = MaterialTheme.typography.titleMedium.merge(TextStyle(fontFeatureSettings = "tnum"))
    Column(
        Modifier
            .fillMaxWidth()
            .matchRowFocus()
            .padding(horizontal = 14.dp, vertical = 7.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${stat.label}: ${stat.display(stat.home)} to ${stat.display(stat.away)}"
            }
            .testTag(MatchCenterTestTags.stat(stat.key)),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stat.display(stat.home),
                modifier = Modifier.width(76.dp),
                style = numberStyle,
                fontWeight = if (homeLeads) FontWeight.Bold else FontWeight.Medium,
                color = if (awayLeads) colors.onSurfaceVariant else colors.onSurface,
            )
            Text(
                stat.label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stat.display(stat.away),
                modifier = Modifier.width(76.dp),
                style = numberStyle,
                fontWeight = if (awayLeads) FontWeight.Bold else FontWeight.Medium,
                color = if (homeLeads) colors.onSurfaceVariant else colors.onSurface,
                textAlign = TextAlign.End,
            )
        }
        StatSplitBar(stat.homeShare(), stat.home <= 0.0 && stat.away <= 0.0)
    }
}

@Composable
private fun StatSplitBar(homeShare: Float, empty: Boolean) {
    val colors = MaterialTheme.colorScheme
    val homeColor = if (empty) colors.surfaceVariant else colors.primary
    val awayColor = if (empty) colors.surfaceVariant else colors.secondary
    Row(Modifier.fillMaxWidth().height(6.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        if (homeShare > 0f) {
            Box(Modifier.weight(homeShare).height(6.dp).clip(RoundedCornerShape(3.dp)).background(homeColor))
        }
        if (homeShare < 1f) {
            Box(Modifier.weight(1f - homeShare).height(6.dp).clip(RoundedCornerShape(3.dp)).background(awayColor))
        }
    }
}

/** Kick-off at the top, then each moment on its team's side of the clock, half-time between the halves. */
private fun LazyListScope.timelineItems(center: MatchCenterState, now: Long) {
    val details = center.details ?: return
    val status = center.status()
    item(key = "timeline-kickoff", contentType = "timeline-marker") { TimelineMarker("Kick-off") }
    var halfTimeShown = false
    val halfTime = details.halfTime
    details.events.forEachIndexed { index, event ->
        if (!halfTimeShown && event.minute > 45 && halfTime != null) {
            halfTimeShown = true
            item(key = "timeline-ht", contentType = "timeline-marker") {
                TimelineMarker("Half-time ${halfTime.home}–${halfTime.away}")
            }
        }
        item(key = "event:$index:${event.type}:${event.timeLabel}:${event.player}", contentType = "timeline-event") {
            TimelineEventRow(event)
        }
    }
    if (!halfTimeShown && halfTime != null) {
        item(key = "timeline-ht", contentType = "timeline-marker") { TimelineMarker("Half-time ${halfTime.home}–${halfTime.away}") }
    }
    val homeScore = center.homeScore()
    val awayScore = center.awayScore()
    when {
        status == FootballMatchStatus.FINISHED && homeScore != null && awayScore != null ->
            item(key = "timeline-ft", contentType = "timeline-marker") { TimelineMarker("Full-time $homeScore–$awayScore") }
        center.isLiveAt(now) && center.clock().isNotBlank() && center.clock() != "HT" ->
            item(key = "timeline-now", contentType = "timeline-marker") { TimelineMarker("Now ${center.clock()}", live = true) }
    }
}

@Composable
private fun TimelineMarker(label: String, live: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().matchRowFocus().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(colors.outlineVariant))
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (live) LiveStatusRed else colors.onSurfaceVariant,
        )
        Box(Modifier.weight(1f).height(1.dp).background(colors.outlineVariant))
    }
}

@Composable
private fun TimelineEventRow(event: FootballMatchEvent) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .matchRowFocus()
            .heightIn(min = 44.dp)
            .padding(vertical = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = event.accessibleText() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (event.home) TimelineEventContent(event, alignEnd = true)
        }
        Box(Modifier.width(76.dp), contentAlignment = Alignment.Center) {
            Text(
                event.timeLabel,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelLarge.merge(TextStyle(fontFeatureSettings = "tnum")),
                fontWeight = FontWeight.SemiBold,
                color = if (event.type.isGoal) colors.onSurface else colors.onSurfaceVariant,
            )
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (!event.home) TimelineEventContent(event, alignEnd = false)
        }
    }
}

@Composable
private fun TimelineEventContent(event: FootballMatchEvent, alignEnd: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(horizontal = 8.dp),
    ) {
        val glyph: @Composable () -> Unit = { EventGlyph(event.type) }
        if (!alignEnd) glyph()
        Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
            when (event.type) {
                FootballMatchEventType.SUBSTITUTION -> {
                    SubstitutionLine(event.player, on = true, alignEnd = alignEnd)
                    if (event.playerOff.isNotBlank()) SubstitutionLine(event.playerOff, on = false, alignEnd = alignEnd)
                }
                else -> {
                    Text(
                        event.player,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (event.type.isGoal) FontWeight.Bold else FontWeight.Medium,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    eventNote(event.type)?.let { note ->
                        Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
        if (alignEnd) glyph()
    }
}

private fun eventNote(type: FootballMatchEventType): String? = when (type) {
    FootballMatchEventType.PENALTY_GOAL -> "Penalty"
    FootballMatchEventType.OWN_GOAL -> "Own goal"
    FootballMatchEventType.SECOND_YELLOW -> "Second yellow"
    FootballMatchEventType.RED_CARD -> "Sent off"
    else -> null
}

private fun FootballMatchEvent.accessibleText(): String {
    val what = when (type) {
        FootballMatchEventType.GOAL -> "Goal, $player"
        FootballMatchEventType.PENALTY_GOAL -> "Penalty goal, $player"
        FootballMatchEventType.OWN_GOAL -> "Own goal, $player"
        FootballMatchEventType.YELLOW_CARD -> "Yellow card, $player"
        FootballMatchEventType.SECOND_YELLOW -> "Second yellow card, $player sent off"
        FootballMatchEventType.RED_CARD -> "Red card, $player"
        FootballMatchEventType.SUBSTITUTION -> "Substitution, $player on" + if (playerOff.isBlank()) "" else ", $playerOff off"
    }
    return "$timeLabel, $what"
}

@Composable
private fun SubstitutionLine(name: String, on: Boolean, alignEnd: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val arrow: @Composable () -> Unit = {
            Icon(
                if (on) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = if (on) colors.primary else colors.onSurfaceVariant,
            )
        }
        if (!alignEnd) arrow()
        Text(
            name,
            style = if (on) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodySmall,
            fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
            color = if (on) colors.onSurface else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (alignEnd) arrow()
    }
}

@Composable
private fun EventGlyph(type: FootballMatchEventType) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
        when {
            type.isGoal -> Icon(
                Icons.Rounded.SportsSoccer,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (type == FootballMatchEventType.OWN_GOAL) colors.error else colors.onSurface,
            )
            type == FootballMatchEventType.SUBSTITUTION -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(11.dp), tint = colors.primary)
                Icon(Icons.Rounded.ArrowDownward, contentDescription = null, modifier = Modifier.size(11.dp), tint = colors.onSurfaceVariant)
            }
            else -> CardGlyph(type)
        }
    }
}

/** A booking drawn as the card itself; a second yellow is the yellow behind the red. */
@Composable
private fun CardGlyph(type: FootballMatchEventType, height: Dp = 15.dp) {
    val width = height * 0.72f
    when (type) {
        FootballMatchEventType.SECOND_YELLOW -> Box(Modifier.size(width + 4.dp, height + 2.dp)) {
            Box(Modifier.size(width, height).clip(CardShape).background(YellowCardColor))
            Box(Modifier.offset(4.dp, 2.dp).size(width, height).clip(CardShape).background(LiveStatusRed))
        }
        FootballMatchEventType.RED_CARD -> Box(Modifier.size(width, height).clip(CardShape).background(LiveStatusRed))
        FootballMatchEventType.YELLOW_CARD -> Box(Modifier.size(width, height).clip(CardShape).background(YellowCardColor))
        else -> Unit
    }
}

/** Both teams side by side: formation and manager, the starting eleven, then the substitutes. */
private fun LazyListScope.lineupItems(details: FootballMatchDetails) {
    item(key = "lineup-teams", contentType = "lineup-teams") {
        LineupPairRow(
            home = { LineupTeamHeading(details.home, MaterialTheme.colorScheme.primary) },
            away = { LineupTeamHeading(details.away, MaterialTheme.colorScheme.secondary) },
            focusable = true,
        )
    }
    val starters = maxOf(details.home.starters.size, details.away.starters.size)
    items(starters, key = { "starter:$it" }, contentType = { "lineup-player" }) { index ->
        LineupPairRow(
            home = { details.home.starters.getOrNull(index)?.let { LineupPlayer(it) } },
            away = { details.away.starters.getOrNull(index)?.let { LineupPlayer(it) } },
            focusable = true,
        )
    }
    val substitutes = maxOf(details.home.substitutes.size, details.away.substitutes.size)
    if (substitutes > 0) {
        item(key = "lineup-subs-heading", contentType = "lineup-heading") {
            MatchSectionHeading("Substitutes")
        }
        items(substitutes, key = { "substitute:$it" }, contentType = { "lineup-player" }) { index ->
            LineupPairRow(
                home = { details.home.substitutes.getOrNull(index)?.let { LineupPlayer(it) } },
                away = { details.away.substitutes.getOrNull(index)?.let { LineupPlayer(it) } },
                focusable = true,
            )
        }
    }
    if (details.referee.isNotBlank()) {
        item(key = "lineup-referee", contentType = "lineup-note") {
            Text(
                "Referee: ${details.referee}",
                modifier = Modifier.padding(top = 12.dp, start = 14.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LineupPairRow(
    home: @Composable () -> Unit,
    away: @Composable () -> Unit,
    focusable: Boolean,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (focusable) Modifier.matchRowFocus() else Modifier)
            .padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { home() }
        Box(Modifier.weight(1f)) { away() }
    }
}

@Composable
private fun LineupTeamHeading(team: FootballMatchTeam, color: Color) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(color))
            Text(team.displayShort(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (team.formation.isNotBlank()) {
                Text(team.formation, style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
            }
        }
        if (team.manager.isNotBlank()) {
            Text("Manager: ${team.manager}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun LineupPlayer(player: FootballMatchPlayer) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            player.shirtNumber?.toString().orEmpty(),
            modifier = Modifier.width(26.dp),
            style = MaterialTheme.typography.labelLarge.merge(TextStyle(fontFeatureSettings = "tnum")),
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.End,
        )
        Text(
            player.name + if (player.captain) " (c)" else "",
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.bodyLarge,
            color = if (player.redCard) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        repeat(player.goals.coerceAtMost(3)) {
            Icon(Icons.Rounded.SportsSoccer, contentDescription = "Goal", modifier = Modifier.size(14.dp), tint = colors.onSurface)
        }
        when {
            player.redCard && player.yellowCards > 1 -> CardGlyph(FootballMatchEventType.SECOND_YELLOW, 13.dp)
            player.redCard -> CardGlyph(FootballMatchEventType.RED_CARD, 13.dp)
            player.yellowCards > 0 -> CardGlyph(FootballMatchEventType.YELLOW_CARD, 13.dp)
        }
        val subbed = player.subbedOn.ifBlank { player.subbedOff }
        if (subbed.isNotBlank()) {
            Icon(
                if (player.subbedOn.isNotBlank()) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                contentDescription = if (player.subbedOn.isNotBlank()) "Came on" else "Went off",
                modifier = Modifier.size(14.dp),
                tint = if (player.subbedOn.isNotBlank()) colors.primary else colors.onSurfaceVariant,
            )
            Text(subbed, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
private fun MatchCenterLoading() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
        Text("Loading match details…", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MatchCenterMessage(message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 36.dp).testTag(MatchCenterTestTags.Message),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            message,
            modifier = Modifier.widthIn(max = 520.dp),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            FilledTonalButton(
                onClick = onAction,
                modifier = Modifier.televisionActionFocusOutline().testTag(MatchCenterTestTags.Retry),
            ) { Text(actionLabel) }
        }
    }
}

@Composable
private fun MatchAttribution(details: FootballMatchDetails) {
    val source = details.source.ifBlank { return }
    val updated = details.updatedAt?.let { " · updated ${formatMatchTime(it)}" }.orEmpty()
    Text(
        "Match data from $source$updated",
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp).testTag(MatchCenterTestTags.Attribution),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}
