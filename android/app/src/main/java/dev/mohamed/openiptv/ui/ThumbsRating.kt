package dev.mohamed.openiptv.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbDownOffAlt
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material.icons.rounded.ThumbUpOffAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mohamed.openiptv.data.ContentRating
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay

/*
 * One rating control for Details' More menu, the player's Options menu and the end of a film:
 * three thumbs, low to high, and one label line. Focus is the shared white TV ring; the rating
 * is the filled, mint icon. The label names the focused choice and then says what a save did.
 */

/** Left to right, as the thumbs read: Not for me, I like this, Love this. */
internal val ThumbsOrder = listOf(ContentRating.NOT_MY_THING, ContentRating.LIKED_IT, ContentRating.LOVED_IT)

internal enum class ThumbsSize(val button: Dp, val icon: Dp, val gap: Dp) {
    Menu(button = 40.dp, icon = 22.dp, gap = 8.dp),
    Large(button = 52.dp, icon = 28.dp, gap = 14.dp),
}

internal enum class ThumbsLabelTone { Plain, Saved, Error }

/** What the label line says: a name or result first, and an optional quieter second part. */
internal data class ThumbsLabel(
    val primary: String,
    val secondary: String = "",
    val tone: ThumbsLabelTone = ThumbsLabelTone.Plain,
)

internal fun thumbsFocusLabel(focused: ContentRating, rating: ContentRating?): ThumbsLabel =
    ThumbsLabel(focused.label, if (focused == rating) "OK removes your rating" else "")

internal fun thumbsSavedLabel(requested: ContentRating?): ThumbsLabel = when (requested) {
    null -> ThumbsLabel("Rating removed")
    ContentRating.NOT_MY_THING -> ThumbsLabel("Saved", "Hidden from your recommendations", ThumbsLabelTone.Saved)
    else -> ThumbsLabel("Saved", requested.label, ThumbsLabelTone.Saved)
}

internal val ThumbsFailedLabel = ThumbsLabel("Couldn’t save", "Press OK to try again", ThumbsLabelTone.Error)

/** OK on the current rating removes it; any other thumb replaces it. */
internal fun thumbsNextRating(current: ContentRating?, pressed: ContentRating): ContentRating? =
    if (current == pressed) null else pressed

/** How long "Saved" stays before the label, or the menu, settles. */
internal const val THUMBS_RESULT_MS = 1_200L

/**
 * Follows one press through the screen's own save state. A save that ends with the requested
 * rating succeeded; one that ends without it, or reports [failed], did not. A press the screen
 * ignores leaves no message.
 */
@Stable
internal class ThumbsSaveFeedback {
    private var requested: ContentRating? = null
    private var awaiting = false
    private var sawSaving = false
    var result by mutableStateOf<ThumbsLabel?>(null)
        private set
    /** Bumped on every successful save of a rating, for the saved thumb's short pop. */
    var savedSignal by mutableIntStateOf(0)
        private set
    var savedChoice by mutableStateOf<ContentRating?>(null)
        private set

    fun request(next: ContentRating?) {
        requested = next
        awaiting = true
        sawSaving = false
        result = null
    }

    fun observe(rating: ContentRating?, saving: Boolean, failed: Boolean) {
        if (!awaiting) return
        if (saving) {
            sawSaving = true
            return
        }
        if (!failed && rating == requested) {
            awaiting = false
            result = thumbsSavedLabel(requested)
            requested?.let {
                savedChoice = it
                savedSignal++
            }
        } else if (failed || sawSaving) {
            awaiting = false
            result = ThumbsFailedLabel
        }
    }

    fun clearResult() {
        result = null
    }
}

/** The thumb glyph; Love this is two thumbs, the front one cut out of the back one. */
@Composable
internal fun ThumbIcon(choice: ContentRating, filled: Boolean, tint: Color, size: Dp, modifier: Modifier = Modifier) {
    when (choice) {
        ContentRating.NOT_MY_THING -> Icon(
            if (filled) Icons.Rounded.ThumbDown else Icons.Rounded.ThumbDownOffAlt, null, modifier.size(size), tint,
        )
        ContentRating.LIKED_IT -> Icon(
            if (filled) Icons.Rounded.ThumbUp else Icons.Rounded.ThumbUpOffAlt, null, modifier.size(size), tint,
        )
        ContentRating.LOVED_IT -> DoubleThumbIcon(filled, tint, size, modifier)
    }
}

@Composable
private fun DoubleThumbIcon(filled: Boolean, tint: Color, size: Dp, modifier: Modifier) {
    val glyph = if (filled) Icons.Rounded.ThumbUp else Icons.Rounded.ThumbUpOffAlt
    val back = rememberVectorPainter(glyph)
    val front = rememberVectorPainter(glyph)
    val silhouette = rememberVectorPainter(Icons.Rounded.ThumbUp)
    val filter = remember(tint) { ColorFilter.tint(tint) }
    val cutout = remember { Paint().apply { blendMode = BlendMode.DstOut } }
    Canvas(
        modifier
            .size(width = size * 1.16f, height = size)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
    ) {
        val backSide = this.size.height * .80f
        val frontSide = this.size.height * .90f
        val gap = this.size.height * .08f
        val frontLeft = this.size.width - frontSide
        val frontTop = this.size.height - frontSide
        with(back) { draw(Size(backSide, backSide), colorFilter = filter) }
        drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, this.size), cutout) }
        translate(frontLeft - gap, frontTop - gap) {
            with(silhouette) { draw(Size(frontSide + gap * 2, frontSide + gap * 2)) }
        }
        drawIntoCanvas { it.restore() }
        translate(frontLeft, frontTop) { with(front) { draw(Size(frontSide, frontSide), colorFilter = filter) } }
    }
}

/**
 * One round thumb. It stays focusable while a save runs, so the remote never loses its place;
 * [interactive] false only ignores presses.
 */
@Composable
internal fun ThumbButton(
    choice: ContentRating,
    selected: Boolean,
    size: ThumbsSize,
    interactive: Boolean,
    popSignal: Int,
    onFocusChanged: (Boolean) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val scheme = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val focusScale by animateFloatAsState(if (focused && television) 1.1f else 1f, tween(120), label = "thumbFocus")
    val pop = remember { Animatable(1f) }
    LaunchedEffect(popSignal) {
        if (popSignal <= 0) return@LaunchedEffect
        pop.animateTo(1.3f, tween(130))
        pop.animateTo(1f, tween(210))
    }
    val background = when {
        focused && selected -> scheme.primaryContainer
        focused -> scheme.onSurface.copy(alpha = .18f)
        selected -> scheme.primary.copy(alpha = .16f)
        else -> scheme.onSurface.copy(alpha = .08f)
    }
    Box(
        modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChanged(it.isFocused)
            }
            .graphicsLayer {
                scaleX = focusScale
                scaleY = focusScale
            }
            .televisionActionFocusOutline(radius = size.button / 2)
            .size(size.button)
            .clip(CircleShape)
            .background(background)
            .semantics {
                contentDescription = choice.label
                if (!interactive) disabled()
            }
            .selectable(selected = selected, role = Role.RadioButton, onClick = { if (interactive) onClick() }),
        contentAlignment = Alignment.Center,
    ) {
        ThumbIcon(
            choice = choice,
            filled = selected,
            tint = if (selected) scheme.primary else scheme.onSurface,
            size = size.icon,
            modifier = Modifier.graphicsLayer {
                scaleX = pop.value
                scaleY = pop.value
            },
        )
    }
}

/** The label line. Its height never changes, so moving between thumbs never moves the menu. */
@Composable
internal fun ThumbsLabelText(label: ThumbsLabel, stacked: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val primaryColor = when (label.tone) {
        ThumbsLabelTone.Saved -> scheme.primary
        ThumbsLabelTone.Error -> scheme.error
        ThumbsLabelTone.Plain -> scheme.onSurface
    }
    val primaryStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, lineHeight = 20.sp)
    val secondaryStyle = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp)
    val semantics = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
    if (stacked) {
        Column(modifier.heightIn(min = 38.dp).then(semantics)) {
            Text(label.primary, style = primaryStyle, color = primaryColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(label.secondary, style = secondaryStyle, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Row(
            modifier.heightIn(min = 22.dp).then(semantics),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label.primary, style = primaryStyle, color = primaryColor, maxLines = 1)
            if (label.secondary.isNotEmpty()) {
                Text(label.secondary, style = secondaryStyle, color = scheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

/**
 * The rating row inside a TV menu, in place of a Rate item and its dialog. Focus enters on the
 * current rating, or on I like this. After a save it shows the result, then calls [onSettled]
 * if the row still has focus, so the menu can close.
 */
@Composable
internal fun ThumbsRatingMenuRow(
    idleTitle: String,
    rating: ContentRating?,
    saving: Boolean,
    failed: Boolean,
    enabled: Boolean,
    onRating: (ContentRating?) -> Unit,
    onSettled: () -> Unit,
    modifier: Modifier = Modifier,
    choiceTagPrefix: String = THUMBS_MENU_CHOICE_TAG_PREFIX,
    /** True when the row is all the menu holds: focus starts on the current rating, or I like this. */
    focusOnOpen: Boolean = false,
) {
    val feedback = remember { ThumbsSaveFeedback() }
    LaunchedEffect(rating, saving, failed) { feedback.observe(rating, saving, failed) }
    val requesters = remember { ThumbsOrder.associateWith { FocusRequester() } }
    if (focusOnOpen) {
        LaunchedEffect(Unit) {
            // The menu's popup window attaches a frame or two after it is asked for.
            repeat(3) {
                withFrameNanos { }
                if (runCatching { requesters.getValue(rating ?: ContentRating.LIKED_IT).requestFocus() }
                        .getOrDefault(false)) return@LaunchedEffect
            }
        }
    }
    var focusedChoice by remember { mutableStateOf<ContentRating?>(null) }
    val latestSettled by rememberUpdatedState(onSettled)
    val latestFocused by rememberUpdatedState(focusedChoice)
    val television = LocalAppDeviceClass.current.isTelevision
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val result = feedback.result
    LaunchedEffect(result) {
        if (result == null || result.tone == ThumbsLabelTone.Error) return@LaunchedEffect
        delay(THUMBS_RESULT_MS)
        feedback.clearResult()
        // A remote that moved on to another menu item keeps the menu; a tap has no focus to keep.
        if (latestFocused != null || !television) latestSettled()
    }
    val label = result
        ?: focusedChoice?.let { thumbsFocusLabel(it, rating) }
        ?: ThumbsLabel(if (rating == null) idleTitle else "Your rating")
    Column(
        modifier
            // A fixed width: a longer result line never resizes the menu under the remote.
            .width(264.dp)
            .padding(start = 18.dp, end = 14.dp, top = 8.dp, bottom = 10.dp),
    ) {
        ThumbsLabelText(label, stacked = true)
        Row(
            Modifier
                .padding(top = 6.dp)
                .focusRestorer(requesters.getValue(rating ?: ContentRating.LIKED_IT))
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(ThumbsSize.Menu.gap),
        ) {
            ThumbsOrder.forEachIndexed { index, choice ->
                ThumbButton(
                    choice = choice,
                    selected = rating == choice,
                    size = ThumbsSize.Menu,
                    interactive = enabled && !saving,
                    popSignal = if (feedback.savedChoice == choice) feedback.savedSignal else 0,
                    onFocusChanged = { hasFocus ->
                        if (hasFocus) focusedChoice = choice else if (focusedChoice == choice) focusedChoice = null
                    },
                    onClick = {
                        val next = thumbsNextRating(rating, choice)
                        feedback.request(next)
                        onRating(next)
                    },
                    modifier = Modifier
                        .focusRequester(requesters.getValue(choice))
                        .focusProperties {
                            // The ends stop here; Up and Down leave for the menu's other items.
                            // The first thumb sits on the right in right-to-left layouts.
                            val first = index == 0
                            val last = index == ThumbsOrder.lastIndex
                            if (if (rtl) last else first) left = FocusRequester.Cancel
                            if (if (rtl) first else last) right = FocusRequester.Cancel
                        }
                        .testTag(choiceTagPrefix + choice.name),
                )
            }
        }
    }
}

/** The phone's Details row: the same three thumbs, without a label (touch has no focus). */
@Composable
internal fun ThumbsRatingInline(
    rating: ContentRating?,
    saving: Boolean,
    onRating: (ContentRating?) -> Unit,
    modifier: Modifier = Modifier,
    choiceTagPrefix: String = THUMBS_MENU_CHOICE_TAG_PREFIX,
) {
    val feedback = remember { ThumbsSaveFeedback() }
    LaunchedEffect(rating, saving) { feedback.observe(rating, saving, failed = false) }
    Row(
        modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ThumbsSize.Menu.gap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThumbsOrder.forEach { choice ->
            ThumbButton(
                choice = choice,
                selected = rating == choice,
                size = ThumbsSize.Menu,
                interactive = !saving,
                popSignal = if (feedback.savedChoice == choice) feedback.savedSignal else 0,
                onFocusChanged = {},
                onClick = {
                    val next = thumbsNextRating(rating, choice)
                    feedback.request(next)
                    onRating(next)
                },
                modifier = Modifier.testTag(choiceTagPrefix + choice.name),
            )
        }
    }
}

/** Menus and the phone row tag thumbs `content-rating-<CHOICE>`, as the dialog they replace did. */
internal const val THUMBS_MENU_CHOICE_TAG_PREFIX = "content-rating-"

/** What Details' Rate button carries: the title's rating and how to save one. */
internal class DetailsRating(
    val title: String,
    val rating: ContentRating?,
    val saving: Boolean,
    val onRating: (ContentRating?) -> Unit,
)

/** The closed Rate button's glyph: your rating, filled, or an empty thumb when there is none. */
@Composable
internal fun RatingStateIcon(rating: ContentRating?, size: Dp = 20.dp) {
    ThumbIcon(
        choice = rating ?: ContentRating.LIKED_IT,
        filled = rating != null,
        tint = if (rating != null) MaterialTheme.colorScheme.primary else LocalContentColor.current,
        size = size,
    )
}

internal fun detailsRatingSpokenLabel(details: DetailsRating): String =
    details.rating?.let { "Your rating: ${it.label}. Change rating" } ?: details.title

/**
 * Details' Rate action: one button in the action row that opens the three thumbs where it is, in
 * place of a Rate item and its dialog. A save shows "Saved", closes the thumbs and returns focus
 * to the button; Back closes them unchanged. The button stays enabled while a save runs: a
 * disabled button would hand its focus to Play under the open thumbs.
 */
@Composable
internal fun DetailsRateAction(
    details: DetailsRating,
    button: @Composable (onClick: () -> Unit, focus: FocusRequester) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val buttonFocus = remember { FocusRequester() }
    RouteModalActiveEffect(open)
    LaunchedEffect(open, restoreFocus) {
        if (open || !restoreFocus) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { buttonFocus.requestFocus() }.getOrDefault(false)) {
                restoreFocus = false
                return@LaunchedEffect
            }
        }
        restoreFocus = false
    }
    fun close() {
        open = false
        restoreFocus = true
    }
    Box {
        button({ open = true }, buttonFocus)
        DropdownMenu(
            expanded = open,
            onDismissRequest = ::close,
            modifier = Modifier
                .consumeTvModalEscapingKeys(onBack = ::close)
                .testTag(DETAILS_RATING_MENU_TAG),
        ) {
            ThumbsRatingMenuRow(
                idleTitle = details.title,
                rating = details.rating,
                saving = details.saving,
                failed = false,
                enabled = true,
                onRating = details.onRating,
                onSettled = ::close,
                focusOnOpen = true,
            )
        }
    }
}

internal const val DETAILS_RATING_MENU_TAG = "details-rating-menu"
