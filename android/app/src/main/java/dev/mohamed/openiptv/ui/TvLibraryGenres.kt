package dev.mohamed.openiptv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.ChildCare
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.Landscape
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.SentimentVerySatisfied
import androidx.compose.material.icons.rounded.SportsSoccer
import androidx.compose.material.icons.rounded.TheaterComedy
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material.icons.rounded.Whatshot
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaGenre
import dev.mohamed.openiptv.domain.MediaGenres
import dev.mohamed.openiptv.domain.MediaPresentationCache
import dev.mohamed.openiptv.domain.NativeTitleParser
import kotlinx.coroutines.delay

/** The rail entry that shows the tab's recommendation rows. Genre ids never contain a hyphen. */
internal const val TV_GENRE_FOR_YOU = "for-you"

internal object TvLibraryGenreTestTags {
    const val Rail = "tv-genre-rail"
    const val Grid = "tv-genre-grid"
    const val Retry = "tv-genre-retry"
    fun rail(key: String) = "tv-genre-rail:$key"
}

private val TvGenreGridStartPadding = 18.dp
private val TvGenreGridSpacing = 14.dp
private val TvGenrePosterMinWidth = 96.dp

/**
 * TV Movies and Series: a genre rail beside the tab's content, laid out and driven like Live TV's.
 * For you, the first entry and the default, shows [forYou] (the recommendation rows) unchanged;
 * a genre shows a paged grid of its titles. Without genres (an older catalog, a direct provider,
 * a failed read) there is no rail and [forYou] fills the tab as before.
 */
@Composable
internal fun TvLibraryGenreBrowse(
    type: ContentType,
    genres: LibraryGenresState?,
    kidsViewer: Boolean,
    onSelectGenre: (String?) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenEntry: (MediaEntry) -> Unit,
    modifier: Modifier = Modifier,
    forYou: @Composable () -> Unit,
) {
    val rail = remember(genres?.genres, kidsViewer) { libraryGenreRail(genres?.genres.orEmpty(), kidsViewer) }
    val shownGenre = genres?.shownGenre(rail)
    val shownKey = shownGenre ?: TV_GENRE_FOR_YOU
    val shownTitles = shownGenre?.let { genres?.titlesOf(it) }
    val requesters = remember { HashMap<String, FocusRequester>() }
    fun requesterFor(key: String) = requesters.getOrPut(key) { FocusRequester() }
    // Each entry keeps its own scroll and focus state while another is on screen.
    val savedStates = rememberSaveableStateHolder()
    // The entry OK or Right was pressed on; its content takes focus once it can.
    var pendingEnter by remember { mutableStateOf<String?>(null) }
    var railEnterSignal by remember { mutableIntStateOf(0) }
    val shellContentFocusSignal = LocalContentFocusSignal.current
    val enter: (String) -> Unit = { key ->
        onSelectGenre(key.takeUnless { it == TV_GENRE_FOR_YOU })
        pendingEnter = key
    }
    // The rail and the content keep their call sites whether or not the rail shows, so rows painted
    // before the genres arrive keep their focus and scroll.
    Row(modifier.fillMaxSize()) {
        if (rail.isNotEmpty()) {
            TvLibraryGenreRail(
                genres = rail,
                selected = shownKey,
                // Down from the tabs lands on the rail while the grid has nothing to focus.
                selectedTakesContentFocus = shownTitles != null && shownTitles.items.isEmpty() && shownTitles.error == null,
                requesterFor = ::requesterFor,
                onSelect = { key -> onSelectGenre(key.takeUnless { it == TV_GENRE_FOR_YOU }) },
                onEnterEntry = enter,
                onEntryFocused = { key -> if (pendingEnter != key) pendingEnter = null },
                onRailLeft = { pendingEnter = null },
                modifier = Modifier
                    .padding(start = TvScreenGutter, top = LocalTvShellContentTopInset.current + 6.dp)
                    .width(RailWidth)
                    .fillMaxHeight(),
            )
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (shownGenre == null || shownTitles == null) {
                savedStates.SaveableStateProvider(TV_GENRE_FOR_YOU) {
                    CompositionLocalProvider(
                        // The rows enter at their own remembered card, as from the tabs.
                        LocalContentFocusSignal provides shellContentFocusSignal + railEnterSignal,
                        LocalTvBrowseLeadingFocusRequester provides
                            requesterFor(TV_GENRE_FOR_YOU).takeIf { rail.isNotEmpty() },
                    ) {
                        forYou()
                    }
                }
                LaunchedEffect(pendingEnter) {
                    if (pendingEnter != TV_GENRE_FOR_YOU) return@LaunchedEffect
                    // A frame after the rows compose, so they read the hand-off as new.
                    withFrameNanos { }
                    railEnterSignal++
                    pendingEnter = null
                }
            } else {
                val genre = rail.first { it.id == shownGenre }
                savedStates.SaveableStateProvider("genre:$shownGenre") {
                    TvLibraryGenreGrid(
                        type = type,
                        genre = genre,
                        titles = shownTitles,
                        scopeKey = "${genres?.providerId}:${genres?.includeLocked}",
                        enterRequested = pendingEnter == shownGenre,
                        onEntered = { pendingEnter = null },
                        onFocusRail = {
                            runCatching { requesterFor(shownKey).requestFocus() }.getOrDefault(false) ||
                                runCatching { requesterFor(TV_GENRE_FOR_YOU).requestFocus() }.getOrDefault(false)
                        },
                        onLoadMore = onLoadMore,
                        onRetry = onRetry,
                        onOpenEntry = onOpenEntry,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvLibraryGenreRail(
    genres: List<MediaGenre>,
    selected: String,
    selectedTakesContentFocus: Boolean,
    requesterFor: (String) -> FocusRequester,
    onSelect: (String) -> Unit,
    onEnterEntry: (String) -> Unit,
    onEntryFocused: (String) -> Unit,
    onRailLeft: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedRequester = requesterFor(selected)
    var focusedEntry by remember { mutableStateOf<String?>(null) }
    val select by rememberUpdatedState(onSelect)
    // As on Live TV, walking the rail shows each genre after a short pause.
    LaunchedEffect(focusedEntry) {
        val target = focusedEntry ?: return@LaunchedEffect
        delay(RAIL_SELECT_DWELL_MS)
        select(target)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (genres.indexOfFirst { it.id == selected } - 2).coerceAtLeast(0),
    )
    fun focused(key: String) {
        focusedEntry = key
        onEntryFocused(key)
    }
    // For you stays pinned above the genres. Left from the content enters on the entry on screen.
    Column(
        modifier
            .onFocusChanged {
                if (!it.hasFocus) {
                    focusedEntry = null
                    onRailLeft()
                }
            }
            .onPreviewKeyEvent { event ->
                // Right goes into what the focused entry shows, without waiting for the pause.
                val target = focusedEntry
                if (event.key != Key.DirectionRight || target == null) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) onEnterEntry(target)
                true
            }
            .focusProperties {
                onEnter = {
                    if (requestedFocusDirection == FocusDirection.Left) {
                        runCatching { selectedRequester.requestFocus() }
                    }
                }
            }
            .focusGroup()
            .testTag(TvLibraryGenreTestTags.Rail),
    ) {
        LiveTvRailItem(
            icon = Icons.Rounded.AutoAwesome,
            label = "For you",
            count = null,
            accent = MaterialTheme.colorScheme.primary,
            selected = selected == TV_GENRE_FOR_YOU,
            onClick = { onEnterEntry(TV_GENRE_FOR_YOU) },
            onFocused = { focused(TV_GENRE_FOR_YOU) },
            modifier = Modifier
                .focusRequester(requesterFor(TV_GENRE_FOR_YOU))
                .returnFocusToTelevisionNavigation()
                .testTag(TvLibraryGenreTestTags.rail(TV_GENRE_FOR_YOU)),
        )
        RailDivider()
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(genres, key = MediaGenre::id, contentType = { "genre" }) { genre ->
                val isSelected = genre.id == selected
                LiveTvRailItem(
                    icon = libraryGenreIcon(genre.id),
                    label = genre.name,
                    count = genre.count,
                    accent = libraryGenreAccent(genre.id),
                    selected = isSelected,
                    onClick = { onEnterEntry(genre.id) },
                    onFocused = { focused(genre.id) },
                    modifier = Modifier
                        .focusRequester(requesterFor(genre.id))
                        .then(
                            if (isSelected && selectedTakesContentFocus) {
                                Modifier.contentFocusTarget(targetRequester = requesterFor(genre.id))
                            } else {
                                Modifier
                            },
                        )
                        .testTag(TvLibraryGenreTestTags.rail(genre.id)),
                )
            }
        }
    }
}

private data class TvLibraryGenreGridProjection(
    val genre: String? = null,
    val cards: List<TvBrowseItem> = emptyList(),
    val captions: Map<String, String> = emptyMap(),
)

@Composable
private fun TvLibraryGenreGrid(
    type: ContentType,
    genre: MediaGenre,
    titles: LibraryGenreTitles,
    scopeKey: String,
    enterRequested: Boolean,
    onEntered: () -> Unit,
    onFocusRail: () -> Boolean,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenEntry: (MediaEntry) -> Unit,
) {
    val routeKey = "library:${type.name.lowercase()}"
    val sourceShelfKey = "genre:${genre.id}"
    val presentationCache = remember { MediaPresentationCache(parseBatch = NativeTitleParser::parseBatch) }
    // Titles are parsed off the main thread; one retained projection per tab paints at once on Back.
    val preparation by rememberPreparedTvBrowseProjection(
        "$routeKey:genres:$scopeKey",
        TvLibraryGenreGridProjection(),
        genre.id,
        titles.items,
    ) {
        val entries = titles.items
        val presentations = presentationCache.presentations(entries)
        val cards = entries.mapIndexed { index, entry ->
            tvBrowseMediaItem(
                routeKey = routeKey,
                sourceShelfKey = sourceShelfKey,
                entry = entry,
                programs = emptyList(),
                presentation = presentations[index],
            )
        }
        TvLibraryGenreGridProjection(
            genre = genre.id,
            cards = cards,
            captions = cards.mapIndexed { index, card ->
                card.key to tvSearchCardCaption(card, editionCount = 1, year = card.entry.cardYearLabel(presentations[index]))
            }.toMap(),
        )
    }
    // The retained projection may belong to the genre shown before this one.
    val projection = preparation.projection.takeIf { it.genre == genre.id }
    val preparing = preparation.preparing || projection == null
    val lockedContentVisible = LocalTvBrowsePreparationCache.current?.lockedContentVisible ?: true
    val cards = remember(projection, lockedContentVisible) {
        val all = projection?.cards.orEmpty()
        if (lockedContentVisible) all else all.filterNot { it.entry.locked }
    }
    val cardKeys = remember(cards) { cards.map(TvBrowseItem::key) }
    val focusShelves = remember(sourceShelfKey, cardKeys) { listOf(BrowseFocusShelf(sourceShelfKey, cardKeys)) }
    ReconcileBrowseFocusShelvesEffect(focusShelves, resolveMissingTarget = !titles.loading && !preparing)
    val gridState = rememberLazyGridState()
    // Back from Details: bring the card it opened from on screen before it takes focus again.
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val pendingRestore = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    LaunchedEffect(pendingRestore, cardKeys) {
        val index = pendingRestore?.let(cardKeys::indexOf)?.takeIf { it >= 0 } ?: return@LaunchedEffect
        if (gridState.layoutInfo.visibleItemsInfo.none { it.index == index }) gridState.scrollToItem(index)
    }
    val gridRequester = remember { FocusRequester() }
    LaunchedEffect(enterRequested, cards.isNotEmpty()) {
        if (!enterRequested || cards.isEmpty()) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { gridRequester.requestFocus() }.getOrDefault(false)) {
                onEntered()
                return@LaunchedEffect
            }
        }
    }
    var hasFocus by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxSize()
            .padding(top = LocalTvShellContentTopInset.current + 6.dp)
            .onFocusChanged { hasFocus = it.hasFocus }
            .onKeyEvent { event ->
                // Back from the titles returns to the rail; Back there leaves for the tabs.
                if (!hasFocus || (event.key != Key.Back && event.key != Key.Escape)) return@onKeyEvent false
                if (event.type == KeyEventType.KeyUp) onFocusRail()
                true
            },
    ) {
        TvLibraryGenreHeader(type, genre)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val error = titles.error
            when {
                cards.isNotEmpty() -> TvLibraryGenreCards(
                    cards = cards,
                    captions = projection?.captions.orEmpty(),
                    titles = titles,
                    gridState = gridState,
                    gridRequester = gridRequester,
                    onLoadMore = onLoadMore,
                    onRetry = onRetry,
                    onOpenEntry = onOpenEntry,
                )
                error != null -> TvLibraryGenreMessage(
                    title = "${genre.name} didn't load",
                    body = error,
                    onRetry = onRetry,
                )
                titles.loading || !titles.loaded || preparing -> LoadingPane("Loading ${genre.name}")
                else -> TvLibraryGenreEmpty(type, genre)
            }
        }
    }
}

@Composable
private fun TvLibraryGenreCards(
    cards: List<TvBrowseItem>,
    captions: Map<String, String>,
    titles: LibraryGenreTitles,
    gridState: LazyGridState,
    gridRequester: FocusRequester,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenEntry: (MediaEntry) -> Unit,
) {
    val firstCardRequester = remember { FocusRequester() }
    var focusedIndex by remember { mutableIntStateOf(-1) }
    val loadMore by rememberUpdatedState(onLoadMore)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val usableWidth = maxWidth - TvGenreGridStartPadding - TvScreenGutter
        val columns = ((usableWidth + TvGenreGridSpacing) / (TvGenrePosterMinWidth + TvGenreGridSpacing))
            .toInt().coerceAtLeast(1)
        val posterWidth = (usableWidth - TvGenreGridSpacing * (columns - 1)) / columns
        // The next page is asked for two rows before the end, so holding Down rarely waits.
        LaunchedEffect(focusedIndex, cards.size, titles.nextCursor, titles.loadingMore) {
            if (focusedIndex >= 0 && titles.nextCursor != null && !titles.loadingMore &&
                focusedIndex >= cards.size - columns * 2
            ) {
                loadMore()
            }
        }
        val loadMoreError = titles.loadMoreError
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            contentPadding = PaddingValues(start = TvGenreGridStartPadding, end = TvScreenGutter, top = 4.dp, bottom = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(TvGenreGridSpacing),
            verticalArrangement = Arrangement.spacedBy(TvGenreGridSpacing),
            modifier = Modifier
                .fillMaxSize()
                .contentFocusTarget(targetRequester = gridRequester)
                // Entering from the rail returns to the card last used, else the first.
                .focusRestorer(firstCardRequester)
                .focusGroup()
                .testTag(TvLibraryGenreTestTags.Grid),
        ) {
            itemsIndexed(cards, key = { _, card -> card.key }, contentType = { _, _ -> "genre-card" }) { index, card ->
                TvSearchResultCard(
                    item = card,
                    caption = captions[card.key].orEmpty(),
                    onClick = { onOpenEntry(card.entry) },
                    posterWidth = posterWidth,
                    modifier = Modifier
                        .then(if (index == 0) Modifier.focusRequester(firstCardRequester) else Modifier)
                        .then(if (index < columns) Modifier.returnFocusToTelevisionNavigation() else Modifier)
                        .onFocusChanged { if (it.isFocused) focusedIndex = index }
                        .browseJourneyFocusTarget(card.key),
                )
            }
            if (titles.loadingMore) {
                item(key = "loading-more", span = { GridItemSpan(maxLineSpan) }, contentType = "loading") {
                    Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            } else if (loadMoreError != null) {
                item(key = "load-more-error", span = { GridItemSpan(maxLineSpan) }, contentType = "error") {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            loadMoreError,
                            modifier = Modifier.weight(1f, fill = false),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FilledTonalButton(
                            onClick = onRetry,
                            modifier = Modifier.televisionActionFocusOutline().testTag(TvLibraryGenreTestTags.Retry),
                        ) { Text("Try again") }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvLibraryGenreHeader(type: ContentType, genre: MediaGenre) {
    Row(
        Modifier.fillMaxWidth().padding(start = TvGenreGridStartPadding + 2.dp, end = TvScreenGutter, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(libraryGenreAccent(genre.id), CircleShape))
        Spacer(Modifier.width(10.dp))
        Text(
            genre.name,
            modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            libraryGenreCountLabel(type, genre.count),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A failed first page. Unlike Live TV's, its Try again never takes focus from the rail by itself. */
@Composable
private fun TvLibraryGenreMessage(title: String, body: String, onRetry: () -> Unit) {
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
                .contentFocusTarget()
                .testTag(TvLibraryGenreTestTags.Retry),
        ) { Text("Try again") }
    }
}

@Composable
private fun TvLibraryGenreEmpty(type: ContentType, genre: MediaGenre) {
    Column(
        Modifier.fillMaxSize().padding(top = 48.dp, start = 12.dp, end = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(libraryGenreIcon(genre.id), null, Modifier.size(40.dp), tint = libraryGenreAccent(genre.id))
        Spacer(Modifier.height(14.dp))
        Text(
            "No ${if (type == ContentType.SERIES) "series" else "movies"} in ${genre.name} right now",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Try another genre, or Search in the top bar.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}

internal fun libraryGenreCountLabel(type: ContentType, count: Int): String =
    if (type == ContentType.SERIES) countLabel(count, "series", "series") else countLabel(count, "movie")

private fun libraryGenreIcon(genre: String): ImageVector = when (genre) {
    MediaGenres.ACTION -> Icons.Rounded.Whatshot
    MediaGenres.ADVENTURE -> Icons.Rounded.Explore
    MediaGenres.ANIMATION -> Icons.Rounded.Palette
    MediaGenres.ANIME -> Icons.Rounded.Brush
    MediaGenres.COMEDY -> Icons.Rounded.SentimentVerySatisfied
    MediaGenres.CRIME -> Icons.Rounded.Gavel
    MediaGenres.DOCUMENTARY -> Icons.Rounded.Landscape
    MediaGenres.DRAMA -> Icons.Rounded.TheaterComedy
    MediaGenres.FAMILY -> Icons.Rounded.People
    MediaGenres.FANTASY -> Icons.Rounded.AutoFixHigh
    MediaGenres.HISTORY -> Icons.Rounded.AccountBalance
    MediaGenres.HORROR -> Icons.Rounded.DarkMode
    MediaGenres.KIDS -> Icons.Rounded.ChildCare
    MediaGenres.MUSIC -> Icons.Rounded.MusicNote
    MediaGenres.MYSTERY -> Icons.Rounded.Fingerprint
    MediaGenres.REALITY -> Icons.Rounded.Videocam
    MediaGenres.ROMANCE -> Icons.Rounded.Favorite
    MediaGenres.SCIENCE_FICTION -> Icons.Rounded.RocketLaunch
    MediaGenres.SPORT -> Icons.Rounded.SportsSoccer
    MediaGenres.TALK -> Icons.Rounded.Mic
    MediaGenres.THRILLER -> Icons.Rounded.FlashOn
    MediaGenres.WAR -> Icons.Rounded.Flag
    MediaGenres.WESTERN -> Icons.Rounded.WbSunny
    else -> Icons.Rounded.Movie
}

/** Accents from Live TV's genre palette, so the two rails read as one design. */
private fun libraryGenreAccent(genre: String): Color = when (genre) {
    MediaGenres.ACTION, MediaGenres.HORROR -> Color(0xFFF2837B)
    MediaGenres.ADVENTURE, MediaGenres.DOCUMENTARY -> Color(0xFF7DD3B0)
    MediaGenres.ANIMATION, MediaGenres.FAMILY, MediaGenres.KIDS -> Color(0xFF66C9F2)
    MediaGenres.ANIME, MediaGenres.MUSIC -> Color(0xFFF28DC0)
    MediaGenres.COMEDY -> Color(0xFFF4C65A)
    MediaGenres.DRAMA, MediaGenres.FANTASY -> Color(0xFFB79CF7)
    MediaGenres.HISTORY, MediaGenres.WAR -> Color(0xFFCDB985)
    MediaGenres.MYSTERY, MediaGenres.SCIENCE_FICTION -> Color(0xFF9EAAF6)
    MediaGenres.REALITY, MediaGenres.TALK, MediaGenres.WESTERN -> Color(0xFFF4A766)
    MediaGenres.ROMANCE -> Color(0xFFFF7A90)
    MediaGenres.SPORT -> Color(0xFF5BD08A)
    else -> Color(0xFF93A6BA)
}
