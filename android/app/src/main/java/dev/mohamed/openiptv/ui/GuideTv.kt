package dev.mohamed.openiptv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.mediaPresentation

/*
 * The TV programme guide's own pieces: the details panel, the time bar, the now line and the
 * compact cells. At 960×540 dp five channel rows show below the panel and the time bar.
 */

/** One channel row on TV; programme cells fill it. */
internal val GuideTvRowHeight = 62.dp
internal val GuideTvRowSpacing = 4.dp

/** The gap between the channel column and the programmes, shared by the rows and the time bar. */
internal val GuideTvStripGap = 8.dp
internal val GuideTvTimeBarHeight = 32.dp
internal val GuideTvPanelHeight = 92.dp

/** The space between neighbouring programme cells. */
internal val GuideTvCellGap = 4.dp

private val GuideCellShape = RoundedCornerShape(6.dp)
private val GuideControlShape = RoundedCornerShape(14.dp)

/**
 * A focusable TV guide surface. Focus inverts it to a light container with dark text and a ring,
 * unmistakable from the sofa without scaling over its neighbours or the now line.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GuideTvSurface(
    onClick: () -> Unit,
    container: Color,
    modifier: Modifier = Modifier,
    shape: Shape = GuideCellShape,
    onFocusChanged: (Boolean) -> Unit = {},
    /** Held OK, or the remote's Menu key, while focused. */
    onLongClick: (() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .onFocusChanged { state ->
                if (state.isFocused != focused) {
                    focused = state.isFocused
                    onFocusChanged(state.isFocused)
                }
            }
            .clip(shape)
            .background(if (focused) scheme.inverseSurface else container, shape)
            .then(if (focused) Modifier.border(TelevisionFocusBorderWidth, scheme.primary, shape) else Modifier)
            .then(
                if (onLongClick == null) Modifier.clickable(onClick = onClick)
                else Modifier.menuKeyOpens(onLongClick).combinedClickable(onClick = onClick, onLongClick = onLongClick),
            ),
    ) {
        CompositionLocalProvider(LocalContentColor provides if (focused) scheme.inverseOnSurface else scheme.onSurface) {
            content(focused)
        }
    }
}

/**
 * One programme on the time line. How it can be watched shows before it is focused: on air has an
 * accent tint and a band of the time already gone, a past programme the archive holds carries the
 * replay mark, one it no longer holds is dimmed, and one still to come is plain.
 */
@Composable
internal fun GuideProgrammeCell(
    title: String,
    timeText: String,
    /** The measured width of [timeText]; the time shows only when all of it fits. */
    timeWidth: Dp,
    width: Dp,
    availability: ProgrammeAvailability,
    /**
     * How much of the cell has already aired, for a programme on air. A width rather than a share:
     * a cell running past the screen is measured narrower than [width], and a share of that ended
     * the band short of the now line.
     */
    liveElapsed: Dp?,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val cells = guideCardCells(width, timeWidth)
    val container = when (availability) {
        ProgrammeAvailability.Live -> scheme.primary.copy(alpha = 0.16f).compositeOver(scheme.surfaceContainerHigh)
        ProgrammeAvailability.Missed -> scheme.surfaceContainerLow
        ProgrammeAvailability.CatchUp, ProgrammeAvailability.Upcoming -> scheme.surfaceContainerHigh
    }
    GuideTvSurface(
        onClick = onClick,
        container = container,
        modifier = modifier.width(width).fillMaxHeight(),
        onFocusChanged = { focused -> if (focused) onFocused() },
    ) { focused ->
        if (liveElapsed != null && liveElapsed > 0.dp) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .width(liveElapsed)
                    .height(3.dp)
                    .background(scheme.primary),
            )
        }
        if (!cells.title) return@GuideTvSurface
        // A programme the archive no longer holds stays readable but steps back.
        val dimmed = availability == ProgrammeAvailability.Missed && !focused
        val content = LocalContentColor.current.copy(alpha = if (dimmed) 0.45f else 1f)
        val secondary = if (focused) content.copy(alpha = 0.78f) else scheme.onSurfaceVariant.copy(alpha = if (dimmed) 0.45f else 1f)
        Column(
            Modifier.fillMaxSize().padding(horizontal = GuideCardPadding),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (availability == ProgrammeAvailability.CatchUp) {
                    // The one mark that says a past programme can be watched from its start.
                    Icon(
                        Icons.Rounded.History,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 4.dp).size(16.dp),
                        tint = if (focused) content else CatchUpStatusAmber,
                    )
                }
                Text(
                    title,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    color = content,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (cells.time) {
                Text(timeText, maxLines = 1, softWrap = false, color = secondary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** A channel in the TV rows: its number, logo and display name on one line. */
@Composable
internal fun GuideTvChannelCell(
    channel: MediaEntry,
    displayName: String,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the channel's Details: its whole schedule and catch-up by day. */
    onLongClick: (() -> Unit)? = null,
) {
    // Large text keeps a second line rather than cutting most of the name.
    val nameLines = if (LocalDensity.current.fontScale >= 1.3f) 2 else 1
    GuideTvSurface(
        onClick = onClick,
        container = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier,
        onFocusChanged = { focused -> if (focused) onFocused() },
        onLongClick = onLongClick,
    ) { focused ->
        Row(Modifier.fillMaxSize().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ChannelLogo(channel, Modifier.size(38.dp))
            Column(Modifier.padding(start = 8.dp).weight(1f)) {
                channel.channelNumber?.let { number ->
                    Text(
                        number.toString(),
                        maxLines = 1,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (focused) LocalContentColor.current.copy(alpha = 0.78f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    displayName,
                    maxLines = nameLines,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/** A quiet, unfocusable line in a TV row with nothing to show at this time. */
@Composable
internal fun GuideTvRowNote(text: String, modifier: Modifier = Modifier, loading: Boolean = false) {
    Row(
        modifier.padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        Text(
            text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The panel above the TV rows: the focused programme's title, its channel, day, time and length,
 * how it can be watched, what OK does and what it is about. A focused channel shows what is on it
 * now. It keeps its height whatever it shows, so the rows never move under the remote's focus, and
 * reads the focus itself so moving focus recomposes only this panel.
 */
@Composable
internal fun GuideTvFocusPanel(
    focus: () -> GuideFocus?,
    programsOf: (channelId: String) -> List<Program>,
    now: Long,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    /** The Live TV country the guide lists, named in the corner so the scope is never a surprise. */
    collectionLabel: String? = null,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxWidth()
            .height(GuideTvPanelHeight * fontScale)
            .clipToBounds()
            .testTag(GuideScreenTestTags.FocusDetails),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        val value = focus()
        val channelName = remember(value?.channel) { value?.channel?.mediaPresentation()?.displayTitle.orEmpty() }
        val focusedProgram = value?.program
        // A focused channel describes what is on it now.
        val program = focusedProgram ?: value?.channel?.let { entry -> programsOf(entry.id).firstOrNull { it.isNow(now) } }
        val availability = if (value != null && program != null) value.channel.programmeAvailability(program, now) else null
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = focusedProgram?.title ?: channelName,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            GuideTvRefreshStatus(loading = loading, error = error, onRetry = onRetry, collectionLabel = collectionLabel)
        }
        if (value == null) return@Column
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (program != null && availability != null) {
                GuideStatusChip(
                    availability = availability,
                    label = guideAvailabilityLabel(availability, program, now, { scheduleDayLabel(it, now) }, ::formatTime),
                )
            }
            val meta = when {
                focusedProgram != null -> listOf(
                    channelName,
                    "${scheduleDayLabel(focusedProgram.startAt, now)} ${formatTime(focusedProgram.startAt)}–${formatTime(focusedProgram.endAt)}",
                    guideDurationLabel(focusedProgram.endAt - focusedProgram.startAt),
                ).joinToString(" · ")
                program != null -> "On now: ${program.title} · ${formatTime(program.startAt)}–${formatTime(program.endAt)}"
                else -> "Nothing listed on now"
            }
            Text(
                meta,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
            val hint = if (focusedProgram == null) {
                // Holding OK opens the channel's Details, where its archive is browsed by day.
                if (value?.channel?.let { it.hasCatchup && it.catchupDays > 0 } == true) "OK: watch live · Hold OK: catch up" else "OK: watch live"
            } else {
                availability?.let(::guideOkHint)
            }
            hint?.let {
                Text(it, maxLines = 1, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
        }
        program?.description?.takeIf(String::isNotBlank)?.let { description ->
            Text(
                description,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GuideStatusChip(availability: ProgrammeAvailability, label: String) {
    // Live and catch-up use the app's own pills, so they look as they do in the player.
    when (availability) {
        ProgrammeAvailability.Live -> StatusPill(label, StatusPillKind.Live, compact = true)
        ProgrammeAvailability.CatchUp -> StatusPill(label, StatusPillKind.CatchUp, compact = true)
        ProgrammeAvailability.Missed, ProgrammeAvailability.Upcoming -> {
            val scheme = MaterialTheme.colorScheme
            val content = if (availability == ProgrammeAvailability.Missed) scheme.onSurfaceVariant else scheme.onSurface
            Text(
                label,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(scheme.surfaceContainerHighest)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                maxLines = 1,
                color = content,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/**
 * A refresh shows as a small "Updating" in the panel's corner instead of a banner pushing the rows
 * down; a failed schedule names itself there with its one Retry.
 */
@Composable
private fun GuideTvRefreshStatus(loading: Boolean, error: String?, onRetry: () -> Unit, collectionLabel: String?) {
    val scheme = MaterialTheme.colorScheme
    val message = error
    when {
        message != null -> Row(
            Modifier
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    this.error(message)
                }
                .testTag(RefreshStatusTestTags.Error),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.Error, contentDescription = null, modifier = Modifier.size(16.dp), tint = scheme.error)
            Text(
                message,
                modifier = Modifier.widthIn(max = 320.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
            GuideTvSurface(
                onClick = onRetry,
                container = scheme.surfaceContainerHighest,
                shape = GuideControlShape,
                modifier = Modifier.height(28.dp).testTag(RefreshStatusTestTags.Retry),
            ) {
                Row(
                    Modifier.fillMaxHeight().padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("Retry", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        loading -> Row(
            Modifier
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag(RefreshStatusTestTags.Loading),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text("Updating", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
        }
        collectionLabel != null -> Text(
            "$collectionLabel channels",
            maxLines = 1,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
        )
    }
}

/**
 * The bar above the TV rows, aligned with them: the visible day and the time controls over the
 * channel column, and the half hours over the programmes. Down from a control lands in the first
 * row at the anchor time ([onDown]); Up from the first row returns to the control last used
 * ([entryRequester]).
 */
@Composable
internal fun GuideTimeBar(
    originAt: Long,
    spanMs: Long,
    now: Long,
    /** Local midnight of the day the rows show. */
    shownDay: Long,
    days: () -> List<Long>,
    onEarlier: () -> Unit,
    onNow: () -> Unit,
    onLater: () -> Unit,
    onDay: (Long) -> Unit,
    onDown: () -> Boolean,
    entryRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    var lastControl by remember { mutableStateOf(GuideScreenTestTags.Now) }
    val controlModifier: (String) -> Modifier = { tag ->
        (if (tag == lastControl) Modifier.focusRequester(entryRequester) else Modifier)
            .onFocusChanged { if (it.isFocused) lastControl = tag }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> onDown()
                    // The last control ends the bar; Right never jumps into a row it happens to be near.
                    Key.DirectionRight -> tag == GuideScreenTestTags.Later
                    else -> false
                }
            }
    }
    Row(
        modifier
            .fillMaxWidth()
            .height(GuideTvTimeBarHeight * fontScale)
            .padding(horizontal = guideRowHorizontalPadding(AppDeviceClass.Television))
            .testTag(GuideScreenTestTags.Header),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.width(GuideTvChannelWidth).focusGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            GuideDayPicker(
                shownDay = shownDay,
                now = now,
                days = days,
                onDay = onDay,
                controlModifier = controlModifier(GuideScreenTestTags.DayPicker),
                modifier = Modifier.weight(1f),
            )
            GuideTimeControl(
                tag = GuideScreenTestTags.Earlier,
                onClick = onEarlier,
                spokenLabel = "Earlier",
                modifier = controlModifier(GuideScreenTestTags.Earlier).width(24.dp),
            ) { Icon(Icons.Rounded.ChevronLeft, contentDescription = null, modifier = Modifier.size(20.dp)) }
            GuideTimeControl(
                tag = GuideScreenTestTags.Now,
                onClick = onNow,
                // A fixed width: the control's content fills its width, and an unbounded Now
                // took the whole cell, leaving none for the Day picker or Later.
                modifier = controlModifier(GuideScreenTestTags.Now).width(48.dp),
            ) { Text("Now", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1) }
            GuideTimeControl(
                tag = GuideScreenTestTags.Later,
                onClick = onLater,
                spokenLabel = "Later",
                modifier = controlModifier(GuideScreenTestTags.Later).width(24.dp),
            ) { Icon(Icons.Rounded.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) }
        }
        Spacer(Modifier.width(GuideTvStripGap))
        GuideTimeRuler(originAt = originAt, spanMs = spanMs, now = now, modifier = Modifier.weight(1f).fillMaxHeight())
    }
}

@Composable
private fun GuideTimeControl(
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    spokenLabel: String? = null,
    stateLabel: String? = null,
    content: @Composable RowScope.() -> Unit,
) {
    GuideTvSurface(
        onClick = onClick,
        container = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = GuideControlShape,
        modifier = modifier
            .height(28.dp)
            .browseJourneyFocusTarget(tag)
            .semantics {
                spokenLabel?.let { contentDescription = it }
                stateLabel?.let { stateDescription = it }
            }
            .testTag(tag),
    ) {
        Row(
            Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            content = content,
        )
    }
}

/** The visible day; OK opens the days the archive and the listings reach. */
@Composable
private fun GuideDayPicker(
    shownDay: Long,
    now: Long,
    days: () -> List<Long>,
    onDay: (Long) -> Unit,
    controlModifier: Modifier,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    RouteModalActiveEffect(expanded)
    val label = scheduleDayLabel(shownDay, now)
    // Worked out only when the menu opens: it reads every listed channel's archive.
    val options = remember(expanded) { if (expanded) days() else emptyList() }
    val shownRequester = remember { FocusRequester() }
    LaunchedEffect(expanded) {
        if (!expanded || shownDay !in options) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { shownRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    Box(modifier) {
        GuideTimeControl(
            tag = GuideScreenTestTags.DayPicker,
            onClick = { expanded = true },
            spokenLabel = "Day",
            stateLabel = label,
            modifier = controlModifier.fillMaxWidth(),
        ) {
            // "Sat 21 Nov" fits beside Earlier, Now and Later over the 200 dp channel column.
            Text(
                label,
                modifier = Modifier.padding(start = 8.dp).weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, modifier = Modifier.padding(end = 2.dp).size(16.dp))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .heightIn(max = 400.dp)
                .consumeTvModalEscapingKeys(onBack = { expanded = false })
                .testTag(GuideScreenTestTags.DayMenu),
        ) {
            options.forEach { day ->
                AppMenuItem(
                    text = { Text(scheduleDayLabel(day, now)) },
                    onClick = {
                        expanded = false
                        onDay(day)
                    },
                    trailingIcon = if (day == shownDay) ({ Icon(Icons.Rounded.Check, contentDescription = null) }) else null,
                    modifier = (if (day == shownDay) Modifier.focusRequester(shownRequester) else Modifier)
                        .testTag(GuideScreenTestTags.day(day)),
                )
            }
        }
    }
}

/** The half hours across the programmes; midnight names the day it starts. */
@Composable
private fun GuideTimeRuler(originAt: Long, spanMs: Long, now: Long, modifier: Modifier = Modifier) {
    val ticks = remember(originAt, spanMs) { guideTimeTicks(originAt, spanMs) }
    val tickColor = MaterialTheme.colorScheme.outline
    Box(
        modifier
            .clipToBounds()
            .drawBehind {
                val tickHeight = 6.dp.toPx()
                ticks.forEach { tick ->
                    val x = (tick - originAt) / 60_000f * GuideGridDpPerMinute.toPx()
                    drawLine(tickColor, Offset(x, size.height - tickHeight), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                }
            }
            .testTag(GuideScreenTestTags.TimeRuler),
    ) {
        ticks.forEach { tick ->
            Text(
                if (scheduleDayStart(tick) == tick) scheduleDayLabel(tick, now) else formatTime(tick),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset(x = GuideGridDpPerMinute * ((tick - originAt) / 60_000f) + 4.dp, y = (-2).dp),
                maxLines = 1,
                softWrap = false,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The current time through every row, drawn over them and never focusable. It moves on the
 * guide's 30-second clock only. [stripStartX] is where the programmes start; [topY] is where the
 * line leaves the time bar.
 */
@Composable
internal fun GuideNowLine(originAt: Long, spanMs: Long, now: Long, stripStartX: Dp, topY: Dp, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Spacer(
        modifier.drawBehind {
            if (now < originAt || now >= originAt + spanMs) return@drawBehind
            val x = stripStartX.toPx() + (now - originAt) / 60_000f * GuideGridDpPerMinute.toPx()
            val top = topY.toPx()
            drawCircle(color, radius = 4.dp.toPx(), center = Offset(x, top))
            drawLine(color, Offset(x, top), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        },
    )
}
