package dev.mohamed.openiptv.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.mohamed.openiptv.data.PreviewMode
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FootballFixtureChannel
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.SportsEvent
import kotlinx.coroutines.delay
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** The catalog's live and upcoming sports broadcasts for the selected provider. */
data class SportsEventsState(
    val items: List<SportsEvent> = emptyList(),
    val loadedProviderId: Long? = null,
    val loadedAt: Long = 0L,
)

enum class SportsAlertKind {
    /** The viewer asked to be told. */
    REMINDER,

    /** A major event is starting while the viewer browses. */
    MAJOR,
}

data class SportsAlert(val event: SportsEvent, val kind: SportsAlertKind, val shownAt: Long)

internal object SportsEventsTestTags {
    const val Shelf = "sports-events-shelf"
    const val Alert = "sports-event-alert"
    const val Actions = "sports-event-actions"
    const val MatchDetails = "sports-event-match-details"
    fun card(id: String) = "sports-event-${id.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)}"
}

internal const val SPORTS_ALERT_VISIBLE_MS = 20_000L
/** OK pressed just as the prompt appears was meant for the screen underneath. */
internal const val SPORTS_ALERT_KEY_GUARD_MS = 800L
/** A broadcast this close to its start already shows the build-up: open it rather than remind. */
internal const val SPORTS_EVENT_WATCH_LEAD_MS = 15 * 60_000L
private const val SPORTS_REMINDER_LEAD_MS = 2 * 60_000L
private const val SPORTS_REMINDER_LATE_MS = 10 * 60_000L
private const val SPORTS_MAJOR_LEAD_MS = 5 * 60_000L
private const val SPORTS_MAJOR_LATE_MS = 3 * 60_000L
private const val SPORTS_SHELF_HORIZON_MS = 12 * 3_600_000L
private const val SPORTS_SHELF_LIMIT = 16
private const val SPORTS_SHELF_MINIMUM_LIVE_IMPORTANCE = 60
/** Unrequested prompts: only the biggest events, and not more than one per half hour. */
private const val SPORTS_ALERT_MAJOR_IMPORTANCE = 90
internal const val SPORTS_ALERT_MAJOR_SPACING_MS = 30 * 60_000L
private const val SPORTS_ALERT_TICK_MS = 5_000L

internal fun SportsEvent.watchableAt(now: Long): Boolean =
    isLiveAt(now) || (startAt - now) in 0..SPORTS_EVENT_WATCH_LEAD_MS

private val SportsEvent.hasTeams: Boolean get() = homeTeam.isNotBlank() && awayTeam.isNotBlank()

/** Routes where a prompt about an event the viewer did not ask for may appear. */
private fun AppRoute.allowsUnrequestedSportsAlert(): Boolean = when (this) {
    AppRoute.Home, AppRoute.Sports, AppRoute.Guide, AppRoute.Favorites, AppRoute.Search, is AppRoute.Library -> true
    else -> false
}

/**
 * The one prompt to show now, if any: a reminded event from just before its start (anywhere,
 * playback included), otherwise a major event starting while the viewer browses. Each event is
 * announced once; one already playing is never announced.
 */
internal fun nextSportsAlert(
    events: List<SportsEvent>,
    reminders: Set<String>,
    alreadyShown: Set<String>,
    route: AppRoute,
    playingMediaId: String?,
    now: Long,
    lastMajorAlertAt: Long = 0L,
    majorAlertsEnabled: Boolean = true,
): SportsAlert? {
    val candidates = events.filter { event ->
        event.id !in alreadyShown && !event.hasEndedAt(now) && event.channels.isNotEmpty() &&
            event.channels.none { it.localMediaId == playingMediaId }
    }
    candidates
        .filter { it.id in reminders && now >= it.startAt - SPORTS_REMINDER_LEAD_MS && now <= it.startAt + SPORTS_REMINDER_LATE_MS }
        .minByOrNull(SportsEvent::startAt)
        ?.let { return SportsAlert(it, SportsAlertKind.REMINDER, now) }
    if (!majorAlertsEnabled || !route.allowsUnrequestedSportsAlert() ||
        now - lastMajorAlertAt < SPORTS_ALERT_MAJOR_SPACING_MS
    ) return null
    return candidates
        .filter {
            it.importance >= SPORTS_ALERT_MAJOR_IMPORTANCE &&
                now >= it.startAt - SPORTS_MAJOR_LEAD_MS && now <= it.startAt + SPORTS_MAJOR_LATE_MS
        }
        .maxWithOrNull(compareBy<SportsEvent> { it.importance }.thenByDescending { it.startAt })
        ?.let { SportsAlert(it, SportsAlertKind.MAJOR, now) }
}

/** What the shelf shows: what is on now, then major (or reminded) events of the next hours. */
internal fun List<SportsEvent>.shelfEvents(now: Long, reminders: Set<String>): List<SportsEvent> {
    val live = filter { event ->
        event.isLiveAt(now) && !event.hasEndedAt(now) &&
            (event.importance >= SPORTS_SHELF_MINIMUM_LIVE_IMPORTANCE || event.id in reminders)
    }.sortedWith(compareByDescending<SportsEvent> { it.importance }.thenBy { it.startAt })
    val upcoming = filter { event ->
        !event.isLiveAt(now) && event.startAt > now && event.startAt - now <= SPORTS_SHELF_HORIZON_MS &&
            (event.major || event.id in reminders)
    }.sortedBy(SportsEvent::startAt)
    return (live + upcoming).distinctBy(SportsEvent::id).take(SPORTS_SHELF_LIMIT)
}

internal data class SportsEventBrowseProjection(
    val shelf: TvBrowseShelf?,
    val eventByItemKey: Map<String, SportsEvent>,
)

internal fun sportsEventBrowseProjection(
    routeKey: String,
    events: List<SportsEvent>,
    reminders: Set<String>,
    now: Long = System.currentTimeMillis(),
): SportsEventBrowseProjection {
    val sourceShelfKey = "sports-events"
    val eventByItemKey = LinkedHashMap<String, SportsEvent>()
    val shown = events.shelfEvents(now, reminders)
    val items = shown.map { event ->
        val key = tvBrowseItemKey(routeKey, sourceShelfKey, event.id)
        eventByItemKey[key] = event
        val live = event.isLiveAt(now)
        TvBrowseItem(
            key = key,
            entry = event.previewEntry(now),
            displayTitle = event.title,
            metadata = listOfNotNull(event.scheduleLabel(now), event.channels.firstOrNull()?.prettyName())
                .joinToString(" · "),
            // A scoreboard draws its own LIVE pill.
            artworkBadgeLabel = if (live && !event.hasTeams) "LIVE" else null,
            // A scoreboard already names the competition.
            supportingText = when {
                event.id in reminders && !live -> "Reminder set"
                event.hasTeams -> null
                else -> event.competitionLabel()
            },
            testTag = SportsEventsTestTags.card(event.id),
        )
    }
    val anyLive = shown.any { it.isLiveAt(now) }
    return SportsEventBrowseProjection(
        shelf = items.takeIf(List<TvBrowseItem>::isNotEmpty)?.let {
            TvBrowseShelf(
                key = tvBrowseShelfKey(routeKey, sourceShelfKey),
                title = if (anyLive) "Live sports" else "Coming up in sports",
                items = it,
                actionLabel = "View all",
                testTag = SportsEventsTestTags.Shelf,
                compact = true,
            )
        },
        eventByItemKey = eventByItemKey,
    )
}

/**
 * The card's media is the event's best channel, so focusing it previews that channel from this
 * device. A match draws a scoreboard; other sports show the channel's logo.
 */
internal fun SportsEvent.previewEntry(now: Long): MediaEntry {
    val channel = channels.first()
    return MediaEntry(
        id = channel.localMediaId,
        providerId = providerId,
        remoteId = channel.remoteId,
        type = ContentType.LIVE,
        name = title,
        logoUrl = if (hasTeams) "" else channel.logoUrl,
        genre = competition,
        // The hero already names the competition beside the channel; a subtitle that only repeats
        // it would add a second "Champions League" line.
        plot = subtitle.takeUnless { it.equals(competitionLabel(), ignoreCase = true) }.orEmpty(),
        addedAt = startAt,
        metadata = if (!hasTeams) emptyMap() else buildMap {
            put(FIXTURE_ARTWORK_HOME, homeTeam)
            put(FIXTURE_ARTWORK_AWAY, awayTeam)
            put(FIXTURE_ARTWORK_COMPETITION, competitionLabel())
            if (homeScore != null && awayScore != null) put(FIXTURE_ARTWORK_SCORE, "$homeScore – $awayScore")
            put(FIXTURE_ARTWORK_STATE, if (isLiveAt(now)) matchClock.ifBlank { "LIVE" } else clockLabel(startAt))
            if (isLiveAt(now)) put(FIXTURE_ARTWORK_LIVE, "true")
        },
    )
}

internal fun SportsEvent.competitionLabel(): String = competition.ifBlank { subtitle }.ifBlank { sportLabel() }

private fun SportsEvent.sportLabel(): String = when (sport) {
    "football" -> "Football"
    "motorsport" -> "Motorsport"
    "basketball" -> "Basketball"
    "tennis" -> "Tennis"
    "combat" -> "Fight night"
    "cricket" -> "Cricket"
    "rugby" -> "Rugby"
    "golf" -> "Golf"
    "american-football" -> "NFL"
    else -> "Sports"
}

/** "Live now", "In 12 min" or "Today 20:30". */
internal fun SportsEvent.scheduleLabel(now: Long): String {
    if (isLiveAt(now)) return "Live now"
    val minutes = ((startAt - now) / 60_000L).coerceAtLeast(0L)
    return when {
        minutes < 1 -> "Starting now"
        minutes < 60 -> "In $minutes min"
        else -> "${dayLabel(startAt, now)} ${clockLabel(startAt)}"
    }
}

private fun clockLabel(epochMillis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMillis))

private fun dayLabel(epochMillis: Long, now: Long): String {
    val day = Calendar.getInstance().apply { timeInMillis = epochMillis }
    val today = Calendar.getInstance().apply { timeInMillis = now }
    val sameYear = day.get(Calendar.YEAR) == today.get(Calendar.YEAR)
    val dayDelta = day.get(Calendar.DAY_OF_YEAR) - today.get(Calendar.DAY_OF_YEAR)
    return when {
        sameYear && dayDelta == 0 -> "Today"
        sameYear && dayDelta == 1 -> "Tomorrow"
        else -> SimpleDateFormat("EEE", Locale.getDefault()).format(Date(epochMillis))
    }
}

private val channelPrefix = Regex("""^\s*[\p{L}\p{N}◉]{1,5}\s*:\s*""")
private val channelNoise = Regex(
    """(?i)(?<![\p{L}\p{N}])(?:hd|fhd|uhd|sd|lq|raw|hevc|h265|3840p|2160p|1080p|vip|50fps|60fps|fps|\(event( only)?\)|\(live[- ]event( only)?\))(?![\p{L}\p{N}])""",
)

/** "NM: beIN SP⚽RTS 1 ᴴᴰ" reads "beIN SPORTS 1". */
internal fun FootballFixtureChannel.prettyName(): String = prettySportsChannelName(name).ifBlank { displayName }

internal fun prettySportsChannelName(raw: String): String {
    var name = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        .replace("SP⚽RTS", "SPORTS").replace("Sp⚽rts", "Sports").replace("⚽", "")
    name = channelPrefix.replace(name, "").replace("◉", " ")
    name = channelNoise.replace(name, " ")
    return name.replace(Regex("""\s+"""), " ").trim()
}

/**
 * Back dismisses a visible prompt. A reminder the viewer asked for is accepted with OK; a big-match
 * prompt they did not ask for leaves OK to the screen underneath (OK on a film must not tune a
 * match) and is accepted with the remote's Play key instead. Returns whether the key was consumed.
 */
private var sportsAlertKeyDownFor: String? = null

internal fun SportsAlert.acceptsKey(key: Key): Boolean = when (kind) {
    // A reminder can appear over playback, where Play/Pause must keep pausing the film.
    SportsAlertKind.REMINDER -> key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter
    SportsAlertKind.MAJOR -> key == Key.MediaPlay || key == Key.MediaPlayPause
}

internal fun handleSportsAlertKey(
    event: KeyEvent,
    alert: SportsAlert?,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
    now: Long = System.currentTimeMillis(),
): Boolean {
    if (alert == null) {
        sportsAlertKeyDownFor = null
        return false
    }
    val accept = alert.acceptsKey(event.key)
    val dismiss = event.key == Key.Back || event.key == Key.Escape
    if (!accept && !dismiss) return false
    val token = alert.event.id + (if (accept) ":ok" else ":back")
    when (event.type) {
        KeyEventType.KeyDown -> {
            if (now - alert.shownAt < SPORTS_ALERT_KEY_GUARD_MS) return false
            sportsAlertKeyDownFor = token
            return true
        }
        KeyEventType.KeyUp -> {
            if (sportsAlertKeyDownFor != token) return false
            sportsAlertKeyDownFor = null
            if (accept) onAccept() else onDismiss()
            return true
        }
        else -> return false
    }
}

/** Keeps the prompt current and draws it above every screen without taking focus. */
@Composable
internal fun SportsAlertHost(alert: SportsAlert?, viewModel: AppViewModel, television: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // A menu or dialog the viewer opened comes first; prompts wait until it closes.
    val modalActive by rememberUpdatedState(LocalRouteModalState.current?.isActive == true)
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                if (!modalActive) viewModel.evaluateSportsAlerts()
                delay(SPORTS_ALERT_TICK_MS)
            }
        }
    }
    // The root key handler reads the prompt from state: a hidden prompt must not keep OK/Back.
    LaunchedEffect(alert != null && modalActive) {
        if (alert != null && modalActive) viewModel.dismissSportsAlert()
    }
    if (alert == null || modalActive) return
    val margin = with(LocalDensity.current) { (if (television) 40.dp else 16.dp).roundToPx() }
    val gutter = with(LocalDensity.current) { TvScreenGutter.roundToPx() }
    Popup(
        alignment = if (television) Alignment.TopEnd else Alignment.TopCenter,
        offset = IntOffset(if (television) -gutter else 0, margin),
        properties = PopupProperties(focusable = false),
    ) {
        SportsAlertBanner(
            alert = alert,
            television = television,
            onWatch = viewModel::acceptSportsAlert,
            onDismiss = viewModel::dismissSportsAlert,
        )
    }
}

@Composable
internal fun SportsAlertBanner(
    alert: SportsAlert,
    television: Boolean,
    onWatch: () -> Unit,
    onDismiss: () -> Unit,
    now: Long = System.currentTimeMillis(),
) {
    val event = alert.event
    val channel = event.channels.firstOrNull()
    val colors = MaterialTheme.colorScheme
    val live = event.isLiveAt(now)
    Surface(
        modifier = Modifier
            .widthIn(min = 360.dp, max = 560.dp)
            .testTag(SportsEventsTestTags.Alert),
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainerHigh,
        tonalElevation = 6.dp,
        shadowElevation = 12.dp,
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (!channel?.logoUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = channel?.logoUrl,
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text(
                        if (live) "LIVE" else "SOON",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = if (live) LiveStatusRed else colors.primary,
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    when {
                        live -> "LIVE NOW"
                        else -> event.scheduleLabel(now).uppercase(Locale.getDefault())
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (live) LiveStatusRed else colors.primary,
                )
                Text(
                    event.title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(channel?.prettyName(), event.competitionLabel().takeIf(String::isNotBlank))
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (television) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 6.dp),
                    ) {
                        KeyHint(if (alert.kind == SportsAlertKind.REMINDER) "OK" else "▶", "Watch", primary = true)
                        KeyHint("Back", "Dismiss", primary = false)
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                        FilledTonalButton(onClick = onWatch) { Text("Watch") }
                        TextButton(onClick = onDismiss) { Text("Dismiss") }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyHint(key: String, label: String, primary: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (primary) colors.primary else Color.Transparent)
                .border(1.dp, if (primary) colors.primary else colors.outline, RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Text(
                key,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = if (primary) colors.onPrimary else colors.onSurfaceVariant,
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (primary) colors.onSurface else colors.onSurfaceVariant,
        )
    }
}

/** More on a sports card: another channel, or the reminder. */
@Composable
internal fun SportsEventActionsDialog(
    event: SportsEvent,
    reminded: Boolean,
    onWatch: (FootballFixtureChannel) -> Unit,
    onToggleReminder: () -> Unit,
    onDismiss: () -> Unit,
    now: Long = System.currentTimeMillis(),
    /** Opens the match centre; offered only for a match the catalog links to a fixture. */
    onMatchDetails: (() -> Unit)? = null,
) {
    RouteModalActiveEffect()
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(SportsEventsTestTags.Actions),
        title = { Text(event.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            // A match can list many channels: the list scrolls so the last ones stay reachable.
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
            ) {
                Text(
                    listOf(event.scheduleLabel(now), event.competitionLabel()).filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (onMatchDetails != null && event.fixtureId.isNotBlank() && event.hasTeams) {
                    OutlinedButton(
                        onClick = { onDismiss(); onMatchDetails() },
                        modifier = Modifier.televisionActionFocusOutline().testTag(SportsEventsTestTags.MatchDetails),
                    ) { Text("Match details: stats and line-ups", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                event.channels.forEachIndexed { index, channel ->
                    val label = "Watch on ${channel.prettyName()}"
                    if (index == 0) {
                        FilledTonalButton(
                            onClick = { onDismiss(); onWatch(channel) },
                            modifier = Modifier.televisionActionFocusOutline(),
                        ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    } else {
                        OutlinedButton(
                            onClick = { onDismiss(); onWatch(channel) },
                            modifier = Modifier.televisionActionFocusOutline(),
                        ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        },
        confirmButton = {
            if (!event.isLiveAt(now)) {
                TextButton(
                    onClick = { onDismiss(); onToggleReminder() },
                    modifier = Modifier.televisionActionFocusOutline(),
                ) {
                    Text(if (reminded) "Remove reminder" else "Remind me")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.televisionActionFocusOutline()) { Text("Close") }
        },
    )
}

/** The Sports tab: what is on (and next) across sports first, then the football fixture list. */
@Composable
internal fun SportsRoute(state: AppUiState, viewModel: AppViewModel) {
    val now = rememberFootballFixtureNow(active = state.sportsEvents.items.isNotEmpty())
    val events = remember(state.sportsEvents.items, state.sportsReminders, now) {
        state.sportsEvents.items.shelfEvents(now, state.sportsReminders)
    }
    var menuEvent by remember { mutableStateOf<SportsEvent?>(null) }
    FootballFixturesScreen(
        state = state.footballFixtures,
        onPreviousWindow = viewModel::showPreviousFootballFixtures,
        onNextWindow = viewModel::showNextFootballFixtures,
        onRetry = viewModel::retryFootballFixtures,
        onFixtureClick = viewModel::openMatchCenter,
        leadingContent = if (events.isEmpty()) null else ({
            SportsEventsStrip(
                events = events,
                now = now,
                reminders = state.sportsReminders,
                previewMode = state.settings.previewMode,
                viewModel = viewModel,
                onMore = { menuEvent = it },
            )
        }),
        filtersTakeContentFocus = events.isEmpty(),
    )
    menuEvent?.let { event ->
        SportsEventActionsDialog(
            event = event,
            reminded = event.id in state.sportsReminders,
            onWatch = viewModel::watchSportsEventChannel,
            onToggleReminder = { viewModel.toggleSportsReminder(event) },
            onDismiss = { menuEvent = null },
            onMatchDetails = { viewModel.openSportsEventMatch(event) },
        )
    }
}

@Composable
private fun SportsEventsStrip(
    events: List<SportsEvent>,
    now: Long,
    reminders: Set<String>,
    previewMode: PreviewMode,
    viewModel: AppViewModel,
    onMore: (SportsEvent) -> Unit,
) {
    val coordinator = rememberDiscoveryPreviewCoordinator(
        mode = previewMode,
        resolvePlayback = viewModel::resolveDiscoveryPreviewPlayback,
        onQualityObserved = viewModel::recordPreviewVideoQuality,
    )
    var focusedId by remember { mutableStateOf<String?>(null) }
    DisposableEffect(coordinator) { onDispose { coordinator.focus(null) } }
    val rowState = rememberLazyListState()
    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(bottom = 8.dp).testTag(SportsEventsTestTags.Shelf),
    ) {
        Text(
            if (events.any { it.isLiveAt(now) }) "Live sports" else "Coming up in sports",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            state = rowState,
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp),
        ) {
            itemsIndexed(events, key = { _, event -> event.id }) { index, event ->
                SportsEventCard(
                    event = event,
                    now = now,
                    reminded = event.id in reminders,
                    focused = focusedId == event.id,
                    coordinator = coordinator,
                    modifier = if (index == 0) Modifier.contentFocusTarget() else Modifier,
                    onFocusChange = { focused ->
                        if (focused) {
                            focusedId = event.id
                            coordinator.focus(event.previewEntry(now))
                        } else if (focusedId == event.id) {
                            focusedId = null
                            coordinator.focus(null)
                        }
                    },
                    onClick = { viewModel.openSportsEvent(event) },
                    onLongClick = { onMore(event) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SportsEventCard(
    event: SportsEvent,
    now: Long,
    reminded: Boolean,
    focused: Boolean,
    coordinator: DiscoveryPreviewCoordinator,
    onFocusChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val live = event.isLiveAt(now)
    val channel = event.channels.first()
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .width(304.dp)
            .onFocusChanged { onFocusChange(it.isFocused) }
            .menuKeyOpens(onLongClick)
            // The artwork's outline shows focus; the default highlight would grey the text block.
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .testTag(SportsEventsTestTags.card(event.id)),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(
                    Brush.linearGradient(listOf(colors.surfaceVariant, colors.primary.copy(alpha = .22f), colors.background)),
                )
                .border(if (focused) TelevisionFocusBorderWidth else 0.dp, if (focused) tvFocusRingColor() else Color.Transparent, shape),
        ) {
            if (event.hasTeams) {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(event.homeTeam, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (event.homeScore != null && event.awayScore != null) "${event.homeScore} – ${event.awayScore}" else if (live) "vs" else clockLabel(event.startAt),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.primary,
                    )
                    Text(event.awayTeam, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else if (channel.logoUrl.isNotBlank()) {
                AsyncImage(
                    model = channel.logoUrl,
                    contentDescription = null,
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth(.5f).aspectRatio(1.6f),
                    contentScale = ContentScale.Fit,
                )
            }
            // The preview draws over the card once its first frame arrives; artwork stays until then.
            if (focused) DiscoveryPreviewSurface(coordinator, Modifier.matchParentSize().clip(shape))
            if (live) {
                LiveBadge(modifier = Modifier.align(Alignment.TopStart).padding(10.dp), detail = event.matchClock)
            }
        }
        Text(
            event.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = if (focused) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            listOfNotNull(
                if (reminded && !live) "Reminder set" else event.scheduleLabel(now),
                channel.prettyName(),
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
