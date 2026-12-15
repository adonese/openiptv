package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.VideoQualityEvidence
import dev.mohamed.openiptv.domain.mediaTechnicalInfo

internal object SeriesVersionsTestTags {
    const val Title = "details-series-versions-title"
    const val Loading = "details-series-versions-loading"
    const val Error = "details-series-versions-error"
    const val Empty = "details-series-versions-empty"
    const val Retry = "details-series-versions-retry"
    const val Panel = "details-series-versions-panel"
    fun row(mediaId: String) = "details-series-version-$mediaId"
}

internal const val SERIES_VERSION_FOCUS_PREFIX = "series-version:"
internal fun seriesVersionFocusKey(mediaId: String): String = "$SERIES_VERSION_FOCUS_PREFIX$mediaId"
internal fun seriesVersionItemKey(mediaId: String): String = "series-version-row:$mediaId"

/** Upstream catalog sources can share a single locally connected provider profile. */
internal fun seriesVersionProviderLabel(entry: MediaEntry, providerLabels: Map<Long, String>): String {
    entry.metadata["openiptv:server_provider_name"]?.trim()?.takeIf(String::isNotBlank)?.let { return it }
    val connectedProvider = providerLabels[entry.providerId]?.trim()?.takeIf(String::isNotBlank) ?: "Provider"
    val serverProvider = entry.metadata["openiptv:server_provider_id"]?.trim()?.takeIf(String::isNotBlank)
    return if (serverProvider == null) connectedProvider else "$connectedProvider · Source $serverProvider"
}

internal fun seriesVersionQualityEvidence(entry: MediaEntry): String? =
    when (entry.mediaTechnicalInfo()?.qualityEvidence) {
        VideoQualityEvidence.DECLARED_DIMENSIONS,
        VideoQualityEvidence.DECLARED_QUALITY -> "Provider reported"
        VideoQualityEvidence.MANIFEST_ADVERTISED -> "Stream advertised"
        VideoQualityEvidence.MEDIA3_OBSERVED -> "Video observed"
        null -> null
    }

/** A pending version restore must survive an independent versions request. */
internal fun shouldDiscardDetailsJourneyFocus(
    pendingFocus: String?,
    availableTargets: Set<String>,
    episodesLoading: Boolean,
    versionsLoading: Boolean,
): Boolean = pendingFocus != null && pendingFocus !in availableTargets &&
    if (pendingFocus.startsWith(SERIES_VERSION_FOCUS_PREFIX)) !versionsLoading else !episodesLoading

internal fun LazyListScope.seriesVersionsSection(
    source: MediaEntry,
    versions: List<MediaEntry>,
    loading: Boolean,
    error: String?,
    providerLabels: Map<Long, String>,
    deviceClass: AppDeviceClass,
    onOpenVersion: (MediaEntry) -> Unit,
    onRetry: () -> Unit,
) {
    item(key = "series-versions-title:${source.id}", contentType = "details-section-title") {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                .testTag(SeriesVersionsTestTags.Title),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Other versions", modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text("The same series from your connected providers.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    // Cached offers keep their position while a refresh status appears or disappears.
    items(versions, key = { seriesVersionItemKey(it.id) }, contentType = { "details-series-version" }) { version ->
        SeriesVersionRow(
            entry = version,
            providerLabel = seriesVersionProviderLabel(version, providerLabels),
            onClick = { onOpenVersion(version) },
            modifier = Modifier.browseJourneyFocusTarget(seriesVersionFocusKey(version.id))
                .padding(horizontal = detailsFocusRowHorizontalPadding(deviceClass))
                .testTag(SeriesVersionsTestTags.row(version.id)),
        )
    }
    if (loading) {
        item(key = "series-versions-loading:${source.id}", contentType = "details-status") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                    .padding(vertical = 8.dp).testTag(SeriesVersionsTestTags.Loading),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text(if (versions.isEmpty()) "Finding other versions…" else "Updating other versions…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (error != null) {
        item(key = "series-versions-error:${source.id}", contentType = "details-status") {
            OutlinedCard(
                Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                    .fillMaxWidth().testTag(SeriesVersionsTestTags.Error),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (versions.isEmpty()) "Other versions unavailable" else "Couldn’t update other versions",
                        fontWeight = FontWeight.SemiBold)
                    Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FilledTonalButton(onClick = onRetry, modifier = Modifier.testTag(SeriesVersionsTestTags.Retry)) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                        Text("Retry", Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
    }
    if (versions.isEmpty() && !loading && error == null) {
        item(key = "series-versions-empty:${source.id}", contentType = "details-status") {
            Text("No other versions found in your connected providers.",
                modifier = Modifier.padding(horizontal = utilityScreenHorizontalPadding(deviceClass))
                    .testTag(SeriesVersionsTestTags.Empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The line under the panel's heading: a movie's copies arrive best first from the catalog. */
internal fun versionsPanelSubtitle(source: MediaEntry): String =
    if (source.type == ContentType.MOVIE) "Other copies of this movie, best first."
    else "The same series from your connected providers."

/**
 * TV: the other versions open in a side panel over Details instead of following every episode.
 * Back closes it. Opening a version leaves it open, so Back from that version's Details returns
 * to the same row through the journey focus target. Movie Details uses the same panel; a movie
 * copy's row leads with the provider's own title for it (its market section) and names
 * burned-in subtitles plainly.
 */
@Composable
internal fun SeriesVersionsPanel(
    source: MediaEntry,
    versions: List<MediaEntry>,
    loading: Boolean,
    error: String?,
    providerLabels: Map<Long, String>,
    onOpenVersion: (MediaEntry) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    /** Movie copies' header-read facts by media id, shown on their rows as they arrive. */
    trackFacts: Map<String, MeasuredTracks> = emptyMap(),
    preferredLanguage: String = "",
) {
    // Dialog content has its own Android ComposeView; keep the caller's text scale and direction.
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val firstRowRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val journeyState = LocalBrowseJourneyState.current
    val journeyRouteKey = LocalBrowseJourneyRouteKey.current
    val pendingFocus = journeyRouteKey?.let { journeyState?.pendingFocusRestore(it) }
    val restoredIndex = versions.indexOfFirst { seriesVersionFocusKey(it.id) == pendingFocus }
    val restoringVersion = pendingFocus?.startsWith(SERIES_VERSION_FOCUS_PREFIX) == true
    // One initial focus per opening: a consumed restore must not hand focus back to the first row.
    var initialFocusHandled by remember(source.id) { mutableStateOf(false) }
    RouteModalActiveEffect()
    LaunchedEffect(source.id, restoredIndex, restoringVersion, versions.isNotEmpty()) {
        if (initialFocusHandled) return@LaunchedEffect
        if (restoredIndex >= 0) {
            // The row's journey target takes focus once it is composed.
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == restoredIndex + 1 }) {
                listState.scrollToItem(restoredIndex + 1)
            }
            initialFocusHandled = true
            return@LaunchedEffect
        }
        // A restored row may still be loading; wait for it rather than taking the first row.
        if (restoringVersion || versions.isEmpty()) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { firstRowRequester.requestFocus() }.getOrDefault(false)) {
                initialFocusHandled = true
                return@LaunchedEffect
            }
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalDensity provides density, LocalLayoutDirection provides layoutDirection) {
            Box(
                Modifier.fillMaxSize().consumeTvModalEscapingKeys(onBack = onDismiss),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(.5f)
                        .widthIn(max = 480.dp)
                        .testTag(SeriesVersionsTestTags.Panel),
                    shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item(key = "series-versions-title:${source.id}", contentType = "details-section-title") {
                            Column(
                                Modifier.fillMaxWidth().padding(bottom = 4.dp).testTag(SeriesVersionsTestTags.Title),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text("Other versions", modifier = Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                                Text(versionsPanelSubtitle(source),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        items(versions, key = { seriesVersionItemKey(it.id) }, contentType = { "details-series-version" }) { version ->
                            val rowModifier = Modifier.browseJourneyFocusTarget(seriesVersionFocusKey(version.id))
                                .then(
                                    if (version.id == versions.first().id) Modifier.focusRequester(firstRowRequester)
                                    else Modifier,
                                )
                                .testTag(SeriesVersionsTestTags.row(version.id))
                            if (source.type == ContentType.MOVIE) {
                                MovieVersionRow(
                                    entry = version,
                                    sourceLabel = movieVersionSourceLabel(version, versions, providerLabels),
                                    measured = trackFacts[version.id],
                                    preferredLanguage = preferredLanguage,
                                    onClick = { onOpenVersion(version) },
                                    modifier = rowModifier,
                                )
                            } else {
                                SeriesVersionRow(
                                    entry = version,
                                    providerLabel = seriesVersionProviderLabel(version, providerLabels),
                                    onClick = { onOpenVersion(version) },
                                    modifier = rowModifier,
                                )
                            }
                        }
                        if (loading) {
                            item(key = "series-versions-loading:${source.id}", contentType = "details-status") {
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag(SeriesVersionsTestTags.Loading),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                                    Text(if (versions.isEmpty()) "Finding other versions…" else "Updating other versions…",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if (error != null) {
                            item(key = "series-versions-error:${source.id}", contentType = "details-status") {
                                OutlinedCard(Modifier.fillMaxWidth().testTag(SeriesVersionsTestTags.Error)) {
                                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(if (versions.isEmpty()) "Other versions unavailable" else "Couldn’t update other versions",
                                            fontWeight = FontWeight.SemiBold)
                                        Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        FilledTonalButton(
                                            onClick = onRetry,
                                            modifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                                .testTag(SeriesVersionsTestTags.Retry),
                                        ) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = null)
                                            Text("Retry", Modifier.padding(start = 8.dp))
                                        }
                                    }
                                }
                            }
                        }
                        if (versions.isEmpty() && !loading && error == null) {
                            item(key = "series-versions-empty:${source.id}", contentType = "details-status") {
                                Text("No other versions found in your connected providers.",
                                    modifier = Modifier.testTag(SeriesVersionsTestTags.Empty),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SeriesVersionRow(
    entry: MediaEntry,
    providerLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val compact = LocalAppDeviceClass.current == AppDeviceClass.Phone
    val facts = reportedVersionFacts(entry, seriesVersionQualityEvidence(entry))
    FocusSurface(onClick = onClick, modifier = modifier.fillMaxWidth(),
        focusScaleOverride = 1f, animateFocus = false, focusedElevation = 0.dp) {
        if (compact) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SeriesVersionSource(entry, providerLabel, Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Open version",
                        tint = MaterialTheme.colorScheme.primary)
                }
                VersionFacts(facts)
            }
        } else {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 88.dp).padding(horizontal = 18.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                SeriesVersionSource(entry, providerLabel, Modifier.weight(1.3f))
                VersionFacts(facts, Modifier.weight(1.2f))
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Open version",
                    modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/**
 * A movie copy: the provider's title for it (its market section), the source only when copies
 * come from several, then one grey line of facts ("4K · Subtitles EN, AR · Audio EN") and, on its
 * own line in the warning colour, burned-in text.
 */
@Composable
private fun MovieVersionRow(
    entry: MediaEntry,
    sourceLabel: String?,
    measured: MeasuredTracks?,
    preferredLanguage: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val facts = remember(entry, measured, preferredLanguage) { entry.movieVersionFacts(measured, preferredLanguage) }
    FocusSurface(onClick = onClick, modifier = modifier.fillMaxWidth(),
        focusScaleOverride = 1f, animateFocus = false, focusedElevation = 0.dp) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(entry.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                listOfNotNull(sourceLabel, facts.details).forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                facts.subtitles?.takeIf { facts.burnedIn }?.let { line ->
                    Text(line, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Medium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Open version",
                modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun SeriesVersionSource(entry: MediaEntry, label: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(entry.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
