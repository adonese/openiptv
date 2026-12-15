package dev.mohamed.openiptv.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection

/**
 * Fades a horizontally scrolled row out over its content padding, on each side that has more
 * content. A chip cut by the screen edge ("eason 1") then reads as "more this way" instead of as
 * a rendering fault. Scroll state is read in the draw phase only, so scrolling never recomposes.
 */
internal fun Modifier.horizontalScrollEdgeFade(state: LazyListState, width: Dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val fade = width.toPx().coerceAtMost(size.width / 3f)
            if (fade <= 0f) return@drawWithContent
            val rtl = layoutDirection == LayoutDirection.Rtl
            val fadeLeft = if (rtl) state.canScrollForward else state.canScrollBackward
            val fadeRight = if (rtl) state.canScrollBackward else state.canScrollForward
            if (fadeLeft) {
                drawRect(
                    brush = Brush.horizontalGradient(0f to Color.Transparent, 1f to Color.Black, startX = 0f, endX = fade),
                    size = Size(fade, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
            if (fadeRight) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        0f to Color.Black,
                        1f to Color.Transparent,
                        startX = size.width - fade,
                        endX = size.width,
                    ),
                    topLeft = Offset(size.width - fade, 0f),
                    size = Size(fade, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
