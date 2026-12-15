package dev.mohamed.openiptv.ui

import android.view.KeyEvent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.subtitle.normalizeSubtitleDelayMs
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

/** One press of Left or Right moves the subtitles by this much. */
internal const val SUBTITLE_SYNC_FINE_STEP_MS = 100L

/** A long hold switches to this step so a cut that is half a minute off takes seconds, not minutes. */
internal const val SUBTITLE_SYNC_FAST_STEP_MS = 500L
internal const val SUBTITLE_SYNC_FAST_AFTER_HOLD_MS = 1_500L

/** A held key steps at most this often, whatever rate the remote repeats at. */
internal const val SUBTITLE_SYNC_HOLD_INTERVAL_MS = 100L

/** Down rewinds this far so the viewer can hear the line again with the new timing. */
internal const val SUBTITLE_SYNC_REPLAY_MS = 5_000L

/** The live offset is written to storage and the account once the remote rests this long. */
internal const val SUBTITLE_SYNC_SAVE_IDLE_MS = 700L

/** The strip fades back once the remote rests, so it doesn't sit bright over the picture. */
internal const val SUBTITLE_SYNC_FADE_IDLE_MS = 4_000L

internal enum class SubtitleSyncKeyAction { Earlier, Later, Replay, Reset, Done, TogglePlayback, Play, Pause, SeekBack, SeekForward, Consume }

/**
 * While the strip is open the remote adjusts timing: Left/Right move the subtitles, Down replays,
 * Up resets, OK or Back finishes. Media keys keep their playback meaning. Null leaves the key to
 * the system (volume, for example).
 */
internal fun subtitleSyncKeyAction(keyCode: Int): SubtitleSyncKeyAction? = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_LEFT -> SubtitleSyncKeyAction.Earlier
    KeyEvent.KEYCODE_DPAD_RIGHT -> SubtitleSyncKeyAction.Later
    KeyEvent.KEYCODE_DPAD_DOWN -> SubtitleSyncKeyAction.Replay
    KeyEvent.KEYCODE_DPAD_UP -> SubtitleSyncKeyAction.Reset
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> SubtitleSyncKeyAction.Done
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> SubtitleSyncKeyAction.TogglePlayback
    KeyEvent.KEYCODE_MEDIA_PLAY -> SubtitleSyncKeyAction.Play
    KeyEvent.KEYCODE_MEDIA_PAUSE -> SubtitleSyncKeyAction.Pause
    KeyEvent.KEYCODE_MEDIA_REWIND -> SubtitleSyncKeyAction.SeekBack
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> SubtitleSyncKeyAction.SeekForward
    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN,
    KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT,
    -> SubtitleSyncKeyAction.Consume
    else -> null
}

/**
 * Turns Left/Right presses and holds into offsets. A press moves [SUBTITLE_SYNC_FINE_STEP_MS]; a
 * hold repeats at a steady rate and speeds up after [SUBTITLE_SYNC_FAST_AFTER_HOLD_MS]. Passing
 * zero always lands on zero, and a hold stops there until the key is released, so the original
 * timing is easy to find again.
 */
internal class SubtitleSyncNudger {
    private var heldDirection = 0
    private var holdStartedAtMs = 0L
    private var lastStepAtMs = 0L
    private var stoppedAtZero = false

    /** [direction] is -1 for earlier and 1 for later. Returns the new offset, or null to wait. */
    fun nudge(currentMs: Long, direction: Int, repeatCount: Int, eventTimeMs: Long): Long? {
        val held = repeatCount > 0 && direction == heldDirection
        if (!held) {
            heldDirection = direction
            holdStartedAtMs = eventTimeMs
            stoppedAtZero = false
        } else if (stoppedAtZero || eventTimeMs - lastStepAtMs < SUBTITLE_SYNC_HOLD_INTERVAL_MS) {
            return null
        }
        lastStepAtMs = eventTimeMs
        val step = if (held && eventTimeMs - holdStartedAtMs >= SUBTITLE_SYNC_FAST_AFTER_HOLD_MS) {
            SUBTITLE_SYNC_FAST_STEP_MS
        } else {
            SUBTITLE_SYNC_FINE_STEP_MS
        }
        val next = normalizeSubtitleDelayMs(currentMs + direction * step)
        val reachesZero = currentMs != 0L && (next == 0L || (currentMs > 0L) != (next > 0L))
        if (reachesZero) {
            if (held) stoppedAtZero = true
            return 0L
        }
        return next
    }
}

/** Which side of the strip lights up after a nudge; [serial] restarts the flash on every press. */
internal data class SubtitleSyncPulse(val direction: Int, val serial: Long)

/** "+0.4 s", "−1.25 s" or "0.0 s": one decimal unless the offset needs two. */
internal fun formatSubtitleSyncOffset(delayMs: Long): String {
    val magnitude = abs(delayMs)
    val digits = if (magnitude % 100L == 0L) 1 else 2
    val number = "%.${digits}f".format(Locale.US, magnitude / 1_000.0)
    return when {
        delayMs > 0L -> "+$number s"
        delayMs < 0L -> "−$number s"
        else -> "$number s"
    }
}

internal fun subtitleSyncCaption(delayMs: Long): String = when {
    delayMs > 0L -> "Subtitles later"
    delayMs < 0L -> "Subtitles earlier"
    else -> "Original timing"
}

/** The Options entry's second line. */
internal fun subtitleTimingMenuSummary(
    delayMs: Long,
    streamSync: StreamSubtitleSyncUiState? = null,
    playbackPositionMs: Long = 0L,
): String = when (streamSync?.status) {
    StreamSubtitleSyncStatus.SYNCED -> streamTimingSyncSummary(streamSync, playbackPositionMs, delayMs)
    StreamSubtitleSyncStatus.SYNCING, StreamSubtitleSyncStatus.WAITING_FOR_CUES -> "Syncing to stream…"
    else -> if (delayMs == 0L) "Original timing" else "${formatSubtitleSyncOffset(delayMs)} · ${if (delayMs > 0L) "later" else "earlier"}"
}

/**
 * Live subtitle timing over playing video. It sits at the top so the subtitles it moves stay in
 * view at the bottom, and it holds no focus: the player hands it the remote's keys, so Left and
 * Right adjust straight away instead of moving between buttons. Touch gets tappable sides and
 * buttons instead of the key hints.
 */
@Composable
internal fun PlayerSubtitleSyncStrip(
    delayMs: Long,
    pulse: SubtitleSyncPulse?,
    touch: Boolean,
    canReplay: Boolean,
    onEarlier: () -> Unit,
    onLater: () -> Unit,
    onReplay: () -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
    streamSyncCaption: String? = null,
    streamSyncActive: Boolean = false,
    onSyncToStream: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var resting by remember { mutableStateOf(false) }
    LaunchedEffect(pulse?.serial) {
        resting = false
        delay(SUBTITLE_SYNC_FADE_IDLE_MS)
        resting = true
    }
    val panelAlpha by animateFloatAsState(if (resting) .6f else 1f, label = "subtitle-sync-alpha")
    val shape = RoundedCornerShape(22.dp)
    // Left on the remote is always Earlier, whatever the layout direction of the app.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = modifier
                .alpha(panelAlpha)
                .widthIn(min = 440.dp)
                .clip(shape)
                .background(Color.Black.copy(alpha = .76f), shape)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag(PlayerTestTags.SubtitleSync),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "Subtitle timing",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = .7f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SubtitleSyncSide(
                    direction = -1, label = "Earlier", pulse = pulse, touch = touch, onClick = onEarlier,
                    modifier = Modifier.testTag(PlayerTestTags.SubtitleSyncEarlier),
                )
                Column(
                    modifier = Modifier
                        .widthIn(min = 150.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        formatSubtitleSyncOffset(delayMs),
                        modifier = Modifier.testTag(PlayerTestTags.SubtitleSyncValue),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        streamSyncCaption ?: subtitleSyncCaption(delayMs),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = .72f),
                    )
                }
                SubtitleSyncSide(
                    direction = 1, label = "Later", pulse = pulse, touch = touch, onClick = onLater,
                    modifier = Modifier.testTag(PlayerTestTags.SubtitleSyncLater),
                )
            }
            if (touch) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (onSyncToStream != null) {
                        TextButton(
                            onClick = onSyncToStream,
                            modifier = Modifier.testTag(PlayerTestTags.SubtitleStreamSync),
                        ) {
                            Text(if (streamSyncActive) "Stop sync" else "Sync to stream", color = Color.White)
                        }
                    }
                    if (canReplay) TextButton(onClick = onReplay) { Text("Replay 5 s", color = Color.White) }
                    if (delayMs != 0L || streamSyncActive) TextButton(onClick = onReset) { Text("Reset", color = Color.White) }
                    TextButton(onClick = onDone, modifier = Modifier.testTag(PlayerTestTags.SubtitleSyncDone)) {
                        Text("Done", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                Text(
                    buildList {
                        add("Hold to move faster")
                        if (canReplay) add("▼ Replay 5 s")
                        if (delayMs != 0L || streamSyncActive) add("▲ Reset")
                        add("OK Done")
                    }.joinToString("   ·   "),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = .6f),
                )
            }
        }
    }
}

@Composable
private fun SubtitleSyncSide(
    direction: Int,
    label: String,
    pulse: SubtitleSyncPulse?,
    touch: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    var lit by remember { mutableStateOf(false) }
    LaunchedEffect(pulse?.serial) {
        if (pulse?.direction == direction) {
            lit = true
            delay(180L)
        }
        lit = false
    }
    val colors = MaterialTheme.colorScheme
    val background by animateColorAsState(if (lit) colors.primary else Color.White.copy(alpha = .1f), label = "subtitle-sync-side")
    val content = if (lit) colors.onPrimary else Color.White.copy(alpha = .9f)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(shape)
            .background(background, shape)
            .then(if (touch) Modifier.clickable(onClickLabel = "Move subtitles ${label.lowercase()}", onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (direction < 0) Icon(Icons.Rounded.ChevronLeft, null, Modifier.size(20.dp), tint = content)
        Text(label, style = MaterialTheme.typography.labelLarge, color = content)
        if (direction > 0) Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = content)
    }
}
