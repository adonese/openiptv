package dev.mohamed.openiptv.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.isLiveOffAir
import dev.mohamed.openiptv.domain.parseProviderTitle

/** The banner on every live tune stays this long after the last zap or channel open. */
internal const val LIVE_TUNE_BANNER_MS = 4_000L

/** The quiet remote hint shows on this many tunes per app session, then never again. */
internal const val LIVE_TUNE_HINT_TUNES = 3

/** What the tune banner says; only the lines the guide can fill. */
internal data class LiveTuneBannerContent(
    val channelId: String,
    val channelNumber: String?,
    val channelName: String,
    /** False for a channel known to show its "nothing on" clip: no LIVE pill, no programme. */
    val live: Boolean,
    /** Only 4K and above, as on browse cards. */
    val qualityLabel: String?,
    val programTitle: String?,
    val programProgress: Float?,
    val remainingLabel: String?,
    val nextLabel: String?,
)

/**
 * Now/Next for the tuned channel from programmes already loaded for browse or fetched for the
 * player. A channel without guide data shows its number, name and LIVE only.
 */
internal fun liveTuneBannerContent(
    entry: MediaEntry,
    programs: List<Program>,
    now: Long,
    formatTime: (Long) -> String,
): LiveTuneBannerContent {
    val offAir = entry.isLiveOffAir(now)
    val titled = if (offAir) emptyList() else programs.filter { it.title.isNotBlank() && it.endAt > it.startAt }
    val current = titled.firstOrNull { it.isNow(now) }
    val next = titled.filter { it.startAt >= (current?.endAt ?: now) }.minByOrNull(Program::startAt)
    return LiveTuneBannerContent(
        channelId = entry.id,
        channelNumber = entry.channelNumber?.takeIf { it > 0 }?.toString(),
        channelName = parseProviderTitle(entry.name).displayTitle.ifBlank { entry.name.trim() },
        live = !offAir,
        qualityLabel = entry.tvCardQualityBadgeLabel().takeUnless { offAir },
        programTitle = current?.title?.trim(),
        programProgress = current?.progress(now),
        remainingLabel = current?.let { liveProgramRemainingLabel(it.endAt - now) },
        nextLabel = next?.let { "Next ${formatTime(it.startAt)} · ${it.title.trim()}" },
    )
}

/** "40 min left", "1h 20m left"; a programme in its last minute still has "1 min left". */
internal fun liveProgramRemainingLabel(remainingMs: Long): String {
    val minutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
    return if (minutes < 60L) "$minutes min left" else "${formatDuration(minutes * 60_000L)} left"
}

internal fun liveTuneHintVisible(tunesShown: Int): Boolean = tunesShown < LIVE_TUNE_HINT_TUNES

/** Tunes that showed the remote hint in this app session. */
internal object LiveTuneHints {
    var tunesShown = 0
}

internal object LiveTuneBannerTestTags {
    const val Banner = "player-live-tune-banner"
    const val Programme = "player-live-tune-programme"
    const val Next = "player-live-tune-next"
    const val Hint = "player-live-tune-hint"
}

/** Bottom-left Now/Next over a bottom scrim; fades in at once and out after the tune settles. */
@Composable
internal fun BoxScope.LiveTuneBanner(
    entry: MediaEntry?,
    programs: List<Program>,
    visible: Boolean,
    showHint: Boolean,
    now: Long,
) {
    val context = LocalContext.current
    val timeFormat = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
    AnimatedVisibility(
        visible = visible && entry != null,
        modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(450)),
    ) {
        val channel = entry ?: return@AnimatedVisibility
        val content = remember(channel, programs, now) {
            liveTuneBannerContent(channel, programs, now) { at -> timeFormat.format(java.util.Date(at)) }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        .35f to Color.Black.copy(alpha = .55f),
                        1f to Color.Black.copy(alpha = .82f),
                    ),
                )
                .padding(start = 48.dp, end = 48.dp, top = 56.dp, bottom = 32.dp)
                .testTag(LiveTuneBannerTestTags.Banner),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(76.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = .08f)),
                ) {
                    ChannelLogo(channel, Modifier.size(76.dp).padding(8.dp))
                }
                Column(Modifier.width(560.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        content.channelNumber?.let { number ->
                            Text(number, style = MaterialTheme.typography.titleSmall, color = Color.White.copy(alpha = .8f))
                        }
                        Text(
                            content.channelName,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (content.live) LiveBadge(compact = true)
                        content.qualityLabel?.let { TuneBannerPill(it, Color.White.copy(alpha = .16f)) }
                    }
                    content.programTitle?.let { title ->
                        Text(
                            title,
                            modifier = Modifier.testTag(LiveTuneBannerTestTags.Programme),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White.copy(alpha = .92f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (content.programProgress != null && content.remainingLabel != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(180.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = .22f))) {
                                Box(Modifier.fillMaxWidth(content.programProgress).height(3.dp).background(Color.White))
                            }
                            Text(content.remainingLabel, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = .7f))
                        }
                    }
                    content.nextLabel?.let { next ->
                        Text(
                            next,
                            modifier = Modifier.testTag(LiveTuneBannerTestTags.Next),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = .8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (showHint) {
                Text(
                    "▲▼ channels · OK controls",
                    modifier = Modifier.align(Alignment.BottomEnd).testTag(LiveTuneBannerTestTags.Hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = .8f),
                )
            }
        }
    }
}

@Composable
private fun TuneBannerPill(label: String, color: Color) {
    Text(
        label,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color).padding(horizontal = 7.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = Color.White,
    )
}
