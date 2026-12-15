@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import android.graphics.Color
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle

internal fun SubtitleSize.textSizeFraction(defaultFraction: Float): Float? =
    scale?.let { defaultFraction * it }

internal fun SubtitleStyle.captionStyle(): CaptionStyleCompat? = when (this) {
    SubtitleStyle.CLEAN -> CaptionStyleCompat(
        Color.WHITE,
        Color.TRANSPARENT,
        Color.TRANSPARENT,
        CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
        Color.BLACK,
        null,
    )
    SubtitleStyle.OUTLINE -> CaptionStyleCompat(
        Color.WHITE,
        Color.TRANSPARENT,
        Color.TRANSPARENT,
        CaptionStyleCompat.EDGE_TYPE_OUTLINE,
        Color.BLACK,
        null,
    )
    SubtitleStyle.SOFT_BACKGROUND -> CaptionStyleCompat(
        Color.WHITE,
        Color.argb(96, 0, 0, 0),
        Color.TRANSPARENT,
        CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
        Color.BLACK,
        null,
    )
    SubtitleStyle.DEVICE -> null
}

internal fun SubtitleView.applySubtitleAppearance(size: SubtitleSize, style: SubtitleStyle) {
    if (style == SubtitleStyle.DEVICE) {
        setApplyEmbeddedStyles(true)
        setUserDefaultStyle()
    } else {
        setApplyEmbeddedStyles(false)
        setStyle(checkNotNull(style.captionStyle()))
    }
    val fraction = size.textSizeFraction(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION)
    if (fraction == null) {
        setApplyEmbeddedFontSizes(style == SubtitleStyle.DEVICE)
        setUserDefaultTextSize()
    } else {
        setApplyEmbeddedFontSizes(false)
        setFractionalTextSize(fraction)
    }
}
