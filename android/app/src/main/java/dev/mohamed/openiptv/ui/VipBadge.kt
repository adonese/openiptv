package dev.mohamed.openiptv.ui

import androidx.compose.ui.graphics.Color
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.isVipChannel

internal const val VIP_BADGE_LABEL = "VIP"

// A muted champagne accent on an ink background: distinct at TV distance,
// without gradients, glow, iconography, or oversized decoration.
internal val VipBadgeAccent = Color(0xFFE4C27A)
internal val VipBadgeBackground = Color(0xFF19160F)

internal fun MediaEntry.vipBadgeLabel(): String? = VIP_BADGE_LABEL.takeIf { isVipChannel() }
