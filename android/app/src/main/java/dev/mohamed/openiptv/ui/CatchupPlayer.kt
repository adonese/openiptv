package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.CatchupContext
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.archiveCovers
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.playback.CATCHUP_MINUTE_MS
import java.util.Locale
import java.util.TimeZone

/** The player's mode badge for a programme replayed from the archive. */
internal const val CATCHUP_MODE_LABEL = "CATCH-UP"

/** Catch-up's badge is amber, apart from live's red. */
internal val CatchupBadgeColor = CatchUpStatusAmber

/** "Yesterday 05:30–06:20": the day a programme aired, near today, and its guide times. */
internal fun catchupAiredLabel(
    program: Program,
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
    time: (Long) -> String = ::formatTime,
): String = "${scheduleDayLabel(program.startAt, now, zone, locale)} ${time(program.startAt)}–${time(program.endAt)}"

/** The channel as the player names it, without provider prefixes. */
internal fun CatchupContext.channelDisplayTitle(): String =
    parseProviderTitle(channelName).displayTitle.ifBlank { channelName }

/** Catch-up's top bar: the channel, then the programme and when it aired. */
internal fun CatchupContext.catchupPlayerHeading(
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
    time: (Long) -> String = ::formatTime,
): PlayerHeading = PlayerHeading(
    channelDisplayTitle(),
    listOf(program.title, catchupAiredLabel(program, now, zone, locale, time))
        .filter(String::isNotBlank)
        .joinToString(" · "),
)

/**
 * The programme after [program] in a channel's guide: the earliest to start after it, allowing the
 * minute of overlap some guides have. Null when the guide at hand ends with it.
 */
internal fun nextCatchupProgram(program: Program, schedule: List<Program>): Program? =
    schedule
        .filter { candidate ->
            candidate.startAt > program.startAt &&
                candidate.startAt >= program.endAt - CATCHUP_MINUTE_MS &&
                candidate.endAt > candidate.startAt
        }
        .minByOrNull(Program::startAt)

/** The live channel a catch-up attempt replays, from its own channel list. */
internal fun PlaybackSpec.catchupChannel(): MediaEntry? =
    catchup?.let { context -> channelList.firstOrNull { it.id == context.channelId } }

/** Every programme a loaded screen holds for a channel: a past day may be in the guide alone. */
internal fun AppUiState.knownProgramsFor(mediaId: String): List<Program> =
    (
        sequenceOf(livePlayerPrograms, library.programs, homePrograms, searchPrograms, guide.programs)
            .flatMap { programs -> programs[mediaId].orEmpty().asSequence() } +
            details.programs.takeIf { details.entry?.id == mediaId }.orEmpty().asSequence()
        )
        .distinctBy { it.startAt to it.title }
        .toList()

/** This catch-up attempt, when it is still the one [opened], told which programme follows it. */
internal fun PlaybackSpec.withCatchupNextProgram(opened: PlaybackSpec, next: Program): PlaybackSpec? {
    val context = catchup ?: return null
    if (mediaId != opened.mediaId || playbackAttempt != opened.playbackAttempt || context.nextProgram != null) return null
    return copy(catchup = context.copy(nextProgram = next))
}

/** The end card's two ways on. */
internal enum class CatchupUpNextAction {
    /** The offered programme from the archive, from its start. */
    Play,

    /** The channel live. */
    GoLive,
}

/** What the card at the end of a catch-up programme offers. */
internal data class CatchupUpNextContent(
    /** The next programme, the replayed one while it is still on air, or null (only the channel live). */
    val program: Program?,
    /** "UP NEXT", or "CAUGHT UP" when the replay reached the broadcast. */
    val label: String,
    val title: String,
    /** When it airs: "Today 06:20–07:15", "On now · 06:20–07:15". */
    val meta: String,
    val primary: CatchupUpNextAction,
    /** Play's label; null when the archive cannot play [program]. */
    val playLabel: String?,
    /** Play starts by itself when the countdown runs out. */
    val countdown: Boolean,
)

/**
 * The end card for a catch-up programme. Archived next programme: Play next, counting down, with
 * Go live beside it. On air now: Go live, with Start over beside it when the archive holds its
 * start. A replay that reached a programme still on air, or a guide with nothing after it: Go live.
 * [channel] decides archive cover; without it the programme's own archive flag does.
 */
internal fun catchupUpNextContent(
    catchup: CatchupContext,
    channel: MediaEntry?,
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
    time: (Long) -> String = ::formatTime,
): CatchupUpNextContent {
    val replayed = catchup.program
    // Started over while on air: the stream ran into the broadcast.
    if (replayed.endAt > now) {
        return CatchupUpNextContent(
            program = replayed,
            label = "CAUGHT UP",
            title = replayed.title.ifBlank { catchup.channelDisplayTitle() },
            meta = "On now · ${time(replayed.startAt)}–${time(replayed.endAt)}",
            primary = CatchupUpNextAction.GoLive,
            playLabel = null,
            countdown = false,
        )
    }
    val next = catchup.nextProgram ?: return CatchupUpNextContent(
        program = null,
        label = "UP NEXT",
        title = catchup.channelDisplayTitle(),
        meta = "Live now",
        primary = CatchupUpNextAction.GoLive,
        playLabel = null,
        countdown = false,
    )
    val range = "${time(next.startAt)}–${time(next.endAt)}"
    val day = scheduleDayLabel(next.startAt, now, zone, locale)
    val title = next.title.ifBlank { catchup.channelDisplayTitle() }
    return when (channel?.programmeAvailability(next, now) ?: next.guessedAvailability(now)) {
        ProgrammeAvailability.CatchUp -> CatchupUpNextContent(
            program = next,
            label = "UP NEXT",
            title = title,
            meta = "$day $range",
            primary = CatchupUpNextAction.Play,
            playLabel = "Play next",
            countdown = true,
        )
        ProgrammeAvailability.Live -> CatchupUpNextContent(
            program = next,
            label = "UP NEXT",
            title = title,
            meta = "On now · $range",
            primary = CatchupUpNextAction.GoLive,
            playLabel = "Start over".takeIf { channel?.archiveCovers(next, now) == true },
            countdown = false,
        )
        ProgrammeAvailability.Upcoming -> CatchupUpNextContent(
            program = next,
            label = "UP NEXT",
            title = title,
            meta = "$day $range",
            primary = CatchupUpNextAction.GoLive,
            playLabel = null,
            countdown = false,
        )
        ProgrammeAvailability.Missed -> CatchupUpNextContent(
            program = next,
            label = "UP NEXT",
            title = title,
            meta = "$day $range · not in the archive",
            primary = CatchupUpNextAction.GoLive,
            playLabel = null,
            countdown = false,
        )
    }
}

/** Without the channel at hand: air time and the catalog's archive flag alone. */
private fun Program.guessedAvailability(now: Long): ProgrammeAvailability = when {
    startAt > now -> ProgrammeAvailability.Upcoming
    isNow(now) -> ProgrammeAvailability.Live
    hasArchive == false -> ProgrammeAvailability.Missed
    else -> ProgrammeAvailability.CatchUp
}

/**
 * Remote keys the card takes while it holds focus: OK presses the focused button and the D-pad moves
 * between its buttons. Back and the media keys keep their player meaning.
 */
internal fun catchupUpNextOwnsKey(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT -> true
    else -> false
}

internal object CatchupUpNextTestTags {
    const val Card = "player-catchup-up-next-card"
    const val Play = "player-catchup-up-next-play"
    const val GoLive = "player-catchup-up-next-go-live"
    const val Stay = "player-catchup-up-next-stay"
    const val Countdown = "player-catchup-up-next-countdown"
}

/**
 * The card at the end of a catch-up programme, top right like the next-episode card: what comes
 * next on the channel and when, its primary action first (filling up over the countdown when it is
 * Play next), the other beside it, and Stay, which keeps this programme on screen.
 *
 * [countdownElapsedMs] is read only while drawing, so the countdown repaints the button alone.
 */
@Composable
internal fun BoxScope.CatchupUpNextCard(
    content: CatchupUpNextContent,
    channel: MediaEntry?,
    countdownElapsedMs: () -> Long,
    requestFocus: Boolean,
    onPlay: () -> Unit,
    onGoLive: () -> Unit,
    onStay: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Clears the controls' top bar when it is on screen; read during layout only. */
    topInset: () -> Dp = { 28.dp },
) {
    val cardKey = content.program?.id to content.primary
    val primaryFocus = remember(cardKey) { FocusRequester() }
    val secondaryFocus = remember(cardKey) { FocusRequester() }
    val stayFocus = remember(cardKey) { FocusRequester() }
    val inputModeManager = LocalInputModeManager.current
    // The buttons run from the start edge, so Left and Right swap in right-to-left layouts.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latestElapsed by rememberUpdatedState(countdownElapsedMs)
    val countdownSeconds by remember(cardKey) {
        derivedStateOf { nextEpisodeCountdownSeconds(latestElapsed()) }
    }
    val entrance = remember(cardKey) { Animatable(0f) }
    LaunchedEffect(cardKey) {
        entrance.animateTo(1f, tween(durationMillis = 260, easing = FastOutSlowInEasing))
    }
    LaunchedEffect(cardKey, requestFocus) {
        if (!requestFocus) return@LaunchedEffect
        inputModeManager.requestInputMode(InputMode.Keyboard)
        repeat(3) {
            withFrameNanos { }
            if (runCatching { primaryFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    val playButton = content.playLabel?.let { label ->
        val icon = if (content.primary == CatchupUpNextAction.Play) Icons.Rounded.PlayArrow else Icons.Rounded.Replay
        CatchupUpNextButtonSpec(label, icon, onPlay, CatchupUpNextTestTags.Play)
    }
    val liveButton = CatchupUpNextButtonSpec("Go live", Icons.Rounded.LiveTv, onGoLive, CatchupUpNextTestTags.GoLive)
    val primary = if (content.primary == CatchupUpNextAction.Play && playButton != null) playButton else liveButton
    val secondary = when {
        primary === liveButton -> playButton
        else -> liveButton
    }
    Surface(
        modifier = modifier
            .align(Alignment.TopEnd)
            .padding(end = 48.dp)
            .offset { IntOffset(0, topInset().roundToPx()) }
            .width(460.dp)
            .graphicsLayer {
                val shown = entrance.value
                alpha = shown
                translationY = -(1f - shown) * 24.dp.toPx()
            }
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .focusGroup()
            .testTag(CatchupUpNextTestTags.Card),
        shape = RoundedCornerShape(16.dp),
        color = Color.Black.copy(alpha = .82f),
        contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = .14f)),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                if (channel != null) {
                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = .08f)),
                    ) {
                        ChannelLogo(channel, Modifier.size(64.dp).padding(7.dp))
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        content.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = .8f),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        content.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (content.meta.isNotBlank()) {
                        Text(
                            content.meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = .8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // Three buttons fill the row, so the countdown reads here.
                    if (content.countdown && primary === playButton) {
                        Text(
                            nextEpisodeCountdownLabel(countdownSeconds),
                            modifier = Modifier.testTag(CatchupUpNextTestTags.Countdown),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = .8f),
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                val afterPrimary = if (secondary != null) secondaryFocus else stayFocus
                CatchupUpNextButton(
                    spec = primary,
                    filled = if (content.countdown && primary === playButton) {
                        { 1f - nextEpisodeCountdownFraction(latestElapsed()) }
                    } else {
                        null
                    },
                    modifier = Modifier
                        .focusRequester(primaryFocus)
                        .focusProperties {
                            left = if (rtl) afterPrimary else FocusRequester.Cancel
                            right = if (rtl) FocusRequester.Cancel else afterPrimary
                            up = FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        },
                )
                if (secondary != null) {
                    CatchupUpNextButton(
                        spec = secondary,
                        filled = null,
                        modifier = Modifier
                            .focusRequester(secondaryFocus)
                            .focusProperties {
                                left = if (rtl) stayFocus else primaryFocus
                                right = if (rtl) primaryFocus else stayFocus
                                up = FocusRequester.Cancel
                                down = FocusRequester.Cancel
                            },
                    )
                }
                CatchupUpNextButton(
                    spec = CatchupUpNextButtonSpec("Stay", null, onStay, CatchupUpNextTestTags.Stay),
                    filled = null,
                    modifier = Modifier
                        .focusRequester(stayFocus)
                        .focusProperties {
                            val beforeStay = if (secondary != null) secondaryFocus else primaryFocus
                            left = if (rtl) FocusRequester.Cancel else beforeStay
                            right = if (rtl) beforeStay else FocusRequester.Cancel
                            up = FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        },
                )
            }
        }
    }
}

private class CatchupUpNextButtonSpec(
    val label: String,
    val icon: ImageVector?,
    val onClick: () -> Unit,
    val testTag: String,
)

/** The next-episode card's button: with [filled], the countdown already run fills it from the start edge. */
@Composable
private fun CatchupUpNextButton(
    spec: CatchupUpNextButtonSpec,
    filled: (() -> Float)?,
    modifier: Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val content = if (focused) Color.Black else Color.White
    val track = when {
        !focused -> Color.White.copy(alpha = .12f)
        filled != null -> Color.White.copy(alpha = .62f)
        else -> Color.White
    }
    val fill = if (focused) Color.White else Color.White.copy(alpha = .26f)
    Box(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(track, shape)
            .then(
                if (filled != null) {
                    Modifier.drawBehind {
                        val share = filled().coerceIn(0f, 1f)
                        if (share > 0f) {
                            val width = size.width * share
                            val start = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
                            drawRect(fill, topLeft = Offset(start, 0f), size = Size(width, size.height))
                        }
                    }
                } else {
                    Modifier
                },
            )
            .semantics {
                contentDescription = spec.label
                role = Role.Button
            }
            .clickable(onClickLabel = spec.label, role = Role.Button, onClick = spec.onClick)
            .focusable()
            .testTag(spec.testTag),
    ) {
        Row(
            Modifier.heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (spec.icon != null) Icon(spec.icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
            Text(spec.label, color = content, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}
