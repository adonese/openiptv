package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.account.RecentSearch
import dev.mohamed.openiptv.account.SearchAssistance
import dev.mohamed.openiptv.account.SearchSuggestion
import java.util.Locale
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.domain.providerTitleForDisplay

internal data class SearchAssistanceUi(
    val data: SearchAssistance,
    val request: (String, ContentType?) -> Unit,
    val submit: (String) -> Unit,
    val delete: (RecentSearch?) -> Unit,
    val providerId: Long? = null,
    val queryFocusRequester: FocusRequester? = null,
    val firstContentFocusRequester: FocusRequester? = null,
    /** Sets Search's type filter, so a replayed recent search shows what it showed before. */
    val selectType: (ContentType?) -> Unit = {},
)
internal val LocalSearchAssistanceUi = staticCompositionLocalOf<SearchAssistanceUi?> { null }

/** A recent or suggested query as it reads on screen, without provider codes or a year. */
internal fun searchAssistanceLabel(text: String, type: ContentType?): String =
    if (type == ContentType.LIVE) parseProviderTitle(text).displayTitle else providerTitleForDisplay(text)

/**
 * What choosing a recent search or suggestion searches for: the words its label shows. A
 * suggestion carries the provider's raw title, such as "EN - Hunter x Hunter (2011)". Search
 * requires every word, so replaying that code and year finds only the one edition and hides
 * the title's other language editions.
 */
internal fun searchAssistanceQuery(text: String, type: ContentType?): String =
    searchAssistanceLabel(text, type).trim().takeIf { label -> label.any(Char::isLetterOrDigit) } ?: text

/** Years distinguish remakes even when the server has already cleaned the display title. */
internal fun searchSuggestionLabel(suggestion: SearchSuggestion): String {
    val title = searchAssistanceLabel(suggestion.title, suggestion.type)
    if (suggestion.type == ContentType.LIVE) return title
    val year = parseProviderTitle(suggestion.title).year ?: parseProviderTitle(suggestion.query).year
    return if (year != null) "$title ($year)" else title
}

internal fun distinctSearchSuggestions(suggestions: List<SearchSuggestion>): List<SearchSuggestion> =
    suggestions.distinctBy { searchSuggestionLabel(it).lowercase(Locale.ROOT) to it.type }

@Composable
internal fun SearchAssistanceQueryEffect(query: String, filter: ContentType?, accountEpoch: Long) {
    val bindings = LocalSearchAssistanceUi.current
    LaunchedEffect(query, filter, accountEpoch, bindings?.providerId) { bindings?.request?.invoke(query, filter) }
}

/** Late responses never move focus; explicit deletion transfers it before removing its button. */
@Composable
internal fun TvSearchSuggestionPanel(
    query: String,
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
    fallbackFocusRequester: FocusRequester? = null,
    firstFocusRequester: FocusRequester? = null,
    sideBySide: Boolean = false,
) {
    val bindings = LocalSearchAssistanceUi.current ?: return
    val recents = bindings.data.recentSearches.takeIf { query.isBlank() }.orEmpty().take(5)
    // Collapse provider editions while retaining separate works with different years.
    val suggestions = distinctSearchSuggestions(bindings.data.suggestions).take(5)
    val clearRequester = remember { FocusRequester() }
    val firstSuggestionRequester = remember { FocusRequester() }
    fun deleteAndRetainFocus(recent: RecentSearch?) {
        val next = when {
            recent != null && recents.size > 1 -> clearRequester
            suggestions.isNotEmpty() -> firstSuggestionRequester
            else -> fallbackFocusRequester ?: bindings.queryFocusRequester
        }
        if (next != null) runCatching { next.requestFocus() }
        bindings.delete(recent)
    }
    if (recents.isEmpty() && suggestions.isEmpty()) return
    val recentSection: @Composable (Modifier) -> Unit = { sectionModifier ->
        Column(sectionModifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Recent searches", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { deleteAndRetainFocus(null) }, modifier = Modifier.focusRequester(clearRequester).televisionActionFocusOutline().testTag("search-history-clear")) { Text("Clear all") }
            }
            recents.forEach { recent -> key("recent:${recent.type}:${recent.query}") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = {
                        bindings.selectType(recent.type)
                        onSubmit(searchAssistanceQuery(recent.query, recent.type))
                    }, modifier = Modifier.weight(1f).then(if (recent == recents.first() && firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier)
                        .focusProperties { if (recent == recents.first() && fallbackFocusRequester != null) up = fallbackFocusRequester }
                        .televisionActionFocusOutline().testTag("search-recent:${recent.query}")) {
                        Icon(Icons.Rounded.History, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(searchAssistanceLabel(recent.query, recent.type), Modifier.weight(1f).padding(start = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        recent.type?.let { Text(it.displayName(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    IconButton(onClick = { deleteAndRetainFocus(recent) }, modifier = Modifier.televisionActionFocusOutline().testTag("search-history-remove:${recent.query}")) {
                        Icon(Icons.Rounded.Close, contentDescription = "Remove ${recent.query}", modifier = Modifier.size(20.dp))
                    }
                }
            } }
        }
    }
    val suggestionSection: @Composable (Modifier) -> Unit = { sectionModifier ->
        Column(sectionModifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                Text(if (query.isBlank()) "Explore your library" else "Suggestions", style = MaterialTheme.typography.titleMedium)
            }
            suggestions.forEach { suggestion -> key("suggestion:${suggestion.type}:${suggestion.mediaId}:${suggestion.query}") {
                OutlinedButton(onClick = { onSubmit(searchAssistanceQuery(suggestion.query, suggestion.type)) }, modifier = Modifier.fillMaxWidth()
                    .then(if (suggestion == suggestions.first()) Modifier.focusRequester(firstSuggestionRequester) else Modifier)
                    .then(if (suggestion == suggestions.first() && recents.isEmpty() && firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier)
                    .focusProperties { if (suggestion == suggestions.first() && recents.isEmpty() && fallbackFocusRequester != null) up = fallbackFocusRequester }
                    .televisionActionFocusOutline().testTag("search-suggestion:${suggestion.query}")) {
                    Text(searchSuggestionLabel(suggestion), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(suggestion.type.displayName(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } }
        }
    }
    // Side by side, five recents and five suggestions fit one TV screen without scrolling.
    if (sideBySide && recents.isNotEmpty() && suggestions.isNotEmpty()) {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            recentSection(Modifier.weight(1f))
            suggestionSection(Modifier.weight(1f))
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (recents.isNotEmpty()) recentSection(Modifier.fillMaxWidth())
            if (suggestions.isNotEmpty()) suggestionSection(Modifier.fillMaxWidth())
        }
    }
}
