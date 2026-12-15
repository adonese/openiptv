package dev.mohamed.openiptv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.domain.ContentType
import kotlinx.coroutines.delay

/** Focus targets of [PlayerRatingRow]: each rating at its ordinal, then Not now. */
internal const val PLAYER_RATING_DISMISS_INDEX = 3
internal const val PLAYER_RATING_FOCUS_TARGETS = 4

/**
 * The question when a film ends: three thumbs and Not now, then one label line. Stable nodes:
 * saving changes the label line, never the remote's focus target.
 */
@Composable
internal fun PlayerRatingRow(
    state: PlayerRatingState,
    movieEnded: Boolean,
    focusRequesters: List<FocusRequester>,
    primaryFocusRequester: FocusRequester,
    onFocused: (Int) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    onRating: (ContentRating?) -> Unit,
    onDismiss: () -> Unit,
) {
    val feedback = remember { ThumbsSaveFeedback() }
    LaunchedEffect(state.rating, state.saving, state.error) { feedback.observe(state.rating, state.saving, state.error) }
    val result = feedback.result
    LaunchedEffect(result) {
        if (result == null || result.tone == ThumbsLabelTone.Error) return@LaunchedEffect
        delay(THUMBS_RESULT_MS)
        feedback.clearResult()
    }
    var focusedIndex by remember { mutableIntStateOf(-1) }
    // The row runs from the start edge, so Left and Right swap in right-to-left layouts.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val order = buildList {
        ThumbsOrder.forEach { add(it.ordinal) }
        if (movieEnded) add(PLAYER_RATING_DISMISS_INDEX)
    }
    fun Modifier.rowFocus(index: Int): Modifier {
        val offset = order.indexOf(index)
        val before = order.getOrNull(offset - 1)?.let { focusRequesters[it] } ?: FocusRequester.Cancel
        val after = order.getOrNull(offset + 1)?.let { focusRequesters[it] } ?: FocusRequester.Cancel
        return focusRequester(focusRequesters[index])
            .focusProperties {
                up = primaryFocusRequester
                down = FocusRequester.Cancel
                left = if (rtl) after else before
                right = if (rtl) before else after
            }
            .onFocusChanged {
                if (it.isFocused) {
                    focusedIndex = index
                    onFocused(index)
                } else if (focusedIndex == index) {
                    focusedIndex = -1
                }
            }
    }
    val focusedChoice = ContentRating.entries.getOrNull(focusedIndex)
    val label = result ?: focusedChoice?.let { thumbsFocusLabel(it, state.rating) } ?: ThumbsLabel("")
    Column(
        Modifier
            .padding(top = 12.dp)
            .testTag("player-rating-row")
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .focusGroup(),
    ) {
        Text(
            when {
                movieEnded -> "How was the movie?"
                state.target?.type == ContentType.SERIES -> "Rate this show"
                else -> "Rate this movie"
            },
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 20.sp, lineHeight = 26.sp),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(
            Modifier.padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ThumbsSize.Large.gap)) {
                ThumbsOrder.forEach { choice ->
                    ThumbButton(
                        choice = choice,
                        selected = state.rating == choice,
                        size = ThumbsSize.Large,
                        interactive = !state.saving,
                        popSignal = if (feedback.savedChoice == choice) feedback.savedSignal else 0,
                        onFocusChanged = {},
                        onClick = {
                            val next = thumbsNextRating(state.rating, choice)
                            feedback.request(next)
                            onRating(next)
                        },
                        modifier = Modifier.rowFocus(choice.ordinal).testTag("player-rating-" + choice.name),
                    )
                }
            }
            if (movieEnded) {
                Spacer(Modifier.width(22.dp))
                DismissButton(
                    label = if (state.rating == null) "Not now" else "Done",
                    focused = focusedIndex == PLAYER_RATING_DISMISS_INDEX,
                    onClick = onDismiss,
                    modifier = Modifier.rowFocus(PLAYER_RATING_DISMISS_INDEX).testTag("player-rating-dismiss"),
                )
            }
        }
        ThumbsLabelText(label, stacked = false, modifier = Modifier.padding(top = 10.dp).testTag("player-rating-status"))
    }
}

@Composable
private fun DismissButton(label: String, focused: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(22.dp)
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .televisionActionFocusOutline(radius = 22.dp)
            .clip(shape)
            .background(if (focused) scheme.onSurface.copy(alpha = .12f) else scheme.surface.copy(alpha = 0f))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, lineHeight = 20.sp),
            color = if (focused) scheme.onSurface else scheme.onSurface.copy(alpha = .72f),
        )
    }
}
