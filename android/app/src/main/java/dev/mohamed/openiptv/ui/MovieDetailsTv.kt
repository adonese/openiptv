package dev.mohamed.openiptv.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Theaters
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.mediaPresentation

/** Width of the start column on a 960 dp (1080p) TV: Resume, Start over, My list and More on one line. */
private val MOVIE_DETAILS_COLUMN_WIDTH = 440.dp

/** A poster-only title keeps its poster on the end side, on a wash of its colours. */
private const val MOVIE_POSTER_ART_FRACTION = .6f

private val MOVIE_JOURNEY_TARGETS = setOf(SERIES_DETAILS_PRIMARY_FOCUS_KEY)

/**
 * TV movie Details on the model of the series start column. The film's own art fills the page
 * behind a start-side scrim: its backdrop, else its poster on a wash of its colours, never a saved
 * playback frame. Over it: the title, one facts line (year · genres · runtime) with a quality chip
 * only for 4K and above, the synopsis and the lead cast. Play or Resume opens with focus; Start
 * over (once started), My list and More share its line, a caption under them names the focused
 * one, and a bar says what is left. Past its end (92%) the film offers Replay alone.
 * More holds the trailer, the rating, Other versions (when the catalog lists other copies) and
 * About this movie, and each returns focus to More. Other versions opens the series versions
 * panel; picking a copy opens that copy's Details, whose Play or Resume then plays it, and Back
 * returns to the same row. Nothing on the page follows focus.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvMovieDetails(
    entry: MediaEntry,
    onPlay: () -> Unit,
    onPlayFromStart: () -> Unit,
    onToggleFavorite: () -> Unit,
    requestInitialActionFocus: Boolean,
    contentRating: ContentRating?,
    ratingSaving: Boolean,
    onContentRating: ((ContentRating?) -> Unit)?,
    onMessage: (String) -> Unit,
    versions: List<MediaEntry> = emptyList(),
    versionsLoading: Boolean = false,
    versionsError: String? = null,
    versionProviderLabels: Map<Long, String> = emptyMap(),
    onOpenVersion: (MediaEntry) -> Unit = {},
    onRetryVersions: () -> Unit = {},
    versionTrackFacts: Map<String, MeasuredTracks> = emptyMap(),
    subtitleLanguage: String = "",
    onVersionsVisible: (List<String>) -> Unit = {},
    onVersionsHidden: () -> Unit = {},
) {
    val fontScale = LocalDensity.current.fontScale
    val tier = seriesDetailsTextTier(fontScale)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val presentation = remember(entry) { entry.mediaPresentation() }
    val title = presentation.displayTitle
    val facts = remember(entry, presentation) { entry.movieFactsLine(presentation) }
    val quality = remember(entry) { entry.standoutQualityBadgeLabel() }
    val starring = remember(entry) { entry.movieStarringLine() }
    val actionState = remember(entry) { entry.movieDetailsActionState() }
    val onPrimary = if (actionState.primaryFromStart) onPlayFromStart else onPlay
    val canRate = onContentRating != null && entry.canRateInCatalog()
    val moreItems = remember(entry, versions.size) { entry.movieMoreItems(versions.size) }
    val primaryRequester = remember(entry.id) { FocusRequester() }
    val moreRequester = remember(entry.id) { FocusRequester() }

    // Journey restoration: returning from the player lands on Play/Resume again, and returning
    // from another copy's Details reopens Other versions on that copy's row. Any other
    // remembered target no longer exists on this page.
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val pendingJourneyFocus = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    val restoringJourneyFocus = pendingJourneyFocus != null
    var journeyRestoreObserved by rememberSaveable(entry.id) { mutableStateOf(restoringJourneyFocus) }
    LaunchedEffect(restoringJourneyFocus) { if (restoringJourneyFocus) journeyRestoreObserved = true }
    var focusPrimarySignal by remember(entry.id) { mutableIntStateOf(0) }
    var versionsPanelOpen by rememberSaveable(entry.id) { mutableStateOf(false) }
    LaunchedEffect(pendingJourneyFocus, versions) {
        if (pendingJourneyFocus?.startsWith(SERIES_VERSION_FOCUS_PREFIX) == true &&
            versions.any { seriesVersionFocusKey(it.id) == pendingJourneyFocus }
        ) versionsPanelOpen = true
    }
    val availableJourneyTargets = remember(versions) {
        MOVIE_JOURNEY_TARGETS + versions.map { seriesVersionFocusKey(it.id) }
    }
    LaunchedEffect(pendingJourneyFocus, journeyRouteKey, availableJourneyTargets, versionsLoading) {
        val routeKey = journeyRouteKey ?: return@LaunchedEffect
        if (shouldDiscardDetailsJourneyFocus(pendingJourneyFocus, availableJourneyTargets, false, versionsLoading)) {
            journeyState?.fallbackFocusRestore(routeKey, null)
            focusPrimarySignal++
        }
    }
    val requestActionFocus = shouldRequestDetailsInitialActionFocus(
        requested = requestInitialActionFocus,
        restoringJourneyFocus = restoringJourneyFocus,
        journeyRestoreObserved = journeyRestoreObserved,
        seriesStillLoading = false,
    )
    var initialActionFocusHandled by remember(entry.id) { mutableStateOf(false) }
    LaunchedEffect(entry.id, requestActionFocus) {
        if (!requestActionFocus || initialActionFocusHandled) return@LaunchedEffect
        if (requestFocusWithinFrames(primaryRequester)) initialActionFocusHandled = true
    }
    LaunchedEffect(focusPrimarySignal) {
        if (focusPrimarySignal > 0) requestFocusWithinFrames(primaryRequester)
    }

    // More's dialogs return focus to More when they close; so does an action that stays here.
    var moreOpen by remember(entry.id) { mutableStateOf(false) }
    var aboutOpen by rememberSaveable(entry.id) { mutableStateOf(false) }
    var restoreMoreFocus by remember(entry.id) { mutableStateOf(false) }
    RouteModalActiveEffect(moreOpen)
    LaunchedEffect(moreOpen, aboutOpen, versionsPanelOpen, restoreMoreFocus) {
        if (moreOpen || aboutOpen || versionsPanelOpen || !restoreMoreFocus) return@LaunchedEffect
        requestFocusWithinFrames(moreRequester)
        restoreMoreFocus = false
    }
    if (versionsPanelOpen) {
        // Copies' headers are read only while the list is on screen and the app in front; leaving
        // the list, opening a copy or backgrounding the app stops the read in flight.
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val lifecycleState by lifecycle.currentStateFlow.collectAsState()
        val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
        val versionIds = remember(versions) { versions.map(MediaEntry::id) }
        val latestVisible by rememberUpdatedState(onVersionsVisible)
        val latestHidden by rememberUpdatedState(onVersionsHidden)
        DisposableEffect(entry.id, resumed, versionIds) {
            if (resumed) latestVisible(versionIds)
            onDispose { latestHidden() }
        }
        SeriesVersionsPanel(
            source = entry,
            versions = versions,
            loading = versionsLoading,
            error = versionsError,
            providerLabels = versionProviderLabels,
            onOpenVersion = onOpenVersion,
            onRetry = onRetryVersions,
            onDismiss = {
                versionsPanelOpen = false
                restoreMoreFocus = true
            },
            trackFacts = versionTrackFacts,
            preferredLanguage = subtitleLanguage,
        )
    }
    if (aboutOpen) {
        TitleAboutDialog(
            title = title,
            plot = entry.plot,
            emptyPlot = "No description is available for this movie.",
            facts = remember(entry) { entry.movieAboutFacts() },
            dialogTag = DetailsTestTags.MovieAboutDialog,
            textTag = DetailsTestTags.MovieAboutText,
            closeTag = DetailsTestTags.MovieAboutClose,
            onDismiss = {
                aboutOpen = false
                restoreMoreFocus = true
            },
        )
    }
    val rating = onContentRating?.takeIf { canRate }?.let { rate ->
        DetailsRating("Rate this movie", contentRating, ratingSaving, rate)
    }
    val context = LocalContext.current
    val moreActions = moreItems.map { item ->
        when (item) {
            is MovieMoreItem.Trailer -> DetailsMoreAction(
                label = "Trailer",
                icon = Icons.Rounded.Theaters,
                tag = DetailsTestTags.MovieTrailerAction,
                spokenLabel = "Play trailer",
                returnsFocus = true,
            ) {
                if (!context.openExternalVideo(item.url)) onMessage("No app on this device can play the trailer")
            }
            is MovieMoreItem.OtherVersions -> DetailsMoreAction(
                label = otherVersionsActionLabel(item.count),
                icon = Icons.Rounded.Layers,
                tag = DetailsTestTags.OtherVersionsAction,
                spokenLabel = "Other versions, ${item.count}",
                returnsFocus = false,
            ) { versionsPanelOpen = true }
            MovieMoreItem.About -> DetailsMoreAction(
                label = "About this movie",
                icon = Icons.Rounded.Info,
                tag = DetailsTestTags.MovieAboutAction,
                returnsFocus = false,
            ) { aboutOpen = true }
        }
    }

    val background = MaterialTheme.colorScheme.background
    BoxWithConstraints(
        Modifier.fillMaxSize().background(background).detailsPlayKey(onPrimary).testTag(DetailsTestTags.MovieDetails),
    ) {
        val fullBleed = entry.backdropUrl.isNotBlank()
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight()
                .fillMaxWidth(if (fullBleed) 1f else MOVIE_POSTER_ART_FRACTION),
        ) {
            TvBrowseArtwork(
                entry = entry,
                featured = true,
                modifier = Modifier.fillMaxSize().testTag(DetailsTestTags.HeroArtwork),
                displayTitle = title,
            )
            if (!fullBleed) {
                // The poster's wash starts at this box's edge; fade it into the page, not a seam.
                Box(Modifier.matchParentSize().background(startToEndGradient(rtl, 0f to background, .4f to Color.Transparent)))
            }
        }
        Box(
            Modifier
                .matchParentSize()
                .background(
                    startToEndGradient(
                        rtl,
                        0f to background.copy(alpha = .96f),
                        .34f to background.copy(alpha = .86f),
                        .62f to background.copy(alpha = .3f),
                        1f to Color.Transparent,
                    ),
                )
                .background(Brush.verticalGradient(.55f to Color.Transparent, 1f to background.copy(alpha = .75f))),
        )
        val horizontalPadding = TvScreenGutter
        val columnWidth = minOf(MOVIE_DETAILS_COLUMN_WIDTH * fontScale.coerceIn(1f, 1.4f), maxWidth - horizontalPadding * 2)
        Column(
            Modifier
                .fillMaxHeight()
                .padding(horizontal = horizontalPadding)
                .width(columnWidth)
                .verticalScroll(rememberScrollState())
                .then(if (maxHeight != Dp.Infinity) Modifier.heightIn(min = maxHeight) else Modifier)
                .padding(vertical = 32.dp)
                .testTag(DetailsTestTags.MovieInfoColumn),
            verticalArrangement = Arrangement.Center,
        ) {
            MovieTitleBlock(entry, title, facts, quality, starring, tier)
            MovieDetailsActions(
                state = actionState,
                favorite = entry.favorite,
                primaryRequester = primaryRequester,
                moreRequester = moreRequester,
                moreOpen = moreOpen,
                moreActions = moreActions,
                rating = rating,
                onPlay = onPrimary,
                onPlayFromStart = onPlayFromStart,
                onToggleFavorite = onToggleFavorite,
                onOpenMore = { moreOpen = true },
                onDismissMore = { returnFocus ->
                    moreOpen = false
                    restoreMoreFocus = returnFocus
                },
                modifier = Modifier.padding(top = 18.dp),
            )
        }
    }
}

/** Title, one facts line with a quality chip only when it stands out, the synopsis and the lead cast. */
@Composable
private fun MovieTitleBlock(
    entry: MediaEntry,
    title: String,
    facts: String,
    quality: String?,
    starring: String?,
    tier: SeriesDetailsTextTier,
) {
    DetailsTitle(title, maxLines = 2)
    if (facts.isNotBlank() || quality != null) {
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (facts.isNotBlank()) DetailsFacts(facts, Modifier.weight(1f, fill = false))
            quality?.let { DetailsChip(it, Modifier.testTag(DetailsTestTags.HeroQualityBadge)) }
        }
    }
    if (entry.plot.isNotBlank() && tier.synopsisLines > 0) DetailsSynopsis(entry.plot, tier.synopsisLines)
    starring?.let { line ->
        Text(
            line,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag(DetailsTestTags.MovieStarring),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp).atLayoutStart(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Play, Resume or Replay; Start over while resumable, My list, Rate and More; the caption naming
 * the focused one; then the bar with the time left.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MovieDetailsActions(
    state: MovieDetailsActionState,
    favorite: Boolean,
    primaryRequester: FocusRequester,
    moreRequester: FocusRequester,
    moreOpen: Boolean,
    moreActions: List<DetailsMoreAction>,
    rating: DetailsRating?,
    onPlay: () -> Unit,
    onPlayFromStart: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenMore: () -> Unit,
    onDismissMore: (returnFocus: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val secondaryModifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
    val secondaryPadding = PaddingValues(horizontal = 12.dp)
    val labelStyle = DetailsTextStyles.secondaryAction
    var focusedCaption by remember { mutableStateOf<DetailsActionCaption?>(null) }
    fun Modifier.caption(action: DetailsActionCaption): Modifier = onFocusChanged {
        if (it.isFocused) focusedCaption = action else if (focusedCaption == action) focusedCaption = null
    }
    Column(modifier.fillMaxWidth()) {
        // Large text wraps the labelled actions onto another line rather than dropping labels.
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onPlay,
                modifier = Modifier
                    .align(Alignment.CenterVertically)
                    .heightIn(min = 52.dp)
                    .televisionActionFocusOutline()
                    .contentFocusTarget(targetRequester = primaryRequester)
                    .browseJourneyFocusTarget(SERIES_DETAILS_PRIMARY_FOCUS_KEY)
                    .testTag(DetailsTestTags.PlayAction),
                shape = RoundedCornerShape(24.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, null, Modifier.size(24.dp))
                Text(
                    state.primaryLabel,
                    Modifier.padding(start = 8.dp),
                    style = DetailsTextStyles.primaryAction,
                    maxLines = 1,
                )
            }
            if (state.startOver) {
                DetailsSecondaryAction(
                    label = "Start over",
                    icon = { Icon(Icons.Rounded.Replay, null, Modifier.size(20.dp)) },
                    iconOnly = false,
                    onClick = onPlayFromStart,
                    padding = secondaryPadding,
                    labelStyle = labelStyle,
                    modifier = secondaryModifier
                        .align(Alignment.CenterVertically)
                        .caption(DetailsActionCaption.StartOver)
                        .testTag(DetailsTestTags.StartOverAction),
                )
            }
            DetailsSecondaryAction(
                label = MY_LIST_LABEL,
                spokenLabel = myListSpokenLabel(favorite),
                icon = { MyListIcon(favorite) },
                iconOnly = false,
                onClick = onToggleFavorite,
                padding = secondaryPadding,
                labelStyle = labelStyle,
                modifier = secondaryModifier
                    .align(Alignment.CenterVertically)
                    .caption(DetailsActionCaption.MyList)
                    .testTag(DetailsTestTags.FavoriteAction),
            )
            rating?.let { details ->
                Box(Modifier.align(Alignment.CenterVertically)) {
                    DetailsRateAction(details) { open, focus ->
                        DetailsSecondaryAction(
                            label = details.rating?.label ?: "Rate",
                            spokenLabel = detailsRatingSpokenLabel(details),
                            icon = { RatingStateIcon(details.rating) },
                            iconOnly = true,
                            onClick = open,
                            padding = secondaryPadding,
                            labelStyle = labelStyle,
                            modifier = secondaryModifier
                                .focusRequester(focus)
                                .caption(DetailsActionCaption.Rate)
                                .testTag(SERIES_RATING_ACTION_TAG),
                        )
                    }
                }
            }
            Box(Modifier.align(Alignment.CenterVertically)) {
                DetailsSecondaryAction(
                    label = "More",
                    spokenLabel = "More options",
                    icon = { Icon(Icons.Rounded.MoreHoriz, null, Modifier.size(22.dp)) },
                    iconOnly = true,
                    onClick = onOpenMore,
                    padding = secondaryPadding,
                    labelStyle = labelStyle,
                    modifier = secondaryModifier
                        .focusRequester(moreRequester)
                        .caption(DetailsActionCaption.More)
                        .testTag(DetailsTestTags.MovieMoreAction),
                )
                DetailsMoreMenu(
                    expanded = moreOpen,
                    actions = moreActions,
                    onDismiss = onDismissMore,
                    menuTag = DetailsTestTags.MovieMoreMenu,
                )
            }
        }
        DetailsActionCaptionLine(
            detailsActionCaption(focusedCaption, favorite, rating),
            Modifier.padding(top = 4.dp),
        )
        if (state.progress != null || state.timeLeft != null) {
            Row(
                Modifier.padding(top = 6.dp, start = 6.dp).testTag(DetailsTestTags.MovieProgress),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.progress?.let { fraction ->
                    MediaProgressBar(fraction, Modifier.width(120.dp).height(4.dp))
                }
                state.timeLeft?.let { label ->
                    Text(
                        label,
                        style = DetailsTextStyles.progress.leftToRight(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** A horizontal gradient from the layout's start edge to its end edge, mirrored in RTL. */
private fun startToEndGradient(rtl: Boolean, vararg stops: Pair<Float, Color>): Brush =
    if (rtl) {
        Brush.horizontalGradient(*stops.map { (offset, color) -> 1f - offset to color }.reversed().toTypedArray())
    } else {
        Brush.horizontalGradient(*stops)
    }

/** Up to three frames for a newly composed target to accept focus. */
private suspend fun requestFocusWithinFrames(requester: FocusRequester): Boolean {
    repeat(3) {
        withFrameNanos { }
        if (runCatching { requester.requestFocus() }.getOrDefault(false)) return true
    }
    return false
}

/**
 * Opens [url] in the app that handles it (YouTube, else a browser). Fire TV devices may have
 * neither, so a missing handler is reported to the caller rather than thrown.
 */
private fun Context.openExternalVideo(url: String): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
    val activity = findActivity()
    if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        (activity ?: this).startActivity(intent)
        true
    } catch (missing: ActivityNotFoundException) {
        false
    } catch (denied: SecurityException) {
        false
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
