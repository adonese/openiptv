package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SpaceBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mohamed.openiptv.account.RecentSearch
import dev.mohamed.openiptv.account.SearchSuggestion
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import kotlinx.coroutines.delay

/*
 * TV Search, built for a remote: an on-screen keyboard on the left, the results on the right.
 * Results follow every key press, so there is no field to open, no system keyboard and no
 * Search button. Recent searches (or, while typing, title suggestions) sit under the keys.
 */

internal object TvSearchTestTags {
    const val Screen = "tv-search"
    const val Keyboard = "tv-search-keyboard"
    const val Query = "tv-search-query"
    const val Space = "tv-search-key-space"
    const val Delete = "tv-search-key-delete"
    const val Clear = "tv-search-key-clear"
    const val Layout = "tv-search-key-layout"
    const val Results = "tv-search-results"
    const val Prompt = "tv-search-prompt"
    const val NoMatches = "tv-search-no-matches"
    const val Searching = "tv-search-searching"
    fun key(text: String) = "tv-search-key:$text"
    fun recent(query: String) = "search-recent:$query"
    fun suggestion(query: String) = "search-suggestion:$query"
}

/** The letters the keyboard offers. Arabic adds the hamza forms titles are written with. */
internal enum class TvSearchKeyboardLayout(val keys: List<String>, val rightToLeft: Boolean, val switchLabel: String) {
    Latin(
        keys = "abcdefghijklmnopqrstuvwxyz1234567890".map(Char::toString),
        rightToLeft = false,
        switchLabel = "عربي",
    ),
    Arabic(
        keys = "ابتثجحخدذرزسشصضطظعغفقكلمنهوي ةىءأإآؤئ".filterNot(Char::isWhitespace).map(Char::toString),
        rightToLeft = true,
        switchLabel = "ABC",
    ),
}

internal const val TV_SEARCH_KEYBOARD_COLUMNS = 6
internal const val TV_SEARCH_MAX_QUERY_LENGTH = 60

/** Adds typed text. Spaces never lead or repeat, so "the  " and " the" search as "the". */
internal fun tvSearchTyped(query: String, text: String): String {
    if (text.isEmpty()) return query
    if (text.isBlank()) return if (query.isBlank() || query.endsWith(' ')) query else "$query "
    return (query + text.lowercase()).take(TV_SEARCH_MAX_QUERY_LENGTH)
}

internal fun tvSearchErased(query: String): String {
    if (query.isEmpty()) return query
    val end = query.length - if (query.length >= 2 && query.last().isLowSurrogate()) 2 else 1
    return query.substring(0, end)
}

internal sealed interface TvSearchKeyInput {
    data class Type(val text: String) : TvSearchKeyInput
    data object Erase : TvSearchKeyInput
}

/**
 * Keys that type without the on-screen keyboard: a Bluetooth or phone keyboard, digit keys, and
 * the Fire TV remote's own keyboard convention of Rewind to erase and Fast-forward for a space.
 */
internal fun tvSearchHardwareInput(keyCode: Int, unicodeChar: Int): TvSearchKeyInput? = when (keyCode) {
    NativeKeyEvent.KEYCODE_DEL, NativeKeyEvent.KEYCODE_MEDIA_REWIND -> TvSearchKeyInput.Erase
    NativeKeyEvent.KEYCODE_SPACE, NativeKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> TvSearchKeyInput.Type(" ")
    else -> unicodeChar.takeIf { it > 0 && (Character.isLetterOrDigit(it) || it.toChar() in "'&-:.!") }
        ?.let { TvSearchKeyInput.Type(String(Character.toChars(it))) }
}

/** What a result card says under its title: the year, versions and time left, or what a channel shows now. */
internal fun tvSearchCardCaption(item: TvBrowseItem, editionCount: Int, year: String?): String =
    if (item.entry.isLive) {
        item.metadata
    } else {
        listOfNotNull(
            year,
            "$editionCount versions".takeIf { editionCount > 1 },
            item.entry.searchTimeLeftLabel(),
        ).joinToString(" · ")
    }

/** "35 min left" once a title has really been started; a minute's sampling says nothing. */
private fun MediaEntry.searchTimeLeftLabel(): String? {
    if (resumePositionMs < TV_SEARCH_TIME_LEFT_MIN_WATCHED_MS || !hasMeaningfulResumePosition()) return null
    val duration = durationMs?.takeIf { it > resumePositionMs } ?: return null
    return timeLeftLabel(duration - resumePositionMs)
}

private const val TV_SEARCH_TIME_LEFT_MIN_WATCHED_MS = 2 * 60_000L

/** One prepared set of results and the query it answers. */
internal data class TvSearchResults(
    val query: String = "",
    val shelves: List<TvBrowseShelf> = emptyList(),
    val captions: Map<String, String> = emptyMap(),
)

private val TvSearchPanelWidth = 264.dp
private val TvSearchKeyHeight = 32.dp
private val TvSearchKeyGap = 5.dp
private val TvSearchPosterWidth = 100.dp
private val TvSearchLandscapeWidth = 172.dp
private val TvSearchLandscapeHeight = 97.dp
private val TvSearchKeyShape = RoundedCornerShape(8.dp)
private const val TV_SEARCH_LIST_LIMIT = 4
// One fewer than suggestions: the heading and its hint take the fourth row's height.
private const val TV_SEARCH_RECENT_LIMIT = 3

private fun MediaEntry.usesLandscapeSearchCard(): Boolean = isLive || type == ContentType.EPISODE

@Composable
internal fun TvSearchScreen(
    query: String,
    results: TvSearchResults,
    preparing: Boolean,
    loading: Boolean,
    error: String?,
    onTypeQuery: (String) -> Unit,
    onSubmitQuery: (String) -> Unit,
    onRetry: () -> Unit,
    onItemClick: (TvBrowseItem) -> Unit,
    modifier: Modifier = Modifier,
    /** Results shown for one account and provider are never kept for another. */
    scopeKey: Any? = null,
    /**
     * The query as it stands right now. Keys can arrive faster than frames (a Bluetooth keyboard,
     * a phone remote), so each one must build on the previous key, not on the last composition.
     */
    readQuery: () -> String = { query },
) {
    val assistance = LocalSearchAssistanceUi.current
    val navigationRequester = LocalTelevisionNavigationFocusRequester.current
    val currentReadQuery by rememberUpdatedState(readQuery)
    var layout by rememberSaveable { mutableStateOf(TvSearchKeyboardLayout.Latin) }
    var lastKey by rememberSaveable { mutableStateOf(TvSearchTestTags.key(TvSearchKeyboardLayout.Latin.keys.first())) }
    val keyRequesters = remember { mutableMapOf<String, FocusRequester>() }
    fun requesterFor(keyId: String) = keyRequesters.getOrPut(keyId) { FocusRequester() }
    val firstResultRequester = remember { FocusRequester() }
    // A chosen suggestion or recent search hands focus to its results once they arrive.
    var resultsFocusQuery by remember { mutableStateOf<String?>(null) }
    var resultsHaveFocus by remember { mutableStateOf(false) }

    fun focusKeyboard() {
        val target = keyRequesters[lastKey] ?: requesterFor(TvSearchTestTags.key(layout.keys.first()))
        runCatching { target.requestFocus() }
    }
    fun type(text: String) {
        resultsFocusQuery = null
        onTypeQuery(tvSearchTyped(currentReadQuery(), text))
    }
    fun erase() {
        resultsFocusQuery = null
        onTypeQuery(tvSearchErased(currentReadQuery()))
    }
    fun clear() {
        resultsFocusQuery = null
        onTypeQuery("")
    }
    fun choose(text: String) {
        // The chosen row is replaced by the new query's list; park focus on the keys first.
        focusKeyboard()
        resultsFocusQuery = text
        navTrace { "searchChoose query=$text" }
        onSubmitQuery(text)
    }

    // Down from the tab bar, or the remote's Search key, enters the keyboard where it was left.
    val contentFocusSignal = LocalContentFocusSignal.current
    var handledContentFocusSignal by remember { mutableIntStateOf(contentFocusSignal) }
    LaunchedEffect(contentFocusSignal) {
        if (contentFocusSignal == handledContentFocusSignal) return@LaunchedEffect
        handledContentFocusSignal = contentFocusSignal
        repeat(3) {
            withFrameNanos { }
            val target = keyRequesters[lastKey] ?: return@repeat
            if (runCatching { target.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }

    // While the next query loads, keep showing the last results (dimmed) rather than a blank pane.
    // A parental relock or another account/provider starts over, so nothing outlives its scope.
    val lockedContentVisible = LocalTvBrowsePreparationCache.current?.lockedContentVisible ?: true
    val retained = remember(scopeKey, lockedContentVisible) { arrayOfNulls<TvSearchResults>(1) }
    val visibleResults = remember(results, lockedContentVisible) {
        results.copy(shelves = tvBrowseShelvesForVisibility(results.shelves, lockedContentVisible))
    }
    val settled = !preparing && !loading
    val shown: TvSearchResults? = when {
        query.isBlank() -> null
        visibleResults.query == query && visibleResults.shelves.isNotEmpty() && !preparing -> visibleResults
        settled -> visibleResults.copy(query = query)
        else -> retained[0]
    }
    SideEffect {
        retained[0] = if (query.isBlank()) null else shown?.takeIf { it.shelves.isNotEmpty() } ?: retained[0]
    }
    val stale = shown != null && shown.query != query

    LaunchedEffect(resultsFocusQuery, shown, stale) {
        val target = resultsFocusQuery ?: return@LaunchedEffect
        navTrace { "searchResultsFocus target=$target shown=${shown?.query} rows=${shown?.shelves?.size} settled=$settled" }
        if (shown == null || shown.query != target) return@LaunchedEffect
        if (shown.shelves.isEmpty()) {
            if (settled) resultsFocusQuery = null
            return@LaunchedEffect
        }
        repeat(3) {
            withFrameNanos { }
            val focused = runCatching { firstResultRequester.requestFocus() }
            navTrace { "searchResultsFocus request=$focused" }
            if (focused.getOrDefault(false)) {
                resultsFocusQuery = null
                return@LaunchedEffect
            }
        }
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(top = LocalTvShellContentTopInset.current + 10.dp)
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                val input = tvSearchHardwareInput(native.keyCode, native.unicodeChar) ?: return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) {
                    when (input) {
                        TvSearchKeyInput.Erase -> erase()
                        is TvSearchKeyInput.Type -> type(input.text)
                    }
                }
                true
            }
            .testTag(TvSearchTestTags.Screen),
    ) {
        Column(
            Modifier
                .padding(start = TvScreenGutter)
                .width(TvSearchPanelWidth)
                .fillMaxHeight()
                .focusProperties {
                    // Left from the results returns to the key that was last used.
                    onEnter = {
                        if (requestedFocusDirection == FocusDirection.Left) {
                            keyRequesters[lastKey]?.let { runCatching { it.requestFocus() } }
                        }
                    }
                }
                .focusGroup(),
        ) {
            TvSearchQueryLine(query = query, busy = query.isNotBlank() && (loading || preparing))
            Spacer(Modifier.height(12.dp))
            TvSearchKeyboard(
                layout = layout,
                queryIsEmpty = query.isEmpty(),
                requesterFor = ::requesterFor,
                navigationRequester = navigationRequester,
                onKeyFocused = { lastKey = it },
                onType = ::type,
                onErase = ::erase,
                onClear = ::clear,
                onSwitchLayout = {
                    layout = if (layout == TvSearchKeyboardLayout.Latin) TvSearchKeyboardLayout.Arabic else TvSearchKeyboardLayout.Latin
                },
            )
            Spacer(Modifier.height(14.dp))
            if (assistance != null) {
                TvSearchAssistList(
                    query = query,
                    recentSearches = assistance.data.recentSearches,
                    suggestions = assistance.data.suggestions,
                    onChooseRecent = { recent ->
                        // Saved again under the type it was saved with, not as a second entry.
                        assistance.selectType(recent.type)
                        choose(searchAssistanceQuery(recent.query, recent.type))
                    },
                    onChooseSuggestion = ::choose,
                    onRemove = { recent ->
                        focusKeyboard()
                        assistance.delete(recent)
                    },
                )
            }
        }
        Spacer(Modifier.width(32.dp))
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .onFocusChanged { resultsHaveFocus = it.hasFocus }
                .onKeyEvent { event ->
                    // Back from the results returns to the keyboard; Back there leaves for the tabs.
                    if (!resultsHaveFocus || (event.key != Key.Back && event.key != Key.Escape)) return@onKeyEvent false
                    if (event.type == KeyEventType.KeyUp) focusKeyboard()
                    true
                }
                .testTag(TvSearchTestTags.Results),
        ) {
            when {
                shown == null && query.isBlank() -> TvSearchPrompt()
                shown == null || (shown.shelves.isEmpty() && !settled) -> TvSearchStatus(
                    "Searching…",
                    Modifier.testTag(TvSearchTestTags.Searching),
                )
                shown.shelves.isEmpty() && error != null -> TvSearchFailure(error, onRetry)
                shown.shelves.isEmpty() -> TvSearchStatus(
                    "No results for “${query.trim()}”",
                    Modifier.testTag(TvSearchTestTags.NoMatches),
                    detail = "Check the spelling or try fewer words.",
                )
                else -> TvSearchResultRows(
                    results = shown,
                    stale = stale,
                    navigationRequester = navigationRequester,
                    firstResultRequester = firstResultRequester,
                    onItemClick = onItemClick,
                )
            }
        }
    }
}

@Composable
private fun TvSearchQueryLine(query: String, busy: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    query.ifEmpty { "Search" },
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .semantics { contentDescription = query.ifEmpty { "Search" } }
                        .testTag(TvSearchTestTags.Query),
                    color = if (query.isEmpty()) scheme.onSurfaceVariant.copy(alpha = .7f) else scheme.onSurface,
                    fontSize = 22.sp,
                    fontWeight = if (query.isEmpty()) FontWeight.Normal else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
                // A caret says where the next letter lands without a focusable field.
                Box(Modifier.padding(start = 2.dp).width(2.dp).height(24.dp).background(scheme.primary))
            }
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(1.dp).background(scheme.outlineVariant))
    }
}

@Composable
private fun TvSearchKeyboard(
    layout: TvSearchKeyboardLayout,
    queryIsEmpty: Boolean,
    requesterFor: (String) -> FocusRequester,
    navigationRequester: FocusRequester?,
    onKeyFocused: (String) -> Unit,
    onType: (String) -> Unit,
    onErase: () -> Unit,
    onClear: () -> Unit,
    onSwitchLayout: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().testTag(TvSearchTestTags.Keyboard),
        verticalArrangement = Arrangement.spacedBy(TvSearchKeyGap),
    ) {
        // Up from the top row goes back to the tab bar.
        val topRow = Modifier.focusProperties { navigationRequester?.let { up = it } }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSearchKeyGap)) {
            TvSearchKey(
                id = TvSearchTestTags.Space,
                description = "Space",
                onClick = { onType(" ") },
                requesterFor = requesterFor,
                onKeyFocused = onKeyFocused,
                modifier = topRow.weight(1.4f),
            ) { color -> Icon(Icons.Rounded.SpaceBar, null, tint = color, modifier = Modifier.size(22.dp)) }
            TvSearchKey(
                id = TvSearchTestTags.Delete,
                description = "Delete",
                onClick = onErase,
                // Holding Delete clears the whole search.
                onLongClick = onClear,
                requesterFor = requesterFor,
                onKeyFocused = onKeyFocused,
                modifier = topRow.weight(1.4f),
            ) { color -> Icon(Icons.AutoMirrored.Rounded.Backspace, null, tint = color, modifier = Modifier.size(20.dp)) }
            TvSearchKey(
                id = TvSearchTestTags.Clear,
                description = "Clear search",
                onClick = onClear,
                enabled = !queryIsEmpty,
                requesterFor = requesterFor,
                onKeyFocused = onKeyFocused,
                modifier = topRow.weight(1f),
            ) { color -> Icon(Icons.Rounded.Close, null, tint = color, modifier = Modifier.size(20.dp)) }
            TvSearchKey(
                id = TvSearchTestTags.Layout,
                description = if (layout == TvSearchKeyboardLayout.Latin) "Arabic letters" else "English letters",
                onClick = onSwitchLayout,
                requesterFor = requesterFor,
                onKeyFocused = onKeyFocused,
                modifier = topRow.weight(1.2f),
            ) { color -> Text(layout.switchLabel, color = color, fontSize = 15.sp, fontWeight = FontWeight.Medium) }
        }
        // Arabic reads from the right, so its grid starts at the top-right key.
        CompositionLocalProvider(
            LocalLayoutDirection provides if (layout.rightToLeft) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            layout.keys.chunked(TV_SEARCH_KEYBOARD_COLUMNS).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSearchKeyGap)) {
                    row.forEach { letter ->
                        key(letter) {
                            TvSearchKey(
                                id = TvSearchTestTags.key(letter),
                                description = letter,
                                onClick = { onType(letter) },
                                requesterFor = requesterFor,
                                onKeyFocused = onKeyFocused,
                                modifier = Modifier.weight(1f),
                            ) { color ->
                                Text(letter, color = color, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvSearchKey(
    id: String,
    description: String,
    onClick: () -> Unit,
    requesterFor: (String) -> FocusRequester,
    onKeyFocused: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    content: @Composable (Color) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val container = when {
        focused -> scheme.onSurface
        else -> Color.White.copy(alpha = .07f)
    }
    val contentColor = when {
        focused -> scheme.surface
        !enabled -> scheme.onSurfaceVariant.copy(alpha = .4f)
        else -> scheme.onSurface
    }
    Box(
        modifier
            .height(TvSearchKeyHeight)
            .clip(TvSearchKeyShape)
            .background(container)
            .focusRequester(requesterFor(id))
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onKeyFocused(id)
            }
            .combinedClickable(
                interactionSource = null,
                indication = null,
                onClickLabel = description,
                onLongClick = onLongClick,
                onClick = { if (enabled) onClick() },
            )
            .semantics { contentDescription = description }
            .testTag(id),
        contentAlignment = Alignment.Center,
    ) {
        content(contentColor)
    }
}

/** Recent searches while nothing is typed; title suggestions once there is a query. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvSearchAssistList(
    query: String,
    recentSearches: List<RecentSearch>,
    suggestions: List<SearchSuggestion>,
    onChooseRecent: (RecentSearch) -> Unit,
    onChooseSuggestion: (String) -> Unit,
    onRemove: (RecentSearch) -> Unit,
) {
    // The list empties while the next query's suggestions load. Keep the previous rows briefly
    // so the panel does not flicker with every key press.
    val fresh = if (query.isBlank()) emptyList() else distinctSearchSuggestions(suggestions).take(TV_SEARCH_LIST_LIMIT)
    var shownSuggestions by remember { mutableStateOf(fresh) }
    LaunchedEffect(fresh, query.isBlank()) {
        if (fresh.isEmpty() && query.isNotBlank()) delay(1_200)
        shownSuggestions = fresh
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (query.isBlank()) {
            // Searches saved under the old type filter can repeat the same words; list them once.
            val recents = recentSearches.distinctBy { searchAssistanceQuery(it.query, it.type).lowercase() }.take(TV_SEARCH_RECENT_LIMIT)
            if (recents.isNotEmpty()) {
                Text(
                    "Recent searches",
                    modifier = Modifier.padding(horizontal = 10.dp).semantics { heading() },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "Hold OK to remove",
                    modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            recents.forEach { recent ->
                key("recent:${recent.type}:${recent.query}") {
                    TvSearchListRow(
                        text = searchAssistanceLabel(recent.query, recent.type),
                        history = true,
                        onClick = { onChooseRecent(recent) },
                        // Hold OK, or press Menu, to forget a recent search.
                        onLongClick = { onRemove(recent) },
                        testTag = TvSearchTestTags.recent(recent.query),
                    )
                }
            }
        } else {
            shownSuggestions.forEach { suggestion ->
                key("suggestion:${suggestion.type}:${suggestion.mediaId}:${suggestion.query}") {
                    TvSearchListRow(
                        text = searchSuggestionLabel(suggestion),
                        history = false,
                        onClick = { onChooseSuggestion(searchAssistanceQuery(suggestion.query, suggestion.type)) },
                        testTag = TvSearchTestTags.suggestion(suggestion.query),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvSearchListRow(
    text: String,
    history: Boolean,
    onClick: () -> Unit,
    testTag: String,
    onLongClick: (() -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val contentColor = if (focused) scheme.surface else scheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .height(32.dp)
            .clip(TvSearchKeyShape)
            .background(if (focused) scheme.onSurface else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .menuKeyOpens(onLongClick)
            .combinedClickable(
                interactionSource = null,
                indication = null,
                onLongClickLabel = "Remove".takeIf { onLongClick != null },
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (history) {
            Icon(Icons.Rounded.History, null, tint = contentColor, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(
            text,
            color = contentColor,
            fontSize = 15.sp,
            fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TvSearchPrompt() {
    Column(
        Modifier.fillMaxSize().padding(bottom = 64.dp).testTag(TvSearchTestTags.Prompt),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Rounded.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .35f),
            modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text("Find a show, film or channel", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Text(
            "Results appear as you type",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TvSearchStatus(title: String, modifier: Modifier = Modifier, detail: String? = null) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, end = TvScreenGutter).then(modifier), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun TvSearchFailure(message: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, end = TvScreenGutter), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Search failed", style = MaterialTheme.typography.titleMedium)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FilledTonalButton(
            onClick = onRetry,
            modifier = Modifier.televisionActionFocusOutline().testTag(SearchTestTags.Retry),
        ) { Text("Retry") }
    }
}

@Composable
private fun TvSearchResultRows(
    results: TvSearchResults,
    stale: Boolean,
    navigationRequester: FocusRequester?,
    firstResultRequester: FocusRequester,
    onItemClick: (TvBrowseItem) -> Unit,
) {
    val listState = rememberLazyListState()
    // A new query starts at the top; Back from Details keeps the saved position.
    var listQuery by rememberSaveable { mutableStateOf(results.query) }
    LaunchedEffect(results.query) {
        if (listQuery != results.query) {
            listQuery = results.query
            listState.scrollToItem(0)
        }
    }
    val focusShelves = remember(results.shelves) {
        results.shelves.map { shelf -> BrowseFocusShelf(shelf.key, shelf.items.map(TvBrowseItem::key)) }
    }
    ReconcileBrowseFocusShelvesEffect(focusShelves, resolveMissingTarget = !stale)
    // Bring the row holding a card that Back is restoring onto the screen first.
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val pendingRestore = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    LaunchedEffect(pendingRestore, results.shelves) {
        val index = results.shelves.indexOfFirst { shelf -> shelf.items.any { it.key == pendingRestore } }
        if (index >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == index }) listState.scrollToItem(index)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = if (stale) .55f else 1f }
            .focusGroup()
            .testTag(SearchTestTags.ResultsList),
        contentPadding = PaddingValues(bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        itemsIndexed(results.shelves, key = { _, shelf -> shelf.key }, contentType = { _, _ -> "tv-search-row" }) { rowIndex, shelf ->
            TvSearchResultRow(
                shelf = shelf,
                captions = results.captions,
                upRequester = navigationRequester.takeIf { rowIndex == 0 },
                firstResultRequester = firstResultRequester.takeIf { rowIndex == 0 },
                onItemClick = onItemClick,
            )
        }
    }
}

@Composable
private fun TvSearchResultRow(
    shelf: TvBrowseShelf,
    captions: Map<String, String>,
    upRequester: FocusRequester?,
    firstResultRequester: FocusRequester?,
    onItemClick: (TvBrowseItem) -> Unit,
) {
    val rowState = rememberLazyListState()
    val itemKeys = remember(shelf.items) { shelf.items.map(TvBrowseItem::key) }
    RestoreBrowseShelfFocusEffect(rowState, itemKeys)
    Column(Modifier.fillMaxWidth().testTag(shelf.testTag)) {
        Text(
            shelf.title,
            modifier = Modifier.padding(bottom = 6.dp),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        LazyRow(
            state = rowState,
            modifier = Modifier.fillMaxWidth().focusGroup(),
            contentPadding = PaddingValues(start = 2.dp, end = TvScreenGutter, top = 4.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(shelf.items, key = { _, item -> item.key }, contentType = { _, item -> item.entry.usesLandscapeSearchCard() }) { index, item ->
                TvSearchResultCard(
                    item = item,
                    caption = captions[item.key].orEmpty(),
                    onClick = { onItemClick(item) },
                    modifier = Modifier
                        .then(if (index == 0 && firstResultRequester != null) Modifier.focusRequester(firstResultRequester) else Modifier)
                        .focusProperties { upRequester?.let { up = it } }
                        .browseJourneyFocusTarget(item.key),
                )
            }
        }
    }
}

/** A result card: the artwork, its title under it, and [caption] once focused. Also the genre grid's card. */
@Composable
internal fun TvSearchResultCard(
    item: TvBrowseItem,
    caption: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    posterWidth: Dp = TvSearchPosterWidth,
) {
    var focused by remember { mutableStateOf(false) }
    val landscape = item.entry.usesLandscapeSearchCard()
    val width: Dp = if (landscape) TvSearchLandscapeWidth else posterWidth
    val height: Dp = if (landscape) TvSearchLandscapeHeight else posterWidth * 1.5f
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.width(width)) {
        FocusSurface(
            onClick = onClick,
            onFocusChanged = { focused = it },
            focusScaleOverride = 1f,
            animateFocus = false,
            focusedElevation = 0.dp,
            lightweight = true,
            modifier = modifier
                .size(width, height)
                .semantics(mergeDescendants = true) {
                    contentDescription = listOfNotNull(item.displayTitle, item.artworkBadgeLabel, caption)
                        .filter(String::isNotBlank).joinToString(". ")
                }
                .testTag(item.testTag),
        ) {
            Box(Modifier.fillMaxSize()) {
                TvBrowseArtwork(
                    entry = item.entry,
                    featured = false,
                    displayTitle = item.displayTitle,
                    modifier = Modifier.fillMaxSize(),
                )
                item.artworkBadgeLabel?.takeIf(String::isNotBlank)?.let { label ->
                    StatusPill(
                        label,
                        if (label == liveBadgeLabel()) StatusPillKind.Live else StatusPillKind.Scrim,
                        Modifier.align(Alignment.TopEnd).padding(6.dp),
                        compact = true,
                    )
                }
                item.progress?.let { fraction ->
                    MediaProgressBar(
                        fraction,
                        Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
                    )
                }
            }
        }
        Text(
            item.displayTitle,
            modifier = Modifier.padding(top = 7.dp),
            color = if (focused) scheme.onSurface else scheme.onSurfaceVariant,
            fontSize = 13.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // Reserved for every card so rows never shift; shown only for the focused one.
        Text(
            caption.ifBlank { " " },
            modifier = Modifier.graphicsLayer { alpha = if (focused) 1f else 0f },
            color = scheme.onSurfaceVariant,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
