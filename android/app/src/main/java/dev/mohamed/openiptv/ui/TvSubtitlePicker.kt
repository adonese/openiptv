package dev.mohamed.openiptv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import dev.mohamed.openiptv.subtitle.SubtitleSearchResult

private enum class SubtitleSection(val label: String) {
    Tracks("Tracks"), Online("Online search"), Appearance("Appearance"),
}

@Composable
internal fun TvSubtitlePickerDialog(
    options: List<TrackPickerUiOption>,
    subtitleSize: SubtitleSize?,
    onSubtitleSizeChange: ((SubtitleSize) -> Unit)?,
    subtitleStyle: SubtitleStyle?,
    onSubtitleStyleChange: ((SubtitleStyle) -> Unit)?,
    onlineSubtitles: OnlineSubtitleUiState?,
    onlineSearchAvailable: Boolean,
    onlineSubtitleLanguage: SubtitleLanguage,
    onOnlineLanguageChange: (SubtitleLanguage) -> Unit,
    onOnlineQueryChange: (String) -> Unit,
    onOnlineSearch: () -> Unit,
    onOnlineSelect: (SubtitleSearchResult) -> Unit,
    onSubtitleDelayChange: (Long) -> Unit,
    onSubtitleDelayReset: () -> Unit,
    onSubtitleSyncLive: (() -> Unit)? = null,
    streamSyncOffer: StreamSubtitleSyncOffer? = null,
    /** The player's subtitle languages (Settings), which the applied subtitle can be translated into. */
    subtitleTranslationLanguages: List<SubtitleLanguage> = emptyList(),
    onTranslate: ((SubtitleLanguage) -> Unit)? = null,
    embeddedTranslation: EmbeddedTranslationOffer? = null,
    onDefault: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sections = buildList {
        add(SubtitleSection.Tracks)
        if (onlineSearchAvailable && onlineSubtitles != null) add(SubtitleSection.Online)
        if (subtitleSize != null || subtitleStyle != null || onlineSubtitles?.active == true) {
            add(SubtitleSection.Appearance)
        }
    }
    var section by remember { mutableStateOf(SubtitleSection.Tracks) }
    val tabFocus = remember { SubtitleSection.entries.associateWith { FocusRequester() } }
    val contentFocus = remember(section) { FocusRequester() }
    val inputModeManager = LocalInputModeManager.current
    val activeOnline = onlineSubtitles?.active == true
    val selectedTrackIndex = options.indexOfFirst { it.selected && it.enabled }
    val initialTrackIndex = when {
        activeOnline -> 1
        selectedTrackIndex >= 0 -> selectedTrackIndex + 1
        else -> 0
    }
    var dismissed by remember { mutableStateOf(false) }
    val dismissOnce = {
        if (!dismissed) {
            dismissed = true
            onDismiss()
        }
    }
    val initialFocus = remember { TrackPickerInitialFocus() }
    val translationTargets = if (onTranslate != null) {
        onlineSubtitles?.translationTargets(subtitleTranslationLanguages).orEmpty()
    } else emptyList()
    val appliedNotice = rememberAppliedSubtitleCheck(onlineSubtitles)
        ?.notice(builtIn = false, onlineSearch = SubtitleSection.Online in sections)
    // A notice's way to another subtitle: Online search, with the remote on its tab.
    val findAnother: (() -> Unit)? = if (SubtitleSection.Online in sections) {
        {
            section = SubtitleSection.Online
            runCatching { tabFocus.getValue(SubtitleSection.Online).requestFocus() }
        }
    } else null
    var focusedTranslateTarget by remember { mutableStateOf<SubtitleLanguage?>(null) }
    // Removing the focused action also reports a focus loss; that loss must not clear the flag.
    val currentTranslationTargets by rememberUpdatedState(translationTargets)
    LaunchedEffect(Unit) {
        inputModeManager.requestInputMode(InputMode.Keyboard)
    }
    // A finished translation replaces the action with the applied Arabic row; keep the remote there.
    LaunchedEffect(translationTargets) {
        val focused = focusedTranslateTarget
        if (focused != null && focused !in translationTargets) {
            focusedTranslateTarget = null
            runCatching { contentFocus.requestFocus() }
        }
    }
    // Opening Online search is the request: search once in the chosen language, never in a loop.
    LaunchedEffect(section) {
        val state = onlineSubtitles ?: return@LaunchedEffect
        if (
            section == SubtitleSection.Online && state.results.isEmpty() && !state.loading &&
            state.error == null && state.query.isNotBlank()
        ) {
            onOnlineSearch()
        }
    }
    AlertDialog(
        onDismissRequest = dismissOnce,
        containerColor = MaterialTheme.colorScheme.surface,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(0.9f)
            .trackPickerUserMoveGuard(initialFocus)
            .consumeTvModalEscapingKeys(onBack = dismissOnce)
            .testTag(PlayerTestTags.TrackPickerDialog),
        title = { Text("Subtitles") },
        text = {
            // Enter the selected track once the dialog window has focus, unless the remote moved first.
            val windowInfo = LocalWindowInfo.current
            val initialContentFocus = contentFocus
            LaunchedEffect(initialFocus) { initialFocus.place(windowInfo, initialContentFocus) }
            Column(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().focusGroup().selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        sections.forEach { tab ->
                            SubtitleSectionTab(
                                label = tab.label,
                                selected = section == tab,
                                onSelect = { section = tab },
                                modifier = Modifier.weight(1f).focusRequester(tabFocus.getValue(tab))
                                    .focusProperties { down = contentFocus }
                                    .testTag(PlayerTestTags.subtitleSection(tab.label)),
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                key(section) {
                    val listState = rememberLazyListState(
                        initialFirstVisibleItemIndex = if (section == SubtitleSection.Tracks) initialTrackIndex else 0,
                    )
                    val firstItemModifier = Modifier.focusProperties { up = tabFocus.getValue(section) }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                            .testTag(PlayerTestTags.TrackPickerList),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (section) {
                            SubtitleSection.Tracks -> {
                                item(key = "off") {
                                    TrackPickerOptionButton(
                                        label = "Off", selected = !activeOnline && selectedTrackIndex < 0,
                                        enabled = true, onClick = onDefault,
                                        modifier = firstItemModifier.fillMaxWidth()
                                            .then(if (initialTrackIndex == 0) Modifier.focusRequester(contentFocus) else Modifier)
                                            .testTag(PlayerTestTags.TrackPickerDefaultOption),
                                    )
                                }
                                if (activeOnline) {
                                    item(key = "active-online") {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TrackPickerOptionButton(
                                                label = onlineSubtitles?.activeArtifact?.onlineSubtitleDisplayLabel().orEmpty(), selected = true,
                                                enabled = true, onClick = dismissOnce,
                                                modifier = Modifier.fillMaxWidth().focusRequester(contentFocus)
                                                    .testTag(PlayerTestTags.onlineSubtitleResult(onlineSubtitles?.activeResultId.orEmpty())),
                                            )
                                            appliedNotice?.let { InUseSubtitleNotice(it, findAnother) }
                                        }
                                    }
                                    onlineSubtitles?.liveTranslation?.error?.let { message ->
                                        item(key = "live-translation-error") {
                                            Text(
                                                message,
                                                color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.testTag(PlayerTestTags.SubtitleTranslateError),
                                            )
                                        }
                                    }
                                }
                                if (activeOnline && streamSyncOffer != null) {
                                    item(key = "stream-timing-sync") {
                                        SubtitleStreamSyncAction(streamSyncOffer)
                                    }
                                }
                                if (onTranslate != null) {
                                    translationTargets.forEach { target ->
                                        item(key = "translate-${target.name}") {
                                            val (translation, busy) = onlineSubtitles.translateActionState(target)
                                            SubtitleTranslateAction(
                                                target = target,
                                                state = translation,
                                                busy = busy,
                                                onTranslate = { onTranslate(target) },
                                                buttonModifier = Modifier.onFocusChanged { focus ->
                                                    if (focus.isFocused) {
                                                        focusedTranslateTarget = target
                                                    } else if (focusedTranslateTarget == target && target in currentTranslationTargets) {
                                                        focusedTranslateTarget = null
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                items(options, key = { it.key }) { option ->
                                    val inUse = !activeOnline && option.selected
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TrackPickerOptionButton(
                                            label = option.label, selected = inUse,
                                            enabled = option.enabled, onClick = option.onClick,
                                            modifier = Modifier.fillMaxWidth()
                                                .then(if (!activeOnline && option == options.getOrNull(selectedTrackIndex)) {
                                                    Modifier.focusRequester(contentFocus)
                                                } else Modifier)
                                                .testTag(PlayerTestTags.trackPickerOption(option.key)),
                                        )
                                        option.subtitleCheck
                                            ?.notice(builtIn = true, onlineSearch = findAnother != null)
                                            ?.let { notice ->
                                                // A track not in use only names its issue; the one in use explains it.
                                                if (inUse) {
                                                    InUseSubtitleNotice(notice, findAnother)
                                                } else {
                                                    SubtitleFileNoticeRow(notice, Modifier.padding(horizontal = 12.dp), showDetail = false)
                                                }
                                            }
                                    }
                                }
                                embeddedTranslation?.targets?.forEach { target ->
                                    item(key = "embedded-translate-${target.name}") {
                                        SubtitleTranslateAction(
                                            target = target,
                                            state = null,
                                            onTranslate = { embeddedTranslation.onTranslate(target) },
                                        )
                                    }
                                }
                                if (options.isEmpty() && !activeOnline) {
                                    item { Text("This video has no embedded subtitles. Try Online search.") }
                                }
                            }
                            SubtitleSection.Online -> {
                                val state = onlineSubtitles ?: return@LazyColumn
                                item(key = "search") {
                                    OnlineSubtitleControls(
                                        state = state, language = onlineSubtitleLanguage,
                                        onQueryChange = onOnlineQueryChange, onSearch = onOnlineSearch,
                                        onLanguageChange = onOnlineLanguageChange,
                                        onDelayChange = onSubtitleDelayChange, onDelayReset = onSubtitleDelayReset,
                                        queryModifier = firstItemModifier.fillMaxWidth().focusRequester(contentFocus),
                                        showTiming = false,
                                        appliedNotice = appliedNotice,
                                    )
                                }
                                items(state.results, key = { "online:${it.id}:${it.fileId}" }) { result ->
                                    OnlineSubtitleResultRow(
                                        result = result,
                                        selected = state.activeResultId == result.id,
                                        pending = state.loading && state.pendingResultId == result.id,
                                        // Keep the remote on the chosen row while its download is in progress.
                                        enabled = true,
                                        onClick = { if (!state.loading) onOnlineSelect(result) },
                                        modifier = Modifier.testTag(PlayerTestTags.onlineSubtitleResult(result.id)),
                                    )
                                }
                            }
                            SubtitleSection.Appearance -> {
                                if (subtitleStyle != null && onSubtitleStyleChange != null) {
                                    item(key = "style") {
                                        Column(firstItemModifier) {
                                            EnumSetting(
                                                title = "Subtitle appearance", current = subtitleStyle.label,
                                                values = SubtitleStyle.entries.map(SubtitleStyle::label),
                                                selectedFocusRequester = contentFocus,
                                                onSelect = { label -> SubtitleStyle.entries.firstOrNull { it.label == label }?.let(onSubtitleStyleChange) },
                                            )
                                        }
                                    }
                                }
                                if (subtitleSize != null && onSubtitleSizeChange != null) {
                                    item(key = "size") {
                                        Column(if (subtitleStyle == null) firstItemModifier else Modifier) {
                                            EnumSetting(
                                                title = "Subtitle size", current = subtitleSize.label,
                                                values = SubtitleSize.entries.map(SubtitleSize::label),
                                                selectedFocusRequester = contentFocus.takeIf { subtitleStyle == null },
                                                onSelect = { label -> SubtitleSize.entries.firstOrNull { it.label == label }?.let(onSubtitleSizeChange) },
                                            )
                                        }
                                    }
                                }
                                if (activeOnline && onlineSubtitles?.liveTranslation == null) {
                                    item(key = "timing") {
                                        val synced = streamSyncOffer?.state?.takeIf { it.status == StreamSubtitleSyncStatus.SYNCED }
                                        val timingSummary = if (synced != null) {
                                            streamTimingSyncSummary(synced, streamSyncOffer.playbackPositionMs, onlineSubtitles.delayMs)
                                        } else {
                                            subtitleTimingLabel(onlineSubtitles.delayMs, onlineSubtitles.timingFromOtherVersion)
                                        }
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text("Subtitle timing", style = MaterialTheme.typography.titleSmall)
                                            Text(timingSummary, Modifier.testTag(PlayerTestTags.OnlineSubtitleOffset))
                                            if (streamSyncOffer != null) {
                                                SubtitleStreamSyncAction(streamSyncOffer)
                                            }
                                            if (onSubtitleSyncLive != null) {
                                                // Timing is judged against the picture, so it is set over playing video.
                                                TrackPickerCommandButton(
                                                    "Adjust while watching", onSubtitleSyncLive,
                                                    Modifier.fillMaxWidth().testTag(PlayerTestTags.SubtitleSyncAdjustLive),
                                                )
                                            } else {
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    SubtitleDelayButton("Earlier 0.50 s", -500, onSubtitleDelayChange)
                                                    SubtitleDelayButton("Later 0.50 s", 500, onSubtitleDelayChange)
                                                }
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    SubtitleDelayButton("Earlier 0.05 s", -50, onSubtitleDelayChange)
                                                    SubtitleDelayButton("Later 0.05 s", 50, onSubtitleDelayChange)
                                                }
                                            }
                                            TrackPickerCommandButton("Reset timing", onSubtitleDelayReset)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TrackPickerCloseButton(onClick = dismissOnce)
        },
    )
}

/**
 * A section tab. Like TV tabs elsewhere, it opens as the remote reaches it, so Left and Right
 * browse the sections and OK is not needed; the open one is underlined, with no check mark.
 */
@Composable
private fun SubtitleSectionTab(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .onFocusChanged { if (it.isFocused) onSelect() }
            .televisionActionFocusOutline(radius = 12.dp)
            .clip(shape)
            .selectable(selected = selected, role = Role.Tab, onClick = onSelect)
            .heightIn(min = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) colors.primary else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(colors.primary),
            )
        }
    }
}

/** The subtitle in use's notice, and a way to look for another when Online search is offered. */
@Composable
private fun InUseSubtitleNotice(notice: SubtitleFileNotice, onFindAnother: (() -> Unit)?) {
    SubtitleFileNoticeRow(notice, Modifier.padding(horizontal = 12.dp))
    if (onFindAnother != null) {
        TrackPickerCommandButton(
            "Find another subtitle", onFindAnother,
            Modifier.fillMaxWidth().testTag(PlayerTestTags.SubtitleFindAnother),
        )
    }
}
