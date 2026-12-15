package dev.mohamed.openiptv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal enum class QuickSubtitleStatus { Ready, Searching, Loading }

/** One press-to-apply subtitle choice on the player controls: Off, or a language. */
internal data class QuickSubtitleOption(
    /** [QUICK_SUBTITLE_OFF] or a [dev.mohamed.openiptv.data.SubtitleLanguage] name. */
    val key: String,
    val label: String,
    val selected: Boolean,
    val status: QuickSubtitleStatus = QuickSubtitleStatus.Ready,
)

internal const val QUICK_SUBTITLE_OFF = "off"

/**
 * Off · Arabic · English, one press each, next to Options. The languages come from settings and
 * only appear once the stream or OpenSubtitles has something for them, so the bar never offers a
 * choice that would fail. It matches the Options pill so it reads as part of the controls.
 */
@Composable
internal fun PlayerSubtitleQuickBar(
    options: List<QuickSubtitleOption>,
    onSelect: (QuickSubtitleOption) -> Unit,
    modifier: Modifier = Modifier,
    itemModifier: Modifier = Modifier,
    onFocused: (String, Boolean) -> Unit = { _, _ -> },
) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier = modifier
            .background(Color.Black.copy(alpha = .28f), shape)
            .padding(4.dp)
            .testTag(PlayerTestTags.SubtitleQuickBar),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            Icons.Rounded.ClosedCaption,
            contentDescription = null,
            tint = Color.White.copy(alpha = .72f),
            modifier = Modifier.padding(start = 8.dp, end = 4.dp).size(20.dp),
        )
        options.forEach { option ->
            QuickSubtitleSegment(option = option, onSelect = onSelect, modifier = itemModifier, onFocused = onFocused)
        }
    }
}

@Composable
private fun QuickSubtitleSegment(
    option: QuickSubtitleOption,
    onSelect: (QuickSubtitleOption) -> Unit,
    modifier: Modifier,
    onFocused: (String, Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val television = LocalAppDeviceClass.current.isTelevision
    val shape = RoundedCornerShape(16.dp)
    val colors = MaterialTheme.colorScheme
    val background = when {
        focused -> colors.primary
        option.selected -> Color.White.copy(alpha = .92f)
        else -> Color.Transparent
    }
    val content = when {
        focused -> colors.onPrimary
        option.selected -> Color.Black
        else -> Color.White.copy(alpha = .88f)
    }
    val description = when {
        option.key == QUICK_SUBTITLE_OFF -> "Subtitles off"
        option.status == QuickSubtitleStatus.Searching -> "${option.label} subtitles, still looking"
        option.status == QuickSubtitleStatus.Loading -> "${option.label} subtitles, loading"
        else -> "${option.label} subtitles"
    }
    Row(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(shape)
            .background(background, shape)
            .then(
                when {
                    !focused -> Modifier
                    television -> Modifier.border(TelevisionFocusBorderWidth, tvFocusRingColor(), shape)
                    else -> Modifier.border(2.dp, Color.White, shape)
                },
            )
            .onFocusChanged {
                focused = it.isFocused
                onFocused("Subtitles", it.isFocused)
            }
            .selectable(selected = option.selected, role = Role.RadioButton, onClick = { onSelect(option) })
            .semantics { contentDescription = description }
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .testTag(PlayerTestTags.subtitleQuick(option.key)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            option.label,
            style = MaterialTheme.typography.labelLarge,
            color = content,
            fontWeight = if (option.selected) FontWeight.SemiBold else FontWeight.Medium,
        )
        if (option.status != QuickSubtitleStatus.Ready) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = content.copy(alpha = .8f),
            )
        }
    }
}
