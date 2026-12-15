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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaWatchHistory
import dev.mohamed.openiptv.domain.VideoQualityEvidence
import dev.mohamed.openiptv.domain.mediaPresentation
import dev.mohamed.openiptv.domain.mediaTechnicalInfo
import dev.mohamed.openiptv.domain.technicalInfoDetailLabel
import java.util.Locale

internal object SearchEditionsTestTags {
    const val Screen = "search-editions-screen"
    const val List = "search-editions-list"
    const val Back = "search-editions-back"
    fun edition(mediaId: String) = "search-edition-$mediaId"
    fun history(mediaId: String) = "search-edition-history-$mediaId"
    fun historyProgress(mediaId: String) = "search-edition-history-progress-$mediaId"
    fun latestHistory(mediaId: String) = "search-edition-latest-history-$mediaId"
}

internal fun searchEditionQualityLabel(entry: MediaEntry): String =
    entry.technicalInfoDetailLabel() ?: "Not reported"

internal fun searchEditionSubtitleLabel(entry: MediaEntry): String =
    entry.mediaPresentation().subtitleCapabilities
        .map { it.detailLabel() }
        .distinct()
        .joinToString(" · ")
        .ifBlank { "Not reported" }

internal data class VersionFactUi(val label: String, val value: String, val evidence: String? = null)

internal const val VERSION_NO_FACTS_LABEL = "Quality and subtitles not reported"

/**
 * Facts that tell versions apart, listing only what was reported. A title's language/country
 * tags do not establish which audio tracks a stream carries, so audio is never listed, and
 * repeating "Not reported" per fact made every row look alike.
 */
internal fun reportedVersionFacts(entry: MediaEntry, qualityEvidence: String?): List<VersionFactUi> = buildList {
    entry.technicalInfoDetailLabel()?.let { quality -> add(VersionFactUi("Quality", quality, qualityEvidence)) }
    entry.mediaPresentation().subtitleCapabilities.map { it.detailLabel() }.distinct()
        .joinToString(" · ").takeIf(String::isNotBlank)
        ?.let { subtitles -> add(VersionFactUi("Subtitles", subtitles)) }
}

@Composable
internal fun VersionFacts(facts: List<VersionFactUi>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (facts.isEmpty()) {
            Text(
                VERSION_NO_FACTS_LABEL,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        facts.forEach { fact -> EditionFact(fact.label, fact.value, evidence = fact.evidence) }
    }
}

private fun searchEditionQualityEvidence(entry: MediaEntry): String? =
    when (entry.mediaTechnicalInfo()?.qualityEvidence) {
        VideoQualityEvidence.DECLARED_DIMENSIONS,
        VideoQualityEvidence.DECLARED_QUALITY -> "Provider reported"
        VideoQualityEvidence.MANIFEST_ADVERTISED -> "Stream advertised"
        // The detail label already identifies previews and aggregate observations.
        VideoQualityEvidence.MEDIA3_OBSERVED, null -> null
    }

private fun MediaWatchHistory.canResume(): Boolean =
    available && !completed && positionMs > 0L &&
        (durationMs <= 0L || positionMs.toDouble() < durationMs.toDouble() * .92)

internal fun searchEditionHistoryFraction(history: MediaWatchHistory): Float? =
    if (history.canResume() && history.durationMs > 0L) {
        (history.positionMs.toDouble() / history.durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
    } else null

internal fun searchEditionHistoryLabel(history: MediaWatchHistory): String {
    val episode = history.episode?.let { current ->
        when {
            current.episodeNumber > 0 && current.seasonNumber >= 0 ->
                "S${current.seasonNumber} E${current.episodeNumber}"
            current.episodeNumber > 0 -> "E${current.episodeNumber}"
            current.seasonNumber >= 0 -> "episode in S${current.seasonNumber}"
            else -> "episode"
        }
    }
    val status = when {
        !history.available -> "Last watched"
        history.completed -> "Watched"
        history.canResume() -> "Resume"
        history.positionMs > 0L -> "Last played"
        else -> "Previously played"
    }
    return buildList {
        add(listOfNotNull(status, episode).joinToString(" "))
        // Time left, as Details and Continue watching say it; where it stopped only when the
        // length is unknown. A couple of minutes in says nothing yet.
        if (!history.completed && history.positionMs >= RESUME_LABEL_MIN_WATCHED_MS) {
            if (history.durationMs > history.positionMs) {
                add(timeLeftLabel(history.durationMs - history.positionMs))
            } else {
                val seconds = history.positionMs / 1_000L
                add(
                    if (seconds >= 3_600L) {
                        String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3_600L, seconds % 3_600L / 60L, seconds % 60L)
                    } else {
                        String.format(Locale.ROOT, "%02d:%02d", seconds / 60L, seconds % 60L)
                    },
                )
            }
        }
    }.joinToString(" · ")
}

/** Retain provider order when exact-show aliases carry the same latest checkpoint. */
internal fun latestSearchEditionHistoryId(
    entries: List<MediaEntry>,
    watchHistory: Map<String, MediaWatchHistory>,
): String? = entries
    .filter { (watchHistory[it.id]?.playedAt ?: 0L) > 0L }
    .maxByOrNull { watchHistory.getValue(it.id).playedAt }
    ?.id

@Composable
internal fun SearchEditionsContent(
    entries: List<MediaEntry>,
    providerLabels: Map<Long, String>,
    onEntryClick: (MediaEntry) -> Unit,
    onBack: () -> Unit,
    watchHistory: Map<String, MediaWatchHistory> = emptyMap(),
) {
    val deviceClass = LocalAppDeviceClass.current
    val television = deviceClass.isTelevision
    val compact = deviceClass == AppDeviceClass.Phone
    val primary = entries.firstOrNull()
    val listState = rememberLazyListState()
    val initialEditionFocusRequester = remember(primary?.id) { FocusRequester() }
    val backFocusRequester = remember { FocusRequester() }
    val journeyState = LocalBrowseJourneyState.current
    val journeyKey = LocalBrowseJourneyRouteKey.current
    val entryKeys = remember(entries) { entries.map(MediaEntry::id) }
    val latestHistoryId = remember(entries, watchHistory) {
        latestSearchEditionHistoryId(entries, watchHistory)
    }
    // Focus opens on the copy watched last, else the first.
    val initialIndex = entries.indexOfFirst { it.id == latestHistoryId }.coerceAtLeast(0)
    var initialFocusHandled by remember(primary?.id) { mutableStateOf(false) }
    // Where focus opened before watch history was read; the viewer's first key keeps it there.
    var provisionalFocusId by remember(primary?.id) { mutableStateOf<String?>(null) }

    ReconcileBrowseFocusShelvesEffect(
        shelves = listOf(
            BrowseFocusShelf("versions-back", listOf(SearchEditionsTestTags.Back)),
            BrowseFocusShelf("versions", entryKeys),
        ),
    )
    RestoreBrowseShelfFocusEffect(listState, entryKeys)
    LaunchedEffect(primary?.id, television, latestHistoryId) {
        if (!television) return@LaunchedEffect
        // Watch history is read after the screen opens; it moves focus only while focus is still
        // where the screen put it.
        val following = initialFocusHandled
        if (following && (provisionalFocusId == null || provisionalFocusId == latestHistoryId)) return@LaunchedEffect
        withFrameNanos { }
        if (!following && journeyKey != null && (
                journeyState?.pendingFocusRestore(journeyKey) != null ||
                    journeyState?.hasActiveFocus(journeyKey) == true
                )
        ) {
            initialFocusHandled = true
            return@LaunchedEffect
        }
        // Saved scroll can outlive the in-memory focus history after activity recreation.
        // With no target to restore, compose the initial version before requesting focus.
        if (primary != null) listState.scrollToItem((initialIndex - 1).coerceAtLeast(0))
        repeat(3) {
            withFrameNanos { }
            if (following && provisionalFocusId == null) return@LaunchedEffect
            if (!following && journeyKey != null && (
                    journeyState?.pendingFocusRestore(journeyKey) != null ||
                        journeyState?.hasActiveFocus(journeyKey) == true
                    )
            ) {
                initialFocusHandled = true
                return@LaunchedEffect
            }
            val requester = if (primary == null) backFocusRequester else initialEditionFocusRequester
            if (runCatching { requester.requestFocus() }.getOrDefault(false)) {
                initialFocusHandled = true
                provisionalFocusId = if (latestHistoryId == null) primary?.id else null
                return@LaunchedEffect
            }
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) provisionalFocusId = null
                false
            }
            .testTag(SearchEditionsTestTags.Screen),
    ) {
        val shortHeader = maxHeight < 480.dp
        Column(Modifier.fillMaxSize()) {
            val background = MaterialTheme.colorScheme.background
            Box(
                Modifier.fillMaxWidth().heightIn(min = when {
                    shortHeader -> 0.dp
                    compact -> 174.dp
                    else -> 160.dp
                }),
            ) {
                primary?.let { entry ->
                    MediaBackdrop(entry, Modifier.matchParentSize())
                    Box(
                        Modifier.matchParentSize().background(
                            Brush.horizontalGradient(
                                listOf(background, background.copy(alpha = .88f), background.copy(alpha = .48f)),
                            ),
                        ),
                    )
                    Box(
                        Modifier.matchParentSize().background(
                            Brush.verticalGradient(listOf(Color.Transparent, background)),
                        ),
                    )
                }
                Column(
                    Modifier.fillMaxWidth().padding(
                        horizontal = if (television) 40.dp else 12.dp,
                        vertical = if (shortHeader) 6.dp else 12.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = if (shortHeader) Arrangement.spacedBy(16.dp) else Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = onBack,
                            modifier = Modifier
                                .then(
                                    if (television && !shortHeader) {
                                        Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
                                    } else Modifier,
                                )
                                .focusRequester(backFocusRequester)
                                .browseJourneyFocusTarget(SearchEditionsTestTags.Back)
                                .testTag(SearchEditionsTestTags.Back),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Back to search")
                        }
                        if (shortHeader) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    primary?.mediaPresentation()?.displayTitle ?: "Available versions",
                                    modifier = Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${entries.size} versions",
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        } else if (entries.isNotEmpty() && !compact) {
                            Text(
                                "${entries.size} versions",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                    if (!shortHeader) Text(
                        primary?.mediaPresentation()?.displayTitle ?: "Available versions",
                        modifier = Modifier.semantics { heading() },
                        style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = if (compact) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    primary?.takeUnless { shortHeader }?.let { entry ->
                        Text(
                            listOfNotNull(
                                when (entry.type) {
                                    ContentType.SERIES -> "Series"
                                    ContentType.MOVIE -> "Movie"
                                    ContentType.LIVE -> "Live TV"
                                    ContentType.EPISODE -> "Episode"
                                },
                                entry.mediaPresentation().year?.toString(),
                            ).joinToString(" · "),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            if (primary == null) {
                EmptyState("No versions available", "Return to search to find this title again.", Modifier.weight(1f))
                return@Column
            }
            if (!shortHeader) Row(
                Modifier.fillMaxWidth().padding(
                    horizontal = if (television) 44.dp else 16.dp,
                    vertical = 10.dp,
                ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (compact) "${entries.size} versions" else "Available versions",
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!compact) {
                    Text(
                        if (primary.type == ContentType.SERIES) "Choose a version to explore its episodes" else "Choose a version to continue",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().focusGroup().testTag(SearchEditionsTestTags.List),
                contentPadding = PaddingValues(
                    start = if (television) 40.dp else 12.dp,
                    end = if (television) 40.dp else 12.dp,
                    top = 4.dp,
                    bottom = if (television) 28.dp else 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                    SearchEditionRow(
                        entry = entry,
                        ordinal = index + 1,
                        providerLabel = providerLabels[entry.providerId]?.takeIf(String::isNotBlank) ?: "Provider",
                        compact = compact,
                        history = watchHistory[entry.id],
                        mostRecentlyWatched = latestHistoryId == entry.id,
                        modifier = Modifier
                            .then(if (index == initialIndex) Modifier.focusRequester(initialEditionFocusRequester) else Modifier)
                            .then(if (index == 0) Modifier.focusProperties { up = backFocusRequester } else Modifier)
                            .browseJourneyFocusTarget(entry.id)
                            .testTag(SearchEditionsTestTags.edition(entry.id)),
                        onClick = { onEntryClick(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchEditionRow(
    entry: MediaEntry,
    ordinal: Int,
    providerLabel: String,
    compact: Boolean,
    history: MediaWatchHistory?,
    mostRecentlyWatched: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val facts = reportedVersionFacts(entry, searchEditionQualityEvidence(entry))
    FocusSurface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        focusScaleOverride = 1f,
        animateFocus = false,
    ) {
        Column {
            if (compact) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    EditionSourceHeading(entry, ordinal, providerLabel)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        VersionFacts(facts, Modifier.weight(1f))
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Open version", tint = MaterialTheme.colorScheme.primary)
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 106.dp).padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EditionSourceHeading(entry, ordinal, providerLabel, Modifier.weight(1.55f))
                    VersionFacts(facts, Modifier.weight(1.6f))
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = "Open version",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            history?.let { progress ->
                EditionHistoryStrip(
                    mediaId = entry.id,
                    history = progress,
                    mostRecentlyWatched = mostRecentlyWatched,
                    compact = compact,
                    modifier = Modifier.fillMaxWidth().padding(
                        start = if (compact) 16.dp else 18.dp,
                        end = if (compact) 16.dp else 18.dp,
                        bottom = if (compact) 16.dp else 12.dp,
                    ),
                )
            }
        }
    }
}

@Composable
private fun EditionHistoryStrip(
    mediaId: String,
    history: MediaWatchHistory,
    mostRecentlyWatched: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val fraction = searchEditionHistoryFraction(history)
    val accent = if (history.completed || !history.available) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else MaterialTheme.colorScheme.primary
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.primary.copy(alpha = .07f),
        shape = RoundedCornerShape(6.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (compact && mostRecentlyWatched) {
                EditionLatestHistoryLabel(mediaId)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    when {
                        history.completed -> Icons.Rounded.CheckCircle
                        history.canResume() -> Icons.Rounded.PlayArrow
                        else -> Icons.Rounded.History
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accent,
                )
                Text(
                    searchEditionHistoryLabel(history),
                    modifier = Modifier.weight(1f).testTag(SearchEditionsTestTags.history(mediaId)),
                    color = accent,
                    style = if (television) MaterialTheme.typography.labelLarge.copy(
                        fontSize = 16.sp, lineHeight = 22.sp,
                    ) else MaterialTheme.typography.labelLarge,
                )
                if (!compact && mostRecentlyWatched) {
                    EditionLatestHistoryLabel(mediaId)
                }
            }
            fraction?.let { progress ->
                MediaProgressBar(
                    progress = progress,
                    modifier = Modifier.fillMaxWidth().height(3.dp)
                        .testTag(SearchEditionsTestTags.historyProgress(mediaId)),
                    // This panel is light on phones; the default track is drawn for dark artwork.
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .16f),
                )
            }
        }
    }
}

@Composable
private fun EditionLatestHistoryLabel(mediaId: String) {
    Text(
        "Latest progress",
        modifier = Modifier.testTag(SearchEditionsTestTags.latestHistory(mediaId)),
        color = MaterialTheme.colorScheme.primary,
        style = if (LocalAppDeviceClass.current.isTelevision) MaterialTheme.typography.labelSmall.copy(
            fontSize = 14.sp, lineHeight = 20.sp,
        ) else MaterialTheme.typography.labelSmall,
    )
}

@Composable
private fun EditionSourceHeading(
    entry: MediaEntry,
    ordinal: Int,
    providerLabel: String,
    modifier: Modifier = Modifier,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = .12f), shape = RoundedCornerShape(6.dp)) {
            Box(
                Modifier.defaultMinSize(minWidth = 30.dp, minHeight = 30.dp)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    ordinal.toString().padStart(2, '0'),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                providerLabel,
                style = if (television) MaterialTheme.typography.titleSmall.copy(
                    fontSize = 16.sp, lineHeight = 22.sp,
                ) else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                entry.name,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = if (television) MaterialTheme.typography.bodySmall.copy(
                    fontSize = 14.sp, lineHeight = 20.sp,
                ) else MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EditionFact(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    evidence: String? = null,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val labelStyle = if (television) MaterialTheme.typography.labelSmall.copy(
        fontSize = 14.sp, lineHeight = 20.sp,
    ) else MaterialTheme.typography.labelSmall
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = labelStyle)
        Text(value, style = if (television) MaterialTheme.typography.bodyMedium.copy(
            fontSize = 16.sp, lineHeight = 22.sp,
        ) else MaterialTheme.typography.bodyMedium)
        evidence?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = labelStyle) }
    }
}
