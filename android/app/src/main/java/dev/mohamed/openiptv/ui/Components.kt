package dev.mohamed.openiptv.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaSubtitleCapability
import dev.mohamed.openiptv.domain.MediaSubtitleCapabilityCertainty
import dev.mohamed.openiptv.domain.MediaSubtitleCapabilityKind
import dev.mohamed.openiptv.domain.MediaSubtitleCapabilityScope
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaPresentation
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.videoQualityBadgeLabel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

internal object MediaCardTestTags {
    const val Artwork = "media-card-artwork"
    const val BackdropArtwork = "media-backdrop-artwork"
    const val BackdropMonogram = "media-backdrop-monogram"
    const val ArtworkFallback = "media-card-artwork-fallback"
    const val ArtworkLoading = "media-card-artwork-loading"
    const val Details = "media-card-details"
    const val ChannelBadge = "media-card-channel-badge"
    const val ProgramProgress = "media-card-program-progress"
    const val ResumeProgress = "media-card-resume-progress"
    const val ContinuationBadge = "media-card-continuation-badge"
    const val VipBadge = "media-card-vip-badge"
    const val SubtitleCapabilityBadge = "media-card-subtitle-capability-badge"
    const val VideoQualityBadge = "media-card-video-quality-badge"
    const val ChannelLogoFallback = "channel-logo-fallback"
    const val EpisodeThumbnailFallback = "episode-thumbnail-fallback"
}

internal object SectionTitleTestTags {
    const val Container = "section-title-container"
    const val Title = "section-title-title"
    const val Subtitle = "section-title-subtitle"
}

internal const val TELEVISION_FOCUS_SCALE = 1.08f
internal const val NON_TELEVISION_FOCUS_SCALE = 1.025f
internal const val FOCUS_SCALE_ANIMATION_DURATION_MS = 120
internal val TelevisionFocusBorderWidth = 3.dp
internal val FocusScaleAnimationSpec = tween<Float>(
    durationMillis = FOCUS_SCALE_ANIMATION_DURATION_MS,
    easing = FastOutSlowInEasing,
)

internal fun focusScaleFor(deviceClass: AppDeviceClass): Float =
    if (deviceClass.isTelevision) TELEVISION_FOCUS_SCALE else NON_TELEVISION_FOCUS_SCALE

internal fun sectionTitleHorizontalPadding(deviceClass: AppDeviceClass): Dp =
    if (deviceClass.isTelevision) TvScreenGutter else 4.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FocusSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onFocusChanged: (Boolean) -> Unit = {},
    focusScaleOverride: Float? = null,
    animateFocus: Boolean = true,
    focusedElevation: Dp = 8.dp,
    lightweight: Boolean = false,
    focusBorderColorOverride: Color? = null,
    retainFocusTarget: Boolean = false,
    content: @Composable () -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    val shape = RoundedCornerShape(8.dp)
    val focusBorderWidth = if (deviceClass.isTelevision) TelevisionFocusBorderWidth else 2.dp
    // TV focus is the near-white ring every TV surface uses; teal stays the "selected" colour.
    val focusBorderColor = focusBorderColorOverride
        ?: if (deviceClass.isTelevision) tvFocusRingColor() else MaterialTheme.colorScheme.primary
    // A selected item that isn't focused keeps the teal outline, so it never looks focused.
    val selectedBorderColor = focusBorderColorOverride ?: MaterialTheme.colorScheme.primary
    val containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
    if (lightweight) {
        val visualModifier = modifier
            .lightweightFocusBorder(
                selected = selected,
                color = focusBorderColor,
                width = focusBorderWidth,
                radius = 8.dp,
                focusedScale = focusScaleOverride ?: 1f,
                onFocusChanged = onFocusChanged,
                selectedColor = selectedBorderColor,
            )
            .clip(shape)
            .background(containerColor, shape)
        val interactionModifier = if (onLongClick == null && !retainFocusTarget) {
            visualModifier.clickable(onClick = onClick)
        } else {
            visualModifier.menuKeyOpens(onLongClick).combinedClickable(
                onClick = onClick,
                onLongClickLabel = "Show item actions".takeIf { onLongClick != null },
                onLongClick = onLongClick,
            )
        }
        Box(interactionModifier) { content() }
        return
    }
    var focused by remember { mutableStateOf(false) }
    val targetScale = if (focused) focusScaleOverride ?: focusScaleFor(deviceClass) else 1f
    val scale = if (animateFocus) {
        val animatedScale by animateFloatAsState(
            targetValue = targetScale,
            animationSpec = FocusScaleAnimationSpec,
            label = "focus-scale",
        )
        animatedScale
    } else {
        targetScale
    }
    val appliesFocusTransform = animateFocus || focusScaleOverride != 1f
    val focusTransformModifier = if (appliesFocusTransform) {
        modifier
            .scale(scale)
            .zIndex(if (focused) 1f else 0f)
    } else {
        // Modifier.scale(1f) still allocates a graphics layer. Browse rails deliberately skip
        // both that layer and z-order sorting when their focus geometry is fixed.
        modifier
    }
    val decoratedModifier = focusTransformModifier
        .onFocusChanged {
            val isFocused = it.isFocused
            focused = isFocused
            onFocusChanged(isFocused)
        }
    val border = when {
        focused -> BorderStroke(focusBorderWidth, focusBorderColor)
        selected -> BorderStroke(focusBorderWidth, selectedBorderColor)
        else -> null
    }
    val elevation = CardDefaults.cardElevation(defaultElevation = if (focused) focusedElevation else 0.dp)
    val colors = CardDefaults.cardColors(containerColor = containerColor)
    if (onLongClick == null && !retainFocusTarget) {
        Card(
            onClick = onClick,
            modifier = decoratedModifier,
            shape = shape,
            border = border,
            elevation = elevation,
            colors = colors,
            content = { content() },
        )
    } else {
        Card(
            modifier = decoratedModifier
                .menuKeyOpens(onLongClick)
                .combinedClickable(
                    onClick = onClick,
                    onLongClickLabel = "Show item actions".takeIf { onLongClick != null },
                    onLongClick = onLongClick,
                ),
            shape = shape,
            border = border,
            elevation = elevation,
            colors = colors,
            content = { content() },
        )
    }
}

private fun Modifier.lightweightFocusBorder(
    selected: Boolean,
    color: Color,
    width: Dp,
    radius: Dp,
    focusedScale: Float,
    onFocusChanged: (Boolean) -> Unit,
    selectedColor: Color = color,
): Modifier = this.then(
    LightweightFocusBorderElement(selected, color, width, radius, focusedScale, onFocusChanged, selectedColor),
)

private val TelevisionMenuItemShape = RoundedCornerShape(8.dp)

/**
 * A [DropdownMenuItem] whose focus reads from across the room on TV: the focused item fills with
 * the light on-surface colour and its text and icons turn dark, like the tab bar's focused pill.
 * Material's own focus tint is too faint on a television. Other devices get the plain item.
 */
@Composable
internal fun AppMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    if (!LocalAppDeviceClass.current.isTelevision) {
        DropdownMenuItem(
            text = text,
            onClick = onClick,
            modifier = modifier,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            enabled = enabled,
        )
        return
    }
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val content = if (focused) scheme.surface else scheme.onSurface
    DropdownMenuItem(
        text = text,
        onClick = onClick,
        modifier = modifier
            .padding(horizontal = 6.dp)
            .clip(TelevisionMenuItemShape)
            .then(if (focused) Modifier.background(scheme.onSurface, TelevisionMenuItemShape) else Modifier),
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        enabled = enabled,
        colors = MenuDefaults.itemColors(
            textColor = content,
            leadingIconColor = content,
            trailingIconColor = content,
        ),
        interactionSource = interactionSource,
    )
}

/** Give Material action controls a clear TV focus outline without adding another focus stop. */
@Composable
internal fun Modifier.televisionActionFocusOutline(radius: Dp = 24.dp, colorOverride: Color? = null): Modifier {
    if (!LocalAppDeviceClass.current.isTelevision) return this
    return lightweightFocusBorder(
        selected = false,
        color = colorOverride ?: MaterialTheme.colorScheme.onSurface,
        width = TelevisionFocusBorderWidth,
        radius = radius,
        focusedScale = 1f,
        onFocusChanged = {},
    )
}

private data class LightweightFocusBorderElement(
    val selected: Boolean,
    val color: Color,
    val width: Dp,
    val radius: Dp,
    val focusedScale: Float,
    val onFocusChanged: (Boolean) -> Unit,
    val selectedColor: Color,
) : ModifierNodeElement<LightweightFocusBorderNode>() {
    override fun create(): LightweightFocusBorderNode =
        LightweightFocusBorderNode(selected, color, width, radius, focusedScale, onFocusChanged, selectedColor)

    override fun update(node: LightweightFocusBorderNode) {
        node.update(selected, color, width, radius, focusedScale, onFocusChanged, selectedColor)
    }
}

private class LightweightFocusBorderNode(
    private var selected: Boolean,
    private var color: Color,
    private var width: Dp,
    private var radius: Dp,
    private var focusedScale: Float,
    private var onFocusChanged: (Boolean) -> Unit,
    private var selectedColor: Color,
) : Modifier.Node(), FocusEventModifierNode, DrawModifierNode {
    private var focused = false

    override fun onFocusEvent(focusState: FocusState) {
        val isFocused = focusState.isFocused
        if (focused == isFocused) return
        focused = isFocused
        onFocusChanged(isFocused)
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        // Draw-only emphasis preserves D-pad hit boxes and never remeasures a rail
        // or allocates an animated graphics layer for each neighboring card.
        scale(if (focused) focusedScale else 1f) {
            this@draw.drawFocusedContent()
        }
    }

    private fun ContentDrawScope.drawFocusedContent() {
        val radiusPx = radius.toPx()
        drawContent()
        if (!focused && !selected) return
        val strokeWidth = width.toPx().coerceAtMost(size.minDimension)
        val halfStroke = strokeWidth / 2f
        drawRoundRect(
            color = if (focused) color else selectedColor,
            topLeft = Offset(halfStroke, halfStroke),
            size = Size(
                width = (size.width - strokeWidth).coerceAtLeast(0f),
                height = (size.height - strokeWidth).coerceAtLeast(0f),
            ),
            cornerRadius = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f)),
            style = Stroke(strokeWidth),
        )
    }

    fun update(
        selected: Boolean,
        color: Color,
        width: Dp,
        radius: Dp,
        focusedScale: Float,
        onFocusChanged: (Boolean) -> Unit,
        selectedColor: Color,
    ) {
        val visualChanged = this.selected != selected ||
            this.color != color ||
            this.selectedColor != selectedColor ||
            this.width != width ||
            this.radius != radius || this.focusedScale != focusedScale
        this.selected = selected
        this.color = color
        this.width = width
        this.radius = radius
        this.focusedScale = focusedScale
        this.onFocusChanged = onFocusChanged
        this.selectedColor = selectedColor
        if (visualChanged) invalidateDraw()
    }
}

@Composable
fun MediaCard(
    entry: MediaEntry,
    program: Program? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    journeyFocusKey: String = entry.id,
    onLongClick: (() -> Unit)? = null,
    displayTitle: String = entry.mediaPresentation().displayTitle,
    displaySubtitle: String? = null,
    supportingText: String? = null,
    badgeLabel: String? = entry.vipBadgeLabel(),
    capabilityBadgeLabel: String? = entry.subtitleCardBadgeLabel(),
    qualityBadgeLabel: String? = entry.videoQualityBadgeLabel(),
    detailsEndPadding: Dp = 12.dp,
    onFocusChanged: (Boolean) -> Unit = {},
) {
    val deviceClass = LocalAppDeviceClass.current
    val artwork = remember(entry) { entry.cardArtwork() }
    val artworkUrl = artwork.model
    val backupArtworkUrl = artwork.backupModel
    val logoOnlyArtwork = artwork.logoOnly
    val artworkAspectRatio = artwork.frameAspectRatio
    val artworkContentScale = if (artwork.fitInFrame) ContentScale.Fit else ContentScale.Crop
    val detailsHeight = mediaCardDetailsHeight(
        deviceClass = deviceClass,
        hasSupportingText = supportingText != null,
        fontScale = LocalDensity.current.fontScale,
    )
    val detailsVerticalPadding = if (deviceClass.isTelevision) 10.dp else 8.dp
    FocusSurface(
        onClick = onClick,
        onLongClick = onLongClick,
        onFocusChanged = onFocusChanged,
        modifier = modifier.browseJourneyFocusTarget(journeyFocusKey),
    ) {
        Column(Modifier.fillMaxWidth()) {
            MediaCardArtworkFrame(
                entry = entry,
                displayTitle = displayTitle,
                program = program,
                artworkUrl = artworkUrl,
                backupArtworkUrl = backupArtworkUrl,
                logoOnlyArtwork = logoOnlyArtwork,
                contentScale = artworkContentScale,
                aspectRatio = artworkAspectRatio,
                badgeLabel = badgeLabel,
                capabilityBadgeLabel = capabilityBadgeLabel,
                qualityBadgeLabel = qualityBadgeLabel,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .height(detailsHeight)
                    .testTag(MediaCardTestTags.Details)
                    .padding(
                        start = 10.dp,
                        top = detailsVerticalPadding,
                        end = detailsEndPadding,
                        bottom = detailsVerticalPadding,
                    ),
            ) {
                Text(
                    displayTitle,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = if (deviceClass.isTelevision) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.mediaCardTitle,
                )
                Text(
                    displaySubtitle ?: entry.cardSubtitle(program),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.mediaCardMetadata,
                )
                supportingText?.let { text ->
                    Text(
                        text,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.mediaCardMetadata,
                    )
                }
            }
        }
    }
}

internal fun mediaCardDetailsHeight(
    deviceClass: AppDeviceClass,
    hasSupportingText: Boolean,
    fontScale: Float = 1f,
): Dp {
    val television = deviceClass.isTelevision
    val titleLines = if (television) 2f else 1f
    val verticalPadding = if (television) 20.dp else 16.dp
    val supportingLineHeight = if (hasSupportingText) 16.dp else 0.dp
    val textHeight = (
        20.dp * titleLines + 16.dp + supportingLineHeight
    ) * fontScale.coerceAtLeast(1f) + verticalPadding
    val baseline = when {
        television && hasSupportingText -> 96.dp
        television -> 80.dp
        hasSupportingText -> 72.dp
        else -> 56.dp
    }
    return maxOf(baseline, textHeight)
}

@Composable
private fun MediaCardArtworkFrame(
    entry: MediaEntry,
    displayTitle: String,
    program: Program?,
    artworkUrl: String,
    backupArtworkUrl: String,
    logoOnlyArtwork: Boolean,
    contentScale: ContentScale,
    aspectRatio: Float,
    badgeLabel: String?,
    capabilityBadgeLabel: String?,
    qualityBadgeLabel: String?,
) {
    val frameModifier = Modifier
        .fillMaxWidth()
        .aspectRatio(aspectRatio)
        .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant)
        .testTag(MediaCardTestTags.Artwork)
    if (logoOnlyArtwork) {
        BoxWithConstraints(modifier = frameModifier) {
            MediaCardLoadableArtwork(
                entry = entry,
                displayTitle = displayTitle,
                program = program,
                artworkUrl = artworkUrl,
                backupArtworkUrl = backupArtworkUrl,
                modifier = Modifier.matchParentSize(),
                imageModifier = Modifier.fillMaxSize().padding(artworkLogoPadding(maxWidth, maxHeight)),
                contentScale = contentScale,
                badgeLabel = badgeLabel,
                capabilityBadgeLabel = capabilityBadgeLabel,
                qualityBadgeLabel = qualityBadgeLabel,
            )
        }
    } else {
        MediaCardLoadableArtwork(
            entry = entry,
            displayTitle = displayTitle,
            program = program,
            artworkUrl = artworkUrl,
            backupArtworkUrl = backupArtworkUrl,
            modifier = frameModifier,
            imageModifier = Modifier.fillMaxSize(),
            contentScale = contentScale,
            badgeLabel = badgeLabel,
            capabilityBadgeLabel = capabilityBadgeLabel,
            qualityBadgeLabel = qualityBadgeLabel,
        )
    }
}

@Composable
private fun MediaCardLoadableArtwork(
    entry: MediaEntry,
    displayTitle: String,
    program: Program?,
    artworkUrl: String,
    backupArtworkUrl: String,
    modifier: Modifier = Modifier,
    imageModifier: Modifier,
    contentScale: ContentScale,
    badgeLabel: String?,
    capabilityBadgeLabel: String?,
    qualityBadgeLabel: String?,
) {
    val headers = remember(artworkUrl, entry.headers, entry.streamUrl) {
        artworkHeadersForRequest(artworkUrl, entry.headers, entry.streamUrl)
    }
    val backupHeaders = remember(backupArtworkUrl, entry.headers, entry.streamUrl) {
        artworkHeadersForRequest(backupArtworkUrl, entry.headers, entry.streamUrl)
    }
    LoadableArtwork(
        model = artworkUrl,
        contentDescription = null,
        modifier = modifier,
        imageModifier = imageModifier,
        contentScale = contentScale,
        headers = headers,
        backupModel = backupArtworkUrl,
        backupHeaders = backupHeaders,
        fallback = { ArtworkFallback(entry, displayTitle, Modifier.matchParentSize()) },
    ) { fallbackVisible ->
        Box(
            Modifier.fillMaxSize().align(Alignment.BottomCenter),
            contentAlignment = Alignment.BottomStart,
        ) {
            MediaCardArtworkOverlay(
                entry = entry,
                program = program,
                showChannelBadge = !fallbackVisible,
                badgeLabel = badgeLabel,
                capabilityBadgeLabel = capabilityBadgeLabel,
                qualityBadgeLabel = qualityBadgeLabel,
            )
            if (entry.hasMeaningfulResumePosition()) {
                Surface(Modifier.align(Alignment.BottomStart).padding(8.dp), shape = RoundedCornerShape(20.dp), color = Color.Black.copy(alpha = .72f)) {
                    Row(Modifier.padding(horizontal = 9.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(15.dp))
                        Text(formatDuration(entry.resumePositionMs), style = MaterialTheme.typography.labelMedium, color = Color.White)
                    }
                }
            }
        }
    }
}

internal fun MediaEntry.cardArtworkUrl(): String = cardArtwork().model

private const val landscapeArtworkAspectRatio = 16f / 9f
private const val posterArtworkAspectRatio = 2f / 3f

internal data class ArtworkChoice(
    val model: String,
    val backupModel: String = "",
    val logoOnly: Boolean,
    val fitInFrame: Boolean = logoOnly,
    val frameAspectRatio: Float = posterArtworkAspectRatio,
)

internal fun artworkLogoPadding(maxWidth: Dp, maxHeight: Dp): Dp =
    minOf(maxWidth, maxHeight).let { minDimension ->
        when {
            minDimension < 90.dp -> 8.dp
            minDimension < 130.dp -> 12.dp
            minDimension < 180.dp -> 18.dp
            else -> 24.dp
        }
    }

internal fun MediaEntry.cardArtworkAspectRatio(): Float = cardArtwork().frameAspectRatio

internal fun MediaEntry.cardArtwork(): ArtworkChoice {
    val logo = UrlTools.cleanArtworkUrl(logoUrl)
    val backdrop = UrlTools.cleanArtworkUrl(backdropUrl)
    return if (isLive) {
        ArtworkChoice(
            model = backdrop.ifBlank { logo },
            backupModel = logo.takeIf { backdrop.isNotBlank() && it.isNotBlank() && it != backdrop }.orEmpty(),
            logoOnly = backdrop.isBlank() && logo.isNotBlank(),
            frameAspectRatio = landscapeArtworkAspectRatio,
        )
    } else {
        val logoShape = logo.artworkShapeHint()
        val poster = logo.takeIf {
            it.isBlank() || logoShape == ArtworkShapeHint.Poster || logoShape == ArtworkShapeHint.Unknown
        }.orEmpty()
        val usingBackdropFallback = poster.isBlank() && backdrop.isNotBlank()
        val model = poster.ifBlank { backdrop.ifBlank { logo } }
        val modelShape = model.artworkShapeHint()
        val backupModel = when {
            model == poster && backdrop.isNotBlank() && backdrop != model -> backdrop
            model == backdrop && logo.isNotBlank() && logo != model -> logo
            else -> ""
        }
        val useLandscapeFrame =
            type == ContentType.EPISODE ||
                poster.isBlank() &&
                model.isNotBlank() &&
                (usingBackdropFallback || modelShape == ArtworkShapeHint.Landscape || modelShape == ArtworkShapeHint.Logo)
        ArtworkChoice(
            model = model,
            backupModel = backupModel,
            logoOnly = poster.isBlank() && modelShape == ArtworkShapeHint.Logo,
            fitInFrame = poster.isBlank() &&
                model.isNotBlank() &&
                (usingBackdropFallback || modelShape == ArtworkShapeHint.Landscape || modelShape == ArtworkShapeHint.Logo),
            frameAspectRatio = if (useLandscapeFrame) landscapeArtworkAspectRatio else posterArtworkAspectRatio,
        )
    }
}

internal fun MediaEntry.backdropArtwork(): ArtworkChoice {
    val logo = UrlTools.cleanArtworkUrl(logoUrl)
    val backdrop = UrlTools.cleanArtworkUrl(backdropUrl)
    if (backdrop.isNotBlank()) {
        return ArtworkChoice(
            model = backdrop,
            backupModel = logo.takeIf { it.isNotBlank() && it != backdrop }.orEmpty(),
            logoOnly = false,
            frameAspectRatio = landscapeArtworkAspectRatio,
        )
    }
    return cardArtwork().copy(frameAspectRatio = landscapeArtworkAspectRatio)
}

internal fun MediaEntry.cardSubtitle(program: Program?, presentation: MediaPresentation? = null): String {
    val programTitle = program?.title.orEmpty().trim()
    if (programTitle.isNotBlank()) return programTitle

    return buildList {
        if (!isLive) {
            cardYearLabel(presentation)?.let(::add)
        }
        // Provider ratings carry no vote counts (a single vote reads as ★ 10.0); cards leave
        // ratings to About.
        displayGenres(genre).takeIf(String::isNotBlank)?.let(::add)
        if (!isLive) {
            durationMs?.takeIf { it > 0L }?.let { add(formatDuration(it)) }
        }
        if (isLive && hasCatchup) {
            add("Catch-up ${catchupDays.takeIf { it > 0 }?.let { countLabel(it, "day") } ?: "available"}")
        }
    }.joinToString(" · ").ifBlank { type.cardSubtitleFallback() }
}

/**
 * At most [limit] distinct genres in one style ("Comedy / Drama"), whatever separators the
 * provider used.
 */
internal fun displayGenres(raw: String, limit: Int = 2): String =
    raw.split(',', '/', '|', ';')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinctBy { it.lowercase(Locale.ROOT) }
        .take(limit)
        .joinToString(" / ")

/** A compact, positive-only subtitle signal suitable for a tile. */
internal fun MediaEntry.subtitleCardBadgeLabel(): String? = mediaPresentation().subtitleCardBadgeLabel()

internal fun MediaPresentation.subtitleCardBadgeLabel(): String? =
    subtitleCapabilities.preferredSubtitleCapability()?.compactLabel()

/**
 * Plain words for a details header chip: "AR subtitles", or "Subtitles" without a language. How
 * the subtitles are delivered (selectable, burned in, likely) is left to the fuller labels.
 */
internal fun MediaEntry.subtitleChipLabel(): String? =
    mediaPresentation().subtitleCapabilities.preferredSubtitleCapability()?.let { capability ->
        val language = capability.languages.subtitleLanguageBadgePrefix()
        if (language.isBlank()) "Subtitles" else "$language subtitles"
    }

/** A fuller subtitle signal for details surfaces, including whether the evidence is only a hint. */
internal fun MediaEntry.subtitleDetailBadgeLabel(): String? =
    mediaPresentation().subtitleCapabilities.preferredSubtitleCapability()?.detailLabel()

private fun List<MediaSubtitleCapability>.preferredSubtitleCapability(): MediaSubtitleCapability? =
    sortedWith(
        compareByDescending<MediaSubtitleCapability> {
            it.certainty == MediaSubtitleCapabilityCertainty.VERIFIED
        }.thenBy { capability ->
            when (capability.kind) {
                MediaSubtitleCapabilityKind.SELECTABLE -> 0
                MediaSubtitleCapabilityKind.EXTERNAL -> 1
                MediaSubtitleCapabilityKind.BURNED_IN -> 2
            }
        },
    ).firstOrNull()

private fun MediaSubtitleCapability.compactLabel(): String {
    val language = languages.subtitleLanguageBadgePrefix()
    return when (kind) {
        MediaSubtitleCapabilityKind.SELECTABLE -> buildList {
            add(listOf("CC", language).filter(String::isNotBlank).joinToString(" "))
            if (scope == MediaSubtitleCapabilityScope.OBSERVED_EPISODE) add("episode")
        }.joinToString(" · ")
        MediaSubtitleCapabilityKind.EXTERNAL -> listOf("Subs", language).filter(String::isNotBlank).joinToString(" ")
        MediaSubtitleCapabilityKind.BURNED_IN -> listOf(
            language,
            if (certainty == MediaSubtitleCapabilityCertainty.VERIFIED) "burned-in" else "likely burned-in",
        ).filter(String::isNotBlank).joinToString(" · ")
    }
}

internal fun MediaSubtitleCapability.detailLabel(): String {
    val language = languages.subtitleLanguageBadgePrefix()
    return when (kind) {
        MediaSubtitleCapabilityKind.SELECTABLE -> listOf(
            if (scope == MediaSubtitleCapabilityScope.OBSERVED_EPISODE) {
                "Selectable subtitles observed in an episode"
            } else {
                "Selectable subtitles"
            },
            language,
        ).filter(String::isNotBlank).joinToString(" · ")
        MediaSubtitleCapabilityKind.EXTERNAL -> listOf("Subtitles available", language).filter(String::isNotBlank).joinToString(" · ")
        MediaSubtitleCapabilityKind.BURNED_IN -> buildList {
            language.takeIf(String::isNotBlank)?.let(::add)
            add(
                if (certainty == MediaSubtitleCapabilityCertainty.VERIFIED) {
                    "Burned-in subtitles"
                } else {
                    "Likely burned-in subtitles"
                },
            )
        }.joinToString(" · ")
    }
}

private fun List<String>.subtitleLanguageBadgePrefix(): String =
    take(2).joinToString("/") { language -> language.uppercase(Locale.ROOT) }

internal fun MediaEntry.cardYearLabel(presentation: MediaPresentation? = null): String? =
    (presentation ?: mediaPresentation()).year?.takeIf { it > 0 }?.toString()
        ?: releaseYearRegex.find(releaseDate)?.value

internal enum class ArtworkShapeHint {
    Poster,
    Landscape,
    Logo,
    Unknown,
}

internal fun String.artworkShapeHint(): ArtworkShapeHint {
    val value = lowercase(Locale.ROOT)
    val tokens = value
        .split('/', '\\', '?', '&', '=', '_', '-', '.', ' ')
        .filter(String::isNotBlank)
    return when {
        landscapeArtworkPhrases.any { it in value } -> ArtworkShapeHint.Landscape
        tokens.any { it in strongLandscapeArtworkTokens } -> ArtworkShapeHint.Landscape
        tokens.any { it in posterArtworkTokens } -> ArtworkShapeHint.Poster
        logoArtworkPhrases.any { it in value } -> ArtworkShapeHint.Logo
        tokens.any { it in logoArtworkTokens } -> ArtworkShapeHint.Logo
        tokens.any { it in landscapeArtworkTokens } -> ArtworkShapeHint.Landscape
        else -> ArtworkShapeHint.Unknown
    }
}

private fun ContentType.cardSubtitleFallback(): String =
    when (this) {
        ContentType.LIVE -> "Live TV"
        ContentType.MOVIE -> "Movie"
        ContentType.SERIES -> "Series"
        ContentType.EPISODE -> "Episode"
    }

@Composable
private fun BoxScope.MediaCardArtworkOverlay(
    entry: MediaEntry,
    program: Program?,
    showChannelBadge: Boolean,
    badgeLabel: String? = null,
    capabilityBadgeLabel: String? = null,
    qualityBadgeLabel: String? = null,
) {
    Row(
        modifier = Modifier
            .align(Alignment.TopStart)
            .fillMaxWidth()
            .padding(8.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        badgeLabel?.takeIf(String::isNotBlank)?.let { label ->
            val vip = label.equals(VIP_BADGE_LABEL, ignoreCase = true)
            Surface(
                modifier = Modifier.testTag(
                    if (vip) MediaCardTestTags.VipBadge else MediaCardTestTags.ContinuationBadge,
                ),
                shape = RoundedCornerShape(if (vip) 6.dp else 20.dp),
                color = if (vip) VipBadgeBackground.copy(alpha = .9f) else {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = .94f)
                },
                contentColor = if (vip) VipBadgeAccent else MaterialTheme.colorScheme.onPrimaryContainer,
                border = if (vip) BorderStroke(1.dp, VipBadgeAccent.copy(alpha = .62f)) else null,
            ) {
                Text(
                    label,
                    modifier = Modifier.padding(
                        horizontal = if (vip) 8.dp else 9.dp,
                        vertical = if (vip) 3.dp else 4.dp,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (vip) FontWeight.SemiBold else FontWeight.Bold,
                )
            }
        }
        capabilityBadgeLabel
            ?.takeIf(String::isNotBlank)
            ?.takeIf { badgeLabel.isNullOrBlank() }
            ?.let { label ->
                Surface(
                    modifier = Modifier.testTag(MediaCardTestTags.SubtitleCapabilityBadge),
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = .74f),
                    contentColor = Color.White,
                ) {
                    Text(
                        label,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        if (showChannelBadge && entry.isLive) {
            entry.channelNumber?.let { number ->
                Surface(
                    modifier = Modifier.testTag(MediaCardTestTags.ChannelBadge),
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = .74f),
                    contentColor = Color.White,
                ) {
                    Text(
                        number.toString(),
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        qualityBadgeLabel?.takeIf(String::isNotBlank)?.let { label ->
            Surface(
                modifier = Modifier.testTag(MediaCardTestTags.VideoQualityBadge),
                shape = RoundedCornerShape(5.dp),
                color = ArtworkLabelScrim,
                contentColor = Color.White,
                border = BorderStroke(1.dp, Color.White.copy(alpha = .28f)),
            ) {
                Text(
                    label,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        if (entry.locked) MediaStatusBadge(Icons.Rounded.Lock, MaterialTheme.colorScheme.error)
        if (entry.favorite) MediaStatusBadge(Icons.Rounded.Favorite, MaterialTheme.colorScheme.primary)
    }
    if (entry.isLive && program != null) {
        MediaProgressBar(
            progress = program.progress(),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .height(3.dp)
                .testTag(MediaCardTestTags.ProgramProgress),
        )
    } else {
        entry.resumeProgress()?.let { progress ->
            MediaProgressBar(
                progress = progress,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(3.dp)
                    .testTag(MediaCardTestTags.ResumeProgress),
            )
        }
    }
}

internal fun MediaEntry.resumeProgress(): Float? {
    if (!hasMeaningfulResumePosition()) return null
    val duration = durationMs?.takeIf { it > 0L } ?: return null
    return (resumePositionMs.toFloat() / duration).coerceIn(0f, 1f)
}

@Composable
private fun MediaStatusBadge(icon: ImageVector, tint: Color) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color.Black.copy(alpha = .68f),
        contentColor = tint,
    ) {
        Icon(icon, null, Modifier.padding(5.dp).size(16.dp), tint = tint)
    }
}

@Composable
fun ChannelLogo(channel: MediaEntry, modifier: Modifier = Modifier) {
    val headers = remember(channel.logoUrl, channel.headers, channel.streamUrl) {
        artworkHeadersForRequest(channel.logoUrl, channel.headers, channel.streamUrl)
    }
    LoadableArtwork(
        model = channel.logoUrl,
        contentDescription = null,
        modifier = modifier.clip(RoundedCornerShape(8.dp)),
        contentScale = ContentScale.Fit,
        headers = headers,
        fallback = {
            CompactArtworkFallback(
                label = channel.artworkFallbackLabel(),
                icon = Icons.Rounded.Tv,
                testTag = MediaCardTestTags.ChannelLogoFallback,
                accent = MaterialTheme.colorScheme.primary,
                modifier = Modifier.matchParentSize(),
            )
        },
    )
}

/**
 * A logo fitted inside its frame. Nothing is drawn while it loads; [failed] replaces it when no
 * image can be read, so a missing logo never flashes a placeholder over one that is on its way.
 */
@Composable
internal fun FittedLogoArtwork(
    model: String,
    headers: Map<String, String>,
    modifier: Modifier = Modifier,
    imageModifier: Modifier = Modifier.fillMaxSize(),
    failed: @Composable BoxScope.() -> Unit,
) {
    LoadableArtwork(
        model = model,
        contentDescription = null,
        modifier = modifier,
        imageModifier = imageModifier,
        contentScale = ContentScale.Fit,
        headers = headers,
        fallback = { if (model.isBlank()) failed() },
        failedFallback = failed,
    )
}

@Composable
fun MediaBackdrop(
    entry: MediaEntry,
    modifier: Modifier = Modifier,
    showFallbackMonogram: Boolean = false,
    preferPlaybackThumbnail: Boolean = false,
) {
    val artwork = remember(entry) { entry.backdropArtwork() }
    val backupShape = artwork.backupModel.artworkShapeHint()
    val backupLogoOnly = backupShape == ArtworkShapeHint.Logo
    val backupFitInFrame = backupLogoOnly || backupShape == ArtworkShapeHint.Landscape
    val headers = remember(artwork.model, entry.headers, entry.streamUrl) {
        artworkHeadersForRequest(artwork.model, entry.headers, entry.streamUrl)
    }
    val backupHeaders = remember(artwork.backupModel, entry.headers, entry.streamUrl) {
        artworkHeadersForRequest(artwork.backupModel, entry.headers, entry.streamUrl)
    }

    LoadableArtwork(
        // Saved frames belong to Details; browsing keeps the title's artwork.
        preferredModel = if (preferPlaybackThumbnail) rememberPlaybackThumbnail(entry) else "",
        model = artwork.model,
        contentDescription = null,
        modifier = modifier.testTag(MediaCardTestTags.BackdropArtwork),
        imageModifier = Modifier.fillMaxSize().padding(if (artwork.logoOnly) 32.dp else 0.dp),
        contentScale = if (artwork.fitInFrame) ContentScale.Fit else ContentScale.Crop,
        headers = headers,
        backupModel = artwork.backupModel,
        backupHeaders = backupHeaders,
        backupImageModifier = Modifier.fillMaxSize().padding(if (backupLogoOnly) 32.dp else 0.dp),
        backupContentScale = if (backupFitInFrame) ContentScale.Fit else ContentScale.Crop,
        fallback = { BackdropArtworkFallback(entry, Modifier.matchParentSize(), showFallbackMonogram) },
    )
}

/**
 * Posters for neighboring titles, landscape art for the selected title, and channel logos on a light
 * plate. [titleOnFailure] names the title beside the initials of a failed or missing image, for a
 * card that shows its title nowhere else.
 */
@Composable
internal fun TvBrowseArtwork(
    entry: MediaEntry,
    featured: Boolean,
    modifier: Modifier = Modifier,
    displayTitle: String? = null,
    titleOnFailure: Boolean = false,
) {
    val artwork = remember(entry, featured) {
        if (featured) entry.backdropArtwork() else entry.cardArtwork()
    }
    val posterFallback = featured && !entry.isLive && entry.backdropUrl.isBlank()
    val fit = entry.isLive || artwork.fitInFrame || posterFallback
    val backupFit = entry.isLive || featured || artwork.backupModel.artworkShapeHint() == ArtworkShapeHint.Landscape
    val headers = remember(artwork.model, entry.headers, entry.streamUrl) {
        artworkHeadersForRequest(artwork.model, entry.headers, entry.streamUrl)
    }
    val backupHeaders = remember(artwork.backupModel, entry.headers, entry.streamUrl) {
        artworkHeadersForRequest(artwork.backupModel, entry.headers, entry.streamUrl)
    }
    val logo = entry.isLive || artwork.logoOnly
    // Every channel sits on the same neutral card, its logo on a light plate (as on Live TV). A
    // tile tinted with each logo's own colour turned live rows into random grey, black and red.
    val logoPlate = entry.isLive && artwork.logoOnly
    LoadableArtwork(
        model = artwork.model,
        contentDescription = null,
        modifier = if (entry.isLive) {
            modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
        } else {
            modifier.background(tvBrowseArtworkSurface())
        },
        imageModifier = if (logoPlate) {
            Modifier
                .fillMaxSize()
                .wrapContentSize()
                .fillMaxWidth(if (featured) .5f else .78f)
                .aspectRatio(16f / 9f)
                .clip(TvBrowseLogoPlateShape)
                // TV is always dark, so this is a light plate, as on Live TV.
                .background(MaterialTheme.colorScheme.inverseSurface)
                .padding(horizontal = if (featured) 20.dp else 12.dp, vertical = if (featured) 12.dp else 8.dp)
        } else {
            Modifier.fillMaxSize().padding(if (logo) tvBrowseLogoPadding(featured) else 0.dp)
        },
        contentScale = if (fit) ContentScale.Fit else ContentScale.Crop,
        headers = headers,
        backupModel = artwork.backupModel,
        backupHeaders = backupHeaders,
        backupContentScale = if (backupFit) ContentScale.Fit else ContentScale.Crop,
        // Channel logos are often small square sources. A bounded enlargement keeps them legible
        // at couch distance instead of drawing them at intrinsic size in a large empty card.
        maximumUpscale = if (logo) TV_BROWSE_LOGO_MAXIMUM_UPSCALE else null,
        // A portrait poster in a wide selected frame, or a title's logo, sits on a soft wash of its
        // own colors instead of flat grey bars. Logos use a coarser sample: their lettering would
        // otherwise remain recognizable as blocks in the enlarged wash.
        ambientFill = when {
            !fit || entry.isLive -> null
            logo -> AmbientArtworkFill.Logo
            else -> AmbientArtworkFill.Artwork
        },
        // While artwork loads, only the plain card shows: initials in every tile read as a row of
        // codes until the posters arrive. A match card without artwork keeps its scoreboard.
        fallback = {
            if (entry.metadata[FIXTURE_ARTWORK_HOME] != null) BackdropArtworkFallback(entry, Modifier.matchParentSize())
        },
        failedFallback = {
            BackdropArtworkFallback(
                entry = entry,
                modifier = Modifier.matchParentSize(),
                showMonogram = true,
                displayTitle = displayTitle,
                showTitle = titleOnFailure,
            )
        },
    )
}

/** Live TV's logo plate: logos come in every shape and colour, and a light plate frames them alike. */
private val TvBrowseLogoPlateShape = RoundedCornerShape(10.dp)

@Composable
private fun tvBrowseArtworkSurface(): Brush {
    val colors = MaterialTheme.colorScheme
    return Brush.linearGradient(listOf(colors.surfaceVariant, colors.surface))
}

private fun tvBrowseLogoPadding(featured: Boolean): Dp = if (featured) 36.dp else 22.dp

internal const val TV_BROWSE_LOGO_MAXIMUM_UPSCALE = 2.5f

/** Color sample upscaled behind letterboxed artwork, and the scrim that keeps it secondary. */
internal enum class AmbientArtworkFill(val sampleWidth: Int, val sampleHeight: Int, val scrimAlpha: Float) {
    Artwork(sampleWidth = 8, sampleHeight = 12, scrimAlpha = .42f),
    // One averaged color: a coarser grid still showed blocks behind large channel logos.
    Logo(sampleWidth = 1, sampleHeight = 1, scrimAlpha = .55f),
}

/** Fits content without enlarging it beyond [maximum], which preserves small sources' legibility. */
internal class BoundedUpscaleFit(private val maximum: Float) : ContentScale {
    override fun computeScaleFactor(srcSize: Size, dstSize: Size): androidx.compose.ui.layout.ScaleFactor {
        if (srcSize.width <= 0f || srcSize.height <= 0f) return androidx.compose.ui.layout.ScaleFactor(1f, 1f)
        val fit = minOf(dstSize.width / srcSize.width, dstSize.height / srcSize.height)
        val scale = minOf(fit, maximum)
        return androidx.compose.ui.layout.ScaleFactor(scale, scale)
    }
}

/**
 * Draws a heavily downsampled copy of [key] across the frame. Bilinear upscaling of a tiny
 * bitmap gives a blur-like color wash on every supported API level, including Fire OS API 30
 * where RenderEffect blur is unavailable. The full source stays in Coil's disk cache.
 */
@Composable
private fun BoxScope.AmbientArtworkFill(key: ArtworkRequestKey, fill: AmbientArtworkFill) {
    val context = LocalContext.current
    val request = remember(context, key, fill) {
        ImageRequest.Builder(context).apply {
            data(key.model)
            memoryCacheKey("${key.cacheKey}#ambient-${fill.sampleWidth}x${fill.sampleHeight}")
            diskCacheKey(key.cacheKey)
            size(fill.sampleWidth, fill.sampleHeight)
            precision(coil3.size.Precision.EXACT)
            key.headers.toArtworkNetworkHeaders()?.let { httpHeaders(it) }
        }.build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = Modifier.matchParentSize(),
        contentScale = ContentScale.Crop,
        filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
    )
    Box(
        Modifier
            .matchParentSize()
            .background(Color.Black.copy(alpha = fill.scrimAlpha)),
    )
}

/** A full-screen backdrop must never look like another small card floating behind the shelves. */
@Composable
private fun BackdropArtworkFallback(
    entry: MediaEntry,
    modifier: Modifier = Modifier,
    showMonogram: Boolean = false,
    displayTitle: String? = null,
    showTitle: Boolean = false,
) {
    val colorScheme = MaterialTheme.colorScheme
    val accent = when (entry.type) {
        ContentType.LIVE -> colorScheme.primary
        ContentType.MOVIE -> colorScheme.tertiary
        else -> colorScheme.secondary
    }
    BoxWithConstraints(
        modifier
            .testTag(MediaCardTestTags.ArtworkFallback)
            .background(
                Brush.linearGradient(
                    listOf(
                        colorScheme.surfaceVariant,
                        accent.copy(alpha = .18f),
                        colorScheme.background,
                    ),
                ),
            ),
    ) {
        val fixtureHome = entry.metadata[FIXTURE_ARTWORK_HOME]
        if (fixtureHome != null) {
            FixtureScoreboardArtwork(entry, fixtureHome, compact = maxWidth < 300.dp)
        } else if (showMonogram) {
            Text(
                entry.artworkFallbackLabel(displayTitle).uppercase(Locale.ROOT),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 30.dp)
                    .testTag(MediaCardTestTags.BackdropMonogram),
                style = if (maxHeight < 120.dp || maxWidth < 220.dp || showTitle) {
                    MaterialTheme.typography.headlineLarge
                } else {
                    MaterialTheme.typography.displayLarge
                },
                fontWeight = FontWeight.Black,
                color = accent.copy(alpha = .5f),
                maxLines = 1,
            )
            if (showTitle) {
                Text(
                    displayTitle ?: entry.mediaPresentation().displayTitle,
                    modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
                    color = colorScheme.onSurface,
                    style = MaterialTheme.typography.mediaCardTitle,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A match card without artwork: competition, status and the score or kickoff time. */
@Composable
private fun BoxScope.FixtureScoreboardArtwork(entry: MediaEntry, home: String, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val away = entry.metadata[FIXTURE_ARTWORK_AWAY].orEmpty()
    val competition = entry.metadata[FIXTURE_ARTWORK_COMPETITION].orEmpty()
    val score = entry.metadata[FIXTURE_ARTWORK_SCORE]
    val state = entry.metadata[FIXTURE_ARTWORK_STATE].orEmpty()
    val live = entry.metadata[FIXTURE_ARTWORK_LIVE] == "true"
    val centerLabel = score ?: state
    // An upcoming match already shows its kickoff time in the middle; a "Kickoff" pill on every
    // card only repeated it. The pill is kept for live and finished matches.
    val statePill: @Composable () -> Unit = {
        when {
            // The match clock, when known; a live state without one is just "LIVE".
            live -> LiveBadge(detail = state.takeIf { score != null && !it.equals("LIVE", ignoreCase = true) })
            score != null -> StatusPill(state, StatusPillKind.Scrim)
            else -> {}
        }
    }
    if (compact) {
        // The trailing card already names both teams at the bottom of a poster-sized card.
        Column(
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            statePill()
            Text(
                centerLabel,
                style = if (score != null) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = if (score != null) colors.onSurface else colors.primary,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                competition,
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        return
    }
    Row(
        modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        statePill()
        Spacer(Modifier.weight(1f))
        Text(
            competition,
            modifier = Modifier.padding(start = 12.dp),
            style = MaterialTheme.typography.labelLarge,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Row(
        modifier = Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            home,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            centerLabel,
            style = if (score != null) MaterialTheme.typography.displaySmall else MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = if (score != null) colors.onSurface else colors.primary,
            maxLines = 1,
        )
        Text(
            away,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Start,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EpisodeThumbnail(episode: Episode, series: MediaEntry, modifier: Modifier = Modifier) {
    val artwork = remember(episode, series) { episode.thumbnailArtwork(series) }
    val headers = remember(artwork.model, artwork.headers, artwork.sourceUrl) {
        artworkHeadersForRequest(artwork.model, artwork.headers, artwork.sourceUrl)
    }
    val backupHeaders = remember(artwork.backupModel, artwork.backupHeaders, artwork.backupSourceUrl) {
        artworkHeadersForRequest(artwork.backupModel, artwork.backupHeaders, artwork.backupSourceUrl)
    }
    LoadableArtwork(
        preferredModel = rememberPlaybackThumbnail(series, episode),
        model = artwork.model,
        contentDescription = null,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        imageModifier = Modifier.fillMaxSize().padding(if (artwork.logoOnly) 12.dp else 0.dp),
        contentScale = if (artwork.fitInFrame) ContentScale.Fit else ContentScale.Crop,
        headers = headers,
        backupModel = artwork.backupModel,
        backupHeaders = backupHeaders,
        backupImageModifier = Modifier.fillMaxSize().padding(if (artwork.backupLogoOnly) 12.dp else 0.dp),
        backupContentScale = if (artwork.backupFitInFrame) ContentScale.Fit else ContentScale.Crop,
        fallback = {
            CompactArtworkFallback(
                label = episode.thumbnailFallbackLabel(),
                icon = Icons.Rounded.VideoLibrary,
                testTag = MediaCardTestTags.EpisodeThumbnailFallback,
                accent = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.matchParentSize(),
            )
        },
    )
}

internal data class EpisodeThumbnailArtwork(
    val model: String,
    val headers: Map<String, String>,
    val sourceUrl: String,
    val logoOnly: Boolean,
    val fitInFrame: Boolean = logoOnly,
    val backupModel: String = "",
    val backupHeaders: Map<String, String> = emptyMap(),
    val backupSourceUrl: String = "",
    val backupLogoOnly: Boolean = false,
    val backupFitInFrame: Boolean = backupLogoOnly,
)

internal fun Episode.thumbnailArtwork(series: MediaEntry): EpisodeThumbnailArtwork {
    val episodeImage = UrlTools.cleanArtworkUrl(imageUrl)
    val seriesBackdrop = UrlTools.cleanArtworkUrl(series.backdropUrl)
    val seriesLogo = UrlTools.cleanArtworkUrl(series.logoUrl)
    val seriesBackupModel = seriesBackdrop.ifBlank { seriesLogo }
    val seriesBackupLogoOnly = seriesBackdrop.isBlank() && seriesLogo.isNotBlank()
    if (episodeImage.isNotBlank()) {
        val episodeImageShape = episodeImage.artworkShapeHint()
        if (episodeImageShape != ArtworkShapeHint.Logo) {
            return EpisodeThumbnailArtwork(
                model = episodeImage,
                headers = headers,
                sourceUrl = streamUrl,
                logoOnly = false,
                fitInFrame = episodeImageShape == ArtworkShapeHint.Poster,
                backupModel = seriesBackupModel,
                backupHeaders = series.headers,
                backupSourceUrl = series.streamUrl,
                backupLogoOnly = seriesBackupLogoOnly,
                backupFitInFrame = seriesBackupLogoOnly,
            )
        }
    }
    if (seriesBackdrop.isNotBlank()) {
        val backupModel = episodeImage.ifBlank { seriesLogo }
        val backupFromSeriesLogo = episodeImage.isBlank() && seriesLogo.isNotBlank()
        return EpisodeThumbnailArtwork(
            model = seriesBackdrop,
            headers = series.headers,
            sourceUrl = series.streamUrl,
            logoOnly = false,
            backupModel = backupModel,
            backupHeaders = if (backupFromSeriesLogo) series.headers else headers,
            backupSourceUrl = if (backupFromSeriesLogo) series.streamUrl else streamUrl,
            backupLogoOnly = backupModel.isNotBlank(),
            backupFitInFrame = backupModel.isNotBlank(),
        )
    }
    if (episodeImage.isNotBlank()) {
        return EpisodeThumbnailArtwork(
            model = episodeImage,
            headers = headers,
            sourceUrl = streamUrl,
            logoOnly = true,
            fitInFrame = true,
            backupModel = seriesLogo,
            backupHeaders = series.headers,
            backupSourceUrl = series.streamUrl,
            backupLogoOnly = seriesLogo.isNotBlank(),
            backupFitInFrame = seriesLogo.isNotBlank(),
        )
    }
    return EpisodeThumbnailArtwork(model = seriesLogo, headers = series.headers, sourceUrl = series.streamUrl, logoOnly = seriesLogo.isNotBlank())
}

/**
 * A TV series Details still requested at the size the caller chose (no automatic upgrade). A
 * missing or failed still shows the series backdrop with the episode number, never the portrait
 * poster, so rows and the viewer keep their geometry. While the still loads, only a light
 * labelled surface is drawn.
 */
@Composable
internal fun SeriesEpisodeStill(
    episode: Episode?,
    series: MediaEntry,
    stillUrl: String,
    label: String,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    val backdrop = remember(series.backdropUrl) { UrlTools.cleanArtworkUrl(series.backdropUrl) }
    val frame = modifier
        .clip(RoundedCornerShape(if (large) 12.dp else 8.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant)
    val savedFrame = if (episode != null) rememberPlaybackThumbnail(series, episode) else ""
    if (stillUrl.isBlank() && savedFrame.isBlank()) {
        EpisodeBackdropFallback(series, backdrop, label, frame, large)
        return
    }
    val shape = remember(stillUrl) { stillUrl.artworkShapeHint() }
    val headers = remember(stillUrl, episode?.headers, episode?.streamUrl) {
        artworkHeadersForRequest(stillUrl, episode?.headers.orEmpty(), episode?.streamUrl.orEmpty())
    }
    LoadableArtwork(
        preferredModel = savedFrame,
        model = stillUrl,
        contentDescription = null,
        modifier = frame,
        imageModifier = Modifier.fillMaxSize().padding(if (shape == ArtworkShapeHint.Logo) 12.dp else 0.dp),
        contentScale = if (shape == ArtworkShapeHint.Poster || shape == ArtworkShapeHint.Logo) ContentScale.Fit else ContentScale.Crop,
        headers = headers,
        upgradeRemote = false,
        fillWhenUndersized = large,
        fallback = { EpisodeStillLabel(label, large, Modifier.matchParentSize()) },
        failedFallback = { EpisodeBackdropFallback(series, backdrop, label, Modifier.matchParentSize(), large) },
    )
}

@Composable
private fun EpisodeBackdropFallback(
    series: MediaEntry,
    backdrop: String,
    label: String,
    modifier: Modifier,
    large: Boolean,
) {
    Box(modifier.testTag(DetailsTestTags.EpisodeStillFallback)) {
        if (backdrop.isNotBlank()) {
            val headers = remember(backdrop, series.headers, series.streamUrl) {
                artworkHeadersForRequest(backdrop, series.headers, series.streamUrl)
            }
            LoadableArtwork(
                model = backdrop,
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.Crop,
                headers = headers,
                upgradeRemote = large,
                fallback = {},
            )
            Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .46f)))
        }
        EpisodeStillLabel(label, large, Modifier.matchParentSize())
    }
}

@Composable
private fun EpisodeStillLabel(label: String, large: Boolean, modifier: Modifier) {
    Box(
        modifier.background(
            Brush.linearGradient(
                listOf(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .35f), Color.Transparent),
            ),
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (label.isNotBlank()) {
            Text(
                label,
                style = if (large) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Black,
                color = Color.White.copy(alpha = .88f),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun LoadableArtwork(
    model: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    imageModifier: Modifier = Modifier.fillMaxSize(),
    contentScale: ContentScale,
    headers: Map<String, String> = emptyMap(),
    preferredModel: String = "",
    backupModel: String = "",
    backupHeaders: Map<String, String> = emptyMap(),
    backupImageModifier: Modifier = imageModifier,
    backupContentScale: ContentScale = contentScale,
    maximumUpscale: Float? = null,
    ambientFill: AmbientArtworkFill? = null,
    // Callers that already chose a sized rendition (TV series stills) keep exactly that request.
    upgradeRemote: Boolean = true,
    // A frame that must stay filled (the TV series viewer) scales a small source up instead.
    fillWhenUndersized: Boolean = false,
    fallback: @Composable BoxScope.() -> Unit,
    // Shown instead of [fallback] once every candidate failed; [fallback] covers loading.
    failedFallback: (@Composable BoxScope.() -> Unit)? = null,
    overlay: @Composable BoxScope.(fallbackVisible: Boolean) -> Unit = {},
) {
    var frameSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    // The last image shown at this call site remains visible while a replacement model loads,
    // e.g. while a selected card swaps its poster for a landscape backdrop.
    var lastLoadedCacheKey by remember { mutableStateOf<String?>(null) }
    val upgradeWidth = if (upgradeRemote) frameSize.width else 0
    val candidates = remember(model, backupModel, preferredModel, headers, backupHeaders, imageModifier, backupImageModifier, contentScale, backupContentScale, upgradeWidth) {
        buildList {
            if (preferredModel.isNotBlank()) add(ArtworkCandidate(artworkRequestKey(preferredModel, emptyMap()), Modifier.fillMaxSize(), ContentScale.Crop))
            fun remote(url: String, requestHeaders: Map<String, String>, imageLayout: Modifier, scale: ContentScale) {
                if (url.isBlank()) return
                val upgraded = if (upgradeRemote) highResolutionArtworkUrl(url, (upgradeWidth * 1.25f).toInt()) else url
                add(ArtworkCandidate(artworkRequestKey(upgraded, requestHeaders), imageLayout, scale))
                if (upgraded != url) add(ArtworkCandidate(artworkRequestKey(url, requestHeaders), imageLayout, scale))
            }
            remote(model, headers, imageModifier, contentScale)
            remote(backupModel, backupHeaders, backupImageModifier, backupContentScale)
        }.filter { it.key.model.isNotBlank() }.distinctBy { it.key }
    }
    var rejected by remember(candidates) { mutableStateOf(emptySet<ArtworkRequestKey>()) }
    var smallFallback by remember(candidates) { mutableStateOf<Pair<ArtworkCandidate, Long>?>(null) }
    val candidate = candidates.firstOrNull { it.key !in rejected } ?: smallFallback?.first
    val requestKey = candidate?.key
    var loaded by remember(requestKey) { mutableStateOf(false) }
    var undersized by remember(requestKey) { mutableStateOf(false) }
    var imageSize by remember(requestKey) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var decodedSize by remember(requestKey) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    LaunchedEffect(requestKey, decodedSize, imageSize, candidates, rejected) {
        if (candidate == null || decodedSize.width <= 0 || imageSize.width <= 0) return@LaunchedEffect
        val small = artworkNeedsLargerSource(decodedSize.width, decodedSize.height,
            imageSize.width, imageSize.height, candidate.scale == ContentScale.Crop)
        undersized = small
        if (small && candidates.any { it.key != requestKey && it.key !in rejected }) {
            val pixels = decodedSize.width.toLong() * decodedSize.height
            if (pixels > (smallFallback?.second ?: 0L)) smallFallback = candidate to pixels
            rejected = rejected + candidate.key
        }
    }
    val context = LocalContext.current
    val imageModel = remember(context, requestKey) {
        requestKey?.let { key ->
            ImageRequest.Builder(context).apply {
                data(key.model)
                memoryCacheKey(key.cacheKey)
                diskCacheKey(key.cacheKey)
                lastLoadedCacheKey?.takeIf { it != key.cacheKey }?.let { previous ->
                    placeholderMemoryCacheKey(previous)
                    crossfade(ARTWORK_REPLACEMENT_CROSSFADE_MILLIS)
                }
                key.headers.toArtworkNetworkHeaders()?.let { httpHeaders(it) }
            }.build()
        }
    }
    Box(modifier.onSizeChanged { frameSize = it }) {
        val replacing = lastLoadedCacheKey != null && lastLoadedCacheKey != requestKey?.cacheKey
        val fallbackVisible = !loaded || candidate == null
        if (fallbackVisible && (!replacing || candidate == null)) {
            if (candidate == null && failedFallback != null) failedFallback() else fallback()
        }
        if (ambientFill != null && candidate != null && loaded) AmbientArtworkFill(candidate.key, ambientFill)
        if (candidate != null) {
            val scale = when {
                maximumUpscale != null && candidate.scale == ContentScale.Fit -> BoundedUpscaleFit(maximumUpscale)
                undersized && !fillWhenUndersized -> ContentScale.Inside
                else -> candidate.scale
            }
            AsyncImage(
                model = imageModel,
                contentDescription = contentDescription,
                modifier = candidate.modifier.onSizeChanged { imageSize = it },
                contentScale = scale,
                onSuccess = { state ->
                    decodedSize = androidx.compose.ui.unit.IntSize(state.result.image.width, state.result.image.height)
                    loaded = true
                    lastLoadedCacheKey = candidate.key.cacheKey
                },
                onError = {
                    if (smallFallback?.first?.key == candidate.key) smallFallback = null
                    rejected = rejected + candidate.key
                },
            )
        }
        overlay(fallbackVisible)
    }
}

private data class ArtworkCandidate(val key: ArtworkRequestKey, val modifier: Modifier, val scale: ContentScale)

private const val ARTWORK_REPLACEMENT_CROSSFADE_MILLIS = 160

internal fun shouldShowArtworkFallback(model: String, loaded: Boolean, failed: Boolean): Boolean =
    model.isBlank() || !loaded || failed

@Composable
private fun ArtworkFallback(entry: MediaEntry, displayTitle: String, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val accent = when (entry.type) {
        ContentType.LIVE -> colorScheme.primary
        ContentType.MOVIE -> colorScheme.tertiary
        else -> colorScheme.secondary
    }
    BoxWithConstraints(
        modifier
            .testTag(MediaCardTestTags.ArtworkFallback)
            .background(
                Brush.linearGradient(
                    listOf(
                        colorScheme.surfaceVariant,
                        accent.copy(alpha = .26f),
                        colorScheme.surfaceVariant.copy(alpha = .88f),
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        val layout = artworkFallbackLayout(maxWidth, maxHeight)
        Surface(
            shape = RoundedCornerShape(layout.cornerRadius),
            color = colorScheme.surface.copy(alpha = .84f),
            border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = .28f)),
        ) {
            Column(
                Modifier.padding(horizontal = layout.horizontalPadding, vertical = layout.verticalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(layout.spacing),
            ) {
                Icon(
                    imageVector = when (entry.type) {
                        ContentType.LIVE -> Icons.Rounded.Tv
                        ContentType.MOVIE -> Icons.Rounded.Movie
                        else -> Icons.Rounded.VideoLibrary
                    },
                    contentDescription = null,
                    modifier = Modifier.size(layout.iconSize),
                    tint = accent,
                )
                Text(
                    entry.artworkFallbackLabel(displayTitle),
                    style = if (layout.tiny) {
                        MaterialTheme.typography.labelMedium
                    } else {
                        MaterialTheme.typography.mediaArtworkFallback
                    },
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal data class ArtworkFallbackLayout(
    val iconSize: Dp,
    val horizontalPadding: Dp,
    val verticalPadding: Dp,
    val spacing: Dp,
    val cornerRadius: Dp,
    val tiny: Boolean,
)

internal fun artworkFallbackLayout(maxWidth: Dp, maxHeight: Dp): ArtworkFallbackLayout =
    when {
        maxWidth < 128.dp || maxHeight < 96.dp -> ArtworkFallbackLayout(
            iconSize = 20.dp,
            horizontalPadding = 8.dp,
            verticalPadding = 6.dp,
            spacing = 2.dp,
            cornerRadius = 10.dp,
            tiny = true,
        )
        maxWidth < 180.dp || maxHeight < 150.dp -> ArtworkFallbackLayout(
            iconSize = 28.dp,
            horizontalPadding = 14.dp,
            verticalPadding = 10.dp,
            spacing = 5.dp,
            cornerRadius = 14.dp,
            tiny = false,
        )
        else -> ArtworkFallbackLayout(
            iconSize = 36.dp,
            horizontalPadding = 20.dp,
            verticalPadding = 16.dp,
            spacing = 8.dp,
            cornerRadius = 18.dp,
            tiny = false,
        )
    }

@Composable
private fun CompactArtworkFallback(label: String, icon: ImageVector, testTag: String, accent: Color, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    BoxWithConstraints(
        modifier
            .testTag(testTag)
            .background(
                Brush.linearGradient(
                    listOf(
                        colorScheme.surfaceVariant,
                        accent.copy(alpha = .18f),
                        colorScheme.surfaceVariant.copy(alpha = .9f),
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        val layout = compactArtworkFallbackLayout(maxWidth, maxHeight)
        Surface(
            shape = RoundedCornerShape(layout.cornerRadius),
            color = colorScheme.surface.copy(alpha = .82f),
            border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = .24f)),
        ) {
            Column(
                Modifier.padding(horizontal = layout.horizontalPadding, vertical = layout.verticalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(layout.spacing),
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(layout.iconSize), tint = accent)
                Text(
                    label,
                    style = if (layout.tiny) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal data class CompactArtworkFallbackLayout(
    val iconSize: Dp,
    val horizontalPadding: Dp,
    val verticalPadding: Dp,
    val spacing: Dp,
    val cornerRadius: Dp,
    val tiny: Boolean,
)

internal fun compactArtworkFallbackLayout(maxWidth: Dp, maxHeight: Dp): CompactArtworkFallbackLayout =
    when {
        maxWidth < 60.dp || maxHeight < 60.dp -> CompactArtworkFallbackLayout(
            iconSize = 14.dp,
            horizontalPadding = 6.dp,
            verticalPadding = 4.dp,
            spacing = 1.dp,
            cornerRadius = 8.dp,
            tiny = true,
        )
        maxWidth < 96.dp || maxHeight < 78.dp -> CompactArtworkFallbackLayout(
            iconSize = 16.dp,
            horizontalPadding = 8.dp,
            verticalPadding = 5.dp,
            spacing = 2.dp,
            cornerRadius = 10.dp,
            tiny = true,
        )
        else -> CompactArtworkFallbackLayout(
            iconSize = 18.dp,
            horizontalPadding = 10.dp,
            verticalPadding = 7.dp,
            spacing = 4.dp,
            cornerRadius = 12.dp,
            tiny = false,
        )
    }

@Composable
fun SectionTitle(title: String, subtitle: String = "", action: (@Composable () -> Unit)? = null) {
    val textLines = if (LocalDensity.current.fontScale >= 1.5f) 2 else 1
    val deviceClass = LocalAppDeviceClass.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = sectionTitleHorizontalPadding(deviceClass), vertical = 10.dp)
            .testTag(SectionTitleTestTags.Container),
        verticalAlignment = Alignment.Bottom,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                modifier = Modifier
                    .semantics { heading() }
                    .testTag(SectionTitleTestTags.Title),
                style = MaterialTheme.typography.mediaScreenTitle,
                fontWeight = FontWeight.SemiBold,
                maxLines = textLines,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    modifier = Modifier.testTag(SectionTitleTestTags.Subtitle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = textLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        action?.invoke()
    }
}

@Composable
fun LoadingPane(label: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator()
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun EmptyState(title: String, body: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    BoxWithConstraints(modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
        // Lazy items have unbounded height. Keep their message viewport finite too, so a lengthy
        // failure cannot push its action several screens below the explanation.
        val contentHeight = if (constraints.hasBoundedHeight) maxHeight else 280.dp
        Column(
            modifier = Modifier.widthIn(max = 560.dp).heightIn(max = contentHeight),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Measure actions first; only the explanation shrinks when the viewport is small.
            // A short empty state still measures to its natural height and stays centered.
            key(title, body) {
                EmptyStateMessage(title, body, Modifier.weight(1f, fill = false))
            }
            action?.invoke()
        }
    }
}

@Composable
private fun EmptyStateMessage(title: String, body: String, modifier: Modifier) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    var consumedScrollKey by remember { mutableStateOf<Key?>(null) }
    val shape = MaterialTheme.shapes.small
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { event ->
                val direction = when (event.key) {
                    Key.DirectionDown -> 1
                    Key.DirectionUp -> -1
                    else -> return@onPreviewKeyEvent false
                }
                if (event.type == KeyEventType.KeyUp) {
                    val consumed = consumedScrollKey == event.key
                    consumedScrollKey = null
                    consumed
                } else if ((direction > 0 && scrollState.canScrollForward) ||
                    (direction < 0 && scrollState.canScrollBackward)
                ) {
                    consumedScrollKey = event.key
                    // Retain overlapping lines even in a short, enlarged-text viewport.
                    val step = (scrollState.viewportSize * .8f).coerceAtLeast(1f)
                    scope.launch { scrollState.scrollBy(direction * step) }
                    true
                } else false
            }
            .semantics(mergeDescendants = true) { }
            .focusable(scrollState.maxValue > 0),
        shape = shape,
        color = Color.Transparent,
        border = BorderStroke(2.dp, if (focused) MaterialTheme.colorScheme.primary else Color.Transparent),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .focusProperties { canFocus = false }
                .verticalScroll(scrollState)
                .padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

fun formatTime(epochMillis: Long): String = formatEpochMillis(clockTimePattern(DeviceClock.uses24Hour), epochMillis)
fun formatDateTime(epochMillis: Long): String =
    formatEpochMillis("EEE, d MMM · " + clockTimePattern(DeviceClock.uses24Hour), epochMillis)
fun formatDuration(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1_000
    val hours = seconds / 3_600
    val minutes = seconds % 3_600 / 60
    return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
}

private data class DateFormatterSlot(
    val locale: Locale,
    val formatter: SimpleDateFormat,
)

private val dateFormatters: ThreadLocal<MutableMap<String, DateFormatterSlot>> =
    object : ThreadLocal<MutableMap<String, DateFormatterSlot>>() {
        override fun initialValue(): MutableMap<String, DateFormatterSlot> = mutableMapOf()
    }

private fun formatEpochMillis(pattern: String, epochMillis: Long): String {
    val locale = Locale.getDefault()
    val cache = dateFormatters.get() ?: mutableMapOf<String, DateFormatterSlot>().also(dateFormatters::set)
    val slot = cache[pattern]
    val formatter = if (slot == null || slot.locale != locale) {
        SimpleDateFormat(pattern, locale).also { cache[pattern] = DateFormatterSlot(locale, it) }
    } else {
        slot.formatter
    }
    return formatter.format(Date(epochMillis))
}

internal fun MediaEntry.artworkFallbackLabel(displayTitle: String? = null): String {
    val title = displayTitle ?: mediaPresentation().displayTitle
    // A provider's channel number ("16190") names nothing a viewer knows; the channel's own
    // letters do, as on Live TV ("BBC News" → "BBC", "Sky Sports Main Event" → "SS").
    if (isLive) return liveTvMonogram(title.withoutArtworkLabelNoise())
    return title.artworkInitials(fallback = type.defaultArtworkFallbackLabel())
}

/** The title's words without quality and codec tags ("[FHD] BBC News" → "BBC News"). */
private fun String.withoutArtworkLabelNoise(): String =
    artworkLabelTokenRegex.findAll(this)
        .map { it.value }
        .filter { token -> token.lowercase(Locale.ROOT) !in ignoredArtworkLabelTokens }
        .joinToString(" ")

internal fun Episode.thumbnailFallbackLabel(): String =
    episodeNumber
        .takeIf { it > 0 }
        ?.let { "E$it" }
        ?: name.artworkInitials(fallback = "EP")

internal fun String.artworkInitials(fallback: String = "TV"): String {
    val tokens = artworkLabelTokenRegex
        .findAll(this)
        .map { it.value }
        .filter { token -> token.lowercase(Locale.ROOT) !in ignoredArtworkLabelTokens }
        .toList()
    return when {
        tokens.isEmpty() -> fallback
        tokens.size == 1 -> tokens.first().take(if (tokens.first().all(Char::isDigit)) 3 else 2)
        else -> tokens.take(2).joinToString("") { it.first().toString() }
    }.uppercase(Locale.ROOT).ifBlank { fallback }
}

private val ignoredArtworkLabelTokens = setOf(
    "4k",
    "8k",
    "uhd",
    "fhd",
    "hd",
    "sd",
    "hdr",
    "hdr10",
    "dv",
    "hevc",
    "h264",
    "h265",
    "x264",
    "x265",
    "1080p",
    "720p",
    "2160p",
    "480p",
    "aac",
    "ac3",
    "atmos",
    "dolby",
)

private val artworkLabelTokenRegex = Regex("[\\p{L}\\p{N}]+")
private val releaseYearRegex = Regex("\\b(?:19|20)\\d{2}\\b")
private val landscapeArtworkPhrases = setOf("fan-art")
private val strongLandscapeArtworkTokens = setOf("backdrop", "background", "fanart", "landscape", "w1280")
private val landscapeArtworkTokens = setOf("still", "stills", "thumb", "thumbnail")
private val posterArtworkTokens = setOf("poster", "posters", "cover", "covers", "portrait", "vertical", "w185", "w342", "w500")
private val logoArtworkPhrases = setOf("clearlogo", "clear-logo")
private val logoArtworkTokens = setOf("logo", "logos", "clearlogo", "logotype")

private fun ContentType.defaultArtworkFallbackLabel(): String =
    when (this) {
        ContentType.LIVE -> "TV"
        ContentType.MOVIE -> "MV"
        ContentType.SERIES -> "SR"
        ContentType.EPISODE -> "EP"
    }
