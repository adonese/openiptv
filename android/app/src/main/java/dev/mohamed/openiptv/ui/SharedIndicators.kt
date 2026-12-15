package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/*
 * Small shared pieces every surface draws the same way: status pills, progress bars, the TV focus
 * ring and the TV screen margin. Use these instead of re-styling a LIVE pill or a progress bar in place.
 */

/** Live's red: the LIVE pill, live dots and the live edge, everywhere. */
internal val LiveStatusRed = Color(0xFFD93A3A)

/** Catch-up's amber, apart from live's red. */
internal val CatchUpStatusAmber = Color(0xFFF2B33D)
private val OnCatchUpStatus = Color(0xFF261A00)

/** The dark plate behind a short label drawn over artwork or video. */
internal val ArtworkLabelScrim = Color.Black.copy(alpha = .78f)

/**
 * The left and right margin of a TV screen: the 5% inset TVs may crop with overscan. Rows may still
 * scroll past it; their first item and every title line up on it.
 */
internal val TvScreenGutter = 48.dp

/** The one focus ring colour on TV. Near-white, so focus never reads as the teal "selected" state. */
@Composable
@ReadOnlyComposable
internal fun tvFocusRingColor(): Color = MaterialTheme.colorScheme.onSurface

internal enum class StatusPillKind { Live, CatchUp, Scrim }

/**
 * A short status label (LIVE, CATCH-UP, 4K...). [compact] is for dense rows such as guide cells and
 * the tune banner; the default size is for cards and heroes.
 */
@Composable
internal fun StatusPill(
    label: String,
    kind: StatusPillKind,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val (container, content) = when (kind) {
        StatusPillKind.Live -> LiveStatusRed to Color.White
        StatusPillKind.CatchUp -> CatchUpStatusAmber to OnCatchUpStatus
        StatusPillKind.Scrim -> ArtworkLabelScrim to Color.White
    }
    Surface(modifier = modifier, shape = StatusPillShape, color = container, contentColor = content) {
        Text(
            label,
            modifier = Modifier.padding(
                horizontal = if (compact) 6.dp else 8.dp,
                vertical = if (compact) 2.dp else 3.dp,
            ),
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val StatusPillShape = RoundedCornerShape(6.dp)

/** "LIVE", or "LIVE · 31'" when a match clock or other short detail is known. */
internal fun liveBadgeLabel(detail: String? = null): String =
    listOfNotNull("LIVE", detail?.trim()?.takeIf(String::isNotEmpty)).joinToString(" · ")

/** The LIVE pill. Every live surface uses this one, so live always looks the same. */
@Composable
internal fun LiveBadge(
    modifier: Modifier = Modifier,
    detail: String? = null,
    compact: Boolean = false,
) {
    StatusPill(liveBadgeLabel(detail), StatusPillKind.Live, modifier, compact)
}

/**
 * A flat progress bar: square ends, no gap between played and unplayed, and no Material stop dot,
 * which read as a stray bullet on cards and heroes.
 */
@Composable
internal fun MediaProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = Color.White.copy(alpha = .24f),
) {
    LinearProgressIndicator(
        progress = { progress.coerceIn(0f, 1f) },
        modifier = modifier,
        color = color,
        trackColor = trackColor,
        strokeCap = StrokeCap.Butt,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

/** "1 item", "3 items"; pass [plural] when adding "s" is wrong ("1 match", "2 matches"). */
internal fun countLabel(count: Int, singular: String, plural: String = "${singular}s"): String =
    "$count ${if (count == 1) singular else plural}"
