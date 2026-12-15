package dev.mohamed.openiptv.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.playback.CapturedSubtitleTrack
import dev.mohamed.openiptv.subtitle.SubtitleDownloadArtifact
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult
import java.util.Locale

/**
 * Language chips for an online subtitle search. Picking one searches again at once, so a remote
 * user reaches Arabic (or any listed language) in a single press. Remote focus entering the row
 * lands on the chosen language rather than the nearest chip.
 */
@Composable
internal fun OnlineSubtitleLanguageRow(
    selected: SubtitleLanguage,
    onSelect: (SubtitleLanguage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val selectedFocus = remember { FocusRequester() }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            Icons.Rounded.Translate,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Row(
            Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .focusProperties {
                    onEnter = {
                        if (requestedFocusDirection != FocusDirection.Enter) selectedFocus.requestFocus()
                    }
                }
                .focusGroup()
                .testTag(PlayerTestTags.OnlineSubtitleLanguages),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            onlineSubtitleLanguageChoices().forEach { language ->
                val isSelected = language == selected
                FilterChip(
                    selected = isSelected,
                    onClick = { if (!isSelected || television) onSelect(language) },
                    label = { Text(language.label) },
                    leadingIcon = if (isSelected) {
                        { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp)) }
                    } else {
                        null
                    },
                    modifier = Modifier
                        .then(if (isSelected) Modifier.focusRequester(selectedFocus) else Modifier)
                        .televisionActionFocusOutline(radius = 8.dp)
                        .semantics {
                            role = Role.RadioButton
                            this.selected = isSelected
                        }
                        .testTag(PlayerTestTags.onlineSubtitleLanguage(language.name)),
                )
            }
        }
    }
}

/**
 * One action under the applied subtitle: translate it into the viewer's language. While the catalog
 * works it reads "Translating to Arabic… 3 of 15" and stays focusable, so the remote never loses
 * its place; a failure shows one short line and offers the action again.
 */
@Composable
internal fun SubtitleTranslateAction(
    target: SubtitleLanguage,
    state: SubtitleTranslationUiState?,
    onTranslate: () -> Unit,
    modifier: Modifier = Modifier,
    buttonModifier: Modifier = Modifier,
    /** Another language's translation is running; pressing this one waits for it. */
    busy: Boolean = false,
) {
    val running = state?.running == true
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TrackPickerCommandButton(
                label = subtitleTranslationActionLabel(target, state),
                onClick = { if (!running && !busy) onTranslate() },
                modifier = buttonModifier
                    .weight(1f)
                    .semantics { stateDescription = if (running) "Translating" else "" }
                    .testTag(PlayerTestTags.SubtitleTranslate),
            )
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp).size(18.dp)
                        .testTag(PlayerTestTags.SubtitleTranslateProgress),
                    strokeWidth = 2.dp,
                )
            }
        }
        state?.error?.takeIf { !running }?.let { message ->
            Text(
                message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 12.dp).testTag(PlayerTestTags.SubtitleTranslateError),
            )
        }
    }
}

/** The Subtitles dialog's offer to translate the selected built-in track, and what pressing it does. */
internal class EmbeddedTranslationOffer(
    val targets: List<SubtitleLanguage>,
    val onTranslate: (SubtitleLanguage) -> Unit,
)

/** The Subtitles dialog's manual action to sync an active online subtitle's timing to the stream's cues. */
internal class StreamSubtitleSyncOffer(
    val state: StreamSubtitleSyncUiState?,
    val tracks: List<CapturedSubtitleTrack>,
    val playbackPositionMs: Long,
    val onToggle: () -> Unit,
)

/**
 * Manual button to match an active online subtitle's timing to the stream's embedded subtitle
 * cues. Shows a spinner while locking, a selected checkmark once synced, and a short message on
 * failure; pressing again turns stream sync off.
 */
@Composable
internal fun SubtitleStreamSyncAction(
    offer: StreamSubtitleSyncOffer,
    modifier: Modifier = Modifier,
    buttonModifier: Modifier = Modifier,
) {
    val state = offer.state
    val status = state?.status
    val busy = status == StreamSubtitleSyncStatus.SYNCING || status == StreamSubtitleSyncStatus.WAITING_FOR_CUES
    val synced = status == StreamSubtitleSyncStatus.SYNCED
    val label = streamTimingSyncButtonLabel(state, offer.tracks, offer.playbackPositionMs)
    val detail = streamTimingSyncDetailLabel(state, offer.playbackPositionMs)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Keep one stable row node across idle/syncing/synced so TV remote focus never drops on toggle.
            TrackPickerRowButton(
                label = label,
                selected = synced,
                enabled = true,
                onClick = offer.onToggle,
                reserveSelectedMark = synced,
                modifier = buttonModifier
                    .weight(1f)
                    .semantics {
                        role = Role.Switch
                        selected = synced
                        stateDescription = when {
                            synced -> "Synced to stream"
                            busy -> "Syncing"
                            else -> "Off"
                        }
                    }
                    .testTag(PlayerTestTags.SubtitleStreamSync),
            )
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp).size(18.dp)
                        .testTag(PlayerTestTags.SubtitleStreamSyncProgress),
                    strokeWidth = 2.dp,
                )
            }
        }
        if (detail != null) {
            Text(
                detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        state?.error?.takeIf { status == StreamSubtitleSyncStatus.FAILED }?.let { message ->
            Text(
                message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 12.dp).testTag(PlayerTestTags.SubtitleStreamSyncError),
            )
        }
    }
}

/** The running translation's state for [target]'s button, and whether another language's is running. */
internal fun OnlineSubtitleUiState?.translateActionState(target: SubtitleLanguage): Pair<SubtitleTranslationUiState?, Boolean> {
    val current = this?.currentTranslation() ?: return null to false
    return if (current.targetLanguage == target) current to false else null to current.running
}

/** Every searchable language, with "All languages" last. */
internal fun onlineSubtitleLanguageChoices(): List<SubtitleLanguage> =
    SubtitleLanguage.entries.filter { it != SubtitleLanguage.ALL } + SubtitleLanguage.ALL

/** One status line under the search controls: progress, the outcome, or what to do next. */
@Composable
internal fun OnlineSubtitleSummary(
    state: OnlineSubtitleUiState,
    language: SubtitleLanguage,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 24.dp).testTag(PlayerTestTags.OnlineSubtitleStatus),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        val error = state.error
        Text(
            text = error ?: onlineSubtitleSummaryText(state, language),
            color = if (error != null) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun onlineSubtitleSummaryText(state: OnlineSubtitleUiState, language: SubtitleLanguage): String {
    val searched = state.resultsLanguage ?: language
    return when {
        state.loading && state.pendingResultId != null -> "Loading subtitle…"
        state.loading -> if (language == SubtitleLanguage.ALL) {
            "Searching subtitles in all languages…"
        } else {
            "Searching ${language.label} subtitles…"
        }
        state.results.isNotEmpty() -> {
            val count = state.results.size
            if (searched == SubtitleLanguage.ALL) {
                val languages = state.results.map { it.language.lowercase(Locale.ROOT) }.distinct().size
                "${countLabel(count, "subtitle")} in ${countLabel(languages, "language")} · best match first"
            } else {
                "${countLabel(count, "${searched.label} subtitle")} · best match first"
            }
        }
        state.active -> "Using ${state.activeArtifact?.onlineSubtitleDisplayLabel().orEmpty()}"
        else -> "Pick a language, then the release that matches this video."
    }
}

internal fun onlineSubtitleEmptyMessage(language: SubtitleLanguage): String =
    if (language == SubtitleLanguage.ALL) {
        "No matching subtitles found"
    } else {
        "No ${language.label} subtitles found. Try another language or All languages."
    }

/** "Arabic · Ozark.S01E01.720p…" for an applied download, whatever code its label starts with. */
internal fun SubtitleDownloadArtifact.onlineSubtitleDisplayLabel(): String {
    if (language.isBlank()) return label
    val release = when {
        label.startsWith("$language · ") -> label.removePrefix("$language · ")
        label == language -> ""
        else -> label
    }.trim()
    val name = subtitleLanguageName(language)
    return if (release.isBlank()) name else "$name · $release"
}

/** The release a result names, which is what the viewer matches against their copy. */
internal fun SubtitleSearchResult.onlineResultTitle(): String =
    releaseName.ifBlank { fileName.substringBeforeLast('.', fileName) }.ifBlank { "Untitled subtitle" }

internal enum class OnlineSubtitleFactTone { Normal, Positive, Warning }

internal data class OnlineSubtitleFact(val text: String, val tone: OnlineSubtitleFactTone = OnlineSubtitleFactTone.Normal)

/**
 * Short facts under a result's release name, most useful first. A machine translation leads, so
 * the one-line row never cuts the warning off.
 */
internal fun SubtitleSearchResult.onlineResultFacts(): List<OnlineSubtitleFact> = buildList {
    if (machineTranslated || aiTranslated) add(OnlineSubtitleFact("Machine translated", OnlineSubtitleFactTone.Warning))
    add(OnlineSubtitleFact(if (language.isBlank()) "Unknown language" else subtitleLanguageName(language)))
    if (movieHashMatch) add(OnlineSubtitleFact("Matches this file", OnlineSubtitleFactTone.Positive))
    if (downloadCount > 0L) add(OnlineSubtitleFact("${compactCount(downloadCount)} downloads"))
    rating?.takeIf { it > 0.0 }?.let { add(OnlineSubtitleFact(String.format(Locale.ROOT, "★ %.1f", it))) }
    if (trusted) add(OnlineSubtitleFact("Trusted", OnlineSubtitleFactTone.Positive))
    if (hearingImpaired) add(OnlineSubtitleFact("SDH"))
}

internal fun compactCount(value: Long): String = when {
    value >= 1_000_000L -> String.format(Locale.ROOT, "%.1fM", value / 1_000_000.0).replace(".0M", "M")
    value >= 10_000L -> "${value / 1_000L}K"
    value >= 1_000L -> String.format(Locale.ROOT, "%.1fK", value / 1_000.0).replace(".0K", "K")
    else -> value.toString()
}

/** A search result: release name, facts (the language among them), and the applied or loading state. */
@Composable
internal fun OnlineSubtitleResultRow(
    result: SubtitleSearchResult,
    selected: Boolean,
    pending: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val container = when {
        selected -> colors.primaryContainer
        else -> colors.surfaceContainerHigh
    }
    val content = if (selected) colors.onPrimaryContainer else colors.onSurface
    val secondary = if (selected) colors.onPrimaryContainer.copy(alpha = 0.8f) else colors.onSurfaceVariant
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        color = container,
        contentColor = content,
        modifier = modifier
            .fillMaxWidth()
            .televisionActionFocusOutline(radius = 16.dp)
            .semantics {
                role = Role.RadioButton
                this.selected = selected
            },
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    result.onlineResultTitle(),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val facts = result.onlineResultFacts()
                val positive = if (selected) content else colors.primary
                Text(
                    buildAnnotatedString {
                        facts.forEachIndexed { index, fact ->
                            if (index > 0) append("  ·  ")
                            val color = when (fact.tone) {
                                OnlineSubtitleFactTone.Normal -> Color.Unspecified
                                OnlineSubtitleFactTone.Positive -> positive
                                OnlineSubtitleFactTone.Warning -> colors.error
                            }
                            withStyle(SpanStyle(color = color)) { append(fact.text) }
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            when {
                pending -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = content)
                selected -> Icon(
                    Icons.Rounded.Check,
                    contentDescription = "In use",
                    modifier = Modifier.size(22.dp).testTag(PlayerTestTags.TrackPickerSelectedMark),
                )
            }
        }
    }
}
