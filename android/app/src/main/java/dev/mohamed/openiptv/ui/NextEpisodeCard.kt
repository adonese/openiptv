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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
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
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.PlaybackSpec

/** Without credits markers, the card appears this long before the episode ends. */
internal const val NEXT_EPISODE_CARD_LEAD_MS = 20_000L

/** How long Play now waits before starting the next episode on its own. */
internal const val NEXT_EPISODE_COUNTDOWN_MS = 10_000L

/** What the card at the credits says about the next episode in the queue. */
internal data class NextEpisodeCardContent(
    val next: Episode,
    /** "S1 E3 · Title", cleaned like the player's top bar. */
    val title: String,
    /** "Series · 48 min". */
    val meta: String,
    /** The next episode starts by itself when the countdown runs out (the auto-play setting). */
    val countdown: Boolean,
)

/**
 * Where the credits begin: the first outro or credits marker in the episode's second half, or
 * [NEXT_EPISODE_CARD_LEAD_MS] before the end when the provider marks none.
 */
internal fun nextEpisodeCardStartMs(segments: List<MediaSegment>, durationMs: Long): Long? {
    if (durationMs <= 0L) return null
    val marker = segments
        .filter { segment ->
            (segment.type == MediaSegmentType.OUTRO || segment.type == MediaSegmentType.CREDITS) &&
                segment.endMs > segment.startMs && segment.startMs >= durationMs / 2 && segment.startMs < durationMs
        }
        .minOfOrNull(MediaSegment::startMs)
    return marker ?: (durationMs - NEXT_EPISODE_CARD_LEAD_MS).coerceAtLeast(durationMs / 2)
}

/**
 * The card for the next episode while the credits of this one play, or null: not an episode, no
 * next episode of the same series in the queue, before the credits, after the end, or once the
 * viewer chose to watch the credits ([dismissed]).
 */
internal fun nextEpisodeCardContent(
    spec: PlaybackSpec,
    positionMs: Long,
    durationMs: Long,
    dismissed: Boolean,
    autoPlay: Boolean,
    ended: Boolean,
): NextEpisodeCardContent? {
    if (spec.isLive || dismissed || ended || durationMs <= 0L || positionMs < 0L || positionMs >= durationMs) return null
    val current = spec.episodeQueue.getOrNull(spec.selectedEpisodeIndex)?.takeIf { it.id == spec.mediaId } ?: return null
    val nextIndex = spec.nextEpisodeQueueIndex() ?: return null
    val next = spec.episodeQueue[nextIndex]
    if (next.providerId != current.providerId || next.seriesRemoteId != current.seriesRemoteId) return null
    val start = nextEpisodeCardStartMs(spec.segments, durationMs) ?: return null
    if (positionMs < start) return null
    val series = spec.seriesTitle.takeIf(String::isNotBlank)?.let(::seriesDisplayTitle).orEmpty()
    // Skip filler leads the line, so the jump past them is never a surprise.
    val skipped = fillerSkipNote(spec.episodeQueue.subList(spec.selectedEpisodeIndex + 1, nextIndex))
    val meta = listOfNotNull(skipped, series.takeIf(String::isNotBlank), next.durationMs?.let(::episodeRuntimeLabel))
        .joinToString(" · ")
    return NextEpisodeCardContent(
        next = next,
        title = next.playerEpisodeLine(series).ifBlank { next.name },
        meta = meta,
        countdown = autoPlay,
    )
}

/** "48 min", "1h 5m"; null for an unknown or zero runtime. */
internal fun episodeRuntimeLabel(durationMs: Long): String? {
    val minutes = ((durationMs + 30_000L) / 60_000L).takeIf { it > 0L } ?: return null
    return if (minutes < 60L) "$minutes min" else formatDuration(minutes * 60_000L)
}

/** "Playing in 7s": the countdown under Play now. */
internal fun nextEpisodeCountdownLabel(seconds: Int): String = "Playing in ${seconds}s"

/** Whole seconds left on the countdown, as "Playing in 7s" shows them. */
internal fun nextEpisodeCountdownSeconds(elapsedMs: Long): Int =
    ((NEXT_EPISODE_COUNTDOWN_MS - elapsedMs.coerceAtLeast(0L) + 999L) / 1_000L).toInt().coerceAtLeast(0)

/** The share of the countdown still to run. */
internal fun nextEpisodeCountdownFraction(elapsedMs: Long): Float =
    (1f - elapsedMs.coerceAtLeast(0L).toFloat() / NEXT_EPISODE_COUNTDOWN_MS).coerceIn(0f, 1f)

internal fun nextEpisodeCountdownDone(elapsedMs: Long): Boolean = elapsedMs >= NEXT_EPISODE_COUNTDOWN_MS

/**
 * Remote keys the card takes while it holds focus: OK presses the focused button, Down moves to
 * Watch credits and Up back to Play now. Left and Right keep seeking; Back and the media keys keep
 * their player meaning.
 */
internal fun nextEpisodeCardOwnsKey(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN -> true
    else -> false
}

/** A stand-in series entry for artwork when the player has only the episode. */
internal fun PlaybackSpec.nextEpisodeArtworkSeries(next: Episode, details: MediaEntry?): MediaEntry =
    details?.takeIf { it.id == parentSeriesMediaId } ?: MediaEntry(
        id = parentSeriesMediaId ?: "${next.providerId}:series:${next.seriesRemoteId}",
        providerId = next.providerId,
        remoteId = next.seriesRemoteId,
        type = ContentType.SERIES,
        name = seriesTitle,
        logoUrl = artworkUri,
        backdropUrl = artworkUri,
    )

internal object NextEpisodeCardTestTags {
    const val Card = "player-next-episode-card"
    const val PlayNow = "player-next-episode-play-now"
    const val WatchCredits = "player-next-episode-watch-credits"
    const val Countdown = "player-next-episode-countdown"
}

/**
 * One calm card at the credits, top right, clear of subtitles (including ones burned into the
 * picture): the next episode's still and name, Play now (the default, filling up over the
 * countdown) and Watch credits, one press of Down away.
 *
 * [countdownElapsedMs] is read only while drawing, so the countdown repaints the button alone
 * each frame instead of recomposing the player around it.
 */
@Composable
internal fun BoxScope.NextEpisodeCard(
    content: NextEpisodeCardContent,
    series: MediaEntry,
    countdownElapsedMs: () -> Long,
    requestFocus: Boolean,
    onPlayNow: () -> Unit,
    onWatchCredits: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Clears the controls' top bar when it is on screen; read during layout only. */
    topInset: () -> Dp = { 28.dp },
) {
    val playFocus = remember(content.next.id) { FocusRequester() }
    val creditsFocus = remember(content.next.id) { FocusRequester() }
    val inputModeManager = LocalInputModeManager.current
    val latestElapsed by rememberUpdatedState(countdownElapsedMs)
    // Recomposes once a second, for the number only.
    val countdownSeconds by remember(content.next.id) {
        derivedStateOf { nextEpisodeCountdownSeconds(latestElapsed()) }
    }
    val entrance = remember(content.next.id) { Animatable(0f) }
    LaunchedEffect(content.next.id) {
        entrance.animateTo(1f, tween(durationMillis = 260, easing = FastOutSlowInEasing))
    }
    LaunchedEffect(content.next.id, requestFocus) {
        if (!requestFocus) return@LaunchedEffect
        inputModeManager.requestInputMode(InputMode.Keyboard)
        repeat(3) {
            withFrameNanos { }
            if (runCatching { playFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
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
            .testTag(NextEpisodeCardTestTags.Card),
        shape = RoundedCornerShape(16.dp),
        color = Color.Black.copy(alpha = .82f),
        contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = .14f)),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                EpisodeThumbnail(
                    episode = content.next,
                    series = series,
                    modifier = Modifier.width(176.dp).aspectRatio(16f / 9f),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        "NEXT EPISODE",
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
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                NextEpisodeCardButton(
                    label = "Play now",
                    icon = Icons.Rounded.PlayArrow,
                    filled = if (content.countdown) {
                        { 1f - nextEpisodeCountdownFraction(latestElapsed()) }
                    } else {
                        null
                    },
                    onClick = onPlayNow,
                    modifier = Modifier
                        .focusRequester(playFocus)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            right = FocusRequester.Cancel
                            up = FocusRequester.Cancel
                            down = creditsFocus
                        }
                        .testTag(NextEpisodeCardTestTags.PlayNow),
                )
                NextEpisodeCardButton(
                    label = "Watch credits",
                    icon = null,
                    filled = null,
                    onClick = onWatchCredits,
                    modifier = Modifier
                        .focusRequester(creditsFocus)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            right = FocusRequester.Cancel
                            up = playFocus
                            down = FocusRequester.Cancel
                        }
                        .testTag(NextEpisodeCardTestTags.WatchCredits),
                )
                if (content.countdown) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        nextEpisodeCountdownLabel(countdownSeconds),
                        modifier = Modifier.testTag(NextEpisodeCardTestTags.Countdown),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = .8f),
                    )
                }
            }
        }
    }
}

/**
 * A card button. With [filled], the share of the countdown already run fills it from the start
 * edge (the right in Arabic), the way a progress bar does; the lambda is read only in the draw phase.
 */
@Composable
private fun NextEpisodeCardButton(
    label: String,
    icon: ImageVector?,
    filled: (() -> Float)?,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val content = if (focused) Color.Black else Color.White
    // A countdown button is a lighter track that the fill turns solid; a plain one is solid when focused.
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
                contentDescription = label
                role = Role.Button
            }
            .clickable(onClickLabel = label, role = Role.Button, onClick = onClick)
            .focusable(),
    ) {
        Row(
            Modifier.heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
            Text(label, color = content, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}
