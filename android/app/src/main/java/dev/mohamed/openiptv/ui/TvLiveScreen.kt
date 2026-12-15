package dev.mohamed.openiptv.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChildCare
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Landscape
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Newspaper
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material.icons.rounded.SportsSoccer
import androidx.compose.material.icons.rounded.TheaterComedy
import androidx.compose.material.icons.rounded.ViewTimeline
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.mohamed.openiptv.domain.LiveChannel
import dev.mohamed.openiptv.domain.LiveChannels
import dev.mohamed.openiptv.domain.LiveDirectory
import dev.mohamed.openiptv.domain.LiveGenres
import dev.mohamed.openiptv.domain.LiveRegion
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.isLiveOffAir
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.text.Normalizer
import java.util.Date
import java.util.Locale

internal object TvLiveTestTags {
    const val Screen = "tv-live"
    const val Rail = "tv-live-rail"
    const val Region = "tv-live-region"
    const val List = "tv-live-list"
    const val Preview = "tv-live-preview"
    const val Guide = "tv-live-guide"
    const val Multiview = "tv-live-multiview"
    const val Retry = "tv-live-retry"
    const val Actions = "tv-live-actions"
    fun rail(collection: String) = "tv-live-rail:$collection"
    fun row(channelId: String) = "tv-live-row:$channelId"
    fun region(id: String) = "tv-live-region:$id"
    fun source(mediaId: String) = "tv-live-source:$mediaId"
}

internal val RailWidth = 196.dp
private val PreviewWidth = 304.dp
private val RowHeight = 76.dp
private val LogoPlateWidth = 92.dp
private val LogoPlateHeight = 52.dp
private val RowShape = RoundedCornerShape(14.dp)
private val PlateShape = RoundedCornerShape(10.dp)
private val LogoPlateColor = Color(0xFFE7ECF1)
internal const val RAIL_SELECT_DWELL_MS = 260L

/** Keeps the focused row a third of the way down, so the rows after it stay in view. */
@Suppress("OVERRIDE_DEPRECATION")
private val LiveListBringIntoViewSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val target = containerSize * 0.32f
        return offset - target
    }
}

@Composable
@ReadOnlyComposable
internal fun liveTvGenreAccent(genre: String): Color = when (genre) {
    LiveGenres.SPORTS -> Color(0xFF5BD08A)
    LiveGenres.NEWS -> Color(0xFFF2837B)
    LiveGenres.ENTERTAINMENT -> Color(0xFFB79CF7)
    LiveGenres.MOVIES -> Color(0xFFF4C65A)
    LiveGenres.KIDS -> Color(0xFF66C9F2)
    LiveGenres.DOCUMENTARY -> Color(0xFF7DD3B0)
    LiveGenres.MUSIC -> Color(0xFFF28DC0)
    LiveGenres.LIFESTYLE -> Color(0xFFF4A766)
    LiveGenres.RELIGION -> Color(0xFFCDB985)
    LiveGenres.LOOPS -> Color(0xFF93A6BA)
    LiveGenres.RADIO -> Color(0xFF9EAAF6)
    LIVE_TV_FOR_YOU -> MaterialTheme.colorScheme.primary
    LIVE_TV_FAVORITES -> Color(0xFFFF7A90)
    else -> Color(0xFF8FA3B8)
}

private fun liveTvCollectionIcon(collection: String): ImageVector = when (collection) {
    LIVE_TV_FOR_YOU -> Icons.Rounded.AutoAwesome
    LIVE_TV_FAVORITES -> Icons.Rounded.Favorite
    LiveGenres.SPORTS -> Icons.Rounded.SportsSoccer
    LiveGenres.NEWS -> Icons.Rounded.Newspaper
    LiveGenres.ENTERTAINMENT -> Icons.Rounded.TheaterComedy
    LiveGenres.MOVIES -> Icons.Rounded.Movie
    LiveGenres.KIDS -> Icons.Rounded.ChildCare
    LiveGenres.DOCUMENTARY -> Icons.Rounded.Landscape
    LiveGenres.MUSIC -> Icons.Rounded.MusicNote
    LiveGenres.LIFESTYLE -> Icons.Rounded.Restaurant
    LiveGenres.RELIGION -> Icons.Rounded.AutoStories
    LiveGenres.LOOPS -> Icons.Rounded.Repeat
    LiveGenres.RADIO -> Icons.Rounded.Radio
    else -> Icons.Rounded.LiveTv
}

/** Up to three letters for a channel without a logo: "BBC News" → "BN", "TNT Sports 1" → "TNT". */
internal fun liveTvMonogram(name: String): String {
    val words = name.split(' ', '-', '/').map { it.filter(Char::isLetterOrDigit) }.filter(String::isNotBlank)
    val first = words.firstOrNull() ?: return "TV"
    if (first.length in 2..4 && first.all { it.isUpperCase() || it.isDigit() }) return first
    return words.take(2).joinToString("") { it.take(1) }.uppercase(Locale.getDefault())
}

/** What a stream's label or measured video says about its quality: "4K", "Full HD", "HD", "SD". */
internal fun liveTvStreamQuality(entry: MediaEntry): String {
    val height = entry.mediaTechnicalInfo()?.height?.takeIf { it > 0 } ?: LiveChannels.labelHeight(entry.name)
    return when {
        height >= 2000 -> "4K"
        height == 600 -> ""
        height >= 1000 -> "Full HD"
        height >= 700 -> "HD"
        height >= 400 -> "SD"
        else -> "Low"
    }
}

private val sourceTagRegex = Regex("""^\s*([^:|]{1,12}):""")
private val decorationRegex = Regex("""[◉●○•▶►☼★☆✪♦♥|▼▲※✓✔]""")

/** A stream's own name, readable: superscript labels as letters, decorations dropped. */
internal fun liveTvStreamName(entry: MediaEntry): String =
    Normalizer.normalize(entry.name, Normalizer.Form.NFKC)
        .replace('ɪ', 'I')
        .replace(decorationRegex, " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

/** The package a provider lists a stream under ("VIP", "NOW", "UK"), when its name says. */
internal fun liveTvStreamPackage(entry: MediaEntry): String =
    sourceTagRegex.find(Normalizer.normalize(entry.name, Normalizer.Form.NFKC))?.groupValues?.get(1)?.trim().orEmpty()

private fun clockTime(at: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvLiveScreen(
    state: LiveTvState,
    kidsViewer: Boolean,
    playingMediaId: String?,
    previewCoordinator: DiscoveryPreviewCoordinator,
    onSelectRegion: (String) -> Unit,
    onSelectCollection: (String) -> Unit,
    onPlay: (LiveChannel, MediaEntry) -> Unit,
    onLoadMore: () -> Unit,
    onRefreshIfStale: () -> Unit,
    onToggleFavorite: (LiveChannel) -> Unit,
    onHide: (LiveChannel) -> Unit,
    onOpenChannelDetails: (LiveChannel) -> Unit,
    onOpenGuide: () -> Unit,
    onOpenMultiView: (() -> Unit)?,
    loadSources: suspend (LiveChannel) -> LiveChannel,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val refresh by rememberUpdatedState(onRefreshIfStale)
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000L)
            now = System.currentTimeMillis()
            refresh()
        }
    }
    Box(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(top = LocalTvShellContentTopInset.current)
            .testTag(TvLiveTestTags.Screen),
    ) {
        val directory = state.directory
        when {
            directory == null && state.directoryError != null -> LiveTvMessage(
                title = "Live TV is unavailable",
                body = state.directoryError,
                onRetry = onRetry,
            )
            directory == null -> LiveTvSkeleton()
            else -> LiveTvContent(
                state = state,
                directory = directory,
                kidsViewer = kidsViewer,
                playingMediaId = playingMediaId,
                now = now,
                previewCoordinator = previewCoordinator,
                onSelectRegion = onSelectRegion,
                onSelectCollection = onSelectCollection,
                onPlay = onPlay,
                onLoadMore = onLoadMore,
                onToggleFavorite = onToggleFavorite,
                onHide = onHide,
                onOpenChannelDetails = onOpenChannelDetails,
                onOpenGuide = onOpenGuide,
                onOpenMultiView = onOpenMultiView,
                loadSources = loadSources,
                onRetry = onRetry,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LiveTvContent(
    state: LiveTvState,
    directory: LiveDirectory,
    kidsViewer: Boolean,
    playingMediaId: String?,
    now: Long,
    previewCoordinator: DiscoveryPreviewCoordinator,
    onSelectRegion: (String) -> Unit,
    onSelectCollection: (String) -> Unit,
    onPlay: (LiveChannel, MediaEntry) -> Unit,
    onLoadMore: () -> Unit,
    onToggleFavorite: (LiveChannel) -> Unit,
    onHide: (LiveChannel) -> Unit,
    onOpenChannelDetails: (LiveChannel) -> Unit,
    onOpenGuide: () -> Unit,
    onOpenMultiView: (() -> Unit)?,
    loadSources: suspend (LiveChannel) -> LiveChannel,
    onRetry: () -> Unit,
) {
    val entries = remember(state.directory, state.region, kidsViewer) { liveTvRailEntries(state, kidsViewer) }
    val region = directory.region(state.region)
    val list = state.current
    val channels = list.channels
    var focusedChannelId by rememberSaveable(state.currentKey) { mutableStateOf<String?>(null) }
    var listHasFocus by remember { mutableStateOf(false) }
    var regionDialog by remember { mutableStateOf(false) }
    var actionsFor by remember { mutableStateOf<LiveChannel?>(null) }
    val previewChannel = channels.firstOrNull { it.id == focusedChannelId } ?: channels.firstOrNull()
    LaunchedEffect(previewChannel?.id, previewChannel?.best?.id, listHasFocus) {
        previewCoordinator.focus(previewChannel?.best?.takeIf { listHasFocus })
    }
    val listRequester = remember { FocusRequester() }
    val firstRowRequester = remember(state.currentKey) { FocusRequester() }
    val railRequesters = remember { HashMap<String, FocusRequester>() }
    fun railRequester(collection: String) = railRequesters.getOrPut(collection) { FocusRequester() }

    Row(
        Modifier
            .fillMaxSize()
            .padding(start = TvScreenGutter, end = TvScreenGutter, top = 6.dp),
    ) {
        LiveTvRail(
            entries = entries,
            region = region,
            selected = state.collection,
            listEmpty = channels.isEmpty(),
            requesterFor = ::railRequester,
            onOpenRegions = { regionDialog = true },
            onSelectCollection = onSelectCollection,
            onEnterList = {
                if (channels.isNotEmpty()) runCatching { listRequester.requestFocus() }.getOrDefault(false) else false
            },
            onOpenGuide = onOpenGuide,
            onOpenMultiView = onOpenMultiView,
            showRegion = !kidsViewer && directory.regions.size > 1,
            modifier = Modifier.width(RailWidth).fillMaxHeight(),
        )
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f).fillMaxHeight()) {
            LiveTvListHeader(
                title = entries.firstOrNull { it.collection == state.collection }?.label ?: "Channels",
                region = region.takeIf { !state.collection.isPersonalLiveTvCollection() },
                count = if (list.loaded) list.total.coerceAtLeast(channels.size) else null,
                accent = liveTvGenreAccent(state.collection),
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    channels.isEmpty() && (list.loading || !list.loaded) && list.error == null -> LiveTvListSkeleton()
                    channels.isEmpty() && list.error != null -> LiveTvMessage(
                        title = "Channels didn't load",
                        body = list.error,
                        onRetry = onRetry,
                    )
                    channels.isEmpty() -> LiveTvEmptyList(state.collection)
                    else -> {
                        val listState = key(state.currentKey) { rememberLazyListState() }
                        val rowKeys = remember(channels) { channels.map { TvLiveTestTags.row(it.id) } }
                        ReconcileBrowseFocusShelvesEffect(
                            shelves = listOf(BrowseFocusShelf("live-tv-list", rowKeys)),
                            resolveMissingTarget = !list.loading,
                        )
                        RestoreBrowseShelfFocusEffect(listState, rowKeys)
                        CompositionLocalProvider(LocalBringIntoViewSpec provides LiveListBringIntoViewSpec) {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(top = 4.dp, bottom = 120.dp, end = 4.dp, start = 2.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .contentFocusTarget(targetRequester = listRequester)
                                    .focusRestorer(firstRowRequester)
                                    .onFocusChanged { listHasFocus = it.hasFocus }
                                    .focusGroup()
                                    .testTag(TvLiveTestTags.List),
                            ) {
                                itemsIndexed(channels, key = { _, channel -> channel.id }, contentType = { _, _ -> "live-channel" }) { index, channel ->
                                    LiveTvChannelRow(
                                        channel = channel,
                                        now = now,
                                        playing = playingMediaId != null && channel.streams.any { it.id == playingMediaId },
                                        showRegion = state.collection.isPersonalLiveTvCollection() &&
                                            channel.region != state.region,
                                        regionFlag = directory.region(channel.region)?.flag.orEmpty(),
                                        onClick = { onPlay(channel, channel.best) },
                                        onLongClick = { actionsFor = channel },
                                        onFocused = {
                                            focusedChannelId = channel.id
                                            if (index >= channels.size - LIVE_TV_LOAD_MORE_THRESHOLD) onLoadMore()
                                        },
                                        modifier = Modifier
                                            // Left lands on the rail, whose entry redirects to the chosen collection.
                                            .then(if (index == 0) Modifier.focusRequester(firstRowRequester).returnFocusToTelevisionNavigation() else Modifier)
                                            .browseJourneyFocusTarget(TvLiveTestTags.row(channel.id)),
                                    )
                                }
                                if (list.loadingMore) {
                                    item(key = "loading-more", contentType = "loading") {
                                        Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(22.dp))
        LiveTvPreviewPanel(
            channel = previewChannel,
            directory = directory,
            now = now,
            previewCoordinator = previewCoordinator,
            modifier = Modifier.width(PreviewWidth).fillMaxHeight(),
        )
    }
    if (regionDialog) {
        LiveTvRegionDialog(
            directory = directory,
            selected = state.region,
            preferred = state.list(LIVE_TV_FOR_YOU).channels.map(LiveChannel::region).distinct(),
            onSelect = { id ->
                regionDialog = false
                onSelectRegion(id)
            },
            onDismiss = { regionDialog = false },
        )
    }
    actionsFor?.let { channel ->
        LiveTvChannelActions(
            channel = channel,
            directory = directory,
            now = now,
            onDismiss = { actionsFor = null },
            onPlay = { stream ->
                actionsFor = null
                onPlay(channel, stream)
            },
            onToggleFavorite = {
                actionsFor = null
                onToggleFavorite(channel)
            },
            onOpenDetails = {
                actionsFor = null
                onOpenChannelDetails(channel)
            },
            onHide = {
                actionsFor = null
                onHide(channel)
            },
            loadSources = loadSources,
        )
    }
}

// ---- Rail ------------------------------------------------------------------------------------

@Composable
private fun LiveTvRail(
    entries: List<LiveTvRailEntry>,
    region: LiveRegion?,
    selected: String,
    listEmpty: Boolean,
    requesterFor: (String) -> FocusRequester,
    onOpenRegions: () -> Unit,
    onSelectCollection: (String) -> Unit,
    onEnterList: () -> Boolean,
    onOpenGuide: () -> Unit,
    onOpenMultiView: (() -> Unit)?,
    showRegion: Boolean,
    modifier: Modifier = Modifier,
) {
    val selectedRequester = requesterFor(selected)
    var focusedCollection by remember { mutableStateOf<String?>(null) }
    val select by rememberUpdatedState(onSelectCollection)
    // Walking the rail shows each list after a short pause, so passing over genres stays cheap.
    LaunchedEffect(focusedCollection) {
        val target = focusedCollection ?: return@LaunchedEffect
        delay(RAIL_SELECT_DWELL_MS)
        select(target)
    }
    // The country stays pinned above the rail: it frames every genre below it. Left from the
    // list enters this column on the collection on screen, not on whichever row lines up.
    Column(
        modifier
            .focusProperties {
                onEnter = {
                    if (requestedFocusDirection == FocusDirection.Left) {
                        runCatching { selectedRequester.requestFocus() }
                    }
                }
            }
            .focusGroup(),
    ) {
    if (showRegion && region != null) {
        LiveTvRegionButton(
            region = region,
            onClick = onOpenRegions,
            modifier = Modifier.returnFocusToTelevisionNavigation().testTag(TvLiveTestTags.Region),
        )
        Spacer(Modifier.height(10.dp))
    }
    LazyColumn(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .testTag(TvLiveTestTags.Rail),
        contentPadding = PaddingValues(bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(entries, key = { _, entry -> entry.collection }, contentType = { _, _ -> "rail" }) { index, entry ->
            if (index == 2 && !entry.collection.isPersonalLiveTvCollection()) RailDivider()
            val isSelected = entry.collection == selected
            LiveTvRailItem(
                icon = liveTvCollectionIcon(entry.collection),
                label = entry.label,
                count = entry.count,
                accent = liveTvGenreAccent(entry.collection),
                selected = isSelected,
                onClick = {
                    select(entry.collection)
                    if (!onEnterList()) Unit
                },
                onFocused = { focusedCollection = entry.collection },
                modifier = Modifier
                    .focusRequester(requesterFor(entry.collection))
                    .then(if (index == 0 && !showRegion) Modifier.returnFocusToTelevisionNavigation() else Modifier)
                    .then(if (isSelected && listEmpty) Modifier.contentFocusTarget(targetRequester = requesterFor(entry.collection)) else Modifier)
                    .testTag(TvLiveTestTags.rail(entry.collection)),
            )
        }
        item(key = "tools", contentType = "tools") {
            RailDivider()
            LiveTvRailItem(
                icon = Icons.Rounded.ViewTimeline,
                label = "TV guide",
                count = null,
                accent = MaterialTheme.colorScheme.onSurfaceVariant,
                selected = false,
                onClick = onOpenGuide,
                onFocused = { focusedCollection = null },
                modifier = Modifier.testTag(TvLiveTestTags.Guide),
            )
            if (onOpenMultiView != null) {
                LiveTvRailItem(
                    icon = Icons.Rounded.GridView,
                    label = "Multiview",
                    count = null,
                    accent = MaterialTheme.colorScheme.onSurfaceVariant,
                    selected = false,
                    onClick = onOpenMultiView,
                    onFocused = { focusedCollection = null },
                    modifier = Modifier.testTag(TvLiveTestTags.Multiview),
                )
            }
        }
    }
    }
}

@Composable
internal fun RailDivider() {
    Box(
        Modifier
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = .7f)),
    )
}

@Composable
private fun LiveTvRegionButton(region: LiveRegion, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) scheme.onSurface else scheme.surfaceContainerHigh, shape)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = "Country"
                stateDescription = region.name
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (region.flag.isNotBlank()) {
            Text(region.flag, fontSize = 22.sp)
        } else {
            Icon(Icons.Rounded.Public, null, Modifier.size(22.dp), tint = if (focused) scheme.surface else scheme.primary)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "Country",
                style = MaterialTheme.typography.labelSmall,
                color = if (focused) scheme.surface.copy(alpha = .78f) else scheme.onSurfaceVariant,
            )
            Text(
                region.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (focused) scheme.surface else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.Rounded.KeyboardArrowDown,
            null,
            Modifier.size(20.dp),
            tint = if (focused) scheme.surface else scheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun LiveTvRailItem(
    icon: ImageVector,
    label: String,
    count: Int?,
    accent: Color,
    selected: Boolean,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val background = when {
        focused -> scheme.onSurface
        selected -> accent.copy(alpha = .14f)
        else -> Color.Transparent
    }
    val content = when {
        focused -> scheme.surface
        selected -> scheme.onSurface
        else -> scheme.onSurfaceVariant
    }
    Row(
        modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(shape)
            .background(background, shape)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).height(18.dp).background(if (selected && !focused) accent else Color.Transparent, CircleShape))
        Spacer(Modifier.width(9.dp))
        Icon(icon, null, Modifier.size(20.dp), tint = if (selected && !focused) accent else content)
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Medium,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        count?.let {
            Text(
                it.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = content.copy(alpha = .78f),
            )
        }
    }
}

// ---- List ------------------------------------------------------------------------------------

@Composable
private fun LiveTvListHeader(title: String, region: LiveRegion?, count: Int?, accent: Color) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 10.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(accent, CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        region?.let {
            Text(
                "  ·  ${it.flag.takeIf(String::isNotBlank)?.plus(" ").orEmpty()}${it.name}",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } ?: Spacer(Modifier.weight(1f))
        count?.takeIf { it > 0 }?.let {
            Text(
                if (it == 1) "1 channel" else "$it channels",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LiveTvChannelRow(
    channel: LiveChannel,
    now: Long,
    playing: Boolean,
    showRegion: Boolean,
    regionFlag: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val program = channel.nowProgram(now)
    val next = channel.nextProgram(now)
    val quality = remember(channel.best) { liveTvStreamQuality(channel.best).takeIf { it == "4K" } }
    val favorite = channel.isFavorite()
    val background = if (focused) scheme.surfaceContainerHighest else scheme.surfaceContainerLow
    Row(
        modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(RowShape)
            .background(background, RowShape)
            .then(if (focused) Modifier.border(TelevisionFocusBorderWidth, tvFocusRingColor(), RowShape) else Modifier)
            .onFocusChanged { if (it.isFocused) onFocused() }
            .menuKeyOpens(onLongClick)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onLongClickLabel = "Channel options",
                onLongClick = onLongClick,
            )
            .semantics(mergeDescendants = true) {
                contentDescription = buildString {
                    append(channel.name)
                    program?.let { append(". Now: ${it.title}") }
                }
            }
            .testTag(TvLiveTestTags.row(channel.id))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiveTvLogoPlate(channel, Modifier.width(LogoPlateWidth).height(LogoPlateHeight))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    channel.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (focused) Color.White else scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (showRegion && regionFlag.isNotBlank()) {
                    Spacer(Modifier.width(6.dp))
                    Text(regionFlag, fontSize = 14.sp)
                }
                if (favorite) {
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.Rounded.Favorite, "Saved", Modifier.size(14.dp), tint = Color(0xFFFF7A90))
                }
                quality?.let {
                    Spacer(Modifier.width(6.dp))
                    LiveTvChip(it)
                }
                if (playing) {
                    Spacer(Modifier.width(6.dp))
                    LiveTvChip("Watching", accent = scheme.primary)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                program?.title ?: next?.let { "Next · ${clockTime(it.startAt)} ${it.title}" } ?: liveTvNoGuideLabel(channel),
                style = MaterialTheme.typography.bodyMedium,
                color = when {
                    program != null && focused -> Color.White.copy(alpha = .86f)
                    program != null -> scheme.onSurfaceVariant
                    else -> scheme.onSurfaceVariant.copy(alpha = .78f)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (program != null) {
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LiveTvProgress(
                        progress = program.progress(now),
                        accent = if (focused) Color.White else liveTvGenreAccent(channel.genre),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        liveTvRemainingLabel(program.endAt, now),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant.copy(alpha = .8f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

internal fun liveTvNoGuideLabel(channel: LiveChannel): String = when (channel.genre) {
    LiveGenres.LOOPS -> "Plays around the clock"
    LiveGenres.RADIO -> "Radio"
    else -> if (channel.best.isLiveOffAir()) "Nothing on right now" else "No programme information"
}

@Composable
private fun LiveTvChip(label: String, accent: Color? = null) {
    val scheme = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = accent ?: scheme.onSurface,
        modifier = Modifier
            .background((accent ?: scheme.onSurface).copy(alpha = .14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
        maxLines = 1,
    )
}

@Composable
private fun LiveTvProgress(progress: Float, accent: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .height(4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .14f)),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(progress.coerceIn(0.02f, 1f))
                .background(accent, CircleShape),
        )
    }
}

/** Logos come in every shape and colour; a light plate gives each the same frame. */
@Composable
private fun LiveTvLogoPlate(channel: LiveChannel, modifier: Modifier = Modifier) {
    val logo = channel.logoUrl.ifBlank { channel.best.logoUrl }
    val headers = remember(logo, channel.best.headers, channel.best.streamUrl) {
        artworkHeadersForRequest(logo, channel.best.headers, channel.best.streamUrl)
    }
    Box(modifier.clip(PlateShape).background(LogoPlateColor, PlateShape)) {
        FittedLogoArtwork(
            model = logo,
            headers = headers,
            modifier = Modifier.matchParentSize(),
            imageModifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            LiveTvMonogram(channel, Modifier.matchParentSize())
        }
    }
}

@Composable
private fun LiveTvMonogram(channel: LiveChannel, modifier: Modifier = Modifier, large: Boolean = false) {
    val accent = liveTvGenreAccent(channel.genre)
    Box(
        modifier.background(
            Brush.linearGradient(listOf(accent.copy(alpha = .95f), accent.copy(alpha = .55f).compositeOver(MaterialTheme.colorScheme.surface))),
        ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            liveTvMonogram(channel.name),
            color = Color(0xFF0B1118),
            fontWeight = FontWeight.Black,
            fontSize = if (large) 40.sp else 17.sp,
            letterSpacing = if (large) 2.sp else 0.5.sp,
            maxLines = 1,
        )
    }
}

// ---- Preview panel ----------------------------------------------------------------------------

@Composable
private fun LiveTvPreviewPanel(
    channel: LiveChannel?,
    directory: LiveDirectory,
    now: Long,
    previewCoordinator: DiscoveryPreviewCoordinator,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.padding(top = 4.dp).testTag(TvLiveTestTags.Preview)) {
        val frameShape = RoundedCornerShape(16.dp)
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(frameShape)
                .background(scheme.surfaceContainerHigh, frameShape),
        ) {
            if (channel != null) {
                key(channel.id) { LiveTvPreviewBackdrop(channel) }
                DiscoveryPreviewSurface(previewCoordinator, Modifier.matchParentSize())
            }
        }
        if (channel == null) return@Column
        val program = channel.nowProgram(now)
        val next = channel.nextProgram(now)
        val region = directory.region(channel.region)
        val genreName = directory.genres.firstOrNull { it.id == channel.genre }?.name
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(LiveStatusRed, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(
                listOfNotNull("LIVE", region?.name, genreName).joinToString("  ·  "),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            channel.name,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (program != null) {
            Spacer(Modifier.height(10.dp))
            Text(
                program.title,
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "${clockTime(program.startAt)} – ${clockTime(program.endAt)}  ·  ${liveTvRemainingLabel(program.endAt, now)}",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            LiveTvProgress(program.progress(now), liveTvGenreAccent(channel.genre), Modifier.fillMaxWidth())
            program.description.takeIf(String::isNotBlank)?.let { description ->
                Spacer(Modifier.height(10.dp))
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Spacer(Modifier.height(10.dp))
            Text(
                liveTvNoGuideLabel(channel),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
        }
        next?.let { upcoming ->
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    "NEXT",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = scheme.primary,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${clockTime(upcoming.startAt)}  ${upcoming.title}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface.copy(alpha = .85f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        val sources = channel.streamCount
        val facts = listOfNotNull(
            liveTvStreamQuality(channel.best).takeIf(String::isNotBlank),
            "Catch-up".takeIf { channel.best.hasCatchup && channel.best.catchupDays > 0 },
            (if (sources == 1) "1 source" else "$sources sources").takeIf { sources > 1 },
        )
        if (facts.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.SettingsInputAntenna, null, Modifier.size(14.dp), tint = scheme.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                Text(
                    facts.joinToString("  ·  "),
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        Text(
            "OK to watch  ·  Hold OK for options",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant.copy(alpha = .78f),
            modifier = Modifier.padding(bottom = 18.dp),
        )
    }
}

@Composable
private fun BoxScope.LiveTvPreviewBackdrop(channel: LiveChannel) {
    val accent = liveTvGenreAccent(channel.genre)
    val logo = channel.logoUrl.ifBlank { channel.best.logoUrl }
    val headers = remember(logo, channel.best.headers, channel.best.streamUrl) {
        artworkHeadersForRequest(logo, channel.best.headers, channel.best.streamUrl)
    }
    Box(
        Modifier
            .matchParentSize()
            .background(Brush.linearGradient(listOf(accent.copy(alpha = .38f), MaterialTheme.colorScheme.surfaceContainerLow))),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .fillMaxWidth(.46f)
                .aspectRatio(16f / 10f)
                .clip(RoundedCornerShape(14.dp))
                .background(LogoPlateColor),
        ) {
            FittedLogoArtwork(
                model = logo,
                headers = headers,
                modifier = Modifier.matchParentSize(),
                imageModifier = Modifier.fillMaxSize().padding(12.dp),
            ) {
                LiveTvMonogram(channel, Modifier.matchParentSize(), large = true)
            }
        }
    }
}

// ---- States ----------------------------------------------------------------------------------

@Composable
private fun LiveTvSkeleton() {
    Row(Modifier.fillMaxSize().padding(start = TvScreenGutter, end = TvScreenGutter, top = 6.dp)) {
        Column(Modifier.width(RailWidth), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(8) { SkeletonBlock(Modifier.fillMaxWidth().height(38.dp)) }
        }
        Spacer(Modifier.width(18.dp))
        Box(Modifier.weight(1f)) { LiveTvListSkeleton() }
        Spacer(Modifier.width(22.dp))
        SkeletonBlock(Modifier.width(PreviewWidth).aspectRatio(16f / 9f))
    }
}

@Composable
private fun LiveTvListSkeleton() {
    Column(Modifier.fillMaxSize().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(6) { index ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(RowHeight)
                    .clip(RowShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 1f - index * .12f))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SkeletonBlock(Modifier.width(LogoPlateWidth).height(LogoPlateHeight))
                Spacer(Modifier.width(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SkeletonBlock(Modifier.width(150.dp).height(14.dp))
                    SkeletonBlock(Modifier.width(220.dp).height(10.dp))
                }
            }
        }
    }
}

@Composable
private fun SkeletonBlock(modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh))
}

@Composable
private fun LiveTvEmptyList(collection: String) {
    val (title, body) = when (collection) {
        LIVE_TV_FOR_YOU -> "Your channels appear here" to "Watch a few channels, or add some to My list, and they'll be waiting for you here."
        LIVE_TV_FAVORITES -> "Nothing in My list yet" to "Hold OK on any channel and choose Add to My list."
        else -> "No channels here" to "Try another genre or country."
    }
    Column(
        Modifier.fillMaxSize().padding(top = 48.dp, start = 12.dp, end = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(liveTvCollectionIcon(collection), null, Modifier.size(40.dp), tint = liveTvGenreAccent(collection))
        Spacer(Modifier.height(14.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}

@Composable
private fun LiveTvMessage(title: String, body: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp),
        )
        Spacer(Modifier.height(18.dp))
        FilledTonalButton(
            onClick = onRetry,
            modifier = Modifier
                .televisionActionFocusOutline()
                .contentFocusTarget(requestInitialFocus = true)
                .testTag(TvLiveTestTags.Retry),
        ) { Text("Try again") }
    }
}

// ---- Dialogs ---------------------------------------------------------------------------------

@Composable
private fun LiveTvDialogFrame(
    onDismiss: () -> Unit,
    width: androidx.compose.ui.unit.Dp,
    content: @Composable () -> Unit,
) {
    RouteModalActiveEffect(true)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 0.dp,
            modifier = Modifier
                .width(width)
                .heightIn(max = 470.dp)
                .consumeTvModalEscapingKeys(onBack = onDismiss),
        ) {
            Box(Modifier.padding(22.dp)) { content() }
        }
    }
}

@Composable
private fun LiveTvRegionDialog(
    directory: LiveDirectory,
    selected: String?,
    preferred: List<String>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // The viewer's own countries first, then the largest collections.
    val regions = remember(directory, preferred) {
        val rank = preferred.withIndex().associate { (index, id) -> id.uppercase(Locale.ROOT) to index }
        directory.regions.sortedWith(
            compareBy<LiveRegion> { rank[it.id.uppercase(Locale.ROOT)] ?: Int.MAX_VALUE }.thenByDescending { it.channels },
        )
    }
    val selectedRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        repeat(4) {
            delay(32)
            if (runCatching { selectedRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    LiveTvDialogFrame(onDismiss = onDismiss, width = 720.dp) {
        Column {
            Text("Choose a country", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(4.dp))
            Text(
                "Genres and channels follow the country you pick. For you and My list show every country.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp),
            ) {
                items(regions, key = LiveRegion::id) { region ->
                    val isSelected = region.id.equals(selected, ignoreCase = true)
                    LiveTvRegionTile(
                        region = region,
                        selected = isSelected,
                        onClick = { onSelect(region.id) },
                        modifier = Modifier
                            .then(if (isSelected) Modifier.focusRequester(selectedRequester) else Modifier)
                            .testTag(TvLiveTestTags.region(region.id)),
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveTvRegionTile(region: LiveRegion, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(shape)
            .background(
                when {
                    focused -> scheme.onSurface
                    selected -> scheme.primary.copy(alpha = .16f)
                    else -> scheme.surfaceContainerHigh
                },
                shape,
            )
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(region.flag.ifBlank { "🌐" }, fontSize = 20.sp)
        Spacer(Modifier.width(10.dp))
        Text(
            region.name,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (focused) scheme.surface else scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Icon(Icons.Rounded.Check, "Selected", Modifier.size(18.dp), tint = if (focused) scheme.surface else scheme.primary)
        } else {
            Text(
                region.channels.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = (if (focused) scheme.surface else scheme.onSurfaceVariant).copy(alpha = .78f),
            )
        }
    }
}

@Composable
private fun LiveTvChannelActions(
    channel: LiveChannel,
    directory: LiveDirectory,
    now: Long,
    onDismiss: () -> Unit,
    onPlay: (MediaEntry) -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenDetails: () -> Unit,
    onHide: () -> Unit,
    loadSources: suspend (LiveChannel) -> LiveChannel,
) {
    var showingSources by remember { mutableStateOf(false) }
    var full by remember(channel.id) { mutableStateOf<LiveChannel?>(null) }
    LaunchedEffect(showingSources) {
        if (showingSources && full == null) full = loadSources(channel)
    }
    val firstRequester = remember { FocusRequester() }
    LaunchedEffect(showingSources, full) {
        repeat(4) {
            delay(32)
            if (runCatching { firstRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    LiveTvDialogFrame(onDismiss = { if (showingSources) showingSources = false else onDismiss() }, width = 560.dp) {
        Column(Modifier.testTag(TvLiveTestTags.Actions)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LiveTvLogoPlate(channel, Modifier.width(LogoPlateWidth).height(LogoPlateHeight))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        channel.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        channel.nowProgram(now)?.title
                            ?: listOfNotNull(directory.region(channel.region)?.name, directory.genres.firstOrNull { it.id == channel.genre }?.name)
                                .joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            if (!showingSources) {
                LiveTvActionRow(Icons.Rounded.PlayArrow, "Watch", onClick = { onPlay(channel.best) }, modifier = Modifier.focusRequester(firstRequester))
                val saved = channel.isFavorite()
                LiveTvActionRow(
                    if (saved) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (saved) "Remove from $MY_LIST_LABEL" else "Add to $MY_LIST_LABEL",
                    onClick = onToggleFavorite,
                )
                if (channel.streamCount > 1) {
                    LiveTvActionRow(
                        Icons.Rounded.SettingsInputAntenna,
                        "Choose a source",
                        trailing = "${channel.streamCount}",
                        onClick = { showingSources = true },
                    )
                }
                LiveTvActionRow(Icons.Rounded.CalendarMonth, "Programme guide and catch-up", onClick = onOpenDetails)
                LiveTvActionRow(Icons.Rounded.VisibilityOff, "Hide this channel", onClick = onHide)
            } else {
                val sources = full
                if (sources == null) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                    }
                } else {
                    Text(
                        "The same channel from different packages. If one stutters or is off air, try another.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    LazyColumn(Modifier.heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        itemsIndexed(sources.streams, key = { _, stream -> stream.id }) { index, stream ->
                            val quality = liveTvStreamQuality(stream)
                            val pkg = liveTvStreamPackage(stream)
                            val offAir = stream.isLiveOffAir(now)
                            val failing = stream.metadata["openiptv:health_status"].equals("error", ignoreCase = true)
                            LiveTvActionRow(
                                icon = if (index == 0) Icons.Rounded.PlayArrow else Icons.Rounded.LiveTv,
                                label = listOf("Source ${index + 1}", quality, pkg).filter(String::isNotBlank).joinToString("  ·  "),
                                detail = when {
                                    offAir -> "Recently off air"
                                    failing -> "Recently failing"
                                    stream.lastPlayedAt != null -> "You watched this one"
                                    else -> liveTvStreamName(stream)
                                },
                                onClick = { onPlay(stream) },
                                modifier = Modifier
                                    .then(if (index == 0) Modifier.focusRequester(firstRequester) else Modifier)
                                    .testTag(TvLiveTestTags.source(stream.id)),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveTvActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    trailing: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (focused) scheme.onSurface else Color.Transparent, shape)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (focused) scheme.surface else scheme.onSurfaceVariant)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (focused) scheme.surface else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            detail?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = (if (focused) scheme.surface else scheme.onSurfaceVariant).copy(alpha = .78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.let {
            Text(it, style = MaterialTheme.typography.labelLarge, color = if (focused) scheme.surface else scheme.onSurfaceVariant)
        }
    }
}

/** The TV Live TV tab: the catalog's channel directory, with a muted preview of the focused channel. */
@Composable
internal fun LiveTvRoute(state: AppUiState, viewModel: AppViewModel) {
    val preview = rememberDiscoveryPreviewCoordinator(
        mode = state.settings.previewMode,
        resolvePlayback = viewModel::resolveDiscoveryPreviewPlayback,
        onQualityObserved = viewModel::recordPreviewVideoQuality,
    )
    val openMultiView: (() -> Unit)? = if (state.allowsSecondStreamOnAny(state.liveLibraryProviderIds())) {
        { viewModel.openMultiView() }
    } else null
    TvLiveScreen(
        state = state.liveTv,
        kidsViewer = state.kidsViewer,
        playingMediaId = state.currentPlayback?.mediaId,
        previewCoordinator = preview,
        onSelectRegion = viewModel::selectLiveTvRegion,
        onSelectCollection = viewModel::selectLiveTvCollection,
        onPlay = { channel, stream -> viewModel.playLiveTvChannel(channel, stream) },
        onLoadMore = viewModel::loadMoreLiveTv,
        onRefreshIfStale = viewModel::refreshLiveTvIfStale,
        onToggleFavorite = viewModel::toggleLiveTvFavorite,
        onHide = viewModel::hideLiveTvChannel,
        onOpenChannelDetails = { channel -> viewModel.openDetails(channel.best.id) },
        onOpenGuide = { viewModel.navigateRoot(AppRoute.Guide) },
        onOpenMultiView = openMultiView,
        loadSources = viewModel::liveTvChannelSources,
        onRetry = viewModel::retryLiveTv,
    )
}
