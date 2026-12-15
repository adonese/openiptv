@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.playback.capturedSubtitleTrackFor
import android.content.Context
import android.os.SystemClock
import android.widget.FrameLayout
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.CaptioningManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPicture
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.measuredTracks
import dev.mohamed.openiptv.playback.containerTrack
import dev.mohamed.openiptv.data.ContentRating
import dev.mohamed.openiptv.data.BufferProfile
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.quickSubtitleLanguages
import dev.mohamed.openiptv.data.SubtitleSize
import dev.mohamed.openiptv.data.SubtitleStyle
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.MediaSegment
import dev.mohamed.openiptv.domain.MediaSegmentType
import dev.mohamed.openiptv.domain.nextEpisodeIndex
import dev.mohamed.openiptv.domain.parseProviderTitle
import dev.mohamed.openiptv.domain.playerQualityBadgeLabel
import dev.mohamed.openiptv.playback.isLiveOffAir
import dev.mohamed.openiptv.playback.AudioTrackPreference
import dev.mohamed.openiptv.playback.CATCHUP_REOPEN_SETTLE_MS
import dev.mohamed.openiptv.playback.programDurationMs
import dev.mohamed.openiptv.playback.programPositionMs
import dev.mohamed.openiptv.playback.reopenStartAt
import dev.mohamed.openiptv.playback.seekableEndMs
import dev.mohamed.openiptv.playback.seeksNatively
import dev.mohamed.openiptv.playback.streamPositionMs
import dev.mohamed.openiptv.playback.DEFAULT_AUDIO_LANGUAGE
import dev.mohamed.openiptv.playback.PLAYER_SEEK_BURST_IDLE_MS
import dev.mohamed.openiptv.playback.PlayerFactory
import dev.mohamed.openiptv.playback.PlaybackCapabilities
import dev.mohamed.openiptv.playback.LiveStreamRecoveryException
import dev.mohamed.openiptv.playback.isRecoverableBufferStall
import dev.mohamed.openiptv.playback.LiveWindowRecoveryBudget
import dev.mohamed.openiptv.playback.checkpointSessionKey
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.playback.PlaybackTimelineKind
import dev.mohamed.openiptv.playback.PlaybackTimelineObservation
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import dev.mohamed.openiptv.playback.RecommendationPlaybackTelemetry
import dev.mohamed.openiptv.playback.accumulatedSeekTargetMs
import dev.mohamed.openiptv.playback.bestAudioTrackIndex
import dev.mohamed.openiptv.playback.classifyPlaybackFailure
import dev.mohamed.openiptv.playback.PlaybackSessionQuality
import dev.mohamed.openiptv.playback.playbackSessionContainer
import dev.mohamed.openiptv.playback.playbackSessionErrorCode
import dev.mohamed.openiptv.playback.playbackSessionStartKind
import dev.mohamed.openiptv.playback.classifyPlaybackCapabilities
import dev.mohamed.openiptv.playback.clampSeekTargetMs
import dev.mohamed.openiptv.playback.observePlaybackTimeline
import dev.mohamed.openiptv.playback.matchesPlaybackMediaItem
import dev.mohamed.openiptv.playback.playbackMediaRequestKey
import dev.mohamed.openiptv.playback.playOrReplay
import dev.mohamed.openiptv.playback.selectableSubtitleTracks
import dev.mohamed.openiptv.playback.showPausePlaybackAction
import dev.mohamed.openiptv.playback.toMediaItem
import dev.mohamed.openiptv.playback.togglePlaybackIntent
import dev.mohamed.openiptv.playback.EmbeddedSubtitleCues
import dev.mohamed.openiptv.subtitle.SubtitleFileCheck
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceKind
import dev.mohamed.openiptv.subtitle.inheritedSubtitleTrackIndex
import dev.mohamed.openiptv.subtitle.SubtitleTrackDescriptor
import dev.mohamed.openiptv.subtitle.bestSubtitleTrackIndex
import dev.mohamed.openiptv.subtitle.preferredSubtitleTrackIndex
import dev.mohamed.openiptv.subtitle.primarySubtitleLanguage
import dev.mohamed.openiptv.subtitle.nextEpisodeSubtitleDemandReached
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal object PlayerTestTags {
    const val PlayerRoot = "player-root"
    const val PlaybackErrorModal = "playback-error-modal"
    const val PlaybackErrorTitle = "playback-error-title"
    const val PlaybackErrorMessage = "playback-error-message"
    const val PlaybackErrorGuidance = "playback-error-guidance"
    const val PlaybackErrorClose = "playback-error-close"
    const val PlaybackErrorRetry = "playback-error-retry"
    const val PlaybackErrorDetail = "playback-error-detail"
    const val RateAction = "player-rate-action"
    const val PlaybackErrorWatchCopy = "playback-error-watch-copy"
    const val LiveOffAirWatchCopy = "live-off-air-watch-copy"
    const val LiveOffAirBack = "live-off-air-back"
    const val LiveOffAirRetry = "live-off-air-retry"
    const val PreviousChannel = "previous-channel"
    const val ChannelDown = "channel-down"
    const val ChannelUp = "channel-up"
    const val GoLive = "player-go-live"
    const val StartOver = "player-start-over"
    /** Catch-up's Go live: leaves the archive for the channel's live stream. */
    const val CatchupGoLive = "player-catchup-go-live"
    const val PlaybackMode = "player-playback-mode"
    const val Close = "player-close"
    const val TogglePlayback = "player-toggle-playback"
    const val SeekBack = "player-seek-back"
    const val SeekForward = "player-seek-forward"
    const val SeekSlider = "player-seek-slider"
    const val SeekTrack = "player-seek-track"
    const val SeekThumb = "player-seek-thumb"
    const val SeekIndicator = "player-seek-indicator"
    const val TogglePlaybackVisual = "player-toggle-playback-visual"
    const val ControlHelp = "player-control-help"
    /** Retired ordinary-focus label; kept so tests can assert it never returns. */
    const val ControlFocusLabel = "player-control-focus-label"
    const val PrimaryControls = "player-primary-controls"
    const val SecondaryActions = "player-secondary-actions"
    const val OptionsAction = "player-options-action"
    const val OptionsMenu = "player-options-menu"
    const val DiagnosticsAction = "player-diagnostics-action"
    const val DiagnosticsPanel = "player-diagnostics-panel"
    const val SegmentAction = "player-segment-action"
    const val AutoSkipNote = "player-auto-skip-note"
    const val AudioAction = "player-audio-action"
    const val SubtitleAction = "player-subtitle-action"
    const val FavoriteAction = "player-favorite-action"
    const val RecordAction = "player-record-action"
    const val MultiViewAction = "player-multiview-action"
    const val ExternalAction = "player-external-action"
    const val SleepAction = "player-sleep-action"
    const val BufferingOverlay = "player-buffering-overlay"
    const val BufferingRetry = "player-buffering-retry"
    const val MultiViewRoot = "multiview-root"
    const val PictureInPicture = "player-pip"
    const val SleepTimerMenu = "sleep-timer-menu"
    const val SleepTimerFirstOption = "sleep-timer-first-option"
    const val SleepTimerCancel = "sleep-timer-cancel"
    const val TrackPickerDialog = "track-picker-dialog"
    const val TrackPickerDefaultOption = "track-picker-default-option"
    const val TrackPickerClose = "track-picker-close"
    const val TrackPickerList = "track-picker-list"
    const val TrackPickerSelectedMark = "track-picker-selected-mark"
    fun subtitleSection(label: String): String = "subtitle-section-$label"
    const val OnlineSubtitleQuery = "online-subtitle-query"
    const val OnlineSubtitleSearch = "online-subtitle-search"
    const val OnlineSubtitleStatus = "online-subtitle-status"
    const val OnlineSubtitleOffset = "online-subtitle-offset"
    const val ExternalSubtitleOverlay = "external-subtitle-overlay"
    fun trackPickerOption(key: String): String = "track-picker-option-$key"
    fun onlineSubtitleResult(id: String): String = "online-subtitle-result-$id"
    const val OnlineSubtitleLanguages = "online-subtitle-languages"
    const val SubtitleQuickBar = "player-subtitle-quick-bar"
    fun subtitleQuick(key: String): String = "player-subtitle-quick-$key"
    fun onlineSubtitleLanguage(name: String): String = "online-subtitle-language-$name"
    const val SubtitleTranslate = "subtitle-translate"
    const val SubtitleTranslateProgress = "subtitle-translate-progress"
    const val SubtitleTranslateError = "subtitle-translate-error"
    fun subtitleOffset(deltaMs: Long): String = "online-subtitle-offset-$deltaMs"
    const val SubtitleTimingAction = "player-subtitle-timing-action"
    const val SubtitleSyncAdjustLive = "subtitle-sync-adjust-live"
    const val SubtitleSync = "player-subtitle-sync"
    const val SubtitleSyncValue = "player-subtitle-sync-value"
    const val SubtitleSyncEarlier = "player-subtitle-sync-earlier"
    const val SubtitleSyncLater = "player-subtitle-sync-later"
    const val SubtitleSyncDone = "player-subtitle-sync-done"
    const val SubtitleStreamSync = "subtitle-stream-sync"
    const val SubtitleStreamSyncProgress = "subtitle-stream-sync-progress"
    const val SubtitleStreamSyncError = "subtitle-stream-sync-error"
    const val SubtitleFileNotice = "subtitle-file-notice"
    const val SubtitleFindAnother = "subtitle-find-another"
}

internal data class TrackPickerUiOption(
    val key: String,
    val label: String,
    val selected: Boolean,
    val enabled: Boolean,
    val onClick: () -> Unit,
    /** What a built-in subtitle track's lines read so far show; null when it was not checked. */
    val subtitleCheck: SubtitleFileCheck? = null,
)

internal enum class PlayerOverlayKind {
    AUDIO_TRACKS,
    SUBTITLE_TRACKS,
    SLEEP_TIMER,
}

internal enum class PlayerControlReturnTarget {
    PRIMARY,
    AUDIO,
    SUBTITLES,
    SLEEP,
}

/** Track selection is a transient configuration task; completion returns to playback control. */
internal fun playerControlReturnTargetAfterOverlay(kind: PlayerOverlayKind): PlayerControlReturnTarget =
    when (kind) {
        PlayerOverlayKind.AUDIO_TRACKS,
        PlayerOverlayKind.SUBTITLE_TRACKS,
        -> PlayerControlReturnTarget.PRIMARY
        PlayerOverlayKind.SLEEP_TIMER -> PlayerControlReturnTarget.SLEEP
    }

internal const val STALLED_BUFFERING_THRESHOLD_MS = 20_000L
internal const val PLAYBACK_RETRY_LOOKBACK_MS = 2_000L
internal const val EXTERNAL_SUBTITLE_POLL_INTERVAL_MS = 50L
internal const val PLAYER_CONTROL_HELP_DURATION_MS = 4_000L

internal enum class PlayerControlLongPressKeyAction {
    PassThrough,
    StartPress,
    ShowHelp,
    Consume,
    FinishLongPress,
}

internal fun playerControlLongPressKeyAction(
    keyCode: Int,
    action: Int,
    repeatCount: Int,
    longPressConsumed: Boolean,
): PlayerControlLongPressKeyAction {
    val activationKey = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
        keyCode == KeyEvent.KEYCODE_BUTTON_A
    if (!activationKey) return PlayerControlLongPressKeyAction.PassThrough
    return when {
        action == KeyEvent.ACTION_DOWN && repeatCount == 0 -> PlayerControlLongPressKeyAction.StartPress
        action == KeyEvent.ACTION_DOWN && !longPressConsumed -> PlayerControlLongPressKeyAction.ShowHelp
        action == KeyEvent.ACTION_DOWN -> PlayerControlLongPressKeyAction.Consume
        action == KeyEvent.ACTION_UP && longPressConsumed -> PlayerControlLongPressKeyAction.FinishLongPress
        else -> PlayerControlLongPressKeyAction.PassThrough
    }
}

internal fun playerControlHelpMessage(label: String): String = when (label) {
    "Playback position" -> "Choose where playback resumes"
    "Close player" -> "Return to browsing"
    "Play / pause" -> "Start or pause playback"
    "Back 10 seconds" -> "Move playback back by 10 seconds"
    "Forward 10 seconds" -> "Move playback forward by 10 seconds"
    "Go live" -> "Catch up with the live broadcast"
    "Watch live" -> "Leave this programme for the channel live"
    else -> label
}

/**
 * Just above the controls' timeline while they show ([controlsContentHeight] is how high their
 * timeline and buttons reach, rating row included); low in the corner while they don't.
 */
internal fun playerSegmentActionBottomInset(controlsVisible: Boolean, controlsContentHeight: Dp): Dp = when {
    !controlsVisible -> 46.dp
    controlsContentHeight > 0.dp -> controlsContentHeight + 16.dp
    // First frame of the controls, before they are measured: a typical TV band.
    else -> 122.dp
}

/**
 * How far above the bottom subtitles must sit to stay clear of the player's own UI: over the
 * controls' timeline while they show, over Skip Intro while it shows. Zero leaves them in place.
 */
internal fun playerSubtitleBottomLift(controlsContentHeight: Dp?, segmentActionInset: Dp?): Dp {
    val controls = controlsContentHeight?.takeIf { it > 0.dp }?.let { it + 16.dp } ?: 0.dp
    val action = segmentActionInset?.let { it + PLAYER_SEGMENT_ACTION_HEIGHT + 8.dp } ?: 0.dp
    return maxOf(controls, action)
}

/** Media3's bottom padding for a lift of [liftPx] in a view [heightPx] tall; at least its default. */
internal fun subtitleBottomPaddingFraction(liftPx: Int, heightPx: Int): Float =
    if (heightPx <= 0) {
        SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION
    } else {
        (liftPx.toFloat() / heightPx).coerceIn(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION, .5f)
    }

private val PLAYER_SEGMENT_ACTION_HEIGHT = 52.dp

/** Up or Down on a focused Skip Intro moves into the controls; Left and Right seek. */
internal fun skipActionKeyEntersControls(keyCode: Int, repeatCount: Int): Boolean =
    repeatCount == 0 && (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)

internal enum class PlayerSegmentActionKind {
    SKIP_INTRO,
    SKIP_RECAP,
    NEXT_EPISODE,
}

internal data class PlayerSegmentAction(
    val kind: PlayerSegmentActionKind,
    val segment: MediaSegment,
) {
    val label: String
        get() = when (kind) {
            PlayerSegmentActionKind.SKIP_INTRO -> "Skip intro"
            PlayerSegmentActionKind.SKIP_RECAP -> "Skip recap"
            PlayerSegmentActionKind.NEXT_EPISODE -> "Next episode"
        }

    /** One Next Episode prompt spans adjacent/overlapping outro and credits regions. */
    val stableKey: String
        get() = when (kind) {
            PlayerSegmentActionKind.NEXT_EPISODE -> kind.name
            else -> "${kind.name}:${segment.startMs}:${segment.endMs}"
        }
}

internal fun playerSegmentActionAt(
    segments: List<MediaSegment>,
    positionMs: Long,
    hasNextEpisode: Boolean,
    /** Playback has ended: with an episode after this one, Next Episode stays offered. */
    ended: Boolean = false,
): PlayerSegmentAction? {
    if (ended && hasNextEpisode) {
        return PlayerSegmentAction(
            PlayerSegmentActionKind.NEXT_EPISODE,
            MediaSegment(MediaSegmentType.CREDITS, positionMs, positionMs),
        )
    }
    return segments
        .asSequence()
        .filter { segment ->
            segment.startMs >= 0L &&
                segment.endMs > segment.startMs &&
                positionMs >= segment.startMs &&
                positionMs < segment.endMs
        }
        .mapNotNull { segment ->
            when (segment.type) {
                MediaSegmentType.INTRO -> PlayerSegmentAction(PlayerSegmentActionKind.SKIP_INTRO, segment)
                MediaSegmentType.RECAP -> PlayerSegmentAction(PlayerSegmentActionKind.SKIP_RECAP, segment)
                MediaSegmentType.OUTRO,
                MediaSegmentType.CREDITS -> if (hasNextEpisode) {
                    PlayerSegmentAction(PlayerSegmentActionKind.NEXT_EPISODE, segment)
                } else {
                    null
                }
                MediaSegmentType.PREVIEW,
                MediaSegmentType.COMMERCIAL -> null
            }
        }
        .minWithOrNull(
            compareBy<PlayerSegmentAction> { action ->
                when (action.kind) {
                    PlayerSegmentActionKind.SKIP_INTRO -> 0
                    PlayerSegmentActionKind.SKIP_RECAP -> 1
                    PlayerSegmentActionKind.NEXT_EPISODE -> 2
                }
            }.thenBy { it.segment.startMs },
        )
}

/** The queue position Next plays, past skippable episodes when the series' Skip filler is on. */
internal fun PlaybackSpec.nextEpisodeQueueIndex(): Int? =
    nextEpisodeIndex(episodeQueue, selectedEpisodeIndex, skipFillerEpisodes)

internal fun PlaybackSpec.hasNextEpisode(): Boolean = nextEpisodeQueueIndex() != null

internal fun isPlayerSegmentActivationKey(keyCode: Int): Boolean =
    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
        keyCode == KeyEvent.KEYCODE_BUTTON_A

internal fun formatSubtitleDelay(delayMs: Long): String = when {
    delayMs == 0L -> "Synced · 0.00 s"
    delayMs > 0L -> "+%.2f s · later".format(Locale.US, delayMs / 1_000.0)
    else -> "−%.2f s · earlier".format(Locale.US, -delayMs / 1_000.0)
}

/** An applied subtitle's timing; timing brought from another version of the title says so. */
internal fun subtitleTimingLabel(delayMs: Long, fromOtherVersion: Boolean): String =
    if (fromOtherVersion) "${formatSubtitleDelay(delayMs)} · from another version" else formatSubtitleDelay(delayMs)

@Composable
fun PlayerScreen(
    state: AppUiState,
    viewModel: AppViewModel,
    inPictureInPicture: Boolean,
    pictureInPictureAvailable: Boolean = true,
    enterPictureInPicture: () -> Unit,
    openCurrentExternally: () -> Boolean = { viewModel.openCurrentExternally() },
    onClose: () -> Unit,
    onRecordIntent: () -> Unit = {},
) {
    val spec = state.currentPlayback
    if (spec == null) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    // On TV a live tune shows the Now/Next banner, not the controls.
    val televisionPlayer = LocalAppDeviceClass.current.isTelevision
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val latestForeground by rememberUpdatedState(foreground && !inPictureInPicture)
    val ratingIdentity = spec.playerRatingIdentity()
    var deliberatePause by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    // The next-episode card at the credits: Watch credits lets this episode end on its own; Back
    // only hides the card, and its countdown keeps running.
    var nextEpisodeCardDismissed by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var nextEpisodeCardHidden by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var nextEpisodeCountdownElapsedMs by remember(spec.mediaId, spec.playbackAttempt) { mutableLongStateOf(0L) }
    var nextEpisodeCardFocused by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    // Live position: how far behind the broadcast this attempt plays, to offer Go live only then.
    var livePausedSinceLive by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var liveOffsetMs by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf<Long?>(null) }
    var liveTargetOffsetMs by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf<Long?>(null) }
    var sleepPausePending by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var completionEngagedMs by remember(spec.mediaId, spec.playbackAttempt) { mutableLongStateOf(0L) }
    var explicitlySoughtToEnd by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var movieEndOffered by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var movieEndFocusAssigned by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var movieEndDismissed by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var ratingRowFocused by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    val ratingFocusRequesters = remember(spec.mediaId, spec.playbackAttempt) {
        List(PLAYER_RATING_FOCUS_TARGETS) { FocusRequester() }
    }
    var lastRatingFocusIndex by remember(spec.mediaId, spec.playbackAttempt) { mutableIntStateOf(-1) }
    LaunchedEffect(foreground, inPictureInPicture) {
        if (!foreground || inPictureInPicture) deliberatePause = false
    }
    val thumbnailCapture = rememberPlaybackThumbnailCapture(spec)
    val controllerConnection by viewModel.playbackController.connection.collectAsState()
    val controller = controllerConnection.controller?.takeIf { it.isConnected }
    var controlsVisible by remember { mutableStateOf(!(spec.isLive && televisionPlayer)) }
    var isPlaying by remember { mutableStateOf(false) }
    var playWhenReady by remember { mutableStateOf(false) }
    var playbackState by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var position by remember { mutableLongStateOf(if (spec.isLive) 0L else spec.startPositionMs) }
    var duration by remember { mutableLongStateOf(0L) }
    // Catch-up shows the programme's own timeline, never the stream's (see CatchupTimeline.kt).
    // Seeks aim at a programme position; one the stream's own timeline cannot be trusted with opens
    // the archive again at the target minute once the remote settles.
    val catchup = spec.catchup
    // This attempt's stream position; unlike [position] it starts at 0 for each reopened stream.
    var catchupStreamPositionMs by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableLongStateOf(0L) }
    var catchupStreamEnded by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableStateOf(false) }
    var catchupSeekTargetMs by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableStateOf<Long?>(null) }
    var catchupSeekFromMs by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableStateOf<Long?>(null) }
    var catchupSeekRevision by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableLongStateOf(0L) }
    // The minute the archive is being reopened at: shown until the new stream replaces this one.
    var catchupReopeningAtMs by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableStateOf<Long?>(null) }
    // The Up next card at the programme's end: Back or Stay dismisses it and stops its countdown.
    var catchupUpNextDismissed by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var catchupUpNextFocused by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var catchupCountdownElapsedMs by remember(spec.mediaId, spec.playbackAttempt) { mutableLongStateOf(0L) }
    var catchupUpNextTaken by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }

    /** Where catch-up is on the programme's timeline: a seek in progress first, else the stream. */
    fun catchupProgramPositionMs(): Long {
        val context = catchup ?: return 0L
        val streamAtMs = controller
            ?.takeIf { it.currentMediaItem?.let(spec::matchesPlaybackMediaItem) == true }
            ?.currentPosition
            ?: catchupStreamPositionMs
        return catchupSeekTargetMs ?: catchupReopeningAtMs ?: context.programPositionMs(streamAtMs)
    }
    var pendingSeekTargetMs by remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableStateOf<Long?>(null)
    }
    var pendingSeekRevision by remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableLongStateOf(0L)
    }
    var playbackCapabilities by remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableStateOf(spec.classifyPlaybackCapabilities(UNKNOWN_TIMELINE_OBSERVATION))
    }
    var lastKnownProgress by remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableStateOf(PlaybackProgressSnapshot())
    }
    var delayedResumeApplied by remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableStateOf(!spec.isLive || spec.startPositionMs <= 0L)
    }
    var error by remember { mutableStateOf<PlaybackException?>(null) }
    val playbackError = controllerConnection.error ?: error
    val liveRecoveryFailure by PlaybackRuntime.liveRecoveryFailure.collectAsState()
    var tracksRevision by remember { mutableIntStateOf(0) }
    var trackSelectionRevision by remember { mutableIntStateOf(0) }
    var diagnosticsVisible by remember(spec.mediaId, spec.uri, spec.playbackAttempt) { mutableStateOf(false) }
    var controlsInteractionSignal by remember { mutableIntStateOf(0) }
    var controlsNavigationActive by remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableStateOf(false)
    }
    var trackDialogType by remember { mutableStateOf<Int?>(null) }
    var optionsMenuVisible by remember { mutableStateOf(false) }
    var sleepDeadline by remember { mutableLongStateOf(0L) }
    var sleepMenu by remember { mutableStateOf(false) }
    var completedProgressMediaId by remember { mutableStateOf<String?>(null) }
    var liveHistoryRecordedAttempt by remember { mutableStateOf<Long?>(null) }
    var closeDispatched by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var dismissedSegmentActionKey by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf<String?>(null) }
    var keepSegmentActionDismissed by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var skippedSegmentAwaitingExit by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf<MediaSegment?>(null) }
    // Auto-skip (Settings › Playback): intros and recaps playback plays into, once each per playback.
    val segmentAutoSkip = remember(spec.mediaId, spec.playbackAttempt) { SegmentAutoSkipMemory() }
    var lastSegmentAutoSkip by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf<SegmentAutoSkip?>(null) }
    val autoSkipSegments by rememberUpdatedState(state.settings.autoSkipIntroRecap && !spec.isLive && spec.catchup == null)
    LaunchedEffect(lastSegmentAutoSkip) {
        if (lastSegmentAutoSkip == null) return@LaunchedEffect
        delay(SEGMENT_AUTO_SKIP_NOTE_MS)
        lastSegmentAutoSkip = null
    }
    var segmentActionFocused by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    val segmentActionFocusRequester = remember { FocusRequester() }
    // Height of the controls' bottom band as last laid out; Skip Intro sits just above it.
    var bottomChromeHeightPx by remember { mutableIntStateOf(0) }
    // Moving into the controls from Skip Intro: they may not be composed yet, so focus is requested
    // after the next frames.
    var controlsFocusRequest by remember { mutableIntStateOf(0) }
    val playbackPersonalizationBoundary = remember(spec.mediaId, spec.playbackAttempt) {
        viewModel.capturePersonalizationBoundary()
    }
    val liveHistoryPlayedAt = remember(spec.mediaId, spec.playbackAttempt) { System.currentTimeMillis() }
    val liveWindowRecovery = remember(spec.checkpointSessionKey()) { LiveWindowRecoveryBudget() }
    val latestPlaybackCapabilities by rememberUpdatedState(playbackCapabilities)
    // Keep each departing effect's last seek intent; a new episode's null target must not
    // overwrite it during the composition that disposes the old episode.
    val latestPendingSeekTarget = remember(spec.mediaId, spec.uri, spec.playbackAttempt) {
        mutableStateOf(pendingSeekTargetMs)
    }.apply { value = pendingSeekTargetMs }
    val latestPendingSeekTargetMs by latestPendingSeekTarget
    val bufferProfile = state.settings.bufferProfile
    var diagnostics by remember(spec.mediaId, spec.playbackAttempt, bufferProfile) { mutableStateOf(PlaybackDiagnosticsSnapshot()) }
    var bufferingOverlayNow by remember(spec.mediaId, spec.playbackAttempt, bufferProfile) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val mediaRequestKey = spec.playbackMediaRequestKey()
    val latestSpec by rememberUpdatedState(spec)
    val recommendationTelemetry = remember(spec.interactionOrigin, spec.playbackAttempt) {
        spec.interactionOrigin?.let {
            RecommendationPlaybackTelemetry(
                emit = { signal ->
                    if (signal is RecommendationPlaybackSignal.Completion) completionEngagedMs = signal.engagedMs
                    viewModel.recordRecommendationPlaybackSignal(
                        spec,
                        signal,
                        playbackPersonalizationBoundary,
                    )
                },
                attemptStartedElapsedRealtimeMs = spec.playbackAttempt,
            )
        }
    }
    // Time to picture and stalls for this attempt, reported once when it ends (next episode, zap, close).
    val sessionQuality = remember(spec.mediaId, spec.playbackAttempt) {
        PlaybackSessionQuality(
            requestedElapsedMs = spec.requestedElapsedMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime(),
            startKind = spec.playbackSessionStartKind(),
            container = spec.playbackSessionContainer(),
        )
    }
    DisposableEffect(sessionQuality, lifecycle) {
        val sessionSpec = spec
        // Home or the TV turning off only stops the activity; Fire OS may then end the process
        // without this effect ever disposing. Keep the attempt's record so far for that case.
        val background = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                sessionQuality.snapshot(
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    nowWallMs = System.currentTimeMillis(),
                    preparedElapsedMs = PlaybackRuntime.preparedElapsedMs(sessionSpec.playbackAttempt),
                )?.let { summary -> viewModel.holdPlaybackSession(sessionSpec, summary) }
            }
        }
        lifecycle.addObserver(background)
        onDispose {
            lifecycle.removeObserver(background)
            sessionQuality.finish(
                nowElapsedMs = SystemClock.elapsedRealtime(),
                nowWallMs = System.currentTimeMillis(),
                preparedElapsedMs = PlaybackRuntime.preparedElapsedMs(sessionSpec.playbackAttempt),
            )
                ?.takeIf { PlaybackRuntime.claimSessionReport(sessionSpec.playbackAttempt) }
                ?.let { summary -> viewModel.recordPlaybackSession(sessionSpec, summary) }
        }
    }
    val closePlayback: () -> Unit = {
        if (!closeDispatched) {
            closeDispatched = true
            val terminalPendingSeekTargetMs = pendingSeekTargetMs
            terminalPendingSeekTargetMs?.let { targetMs ->
                PlaybackRuntime.markExplicitSeek(spec, targetMs)
                controller?.seekTo(targetMs)
                position = targetMs
                lastKnownProgress = PlaybackProgressSnapshot(targetMs, validDuration(controller?.duration ?: duration))
            }
            val finalCapabilities = controller
                ?.playbackCapabilitiesFor(spec)
                ?.preferKnown(playbackCapabilities)
                ?: playbackCapabilities
            val finalProgress = controller
                ?.playbackProgressSnapshot()
                ?.preferUsable(lastKnownProgress)
                ?: lastKnownProgress
            val finalProgressWithPendingSeek = finalProgress.withPendingSeekTarget(
                terminalPendingSeekTargetMs,
                validDuration(controller?.duration ?: duration),
            )
            spec.progressMediaId(finalCapabilities)
                .takeIf {
                    shouldPersistFinalProgress(
                        progressMediaId = it,
                        completedProgressMediaId = completedProgressMediaId,
                        snapshot = finalProgressWithPendingSeek,
                    )
                }
                ?.let { mediaId ->
                    viewModel.updatePlaybackProgress(
                        mediaId = mediaId,
                        position = finalProgressWithPendingSeek.positionMs,
                        duration = finalProgressWithPendingSeek.durationMs,
                        expectedBoundary = playbackPersonalizationBoundary,
                        expectedSnapshot = spec.progressSourceSnapshot,
                    )
                }
            recommendationTelemetry?.close(
                positionMs = finalProgressWithPendingSeek.positionMs,
                durationMs = finalProgressWithPendingSeek.durationMs.takeIf {
                    finalCapabilities.timelineKind == PlaybackTimelineKind.STATIC
                } ?: 0L,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            )
            pendingSeekTargetMs = null
            val closingGeneration = PlaybackRuntime.currentGeneration()
            val finishClose: () -> Unit = {
                if (PlaybackRuntime.currentGeneration() == closingGeneration) controller?.stop()
                if (PlaybackRuntime.currentGeneration() == closingGeneration) controller?.clearMediaItems()
                if (PlaybackRuntime.currentGeneration() == closingGeneration) onClose()
            }
            if (thumbnailCapture != null) thumbnailCapture.beforeClose(finishClose) else finishClose()
        }
    }
    val retryPlayback: () -> Unit = retry@{
        if (catchup != null) {
            // The archive opens again where the viewer was; the stream's own position is not trusted.
            error = null
            liveWindowRecovery.reset()
            viewModel.retryCurrentPlayback(sessionStartPositionMs = null, catchupPositionMs = catchupProgramPositionMs())
            return@retry
        }
        val retryCapabilities = controller
            ?.playbackCapabilitiesFor(spec)
            ?.preferKnown(playbackCapabilities)
            ?: playbackCapabilities
        val retryProgress = controller
            ?.playbackProgressSnapshot()
            ?.preferUsable(lastKnownProgress)
            ?: lastKnownProgress
        val retryPendingSeekTargetMs = pendingSeekTargetMs
        val retryProgressWithPendingSeek = retryProgress.withPendingSeekTarget(
            retryPendingSeekTargetMs,
            validDuration(controller?.duration ?: duration),
        )
        val retryStartPositionMs = retryProgressWithPendingSeek.retryStartPositionMs(retryCapabilities)
        val repairEpisodeCache = spec.shouldRepairEpisodeCache(playbackError)
        error = null
        liveWindowRecovery.reset()
        if (controller?.isConnected == true && !repairEpisodeCache && spec.shouldRetryCurrentMediaItemInPlace(retryCapabilities)) {
            val activeController = controller ?: return@retry
            retryPendingSeekTargetMs?.let { PlaybackRuntime.markExplicitSeek(spec, it) }
            pendingSeekTargetMs = null
            lastKnownProgress = retryProgressWithPendingSeek
            position = retryStartPositionMs ?: retryProgressWithPendingSeek.positionMs
            val retryStartedAtMs = SystemClock.elapsedRealtime()
            diagnostics = diagnostics
                .onPlaybackStateChanged(Player.STATE_IDLE, retryStartedAtMs)
                .onPlaybackStateChanged(Player.STATE_BUFFERING, retryStartedAtMs)
            bufferingOverlayNow = retryStartedAtMs
            activeController.reprepareCurrentMediaItem(retryStartPositionMs)
        } else {
            recommendationTelemetry?.close(
                positionMs = retryProgressWithPendingSeek.positionMs,
                durationMs = retryProgressWithPendingSeek.durationMs.takeIf {
                    retryCapabilities.timelineKind == PlaybackTimelineKind.STATIC
                } ?: 0L,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            )
            viewModel.retryCurrentPlayback(
                sessionStartPositionMs = if (repairEpisodeCache || controller?.isConnected != true) {
                    retryStartPositionMs ?: retryPendingSeekTargetMs
                } else {
                    null
                },
                repairEpisodeCache = repairEpisodeCache,
            )
        }
    }
    val goLive: () -> Unit = {
        controlsVisible = true
        pendingSeekTargetMs = null
        when (
            spec.liveSourceSyncAction(
                playbackCapabilities,
                canSeekToDefaultPosition = controller
                    ?.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION) == true,
            )
        ) {
            LiveSourceSyncAction.SeekToLiveEdge -> {
                livePausedSinceLive = false
                controller?.seekToDefaultPosition()
                controller?.play()
            }
            LiveSourceSyncAction.Reconnect -> viewModel.retryCurrentPlayback(sessionStartPositionMs = null)
            null -> Unit
        }
    }
    // Catch-up's Go live tunes the channel itself, through the ordinary live path.
    val goCatchupLive: () -> Unit = { viewModel.playCatchupChannelLive() }
    val channelActionsAvailable = spec.isLive && !playbackCapabilities.correctedLiveCatalogHint
    val pendingChannelTitle = state.pendingChannelSwitch
        ?.takeIf { channelActionsAvailable && it.id != spec.mediaId }
        ?.let { parseProviderTitle(it.name).displayTitle }
    LaunchedEffect(pendingChannelTitle) {
        // However the zap started (remote, channel key, Options), the viewer sees where it goes:
        // on TV in the tune banner, on a phone in the top bar.
        if (pendingChannelTitle != null && !televisionPlayer) controlsVisible = true
    }
    // Every live tune on TV, a zap starting or a channel opening, names the channel and its Now/Next.
    val tuneEntry = if (televisionPlayer && channelActionsAvailable) {
        state.pendingChannelSwitch ?: spec.channelList.firstOrNull { it.id == spec.mediaId }
    } else {
        null
    }
    var tuneBannerEntry by remember { mutableStateOf<MediaEntry?>(null) }
    var tuneBannerVisible by remember { mutableStateOf(false) }
    var tuneBannerHint by remember { mutableStateOf(false) }
    var tuneBannerAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(tuneEntry?.id, spec.mediaId) {
        val entry = tuneEntry
        if (entry == null) {
            tuneBannerVisible = false
            return@LaunchedEffect
        }
        if (tuneBannerEntry?.id != entry.id) {
            tuneBannerHint = liveTuneHintVisible(LiveTuneHints.tunesShown)
            LiveTuneHints.tunesShown++
        }
        tuneBannerEntry = entry
        tuneBannerAt = System.currentTimeMillis()
        tuneBannerVisible = true
        delay(LIVE_TUNE_BANNER_MS)
        tuneBannerVisible = false
    }

    fun currentSeekDurationMs(): Long = validDuration(controller?.duration ?: duration)

    /** Aims a catch-up seek at [targetMs] on the programme's timeline; it commits once input settles. */
    fun queueCatchupSeek(targetMs: Long) {
        val context = catchup ?: return
        if (catchupSeekTargetMs == null) catchupSeekFromMs = catchupProgramPositionMs()
        catchupSeekTargetMs = targetMs.coerceIn(0L, context.seekableEndMs(System.currentTimeMillis()))
        catchupSeekRevision += 1L
    }

    /**
     * Inside the current stream when its own duration is plausible and it reaches the target;
     * otherwise the archive opens again at the target's minute, which shows until it plays.
     */
    fun commitCatchupSeek() {
        val context = catchup ?: return
        val targetMs = catchupSeekTargetMs ?: return
        val fromMs = catchupSeekFromMs
        catchupSeekTargetMs = null
        catchupSeekFromMs = null
        val activeController = controller?.takeIf { it.currentMediaItem?.let(spec::matchesPlaybackMediaItem) == true }
        val streamTargetMs = context.streamPositionMs(targetMs)
        val streamDurationMs = validDuration(activeController?.duration ?: C.TIME_UNSET)
        if (
            activeController != null &&
            streamTargetMs in 0L..streamDurationMs &&
            context.seeksNatively(streamDurationMs, playbackCapabilities.canSeekWithinSession)
        ) {
            PlaybackRuntime.markExplicitSeek(spec, streamTargetMs)
            activeController.seekTo(streamTargetMs)
            position = streamTargetMs
            catchupStreamPositionMs = streamTargetMs
            return
        }
        catchupReopeningAtMs = context.reopenStartAt(targetMs, System.currentTimeMillis(), fromMs) - context.program.startAt
        viewModel.seekCatchup(targetMs, fromMs, onFailure = { catchupReopeningAtMs = null })
    }

    fun queueAbsoluteSeek(targetMs: Long) {
        if (catchup != null) return queueCatchupSeek(targetMs)
        if (controller == null || !playbackCapabilities.canSeekWithinSession) return
        pendingSeekTargetMs = clampSeekTargetMs(targetMs, currentSeekDurationMs())
    }

    fun queueRelativeSeek(deltaMs: Long) {
        if (catchup != null) {
            val now = System.currentTimeMillis()
            val targetMs = catchupProgramPositionMs() + deltaMs
            // Forward past what has aired of a programme still on air: that is the broadcast.
            if (deltaMs > 0L && catchup.program.endAt > now && targetMs > catchup.seekableEndMs(now)) {
                catchupSeekTargetMs = null
                goCatchupLive()
                return
            }
            queueCatchupSeek(targetMs)
            return
        }
        val activeController = controller ?: return
        if (!playbackCapabilities.canSeekWithinSession) return
        pendingSeekTargetMs = accumulatedSeekTargetMs(
            committedPositionMs = activeController.currentPosition.coerceAtLeast(0L),
            pendingTargetMs = pendingSeekTargetMs,
            deltaMs = deltaMs,
            durationMs = currentSeekDurationMs(),
        )
        pendingSeekRevision += 1L
    }

    // A seek with the controls hidden shows a slim position line, not the controls' dark band over
    // the subtitle the viewer went back to re-read.
    var seekIndicatorVisible by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    var seekIndicatorRevision by remember(spec.mediaId, spec.playbackAttempt) { mutableIntStateOf(0) }
    fun showSeekPosition() {
        if (controlsVisible) return
        if (spec.isLive || (catchup?.programDurationMs() ?: currentSeekDurationMs()) <= 0L) {
            controlsVisible = true
            return
        }
        seekIndicatorVisible = true
        seekIndicatorRevision++
    }
    LaunchedEffect(seekIndicatorRevision) {
        if (!seekIndicatorVisible) return@LaunchedEffect
        delay(PLAYER_SEEK_INDICATOR_MS)
        seekIndicatorVisible = false
    }

    fun commitPendingSeek() {
        if (catchup != null) return commitCatchupSeek()
        val activeController = controller ?: return
        val targetMs = pendingSeekTargetMs ?: return
        val timelineDurationMs = currentSeekDurationMs()
        pendingSeekTargetMs = null
        explicitlySoughtToEnd = timelineDurationMs > 0L && targetMs >= timelineDurationMs - 1_000L
        PlaybackRuntime.markExplicitSeek(spec, targetMs)
        activeController.seekTo(targetMs)
        position = targetMs
        lastKnownProgress = PlaybackProgressSnapshot(targetMs, timelineDurationMs)
    }

    fun prepareReplay() {
        if (movieEndOffered) movieEndDismissed = true
        completedProgressMediaId = null
        pendingSeekTargetMs = null
        position = 0L
        lastKnownProgress = PlaybackProgressSnapshot(0L, currentSeekDurationMs())
        PlaybackRuntime.markExplicitSeek(spec, 0L)
    }

    val pausePlayback: () -> Unit = {
        sleepPausePending = false
        deliberatePause = latestForeground
        if (spec.isLive) livePausedSinceLive = true
        controlsVisible = true
        controller?.pause()
    }
    val togglePlayback: () -> Unit = {
        if (controller?.playWhenReady == true && controller.playbackState != Player.STATE_ENDED) pausePlayback()
        else {
            deliberatePause = false
            controller?.togglePlaybackIntent(::prepareReplay)
        }
    }
    val playPlayback: () -> Unit = {
        deliberatePause = false
        controller?.playOrReplay(::prepareReplay)
    }

    LaunchedEffect(pendingSeekRevision, controller, mediaRequestKey) {
        if (pendingSeekTargetMs == null) return@LaunchedEffect
        val scheduledRevision = pendingSeekRevision
        delay(PLAYER_SEEK_BURST_IDLE_MS)
        if (scheduledRevision == pendingSeekRevision) commitPendingSeek()
    }

    LaunchedEffect(catchupSeekRevision, controller, mediaRequestKey) {
        val context = catchup ?: return@LaunchedEffect
        if (catchupSeekTargetMs == null) return@LaunchedEffect
        val scheduledRevision = catchupSeekRevision
        // Reopening the archive costs a new connection: a burst of presses or a scrub settles first.
        val native = context.seeksNatively(currentSeekDurationMs(), playbackCapabilities.canSeekWithinSession)
        delay(if (native) PLAYER_SEEK_BURST_IDLE_MS else CATCHUP_REOPEN_SETTLE_MS)
        if (scheduledRevision == catchupSeekRevision) commitCatchupSeek()
    }

    KeepScreenOnWhile(active = !inPictureInPicture && (isPlaying || playbackState == Player.STATE_BUFFERING))

    LaunchedEffect(controller, mediaRequestKey) {
        controller ?: return@LaunchedEffect
        if (PlaybackRuntime.current.value?.checkpointSessionKey() != spec.checkpointSessionKey()) return@LaunchedEffect
        if (PlaybackRuntime.liveRecoveryFailure.value == spec.checkpointSessionKey()) {
            error = liveRecoveryPlaybackException()
            controlsVisible = true
            return@LaunchedEffect
        }
        // Preparation may finish (or fail) before this screen attaches.
        error = controller.playerError
        completedProgressMediaId = null
        controlsVisible = !(spec.isLive && televisionPlayer)
    }

    LaunchedEffect(liveRecoveryFailure, mediaRequestKey) {
        if (liveRecoveryFailure == spec.checkpointSessionKey()) {
            error = liveRecoveryPlaybackException()
            controlsVisible = true
        }
    }

    LaunchedEffect(controller) {
        if (controller == null) {
            trackDialogType = null
            isPlaying = false
            playWhenReady = false
            playbackState = Player.STATE_IDLE
        }
    }

    DisposableEffect(controller, mediaRequestKey) {
        if (controller == null) return@DisposableEffect onDispose { }
        if (PlaybackRuntime.current.value?.checkpointSessionKey() != spec.checkpointSessionKey()) {
            return@DisposableEffect onDispose { }
        }
        val effectSpec = spec
        val effectGeneration = PlaybackRuntime.currentGeneration()
        // A replacement can be published before Compose disposes this listener. In particular,
        // the departing episode's ENDED event must not advance the replacement's episode queue.
        fun ownsPlaybackRequest(): Boolean =
            controller.isConnected && PlaybackRuntime.currentGeneration() == effectGeneration
        fun ownsPlaybackMedia(): Boolean =
            ownsPlaybackRequest() && controller.currentMediaItem?.let(effectSpec::matchesPlaybackMediaItem) == true
        val effectPlayedAt = liveHistoryPlayedAt
        var lastRecordedVideoDimensions: Pair<Int, Int>? = null
        var effectCapabilities = controller.playbackCapabilitiesFor(effectSpec)
        fun refreshPlaybackCapabilities() {
            if (!ownsPlaybackMedia()) return
            effectCapabilities = controller
                .playbackCapabilitiesFor(effectSpec)
                .preferKnown(effectCapabilities)
            playbackCapabilities = effectCapabilities
            if (
                !delayedResumeApplied &&
                effectCapabilities.supportsDurableProgress &&
                effectSpec.startPositionMs > 0L
            ) {
                delayedResumeApplied = true
                controller.seekTo(
                    effectSpec.startPositionMs.coerceAtMost(effectCapabilities.resumeUpperBoundMs(controller.duration)),
                )
            }
        }
        // A channel that really played is where a later failed zap returns.
        fun markLiveChannelPlaying(currentlyPlaying: Boolean) {
            if (currentlyPlaying && effectSpec.isLive && ownsPlaybackMedia()) viewModel.markLivePlaying(effectSpec)
        }
        fun recordLiveHistoryIfStarted(currentlyPlaying: Boolean) {
            if (!ownsPlaybackMedia() || effectCapabilities.timelineKind != PlaybackTimelineKind.LIVE) return
            val attempt = liveHistoryAttemptToRecord(effectSpec, liveHistoryRecordedAttempt, currentlyPlaying) ?: return
            liveHistoryRecordedAttempt = attempt
            viewModel.updatePlaybackProgress(
                mediaId = effectSpec.mediaId,
                position = 0L,
                duration = 0L,
                ended = true,
                playedAt = effectPlayedAt,
                expectedBoundary = playbackPersonalizationBoundary,
                expectedSnapshot = effectSpec.progressSourceSnapshot,
            )
        }
        fun recordSelectableSubtitleTracks(tracks: Tracks) {
            if (!ownsPlaybackMedia()) return
            // App-downloaded OpenSubtitles cues render in a separate SubtitleView, so this list
            // contains only tracks exposed by the playback media itself.
            effectSpec.subtitleIdentity?.let {
                tracks.selectableSubtitleTracks()
            }?.let { observation ->
                viewModel.recordSelectableSubtitleTracks(
                    mediaId = effectSpec.mediaId,
                    streamUri = effectSpec.uri,
                    languages = observation.languages,
                    parentSeriesMediaId = effectSpec.parentSeriesMediaId,
                )
            }
        }
        fun recordObservedVideoTrack(tracks: Tracks) {
            if (!ownsPlaybackMedia()) return
            val format = tracks.selectedVideoFormat() ?: return
            val dimensions = format.width to format.height
            if (format.width <= 0 || format.height <= 0 || dimensions == lastRecordedVideoDimensions) return
            lastRecordedVideoDimensions = dimensions
            viewModel.recordObservedVideoTrack(
                spec = effectSpec,
                width = format.width,
                height = format.height,
                expectedBoundary = playbackPersonalizationBoundary,
                tracks = tracks.measuredTrackLists(),
            )
        }
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(value: Boolean, reason: Int) {
                if (!ownsPlaybackMedia()) return
                playWhenReady = value
                sessionQuality.onPlayWhenReadyChanged(value, SystemClock.elapsedRealtime())
                if (value) deliberatePause = false
                else if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST && latestForeground && !sleepPausePending) {
                    deliberatePause = true
                    controlsVisible = true
                } else deliberatePause = false
                if (!value) sleepPausePending = false
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (!ownsPlaybackMedia() || reason != Player.DISCONTINUITY_REASON_SEEK) return
                sessionQuality.onSeek(SystemClock.elapsedRealtime())
                val endMs = validDuration(controller.duration)
                explicitlySoughtToEnd = endMs > 0L && newPosition.positionMs >= endMs - 1_000L
            }
            override fun onIsPlayingChanged(value: Boolean) {
                if (!ownsPlaybackMedia()) return
                isPlaying = value
                recommendationTelemetry?.onPlayingChanged(value, SystemClock.elapsedRealtime())
                sessionQuality.onPlayingChanged(value, SystemClock.elapsedRealtime())
                refreshPlaybackCapabilities()
                recordLiveHistoryIfStarted(value)
                markLiveChannelPlaying(value)
            }
            override fun onRenderedFirstFrame() {
                if (!ownsPlaybackMedia()) return
                diagnostics = diagnostics.copy(renderedFirstFrame = true)
                sessionQuality.onFirstFrame(SystemClock.elapsedRealtime())
            }
            override fun onPlaybackStateChanged(value: Int) {
                if (!ownsPlaybackMedia()) return
                playbackState = value
                catchupStreamEnded = value == Player.STATE_ENDED
                diagnostics = diagnostics.onPlaybackStateChanged(value, SystemClock.elapsedRealtime())
                sessionQuality.onPlaybackStateChanged(value, SystemClock.elapsedRealtime())
                refreshPlaybackCapabilities()
                if (value == Player.STATE_ENDED) {
                    val completedProgress = controller.playbackProgressSnapshot()
                    recommendationTelemetry?.onEnded(
                        positionMs = completedProgress.positionMs,
                        durationMs = completedProgress.durationMs,
                        elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                        isVod = effectCapabilities.timelineKind == PlaybackTimelineKind.STATIC,
                    )
                    effectSpec.progressMediaId(effectCapabilities)?.let { mediaId ->
                        completedProgressMediaId = mediaId
                        viewModel.updatePlaybackProgress(
                            mediaId,
                            completedProgress.positionMs,
                            completedProgress.durationMs,
                            ended = true,
                            expectedBoundary = playbackPersonalizationBoundary,
                            expectedSnapshot = effectSpec.progressSourceSnapshot,
                        )
                    }
                    if (!movieEndOffered && movieEndRatingEligible(
                            effectSpec.playerRatingIdentity(), latestForeground, false, completionEngagedMs,
                            completedProgress.positionMs, completedProgress.durationMs, explicitlySoughtToEnd,
                        )) movieEndOffered = true
                    if (effectSpec.catchup != null) {
                        // The Up next card takes the end; once it was dismissed, the controls do.
                        if (catchupUpNextDismissed) controlsVisible = true
                    } else if (nextEpisodeCardDismissed || !viewModel.playNextEpisode(automatic = true)) {
                        controlsVisible = true
                    }
                }
            }
            override fun onPlayerError(value: PlaybackException) {
                if (!ownsPlaybackMedia()) return
                if (effectSpec.isLive && !effectCapabilities.correctedLiveCatalogHint &&
                    value.isRecoverableBufferStall() &&
                    PlaybackRuntime.liveRecoveryFailure.value != effectSpec.checkpointSessionKey()
                ) {
                    // The service owns the bounded retry budget, including while this
                    // screen is detached. Show its terminal failure only if recovery exhausts.
                    error = null
                    return
                }
                diagnostics = diagnostics.copy(bufferingStartedAtMs = null)
                val behindLiveWindow = effectSpec.shouldRecoverBehindLiveWindow(value)
                if (behindLiveWindow && liveWindowRecovery.tryAcquire()) {
                    error = null
                    controlsVisible = true
                    controller.seekToDefaultPosition()
                    controller.prepare()
                    // prepare preserves playWhenReady. A paused live window must stay paused.
                    return
                }
                val terminalError = if (behindLiveWindow) {
                    PlaybackRuntime.reportLiveRecoveryFailure(effectSpec)
                    liveRecoveryPlaybackException()
                } else {
                    value
                }
                val terminalFailure = classifyPlaybackFailure(terminalError)
                recommendationTelemetry?.onTerminalFailure(terminalFailure, SystemClock.elapsedRealtime())
                sessionQuality.onError(terminalFailure.playbackSessionErrorCode(), SystemClock.elapsedRealtime())
                viewModel.setPlayerModalVisible(true)
                error = terminalError
                controlsVisible = true
            }
            override fun onTrackSelectionParametersChanged(parameters: androidx.media3.common.TrackSelectionParameters) {
                if (ownsPlaybackMedia()) trackSelectionRevision++
            }
            override fun onTracksChanged(tracks: Tracks) {
                if (!ownsPlaybackMedia()) return
                tracksRevision++
                recordSelectableSubtitleTracks(tracks)
                recordObservedVideoTrack(tracks)
            }
            override fun onEvents(player: Player, events: Player.Events) {
                if (!ownsPlaybackMedia()) return
                refreshPlaybackCapabilities()
                recordLiveHistoryIfStarted(player.isPlaying)
                markLiveChannelPlaying(player.isPlaying)
            }
        }
        controller.addListener(listener)
        recordSelectableSubtitleTracks(controller.currentTracks)
        recordObservedVideoTrack(controller.currentTracks)
        refreshPlaybackCapabilities()
        isPlaying = controller.isPlaying
        playWhenReady = controller.playWhenReady
        recommendationTelemetry?.onPlayingChanged(isPlaying, SystemClock.elapsedRealtime())
        playbackState = controller.playbackState
        catchupStreamEnded = ownsPlaybackMedia() && controller.playbackState == Player.STATE_ENDED
        error = controller.playerError
        recordLiveHistoryIfStarted(isPlaying)
        markLiveChannelPlaying(isPlaying)
        diagnostics = diagnostics.onPlaybackStateChanged(controller.playbackState, SystemClock.elapsedRealtime())
        if (ownsPlaybackMedia()) {
            val attachedAt = SystemClock.elapsedRealtime()
            sessionQuality.onPlayWhenReadyChanged(controller.playWhenReady, attachedAt)
            sessionQuality.onPlayingChanged(controller.isPlaying, attachedAt)
            // A continued live preview is already on screen when the player takes it over.
            if (controller.playbackState == Player.STATE_READY && controller.isPlaying) sessionQuality.onFirstFrame(attachedAt)
            sessionQuality.onPlaybackStateChanged(controller.playbackState, attachedAt)
        }
        onDispose {
            controller.removeListener(listener)
            val ownsPlayer = ownsPlaybackRequest()
            if (ownsPlayer) {
                latestPendingSeekTargetMs?.let { targetMs ->
                    PlaybackRuntime.markExplicitSeek(effectSpec, targetMs)
                    controller.seekTo(targetMs)
                }
            }
            val finalCapabilities = if (ownsPlayer) {
                controller.playbackCapabilitiesFor(effectSpec).preferKnown(effectCapabilities)
            } else {
                effectCapabilities
            }
            // Once another request owns the controller, its duration/position are not evidence
            // about this episode. The departing request retains its own last observed checkpoint.
            val finalProgress = (if (ownsPlayer) {
                controller.playbackProgressSnapshot().preferUsable(lastKnownProgress)
            } else {
                lastKnownProgress
            }).withPendingSeekTarget(
                latestPendingSeekTargetMs,
                if (ownsPlayer) validDuration(controller.duration) else lastKnownProgress.durationMs,
            )
            effectSpec.progressMediaId(finalCapabilities)
                .takeIf {
                    !closeDispatched && shouldPersistFinalProgress(
                        progressMediaId = it,
                        completedProgressMediaId = completedProgressMediaId,
                        snapshot = finalProgress,
                    )
                }
                ?.let { mediaId ->
                    viewModel.updatePlaybackProgress(
                        mediaId,
                        finalProgress.positionMs,
                        finalProgress.durationMs,
                        expectedBoundary = playbackPersonalizationBoundary,
                        expectedSnapshot = effectSpec.progressSourceSnapshot,
                    )
                }
            recommendationTelemetry?.close(
                positionMs = finalProgress.positionMs,
                durationMs = finalProgress.durationMs.takeIf {
                    finalCapabilities.timelineKind == PlaybackTimelineKind.STATIC
                } ?: 0L,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            )
        }
    }

    LaunchedEffect(controller, mediaRequestKey) {
        if (PlaybackRuntime.current.value?.checkpointSessionKey() != spec.checkpointSessionKey()) return@LaunchedEffect
        val observedGeneration = PlaybackRuntime.currentGeneration()
        while (isActive) {
            controller?.takeIf {
                it.isConnected && PlaybackRuntime.currentGeneration() == observedGeneration &&
                    it.currentMediaItem?.let(spec::matchesPlaybackMediaItem) == true
            }?.let {
                val observedPosition = it.currentPosition.coerceAtLeast(0L)
                liveWindowRecovery.observePlayback(it.isPlaying, observedPosition, SystemClock.elapsedRealtime())
                if (latestSpec.isLive) {
                    liveOffsetMs = it.currentLiveOffset.takeIf { offset -> offset != C.TIME_UNSET && offset >= 0L }
                    liveTargetOffsetMs = it.currentTimeline.takeUnless(Timeline::isEmpty)
                        ?.getWindow(it.currentMediaItemIndex, Timeline.Window())
                        ?.liveConfiguration?.targetOffsetMs
                        ?.takeIf { target -> target != C.TIME_UNSET }
                }
                position = observedPosition
                catchupStreamPositionMs = observedPosition
                duration = validDuration(it.duration)
                lastKnownProgress = PlaybackProgressSnapshot(position, duration)
                    .preferUsable(lastKnownProgress)
                skippedSegmentAwaitingExit?.let { skipped ->
                    if (observedPosition < skipped.startMs || observedPosition >= skipped.endMs) {
                        skippedSegmentAwaitingExit = null
                        keepSegmentActionDismissed = false
                        dismissedSegmentActionKey = null
                    }
                }
                if (autoSkipSegments && pendingSeekTargetMs == null && it.playWhenReady &&
                    latestPlaybackCapabilities.canSeekWithinSession
                ) {
                    segmentAutoSkipAt(
                        latestSpec.segments, segmentAutoSkip.previousPositionMs, observedPosition, segmentAutoSkip.skipped,
                    )?.let { skip ->
                        segmentAutoSkip.skipped += skip.segments.map(MediaSegment::autoSkipKey)
                        val targetMs = clampSeekTargetMs(skip.targetMs, currentSeekDurationMs())
                        PlaybackRuntime.markExplicitSeek(latestSpec, targetMs)
                        it.seekTo(targetMs)
                        position = targetMs
                        lastKnownProgress = PlaybackProgressSnapshot(targetMs, currentSeekDurationMs())
                        lastSegmentAutoSkip = skip
                    }
                }
                segmentAutoSkip.previousPositionMs = position
                val telemetryCapabilities = it
                    .playbackCapabilitiesFor(latestSpec)
                    .preferKnown(latestPlaybackCapabilities)
                recommendationTelemetry?.observe(
                    position,
                    duration.takeIf { telemetryCapabilities.timelineKind == PlaybackTimelineKind.STATIC } ?: 0L,
                    SystemClock.elapsedRealtime(),
                )
            }
            delay(500)
        }
    }

    val context = LocalContext.current
    val accessibilityServicesEnabled = remember(context) {
        (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isEnabled == true
    }
    LaunchedEffect(controlsVisible) {
        if (!controlsVisible) controlsNavigationActive = false else seekIndicatorVisible = false
    }

    LaunchedEffect(sleepDeadline) {
        if (sleepDeadline > 0L) {
            delay((sleepDeadline - System.currentTimeMillis()).coerceAtLeast(0L))
            sleepPausePending = true
            deliberatePause = false
            controller?.pause()
            controlsVisible = true
            sleepDeadline = 0L
        }
    }

    LaunchedEffect(controlsVisible, state.settings.diagnosticsEnabled) {
        if (!controlsVisible || !state.settings.diagnosticsEnabled) diagnosticsVisible = false
    }

    LaunchedEffect(playbackState, diagnostics.bufferingStartedAtMs) {
        // Brief renderer stalls must not flash a connection warning over playing video.
        // Leaving BUFFERING cancels this delay; startup feedback remains immediate.
        if (playbackState == Player.STATE_BUFFERING && diagnostics.sawReady) {
            delay(REBUFFER_OVERLAY_DELAY_MS)
        }
        while (playbackState == Player.STATE_BUFFERING && diagnostics.bufferingStartedAtMs != null) {
            bufferingOverlayNow = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }

    val bufferingRetryAvailable =
        !inPictureInPicture &&
            playbackState == Player.STATE_BUFFERING &&
            diagnostics.isStalledBuffering(bufferingOverlayNow)
    val chromeModalVisible = state.parentalPromptVisible || playbackError != null || trackDialogType != null || sleepMenu
    PlayerChromeAutoHideEffect(
        controlsVisible = controlsVisible,
        isPlaying = isPlaying,
        inPictureInPicture = inPictureInPicture,
        accessibilityServicesEnabled = accessibilityServicesEnabled,
        // Options and its dialogs live on top of the chrome; hiding it would discard what the viewer is reading.
        chromeOverlayOpen = optionsMenuVisible || chromeModalVisible,
        interactionSignal = controlsInteractionSignal,
        onHide = {
            controlsVisible = false
            controlsNavigationActive = false
        },
    )
    val playerBlockingVisible = chromeModalVisible || bufferingRetryAvailable
    val deviceClass = LocalAppDeviceClass.current
    // Pausing leaves the picture alone; a title is rated at its end or from Options.
    val ratingEnd = movieEndOffered && !movieEndDismissed && playbackState == Player.STATE_ENDED &&
        foreground && !inPictureInPicture && !playerBlockingVisible
    val playerRating = state.playerRating.takeIf { it.identity == ratingIdentity && it.target != null }
    val ratingRowVisible = controlsVisible && ratingEnd && playerRating != null
    val ratingEntryIndex = if (ratingEnd) PLAYER_RATING_DISMISS_INDEX
        else lastRatingFocusIndex.takeIf { it in 0 until PLAYER_RATING_FOCUS_TARGETS }
            ?: playerRating?.rating?.ordinal ?: ContentRating.LIKED_IT.ordinal
    LaunchedEffect(ratingIdentity, ratingEnd, optionsMenuVisible) {
        if (ratingEnd || optionsMenuVisible) viewModel.loadPlayerContentRating(spec)
    }
    // Options rates in place: the menu's thumbs row, enabled once the target has loaded.
    val ratingMenu = ratingIdentity?.let {
        val show = playerRating?.target?.type == ContentType.SERIES || spec.parentSeriesMediaId != null
        PlayerOptionsRating(
            title = if (show) "Rate this show" else "Rate this movie",
            rating = playerRating?.rating,
            saving = playerRating?.saving == true,
            failed = playerRating?.error == true,
            enabled = playerRating != null,
            onRating = { rating -> viewModel.setPlayerContentRating(spec, rating) },
        )
    }
    fun playNextEpisodeNow(onFailure: () -> Unit = {}): Boolean {
        val nextEpisodeStarted = viewModel.playNextEpisode(onFailure = onFailure)
        val completion = nextEpisodeCompletion(
            nextEpisodeStarted = nextEpisodeStarted,
            progressMediaId = spec.progressMediaId(
                controller
                    ?.playbackCapabilitiesFor(spec)
                    ?.preferKnown(playbackCapabilities)
                    ?: playbackCapabilities,
            ),
            currentProgress = controller
                ?.playbackProgressSnapshot()
                ?.preferUsable(lastKnownProgress)
                ?: lastKnownProgress,
        )
        completion?.let {
            completedProgressMediaId = it.mediaId
            // The credits hand off before STATE_ENDED, so onEnded never runs; the episode still finished.
            recommendationTelemetry?.onFinishedByNextEpisode(
                positionMs = it.progress.positionMs,
                durationMs = it.progress.durationMs,
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            )
            viewModel.updatePlaybackProgress(
                mediaId = it.mediaId,
                position = it.progress.positionMs,
                duration = it.progress.durationMs,
                ended = true,
                expectedBoundary = playbackPersonalizationBoundary,
                expectedSnapshot = spec.progressSourceSnapshot,
            )
        }
        return nextEpisodeStarted
    }
    val nextEpisodeCredits = nextEpisodeCardContent(
        spec = spec,
        positionMs = pendingSeekTargetMs ?: position,
        durationMs = duration,
        dismissed = nextEpisodeCardDismissed,
        autoPlay = state.settings.autoPlayNextEpisode,
        ended = playbackState == Player.STATE_ENDED,
    )?.takeIf { !inPictureInPicture && !playerBlockingVisible }
    // The card on screen; Back hides it while its countdown runs on.
    val nextEpisodeCard = nextEpisodeCredits?.takeUnless { nextEpisodeCardHidden }
    LaunchedEffect(nextEpisodeCredits?.next?.id) {
        if (nextEpisodeCredits != null) {
            // The card is the one prompt at the credits; the controls step aside for it.
            controlsVisible = false
            controlsNavigationActive = false
            viewModel.prewarmNextEpisodeRedirect()
        } else {
            nextEpisodeCountdownElapsedMs = 0L
            nextEpisodeCardFocused = false
            nextEpisodeCardHidden = false
        }
    }
    LaunchedEffect(nextEpisodeCredits?.next?.id, nextEpisodeCredits?.countdown == true, isPlaying) {
        // The countdown runs while the credits play, card hidden or not; a pause holds it. It ticks
        // once per frame and only the card's Play now button reads it (while drawing), so the fill
        // moves smoothly without recomposing the player. Time is the real clock; frames only pace
        // the redraw.
        if (nextEpisodeCredits?.countdown != true || !isPlaying) return@LaunchedEffect
        var last = SystemClock.elapsedRealtime()
        while (isActive) {
            withFrameNanos { }
            val now = SystemClock.elapsedRealtime()
            nextEpisodeCountdownElapsedMs += now - last
            last = now
            if (nextEpisodeCountdownDone(nextEpisodeCountdownElapsedMs)) {
                playNextEpisodeNow()
                break
            }
        }
    }
    // The timeline the chrome shows: catch-up's is the programme's own, whatever the stream reports.
    val timelineDurationMs = catchup?.programDurationMs() ?: duration
    val timelinePositionMs = if (catchup != null) {
        catchupSeekTargetMs ?: catchupReopeningAtMs ?: catchup.programPositionMs(catchupStreamPositionMs)
    } else {
        pendingSeekTargetMs ?: position
    }
    // Catch-up can always move: inside the stream, or by opening the archive at another minute.
    val timelineSeekable = catchup != null || playbackCapabilities.canSeekWithinSession
    // Up next at the end of a catch-up programme: its guide end reached, or the stream over.
    val catchupChannelEntry = remember(spec.channelList, catchup?.channelId) { spec.catchupChannel() }
    val catchupAtEnd = catchup != null && catchupSeekTargetMs == null && catchupReopeningAtMs == null &&
        (catchupStreamEnded || timelineDurationMs > 0L && timelinePositionMs >= timelineDurationMs)
    val catchupUpNext = catchup
        ?.takeIf { catchupAtEnd && !catchupUpNextDismissed && !inPictureInPicture && !playerBlockingVisible }
        ?.let { context -> catchupUpNextContent(context, catchupChannelEntry, System.currentTimeMillis()) }
    fun performCatchupUpNext(content: CatchupUpNextContent, action: CatchupUpNextAction) {
        // The countdown stops here; the viewer's own press still goes through if this one failed.
        catchupUpNextTaken = true
        when (action) {
            CatchupUpNextAction.Play -> content.program?.let(viewModel::playCatchupProgram) ?: goCatchupLive()
            CatchupUpNextAction.GoLive -> goCatchupLive()
        }
    }
    fun dismissCatchupUpNext() {
        catchupUpNextDismissed = true
        catchupUpNextFocused = false
        catchupCountdownElapsedMs = 0L
        if (catchupStreamEnded) controlsVisible = true
    }
    LaunchedEffect(catchupUpNext != null) {
        if (catchupUpNext != null) {
            // The card is the one prompt at the end; the controls step aside for it.
            controlsVisible = false
            controlsNavigationActive = false
        } else {
            catchupCountdownElapsedMs = 0L
            catchupUpNextFocused = false
        }
    }
    LaunchedEffect(catchupAtEnd) {
        // Moving back into the programme offers the card again at its end.
        if (!catchupAtEnd) catchupUpNextDismissed = false
    }
    val catchupCountdownRunning = (isPlaying || catchupStreamEnded) && !catchupUpNextTaken
    LaunchedEffect(catchupUpNext?.program?.id, catchupUpNext?.countdown == true, catchupCountdownRunning) {
        // Play next starts by itself unless the viewer acts; a pause holds the countdown.
        val content = catchupUpNext ?: return@LaunchedEffect
        if (!content.countdown || !catchupCountdownRunning) return@LaunchedEffect
        var last = SystemClock.elapsedRealtime()
        while (isActive) {
            withFrameNanos { }
            val now = SystemClock.elapsedRealtime()
            catchupCountdownElapsedMs += now - last
            last = now
            if (nextEpisodeCountdownDone(catchupCountdownElapsedMs)) {
                performCatchupUpNext(content, content.primary)
                break
            }
        }
    }
    val playbackEnded = playbackState == Player.STATE_ENDED && pendingSeekTargetMs == null
    // Ended with an episode after it: Next Episode stays on screen and OK plays it, not a replay.
    val endedWithNextEpisode = playbackEnded && spec.hasNextEpisode()
    val currentSegmentAction = playerSegmentActionAt(
        segments = spec.segments,
        // Treat an in-flight scrub/remote seek as the viewer's current intent so the action
        // disappears immediately instead of waiting for Media3's next position callback.
        positionMs = pendingSeekTargetMs ?: position,
        hasNextEpisode = spec.hasNextEpisode(),
        ended = playbackEnded,
    )
    val segmentAction = currentSegmentAction
        ?.takeUnless { action ->
            playerBlockingVisible || !endedWithNextEpisode && (
                action.stableKey == dismissedSegmentActionKey ||
                    // The next-episode card (shown or hidden) replaces the credits' Next Episode button.
                    (action.kind == PlayerSegmentActionKind.NEXT_EPISODE && (nextEpisodeCredits != null || nextEpisodeCardDismissed))
                )
        }
    // Skip Intro sits just above the controls' band (as measured, rating row included) and drops to
    // the corner when it hides. Read only in layout, so the move does not recompose the player.
    val controlsContentHeight = with(LocalDensity.current) { bottomChromeHeightPx.toDp() }
    val segmentActionInsetTarget = playerSegmentActionBottomInset(controlsVisible, controlsContentHeight)
    val segmentActionBottomInset = animateDpAsState(
        targetValue = segmentActionInsetTarget,
        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
        label = "segment action vertical position",
    )
    val segmentActionOffset = Modifier.offset { IntOffset(0, -segmentActionBottomInset.value.roundToPx()) }
    // The next-episode card sits top right, clear of subtitles (burned-in ones cannot move), and
    // below the controls' top bar while it shows.
    val nextEpisodeCardTopInset = animateDpAsState(
        targetValue = if (controlsVisible) 88.dp else 28.dp,
        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
        label = "next episode card vertical position",
    )
    LaunchedEffect(currentSegmentAction?.stableKey) {
        val currentKey = currentSegmentAction?.stableKey
        if (
            skippedSegmentAwaitingExit == null &&
            !keepSegmentActionDismissed &&
            currentKey != dismissedSegmentActionKey
        ) {
            dismissedSegmentActionKey = null
        }
        if (currentKey == null) segmentActionFocused = false
    }
    val actualVideoQualityLabel = remember(controller, tracksRevision) {
        controller?.selectedVideoFormat()?.let { format ->
            playerQualityBadgeLabel(format.width, format.height)
        }
    }
    // A channel reached by zapping that fails keeps the remote zapping, and Back returns to the last
    // channel that played instead of leaving Live TV.
    val zapFailure = channelActionsAvailable && spec.zapReturnChannel != null &&
        (playbackError != null || bufferingRetryAvailable)
    val zapFailureKeysActive = zapFailure && !inPictureInPicture && !state.parentalPromptVisible &&
        trackDialogType == null && !sleepMenu
    val leaveFailedPlayback: () -> Unit = {
        if (!(zapFailure && viewModel.returnFromFailedZap())) closePlayback()
    }
    // Live subtitle timing: the strip owns the remote while it is open and the video keeps playing.
    val syncableSubtitles = state.onlineSubtitles.takeIf { it.mediaId == spec.mediaId && it.active && it.liveTranslation == null }
    var subtitleSyncOpen by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    // A draft belongs to one subtitle file; picking another file starts from that file's saved offset.
    var subtitleSyncDraftMs by remember(spec.mediaId, spec.playbackAttempt, syncableSubtitles?.activeResultId) {
        mutableStateOf<Long?>(null)
    }
    var subtitleSyncPulse by remember { mutableStateOf<SubtitleSyncPulse?>(null) }
    var subtitleSyncDoneArmed by remember { mutableStateOf(false) }
    val subtitleSyncNudger = remember(spec.mediaId, spec.playbackAttempt) { SubtitleSyncNudger() }
    val subtitleSyncVisible = subtitleSyncOpen && syncableSubtitles != null && !inPictureInPicture &&
        playbackError == null && nextEpisodeCard == null && catchupUpNext == null && !state.parentalPromptVisible
    val subtitleSyncDelayMs = subtitleSyncDraftMs ?: syncableSubtitles?.delayMs ?: 0L
    // While synced to the stream the strip shows the fine-tune, not the offset kept underneath.
    val subtitleSyncShownDelayMs = syncableSubtitles?.currentStreamTimingSync().fineTuneDelayMs(subtitleSyncDelayMs)
    fun closeSubtitleSync() {
        subtitleSyncDraftMs?.let { viewModel.setOnlineSubtitleDelay(spec.mediaId, it) }
        subtitleSyncDraftMs = null
        subtitleSyncDoneArmed = false
        subtitleSyncOpen = false
    }
    val openSubtitleSync: () -> Unit = {
        if (syncableSubtitles != null) {
            subtitleSyncDraftMs = null
            subtitleSyncDoneArmed = false
            subtitleSyncPulse = SubtitleSyncPulse(0, (subtitleSyncPulse?.serial ?: 0L) + 1L)
            subtitleSyncOpen = true
            // The chrome would cover the subtitles being timed.
            controlsVisible = false
            controlsNavigationActive = false
        }
    }
    fun pulseSubtitleSync(direction: Int) {
        subtitleSyncPulse = SubtitleSyncPulse(direction, (subtitleSyncPulse?.serial ?: 0L) + 1L)
    }
    fun nudgeSubtitleSync(direction: Int, repeatCount: Int, eventTimeMs: Long) {
        val next = subtitleSyncNudger.nudge(subtitleSyncDelayMs, direction, repeatCount, eventTimeMs) ?: return
        pulseSubtitleSync(direction)
        if (next != subtitleSyncDelayMs) subtitleSyncDraftMs = next
    }
    fun resetSubtitleSync() {
        pulseSubtitleSync(0)
        viewModel.stopStreamSubtitleSync()
        if (subtitleSyncDelayMs != 0L) subtitleSyncDraftMs = 0L
    }
    fun replaySubtitleSync() {
        pulseSubtitleSync(0)
        queueRelativeSeek(-SUBTITLE_SYNC_REPLAY_MS)
    }
    fun handleSubtitleSyncKey(event: KeyEvent): Boolean {
        val action = subtitleSyncKeyAction(event.keyCode) ?: return false
        val press = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        when (action) {
            SubtitleSyncKeyAction.Earlier, SubtitleSyncKeyAction.Later -> if (event.action == KeyEvent.ACTION_DOWN) {
                nudgeSubtitleSync(if (action == SubtitleSyncKeyAction.Earlier) -1 else 1, event.repeatCount, event.eventTime)
            }
            SubtitleSyncKeyAction.Replay -> if (press) replaySubtitleSync()
            SubtitleSyncKeyAction.Reset -> if (press) resetSubtitleSync()
            // Finish on release, and only for a press that began here: the OK that chose
            // "Subtitle timing" must not also close it.
            SubtitleSyncKeyAction.Done -> when {
                press -> subtitleSyncDoneArmed = true
                event.action == KeyEvent.ACTION_UP && subtitleSyncDoneArmed -> closeSubtitleSync()
            }
            SubtitleSyncKeyAction.TogglePlayback -> if (press) togglePlayback()
            SubtitleSyncKeyAction.Play -> if (press) playPlayback()
            SubtitleSyncKeyAction.Pause -> if (press) pausePlayback()
            SubtitleSyncKeyAction.SeekBack -> if (event.action == KeyEvent.ACTION_DOWN) {
                queueRelativeSeek(-(controller?.seekBackIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS))
            }
            SubtitleSyncKeyAction.SeekForward -> if (event.action == KeyEvent.ACTION_DOWN) {
                queueRelativeSeek(controller?.seekForwardIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS)
            }
            SubtitleSyncKeyAction.Consume -> Unit
        }
        return true
    }
    LaunchedEffect(subtitleSyncOpen, subtitleSyncVisible) {
        // Turning the subtitle off, an error, PiP or the next-episode card ends the session.
        if (subtitleSyncOpen && !subtitleSyncVisible) closeSubtitleSync()
    }
    LaunchedEffect(subtitleSyncDraftMs) {
        val draft = subtitleSyncDraftMs ?: return@LaunchedEffect
        delay(SUBTITLE_SYNC_SAVE_IDLE_MS)
        viewModel.setOnlineSubtitleDelay(spec.mediaId, draft)
    }
    val latestSubtitleSyncDraftMs by rememberUpdatedState(subtitleSyncDraftMs)
    DisposableEffect(spec.mediaId) {
        val mediaId = spec.mediaId
        onDispose { latestSubtitleSyncDraftMs?.let { viewModel.setOnlineSubtitleDelay(mediaId, it) } }
    }
    val handleBack: () -> Unit = handleBack@{
        if (subtitleSyncVisible) {
            closeSubtitleSync()
            return@handleBack
        }
        if (nextEpisodeCard != null) {
            // Hides the card only: the countdown still plays the next episode. Watch credits stops it.
            nextEpisodeCardHidden = true
            nextEpisodeCardFocused = false
            return@handleBack
        }
        if (catchupUpNext != null) {
            // Back cancels the card and its countdown; this programme stays on screen.
            dismissCatchupUpNext()
            return@handleBack
        }
        // At the end Back leaves as before rather than dismissing Next Episode first.
        if (segmentActionFocused && segmentAction != null && !endedWithNextEpisode) {
            dismissedSegmentActionKey = segmentAction.stableKey
            keepSegmentActionDismissed = true
            segmentActionFocused = false
            return@handleBack
        }
        when (
            playerBackAction(
                controlsVisible = controlsVisible,
                isTelevision = deviceClass.isTelevision,
                inPictureInPicture = inPictureInPicture,
                chromeModalVisible = chromeModalVisible,
                bufferingRetryVisible = bufferingRetryAvailable,
                returnsToZapOrigin = zapFailure,
            )
        ) {
            PlayerBackAction.DeferToModal -> Unit
            PlayerBackAction.HideControls -> controlsVisible = false
            PlayerBackAction.ReturnToPreviousChannel -> leaveFailedPlayback()
            PlayerBackAction.ClosePlayback -> closePlayback()
        }
    }
    BackHandler(onBack = handleBack)
    val playerFocusRequester = remember { FocusRequester() }
    val controlsFocusRequester = remember { FocusRequester() }
    // True while the player surface itself, not one of its controls, holds focus.
    var playerSurfaceFocused by remember { mutableStateOf(false) }
    val audioActionFocusRequester = remember { FocusRequester() }
    val subtitleActionFocusRequester = remember { FocusRequester() }
    val sleepActionFocusRequester = remember { FocusRequester() }
    val optionsActionFocusRequester = remember { FocusRequester() }
    val focusRequesterForTarget: (PlayerControlReturnTarget) -> FocusRequester = { target ->
        when (target) {
            PlayerControlReturnTarget.PRIMARY -> controlsFocusRequester
            PlayerControlReturnTarget.AUDIO -> if (deviceClass.isTelevision) optionsActionFocusRequester else audioActionFocusRequester
            PlayerControlReturnTarget.SUBTITLES -> if (deviceClass.isTelevision) optionsActionFocusRequester else subtitleActionFocusRequester
            PlayerControlReturnTarget.SLEEP -> if (deviceClass.isTelevision) optionsActionFocusRequester else sleepActionFocusRequester
        }
    }
    var controlsReturnFocusRequester by remember(spec.mediaId, spec.playbackAttempt) {
        mutableStateOf(controlsFocusRequester)
    }
    var optionsMenuRequested by remember { mutableStateOf(false) }
    val openOptions: () -> Unit = {
        controlsVisible = true
        controlsNavigationActive = true
        controlsReturnFocusRequester = optionsActionFocusRequester
        optionsMenuRequested = true
    }
    LaunchedEffect(controlsVisible) {
        // Return-to-the-last-control holds while the controls stay up; each time they come back,
        // the remote starts on Play/Pause.
        if (!controlsVisible) controlsReturnFocusRequester = controlsFocusRequester
    }
    LaunchedEffect(spec.mediaId, spec.playbackAttempt, deliberatePause) {
        if (deliberatePause && ratingIdentity != null) {
            // A new user pause starts at Resume even after an earlier overlay returned to Options.
            // Modal visibility and save completion are deliberately not keys: they keep user focus.
            controlsReturnFocusRequester = controlsFocusRequester
            segmentActionFocused = false
        }
    }
    LaunchedEffect(
        spec.mediaId,
        spec.playbackAttempt,
        controlsVisible,
        inPictureInPicture,
        playerBlockingVisible,
        segmentAction,
        segmentActionFocused,
        ratingEnd,
        nextEpisodeCard != null,
        catchupUpNext != null,
    ) {
        if (
            !controlsNavigationActive &&
            !inPictureInPicture &&
            !playerBlockingVisible &&
            segmentAction == null && !ratingEnd && nextEpisodeCard == null && catchupUpNext == null
        ) {
            repeat(3) {
                withFrameNanos { }
                if (runCatching { playerFocusRequester.requestFocus() }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
            }
        }
    }
    LaunchedEffect(
        controlsVisible,
        controlsNavigationActive,
        inPictureInPicture,
        playerBlockingVisible,
        controlsReturnFocusRequester,
        segmentAction,
        ratingEnd,
    ) {
        if (
            controlsVisible &&
            (controlsNavigationActive || ratingEnd) &&
            !inPictureInPicture &&
            !playerBlockingVisible &&
            (segmentAction == null || ratingEnd)
        ) {
            repeat(3) {
                withFrameNanos { }
                if (runCatching { controlsReturnFocusRequester.requestFocus() }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
            }
        }
    }
    LaunchedEffect(controlsFocusRequest) {
        if (controlsFocusRequest == 0) return@LaunchedEffect
        repeat(3) {
            withFrameNanos { }
            if (runCatching { controlsFocusRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    LaunchedEffect(ratingRowVisible) {
        if (!ratingRowVisible) {
            ratingRowFocused = false
            if (controlsReturnFocusRequester in ratingFocusRequesters) {
                controlsReturnFocusRequester = controlsFocusRequester
            }
        } else if (ratingEnd && !movieEndFocusAssigned) {
            movieEndFocusAssigned = true
            // Only this entry transition requests neutral focus; save completion never does.
            controlsNavigationActive = true
            controlsReturnFocusRequester = ratingFocusRequesters[PLAYER_RATING_DISMISS_INDEX]
        }
    }
    val audioTrackActionEnabled = remember(controller, tracksRevision) {
        controller?.currentTracks?.hasAlternateAudioTracks() == true
    }
    val subtitleTrackActionEnabled = remember(controller, tracksRevision, spec.subtitleIdentity) {
        controller != null && (
            controller.currentTracks.hasSubtitleTracks() || spec.subtitleIdentity != null
        )
    }
    val externalSubtitleView = remember(spec.mediaId) { arrayOfNulls<SubtitleView>(1) }
    val externalSubtitleState = state.onlineSubtitles.takeIf { it.mediaId == spec.mediaId }
    val externalParsedSubtitle = externalSubtitleState?.parsedSubtitle
    val externalSubtitleDelayMs = subtitleSyncDraftMs ?: externalSubtitleState?.delayMs ?: 0L
    val externalSubtitleStreamSync = externalSubtitleState?.currentStreamTimingSync()
    val externalSubtitleAlignment = externalSubtitleStreamSync?.alignment
    val externalSubtitleRenderDelayMs = externalSubtitleStreamSync.fineTuneDelayMs(externalSubtitleDelayMs)
    val externalSubtitlesActive = externalSubtitleState?.active == true
    val trackMenuSummary = if (deviceClass.isTelevision) {
        remember(controller, tracksRevision, trackSelectionRevision, mediaRequestKey, spec.subtitleIdentity, externalSubtitleState) {
            val current = controller?.takeIf { it.currentMediaItem?.let(spec::matchesPlaybackMediaItem) == true }
            playerTrackMenuSummary(
                tracks = current?.currentTracks,
                textDisabled = current?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true,
                onlineSubtitlesActive = externalSubtitlesActive,
                onlineSubtitleLanguage = externalSubtitleState?.activeArtifact?.language,
                onlineSearchAvailable = current != null && spec.subtitleIdentity != null,
            )
        }
    } else PlayerTrackMenuSummary()
    val quickSubtitleLanguages = remember(state.settings.subtitleLanguage, state.settings.subtitleExtraLanguages) {
        state.settings.quickSubtitleLanguages()
    }
    val quickSubtitleChoices = remember(
        controller, tracksRevision, trackSelectionRevision, mediaRequestKey, externalSubtitleState, quickSubtitleLanguages,
    ) {
        val current = controller?.takeIf { it.currentMediaItem?.let(spec::matchesPlaybackMediaItem) == true }
        if (current == null || spec.isLive) emptyList() else quickSubtitleChoices(current, externalSubtitleState, quickSubtitleLanguages)
    }
    fun selectQuickSubtitle(choice: QuickSubtitleChoice) {
        val activeController = controller ?: return
        if (choice.option.selected) return
        when {
            choice.option.key == QUICK_SUBTITLE_OFF -> {
                viewModel.clearOnlineSubtitle(expectedBoundary = playbackPersonalizationBoundary, rememberOff = false)
                activeController.trackSelectionParameters = activeController.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                viewModel.rememberSubtitlesOff(spec.mediaId, spec.parentSeriesMediaId, playbackPersonalizationBoundary)
            }
            // The stream's own track needs no download and stays in sync with the picture.
            choice.embedded != null -> {
                viewModel.clearOnlineSubtitle(expectedBoundary = playbackPersonalizationBoundary, rememberOff = false)
                activeController.trackSelectionParameters = activeController.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setOverrideForType(
                        TrackSelectionOverride(choice.embedded.group.mediaTrackGroup, listOf(choice.embedded.trackIndex)),
                    )
                    .build()
                viewModel.rememberEmbeddedSubtitle(
                    mediaId = spec.mediaId,
                    parentSeriesMediaId = spec.parentSeriesMediaId,
                    track = choice.embedded.descriptor,
                    expectedBoundary = playbackPersonalizationBoundary,
                )
            }
            choice.online != null -> viewModel.selectOnlineSubtitle(choice.online)
            else -> Unit // Still looking; the chip's spinner already says so.
        }
    }
    LaunchedEffect(controller, tracksRevision, mediaRequestKey, playbackState, externalSubtitlesActive, playbackPersonalizationBoundary) {
        val activeController = controller ?: return@LaunchedEffect
        if (activeController.currentMediaItem?.mediaId != spec.mediaId) return@LaunchedEffect
        viewModel.updateEmbeddedSubtitleTracks(
            mediaId = spec.mediaId,
            playbackAttempt = spec.playbackAttempt,
            tracksReady = activeController.playbackState == Player.STATE_READY && !activeController.currentTracks.isEmpty,
            candidates = activeController.currentTracks.subtitleTrackCandidates().map(PlayerSubtitleTrackCandidate::descriptor),
            expectedBoundary = playbackPersonalizationBoundary,
        )
    }
    // Time this episode has actually played in this attempt; a quick zap never adds up to demand.
    var subtitleDemandPlayedMs by remember(spec.mediaId, spec.playbackAttempt) { mutableLongStateOf(0L) }
    var subtitleDemandNoted by remember(spec.mediaId, spec.playbackAttempt) { mutableStateOf(false) }
    LaunchedEffect(spec.mediaId, spec.playbackAttempt, isPlaying, subtitleDemandNoted) {
        if (!isPlaying || subtitleDemandNoted || spec.isLive || spec.isOneOff || spec.parentSeriesMediaId == null) {
            return@LaunchedEffect
        }
        var last = SystemClock.elapsedRealtime()
        while (isActive) {
            delay(SUBTITLE_DEMAND_TICK_MS)
            val now = SystemClock.elapsedRealtime()
            subtitleDemandPlayedMs += (now - last).coerceIn(0L, SUBTITLE_DEMAND_TICK_MS * 2)
            last = now
            if (nextEpisodeSubtitleDemandReached(subtitleDemandPlayedMs, position, duration)) {
                subtitleDemandNoted = true
                viewModel.noteEpisodeSubtitleDemand(
                    mediaId = spec.mediaId,
                    playbackAttempt = spec.playbackAttempt,
                    audioLanguage = controller?.takeIf { it.currentMediaItem?.mediaId == spec.mediaId }
                        ?.currentTracks?.selectedAudioLanguage(),
                    expectedBoundary = playbackPersonalizationBoundary,
                )
                break
            }
        }
    }
    var audioPreferenceApplied by remember(controller, mediaRequestKey) { mutableStateOf(false) }
    LaunchedEffect(
        controller,
        tracksRevision,
        mediaRequestKey,
        spec.parentSeriesMediaId,
        playbackPersonalizationBoundary,
    ) {
        val activeController = controller ?: return@LaunchedEffect
        if (audioPreferenceApplied || activeController.currentMediaItem?.mediaId != spec.mediaId) {
            return@LaunchedEffect
        }
        val preference = viewModel.audioTrackPreference(
            spec.mediaId,
            spec.parentSeriesMediaId,
            playbackPersonalizationBoundary,
        )
        audioPreferenceApplied = activeController.applyAudioTrackPreference(preference)
    }
    LaunchedEffect(
        controller,
        tracksRevision,
        spec.mediaId,
        spec.parentSeriesMediaId,
        playbackPersonalizationBoundary,
        externalSubtitlesActive,
        state.settings.subtitleLanguage,
    ) {
        val activeController = controller ?: return@LaunchedEffect
        if (activeController.currentMediaItem?.mediaId != spec.mediaId) return@LaunchedEffect
        val preference = viewModel.subtitlePreference(
            spec.mediaId,
            spec.parentSeriesMediaId,
            playbackPersonalizationBoundary,
        )
        when (preference?.kind) {
            SubtitlePreferenceKind.OFF,
            SubtitlePreferenceKind.OPEN_SUBTITLES -> {
                activeController.trackSelectionParameters = activeController.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
            SubtitlePreferenceKind.EMBEDDED -> {
                if (externalSubtitlesActive) return@LaunchedEffect
                val candidates = activeController.currentTracks.subtitleTrackCandidates()
                val selected = preference.track
                    ?.let { wanted ->
                        val descriptors = candidates.map(PlayerSubtitleTrackCandidate::descriptor)
                        if (preference.mediaId != spec.mediaId) {
                            inheritedSubtitleTrackIndex(wanted, descriptors)
                        } else {
                            bestSubtitleTrackIndex(wanted, descriptors)
                                ?: preferredSubtitleTrackIndex(wanted.language, descriptors)
                        }
                    }
                    ?.let(candidates::getOrNull)
                    ?: return@LaunchedEffect
                activeController.trackSelectionParameters = activeController.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setOverrideForType(
                        TrackSelectionOverride(selected.group.mediaTrackGroup, listOf(selected.trackIndex)),
                    )
                    .build()
            }
            null -> {
                if (externalSubtitlesActive) return@LaunchedEffect
                val candidates = activeController.currentTracks.subtitleTrackCandidates()
                val selected = preferredSubtitleTrackIndex(
                    state.settings.subtitleLanguage.apiCode,
                    candidates.map(PlayerSubtitleTrackCandidate::descriptor),
                )?.let(candidates::getOrNull) ?: return@LaunchedEffect
                activeController.trackSelectionParameters = activeController.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setOverrideForType(
                        TrackSelectionOverride(selected.group.mediaTrackGroup, listOf(selected.trackIndex)),
                    )
                    .build()
            }
        }
    }
    LaunchedEffect(controller, externalSubtitlesActive) {
        if (controller != null && externalSubtitlesActive) {
            controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
    }
    LaunchedEffect(
        controller,
        externalParsedSubtitle,
        externalSubtitleRenderDelayMs,
        externalSubtitleAlignment,
        externalSubtitlesActive,
    ) {
        if (controller == null || !externalSubtitlesActive || externalParsedSubtitle == null) {
            externalSubtitleView[0]?.setCues(emptyList())
            return@LaunchedEffect
        }
        var rendered: List<Cue> = emptyList()
        var renderedOnView: SubtitleView? = null
        while (isActive) {
            val view = externalSubtitleView[0]
            if (view != null) {
                val cues = externalParsedSubtitle.activeCuesAt(
                    playbackPositionMs = controller.currentPosition.coerceAtLeast(0L),
                    delayMs = externalSubtitleRenderDelayMs,
                    alignment = externalSubtitleAlignment,
                )
                // A new subtitle file may start with silence, and AndroidView may reattach a
                // different view mid-cue. Always deliver the first (even empty) frame to it.
                if (view !== renderedOnView || cues != rendered) {
                    rendered = cues
                    renderedOnView = view
                    view.setCues(cues)
                }
            }
            delay(if (controller.isPlaying) EXTERNAL_SUBTITLE_POLL_INTERVAL_MS else 250L)
        }
    }
    // Channel keys reach the activity first; any open layer, Options included, keeps them out.
    SideEffect { viewModel.setPlayerModalVisible(playerBlockingVisible || optionsMenuVisible || subtitleSyncVisible) }
    DisposableEffect(Unit) { onDispose { viewModel.setPlayerModalVisible(false) } }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag(PlayerTestTags.PlayerRoot)
            .focusRequester(playerFocusRequester)
            .onFocusChanged { playerSurfaceFocused = it.isFocused }
            .focusable()
            .onPreviewKeyEvent { event ->
                val nativeEvent = event.nativeKeyEvent
                if (subtitleSyncVisible) return@onPreviewKeyEvent handleSubtitleSyncKey(nativeEvent)
                if (
                    nativeEvent.action == KeyEvent.ACTION_DOWN &&
                    nativeEvent.repeatCount == 0 &&
                    controlsVisible
                ) {
                    controlsInteractionSignal++
                }
                if (zapFailureKeysActive) {
                    failedZapKeyAction(nativeEvent.keyCode)?.let { zap ->
                        if (nativeEvent.action == KeyEvent.ACTION_DOWN && nativeEvent.repeatCount == 0) {
                            when (zap) {
                                HiddenPlayerKeyAction.ChannelUp -> viewModel.playAdjacentChannel(1)
                                HiddenPlayerKeyAction.ChannelDown -> viewModel.playAdjacentChannel(-1)
                                else -> viewModel.playPreviousChannel()
                            }
                        }
                        return@onPreviewKeyEvent true
                    }
                }
                if (chromeModalVisible) return@onPreviewKeyEvent false
                if (nextEpisodeCard != null && nextEpisodeCardFocused && nextEpisodeCardOwnsKey(nativeEvent.keyCode)) {
                    return@onPreviewKeyEvent false
                }
                if (catchupUpNext != null && catchupUpNextFocused && catchupUpNextOwnsKey(nativeEvent.keyCode)) {
                    return@onPreviewKeyEvent false
                }
                if (playerRatingOwnsKey(ratingRowVisible && ratingRowFocused, nativeEvent.keyCode)) {
                    return@onPreviewKeyEvent false
                }
                if (ratingRowVisible && nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                    (!controlsNavigationActive || segmentActionFocused)) {
                    if (nativeEvent.action == KeyEvent.ACTION_DOWN) {
                        segmentActionFocused = false
                        controlsNavigationActive = true
                        controlsReturnFocusRequester = ratingFocusRequesters[ratingEntryIndex]
                        runCatching { ratingFocusRequesters[ratingEntryIndex].requestFocus() }
                    }
                    return@onPreviewKeyEvent true
                }
                if (
                    segmentActionFocused &&
                    isPlayerSegmentActivationKey(nativeEvent.keyCode)
                ) {
                    return@onPreviewKeyEvent false
                }
                if (isPlayerBackKeyEvent(nativeEvent.keyCode, nativeEvent.action)) {
                    if (nativeEvent.action == KeyEvent.ACTION_UP) handleBack()
                    return@onPreviewKeyEvent true
                }
                if (bufferingRetryAvailable) {
                    when (stalledBufferingRetryKeyAction(nativeEvent.keyCode, nativeEvent.action)) {
                        StalledBufferingRetryKeyAction.Consume -> return@onPreviewKeyEvent true
                        StalledBufferingRetryKeyAction.Retry -> {
                            retryPlayback()
                            return@onPreviewKeyEvent true
                        }
                        null -> Unit
                    }
                }
                if (endedWithNextEpisode && !controlsNavigationActive && isPlayerSegmentActivationKey(nativeEvent.keyCode)) {
                    // OK at the end moves on to the next episode instead of replaying this one.
                    if (nativeEvent.action == KeyEvent.ACTION_DOWN && nativeEvent.repeatCount == 0 && !playNextEpisodeNow()) {
                        controlsVisible = true
                    }
                    return@onPreviewKeyEvent true
                }
                if (catchupUpNext != null && !controlsNavigationActive && isPlayerSegmentActivationKey(nativeEvent.keyCode)) {
                    // OK at the end of a catch-up programme takes the Up next card's primary action.
                    if (nativeEvent.action == KeyEvent.ACTION_DOWN && nativeEvent.repeatCount == 0) {
                        performCatchupUpNext(catchupUpNext, catchupUpNext.primary)
                    }
                    return@onPreviewKeyEvent true
                }
                val seekDeltaMs = playerSeekDeltaMs(
                    keyCode = nativeEvent.keyCode,
                    seekBackIncrementMs = controller?.seekBackIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS,
                    seekForwardIncrementMs = controller?.seekForwardIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS,
                )
                val directPlaybackNavigation = !controlsNavigationActive || segmentActionFocused
                if (nativeEvent.action != KeyEvent.ACTION_DOWN) {
                    if (
                        directPlaybackNavigation &&
                        (seekDeltaMs != null || nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                            nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    ) {
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent deviceClass.usesSideNavigation && isTvModalEscapingKey(nativeEvent.keyCode)
                }
                if (
                    seekDeltaMs != null &&
                    timelineSeekable &&
                    shouldHandlePlayerSeekDirectly(
                        controlsNavigationActive = controlsNavigationActive,
                        segmentActionFocused = segmentActionFocused,
                        pendingSeek = pendingSeekTargetMs != null,
                    )
                ) {
                    showSeekPosition()
                    queueRelativeSeek(seekDeltaMs)
                    return@onPreviewKeyEvent true
                }
                if (
                    segmentActionFocused &&
                    nativeEvent.keyCode in playerDirectionalDpadKeys
                ) {
                    controlsVisible = true
                    if (skipActionKeyEntersControls(nativeEvent.keyCode, nativeEvent.repeatCount)) {
                        // Up or Down leaves Skip Intro for the controls; it stays on screen above them
                        // and Up from the timeline comes back to it.
                        controlsNavigationActive = true
                        controlsReturnFocusRequester = controlsFocusRequester
                        controlsFocusRequest++
                    }
                    return@onPreviewKeyEvent true
                }
                if (
                    playerDpadKeyBelongsToVisibleControls(
                        controlsVisible = controlsVisible,
                        controlsNavigationActive = controlsNavigationActive,
                        keyCode = nativeEvent.keyCode,
                    )
                ) {
                    // On the Fire Stick focus reaches the controls about a second after OK shows
                    // them. A direction pressed in between would search from the player surface
                    // and be lost (Start over looked dead); it lands on the controls instead.
                    if (playerSurfaceFocused && nativeEvent.keyCode in playerDirectionalDpadKeys) {
                        if (nativeEvent.action == KeyEvent.ACTION_DOWN) {
                            runCatching { controlsReturnFocusRequester.requestFocus() }
                        }
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                if (shouldIgnoreRepeatedPlayerChannelSwitchKey(nativeEvent.keyCode, nativeEvent.repeatCount)) {
                    return@onPreviewKeyEvent true
                }
                if (deviceClass.isTelevision && isPlayerOptionsKey(nativeEvent.keyCode)) {
                    if (nativeEvent.repeatCount == 0) openOptions()
                    return@onPreviewKeyEvent true
                }
                if (playerUsesUnfocusedKeys(controlsVisible, controlsNavigationActive, channelActionsAvailable)) {
                    // Holding Up or Down zaps once; each further channel takes a new press.
                    val heldZapKey = nativeEvent.repeatCount > 0 && channelActionsAvailable &&
                        (nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP || nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    if (heldZapKey) return@onPreviewKeyEvent true
                    when (
                        hiddenPlayerKeyAction(
                            keyCode = nativeEvent.keyCode,
                            isLive = channelActionsAvailable,
                            canSeekWithinSession = timelineSeekable,
                        )
                    ) {
                        HiddenPlayerKeyAction.TogglePlayback -> {
                            controlsVisible = true
                            togglePlayback()
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.Play -> {
                            controlsVisible = true
                            playPlayback()
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.Pause -> {
                            controlsVisible = true
                            pausePlayback()
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.SeekBack -> {
                            showSeekPosition()
                            queueRelativeSeek(-(controller?.seekBackIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS))
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.SeekForward -> {
                            showSeekPosition()
                            queueRelativeSeek(controller?.seekForwardIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS)
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.GoLive -> {
                            goLive()
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.ChannelUp -> {
                            if (!televisionPlayer) controlsVisible = true
                            viewModel.playAdjacentChannel(1)
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.ChannelDown -> {
                            if (!televisionPlayer) controlsVisible = true
                            viewModel.playAdjacentChannel(-1)
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.PreviousChannel -> {
                            if (!televisionPlayer) controlsVisible = true
                            viewModel.playPreviousChannel()
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.ShowControls -> {
                            controlsVisible = true
                            controlsNavigationActive = nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                                nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                            return@onPreviewKeyEvent true
                        }
                        HiddenPlayerKeyAction.FocusControls -> {
                            controlsVisible = true
                            controlsNavigationActive = true
                            return@onPreviewKeyEvent true
                        }
                        null -> Unit
                    }
                }
                when (nativeEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        controlsVisible = true
                        togglePlayback()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        controlsVisible = true
                        queueRelativeSeek(-(controller?.seekBackIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS))
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        controlsVisible = true
                        queueRelativeSeek(controller?.seekForwardIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS)
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (timelineSeekable) {
                            controlsVisible = true
                            queueRelativeSeek(controller?.seekForwardIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS)
                        } else if (spec.isLive && !playbackCapabilities.correctedLiveCatalogHint) {
                            goLive()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        controlsVisible = true
                        controlsNavigationActive = true
                        true
                    }
                    KeyEvent.KEYCODE_CHANNEL_UP -> {
                        controlsVisible = true
                        if (channelActionsAvailable) viewModel.playAdjacentChannel(1)
                        true
                    }
                    KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                        controlsVisible = true
                        if (channelActionsAvailable) viewModel.playAdjacentChannel(-1)
                        true
                    }
                    KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                        controlsVisible = true
                        if (channelActionsAvailable) viewModel.playPreviousChannel()
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { playPlayback(); true }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> { pausePlayback(); true }
                    else -> deviceClass.usesSideNavigation && isTvModalEscapingKey(nativeEvent.keyCode)
                }
            },
    ) {
        if (controller != null) {
            Box(Modifier.fillMaxSize()) {
                PlaybackSubtitleSurface(
                    player = controller,
                    subtitleSize = state.settings.subtitleSize,
                    subtitleStyle = state.settings.subtitleStyle,
                    externalSubtitlesActive = externalSubtitlesActive,
                    externalSubtitleView = externalSubtitleView,
                    thumbnailCapture = thumbnailCapture,
                    // Subtitles move up over the controls or Skip Intro instead of hiding under them.
                    bottomLiftPx = with(LocalDensity.current) {
                        playerSubtitleBottomLift(
                            controlsContentHeight = controlsContentHeight.takeIf {
                                controlsVisible && !subtitleSyncVisible && !inPictureInPicture
                            },
                            segmentActionInset = segmentActionInsetTarget.takeIf { segmentAction != null && !inPictureInPicture },
                        ).roundToPx()
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(PlayerTestTags.ExternalSubtitleOverlay),
                )
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = if (controlsVisible) "Hide playback controls" else "Show playback controls",
                            onClick = {
                                if (subtitleSyncVisible) closeSubtitleSync() else controlsVisible = !controlsVisible
                            },
                        )
                        .semantics {
                            contentDescription =
                                if (controlsVisible) "Hide playback controls" else "Show playback controls"
                            role = Role.Button
                            stateDescription =
                                if (controlsVisible) "Playback controls shown" else "Playback controls hidden"
                        },
                )
            }
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LinearProgressIndicator(Modifier.width(240.dp)) }
        }

        if (!inPictureInPicture && playbackState == Player.STATE_BUFFERING &&
            shouldShowBufferingOverlay(diagnostics, bufferingOverlayNow)
        ) {
            PlayerBufferingOverlay(
                diagnostics = diagnostics,
                modifier = Modifier.align(Alignment.Center),
                nowMs = bufferingOverlayNow,
                onRetry = retryPlayback,
            )
        }

        if (televisionPlayer) {
            LiveTuneBanner(
                entry = tuneBannerEntry,
                programs = tuneBannerEntry?.let { state.liveProgramsFor(it.id) }.orEmpty(),
                visible = tuneBannerVisible && !controlsVisible && !inPictureInPicture && playbackError == null,
                showHint = tuneBannerHint,
                now = tuneBannerAt,
            )
        }

        if (subtitleSyncVisible) {
            val streamSyncActive = externalSubtitleStreamSync != null &&
                externalSubtitleStreamSync.status != StreamSubtitleSyncStatus.FAILED
            val streamSyncStripCaption = when (externalSubtitleStreamSync?.status) {
                StreamSubtitleSyncStatus.SYNCED -> "Fine-tune · ${streamTimingSyncSummary(externalSubtitleStreamSync, position, fineTuneMs = 0L)}"
                StreamSubtitleSyncStatus.SYNCING, StreamSubtitleSyncStatus.WAITING_FOR_CUES -> "Syncing to stream…"
                else -> null
            }
            val canStreamSync = syncableSubtitles.canSyncTimingToStream(EmbeddedSubtitleCues.tracks())
            PlayerSubtitleSyncStrip(
                delayMs = subtitleSyncShownDelayMs,
                pulse = subtitleSyncPulse,
                touch = !deviceClass.isTelevision,
                canReplay = playbackCapabilities.canSeekWithinSession,
                onEarlier = { nudgeSubtitleSync(-1, 0, SystemClock.uptimeMillis()) },
                onLater = { nudgeSubtitleSync(1, 0, SystemClock.uptimeMillis()) },
                onReplay = ::replaySubtitleSync,
                onReset = ::resetSubtitleSync,
                onDone = ::closeSubtitleSync,
                streamSyncCaption = streamSyncStripCaption,
                streamSyncActive = streamSyncActive,
                onSyncToStream = if (canStreamSync) {
                    {
                        subtitleSyncDraftMs = null
                        viewModel.toggleStreamSubtitleSync()
                    }
                } else null,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 28.dp, start = 16.dp, end = 16.dp),
            )
        }

        if (!inPictureInPicture && controlsVisible && !subtitleSyncVisible) {
            PlayerControls(
                spec = spec,
                controller = controller,
                isPlaying = isPlaying,
                playWhenReady = playWhenReady,
                playbackState = playbackState,
                position = timelinePositionMs,
                duration = timelineDurationMs,
                playbackCapabilities = playbackCapabilities,
                sleepDeadline = sleepDeadline,
                onToggle = togglePlayback,
                onGoLive = goLive,
                onCatchupGoLive = goCatchupLive.takeIf { catchup != null },
                // Only where the guide names the programme on air and its archive holds it.
                onStartOver = if (channelActionsAvailable && state.liveStartOverAvailable(spec, System.currentTimeMillis())) {
                    { viewModel.startOverLiveChannel(spec.mediaId) }
                } else {
                    null
                },
                onSeek = { queueAbsoluteSeek(it.toLong()) },
                onSeekFinished = { commitPendingSeek() },
                onSeekBack = {
                    queueRelativeSeek(-(controller?.seekBackIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS))
                },
                onSeekForward = {
                    queueRelativeSeek(controller?.seekForwardIncrement ?: DEFAULT_PLAYER_SEEK_INCREMENT_MS)
                },
                previousChannelTitle = state.previousLiveChannel?.name?.takeIf { channelActionsAvailable },
                onPreviousChannel = viewModel::playPreviousChannel,
                onChannelDown = { viewModel.playAdjacentChannel(-1) },
                onChannelUp = { viewModel.playAdjacentChannel(1) },
                onAudio = {
                    if (controller != null && audioTrackActionEnabled) {
                        controlsReturnFocusRequester = focusRequesterForTarget(
                            playerControlReturnTargetAfterOverlay(PlayerOverlayKind.AUDIO_TRACKS),
                        )
                        viewModel.setPlayerModalVisible(true)
                        trackDialogType = C.TRACK_TYPE_AUDIO
                    }
                },
                onSubtitles = {
                    if (controller != null && subtitleTrackActionEnabled) {
                        controlsReturnFocusRequester = focusRequesterForTarget(
                            playerControlReturnTargetAfterOverlay(PlayerOverlayKind.SUBTITLE_TRACKS),
                        )
                        viewModel.setPlayerModalVisible(true)
                        trackDialogType = C.TRACK_TYPE_TEXT
                    }
                },
                onPip = enterPictureInPicture,
                onExternal = {
                    if (openCurrentExternally()) {
                        recommendationTelemetry?.onExternalHandoff(SystemClock.elapsedRealtime())
                    }
                },
                onFavorite = { viewModel.toggleFavorite(spec.mediaId) },
                onRecord = {
                    runRecordingAction(onRecordIntent) {
                        viewModel.recordCurrent()
                    }
                },
                onMultiView = { viewModel.openMultiView() },
                onSleep = {
                    controlsReturnFocusRequester = focusRequesterForTarget(
                        playerControlReturnTargetAfterOverlay(PlayerOverlayKind.SLEEP_TIMER),
                    )
                    viewModel.setPlayerModalVisible(true)
                    sleepMenu = true
                },
                onClose = closePlayback,
                pictureInPictureAvailable = pictureInPictureAvailable,
                audioTrackActionEnabled = audioTrackActionEnabled,
                subtitleTrackActionEnabled = subtitleTrackActionEnabled,
                trackMenuSummary = trackMenuSummary,
                onSubtitleTiming = openSubtitleSync.takeIf { syncableSubtitles != null },
                subtitleTimingSummary = subtitleTimingMenuSummary(subtitleSyncDelayMs, externalSubtitleStreamSync, position),
                subtitleQuickBar = if (quickSubtitleChoices.isEmpty()) null else { itemModifier ->
                    PlayerSubtitleQuickBar(
                        options = quickSubtitleChoices.map(QuickSubtitleChoice::option),
                        onSelect = { option ->
                            quickSubtitleChoices.firstOrNull { it.option.key == option.key }?.let(::selectQuickSubtitle)
                        },
                        itemModifier = itemModifier,
                    )
                },
                qualityLabel = actualVideoQualityLabel,
                diagnosticsAvailable = state.settings.diagnosticsEnabled,
                diagnosticsVisible = diagnosticsVisible,
                onToggleDiagnostics = { diagnosticsVisible = !diagnosticsVisible },
                primaryActionFocusRequester = controlsFocusRequester,
                audioActionFocusRequester = audioActionFocusRequester,
                subtitleActionFocusRequester = subtitleActionFocusRequester,
                sleepActionFocusRequester = sleepActionFocusRequester,
                optionsActionFocusRequester = optionsActionFocusRequester,
                onOptionsMenuVisibleChange = { optionsMenuVisible = it },
                ratingState = playerRating.takeIf { ratingRowVisible },
                ratingMovieEnded = ratingEnd,
                ratingFocusRequesters = ratingFocusRequesters,
                ratingEntryIndex = ratingEntryIndex,
                onRating = { viewModel.setPlayerContentRating(spec, it) },
                onRatingDismiss = {
                    movieEndDismissed = true
                    controlsReturnFocusRequester = controlsFocusRequester
                },
                onRatingFocusChanged = { ratingRowFocused = it },
                onRatingFocused = { index ->
                    lastRatingFocusIndex = index
                    segmentActionFocused = false
                    controlsNavigationActive = true
                    controlsReturnFocusRequester = ratingFocusRequesters[index]
                },
                pendingChannelTitle = pendingChannelTitle,
                optionsMenuRequested = optionsMenuRequested,
                onOptionsMenuRequestHandled = { optionsMenuRequested = false },
                behindLive = liveBehindLiveEdge(
                    paused = !playWhenReady && playbackState == Player.STATE_READY,
                    pausedSinceLive = livePausedSinceLive,
                    liveOffsetMs = liveOffsetMs,
                    targetOffsetMs = liveTargetOffsetMs,
                ),
                secondStreamActionsAvailable = state.allowsSecondStream(spec.liveProviderId()),
                ratingMenu = ratingMenu,
                onBottomChromeHeightChanged = { bottomChromeHeightPx = it },
                timelineUpFocusRequester = segmentActionFocusRequester.takeIf {
                    segmentAction != null && !inPictureInPicture && !ratingEnd
                },
            )
        }

        if (!inPictureInPicture && seekIndicatorVisible && !controlsVisible && !subtitleSyncVisible && timelineDurationMs > 0L) {
            PlayerSeekIndicator(
                positionMs = timelinePositionMs,
                durationMs = timelineDurationMs,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        // Drawn after the controls so their dark band never covers Skip Intro or the card.
        if (!inPictureInPicture && segmentAction != null) {
            PlayerSegmentActionButton(
                action = segmentAction,
                // Not while the viewer is in the controls; it takes focus back when they hide.
                requestFocus = deviceClass.isTelevision && !ratingEnd && !controlsNavigationActive,
                focusRequester = segmentActionFocusRequester,
                onFocusChanged = { focused -> segmentActionFocused = focused },
                onClick = {
                    dismissedSegmentActionKey = segmentAction.stableKey
                    segmentActionFocused = false
                    when (segmentAction.kind) {
                        PlayerSegmentActionKind.SKIP_INTRO,
                        PlayerSegmentActionKind.SKIP_RECAP -> {
                            keepSegmentActionDismissed = true
                            skippedSegmentAwaitingExit = segmentAction.segment
                            val targetMs = clampSeekTargetMs(segmentAction.segment.endMs, currentSeekDurationMs())
                            pendingSeekTargetMs = null
                            PlaybackRuntime.markExplicitSeek(spec, targetMs)
                            controller?.seekTo(targetMs)
                            position = targetMs
                            lastKnownProgress = PlaybackProgressSnapshot(targetMs, currentSeekDurationMs())
                        }
                        PlayerSegmentActionKind.NEXT_EPISODE -> {
                            keepSegmentActionDismissed = true
                            val restoreAction: () -> Unit = {
                                keepSegmentActionDismissed = false
                                dismissedSegmentActionKey = null
                            }
                            if (!playNextEpisodeNow(onFailure = restoreAction)) {
                                restoreAction()
                                controlsVisible = true
                            }
                        }
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 48.dp)
                    .then(segmentActionOffset),
            )
        }

        if (!inPictureInPicture && segmentAction == null) {
            lastSegmentAutoSkip?.let { skip ->
                PlayerAutoSkipNote(
                    text = skip.note,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 48.dp)
                        .then(segmentActionOffset),
                )
            }
        }

        if (nextEpisodeCard != null) {
            val artworkSeries = remember(nextEpisodeCard.next.id, state.details.entry) {
                spec.nextEpisodeArtworkSeries(nextEpisodeCard.next, state.details.entry)
            }
            NextEpisodeCard(
                content = nextEpisodeCard,
                series = artworkSeries,
                countdownElapsedMs = { nextEpisodeCountdownElapsedMs },
                requestFocus = deviceClass.isTelevision,
                onPlayNow = { playNextEpisodeNow() },
                onWatchCredits = {
                    nextEpisodeCardDismissed = true
                    nextEpisodeCardFocused = false
                },
                onFocusChanged = { nextEpisodeCardFocused = it },
                topInset = { nextEpisodeCardTopInset.value },
            )
        }

        if (catchupUpNext != null) {
            CatchupUpNextCard(
                content = catchupUpNext,
                channel = catchupChannelEntry,
                countdownElapsedMs = { catchupCountdownElapsedMs },
                requestFocus = deviceClass.isTelevision,
                onPlay = { performCatchupUpNext(catchupUpNext, CatchupUpNextAction.Play) },
                onGoLive = { performCatchupUpNext(catchupUpNext, CatchupUpNextAction.GoLive) },
                onStay = ::dismissCatchupUpNext,
                onFocusChanged = { catchupUpNextFocused = it },
                topInset = { nextEpisodeCardTopInset.value },
            )
        }

        if (!inPictureInPicture && diagnosticsVisible && controlsVisible && controller != null) {
            DiagnosticsPanel(
                controller = controller,
                revision = tracksRevision,
                bufferProfile = state.settings.bufferProfile,
                diagnostics = diagnostics,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 68.dp, end = 18.dp),
            )
        }

        if (playbackError != null && !inPictureInPicture) {
            val alternative = remember(spec.mediaId, spec.playbackAttempt, playbackError) {
                // At the account's stream limit another copy fails the same way.
                if (channelActionsAvailable && !playbackError.isStreamLimitRefusal()) viewModel.liveChannelAlternative() else null
            }
            if (playbackError.isLiveOffAir()) {
                LiveOffAirDialog(
                    channelTitle = parseProviderTitle(spec.title).displayTitle,
                    hasAlternative = alternative != null,
                    onWatchAlternative = { alternative?.let(viewModel::playLiveAlternative) },
                    onRetry = retryPlayback,
                    onClose = leaveFailedPlayback,
                )
            } else {
                PlaybackErrorDialog(
                    error = playbackError,
                    onRetry = retryPlayback,
                    onClose = leaveFailedPlayback,
                    onWatchAlternative = alternative?.let { copy -> { viewModel.playLiveAlternative(copy) } },
                    leaveLabel = playbackErrorLeaveLabel(spec.isLive),
                )
            }
        }

        Box(Modifier.align(Alignment.BottomEnd).padding(end = 90.dp, bottom = 80.dp)) {
            SleepTimerMenu(
                expanded = sleepMenu,
                sleepDeadline = sleepDeadline,
                onSetDeadline = { deadline -> sleepDeadline = deadline; sleepMenu = false },
                onCancelDeadline = { sleepDeadline = 0L; sleepMenu = false },
                onDismiss = { sleepMenu = false },
            )
        }
    }

    trackDialogType?.let { type ->
        TrackPickerDialog(
            controller = controller,
            type = type,
            subtitleSize = state.settings.subtitleSize,
            subtitleStyle = state.settings.subtitleStyle,
            onlineSubtitles = state.onlineSubtitles.takeIf { type == C.TRACK_TYPE_TEXT && it.mediaId == spec.mediaId },
            onlineSearchAvailable = type == C.TRACK_TYPE_TEXT && spec.subtitleIdentity != null,
            onSubtitleSizeChange = { subtitleSize ->
                viewModel.updateSettings { it.copy(subtitleSize = subtitleSize) }
            },
            onSubtitleStyleChange = { subtitleStyle ->
                viewModel.updateSettings { it.copy(subtitleStyle = subtitleStyle) }
            },
            onlineSubtitleLanguage = state.onlineSubtitles.language ?: state.settings.subtitleLanguage,
            onOnlineLanguageChange = viewModel::selectOnlineSubtitleLanguage,
            onOnlineQueryChange = viewModel::updateOnlineSubtitleQuery,
            onOnlineSearch = viewModel::searchOnlineSubtitles,
            onOnlineSelect = viewModel::selectOnlineSubtitle,
            onOnlineClear = {
                viewModel.clearOnlineSubtitle(
                    expectedBoundary = playbackPersonalizationBoundary,
                    rememberOff = false,
                )
            },
            onAudioTrackSelected = { preference ->
                audioPreferenceApplied = true
                viewModel.rememberAudioTrack(
                    mediaId = spec.mediaId,
                    parentSeriesMediaId = spec.parentSeriesMediaId,
                    preference = preference,
                    expectedBoundary = playbackPersonalizationBoundary,
                )
            },
            onAudioDefault = {
                audioPreferenceApplied = true
                viewModel.rememberDefaultAudio(
                    mediaId = spec.mediaId,
                    parentSeriesMediaId = spec.parentSeriesMediaId,
                    expectedBoundary = playbackPersonalizationBoundary,
                )
            },
            onEmbeddedSubtitleSelected = { descriptor ->
                viewModel.rememberEmbeddedSubtitle(
                    mediaId = spec.mediaId,
                    parentSeriesMediaId = spec.parentSeriesMediaId,
                    track = descriptor,
                    expectedBoundary = playbackPersonalizationBoundary,
                )
            },
            onSubtitlesOff = {
                viewModel.rememberSubtitlesOff(
                    spec.mediaId,
                    spec.parentSeriesMediaId,
                    playbackPersonalizationBoundary,
                )
            },
            onSubtitleDelayChange = viewModel::adjustOnlineSubtitleDelay,
            onSubtitleDelayReset = viewModel::resetOnlineSubtitleDelay,
            onSubtitleSyncLive = {
                trackDialogType = null
                openSubtitleSync()
            },
            onToggleStreamSync = viewModel::toggleStreamSubtitleSync,
            playbackPositionMs = position,
            // The player's subtitle languages (Settings): translate into any of them.
            subtitleTranslationLanguages = if (type == C.TRACK_TYPE_TEXT) state.settings.quickSubtitleLanguages() else emptyList(),
            onTranslate = viewModel::translateOnlineSubtitle,
            onTranslateEmbedded = viewModel::translateEmbeddedSubtitle,
            onDismiss = {
                val overlayKind = if (type == C.TRACK_TYPE_AUDIO) {
                    PlayerOverlayKind.AUDIO_TRACKS
                } else {
                    PlayerOverlayKind.SUBTITLE_TRACKS
                }
                controlsReturnFocusRequester = focusRequesterForTarget(
                    playerControlReturnTargetAfterOverlay(overlayKind),
                )
                trackDialogType = null
            },
        )
    }
}

@Composable
internal fun PlayerSegmentActionButton(
    action: PlayerSegmentAction,
    requestFocus: Boolean,
    onFocusChanged: (Boolean) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester = remember { FocusRequester() },
) {
    val inputModeManager = LocalInputModeManager.current
    var focused by remember(action.stableKey) { mutableStateOf(false) }
    LaunchedEffect(action.stableKey, requestFocus) {
        if (requestFocus) {
            inputModeManager.requestInputMode(InputMode.Keyboard)
            repeat(3) {
                withFrameNanos { }
                if (runCatching { focusRequester.requestFocus() }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
            }
        }
    }
    val containerColor = if (focused) Color.White else Color.Black.copy(alpha = .76f)
    val contentColor = if (focused) Color.Black else Color.White
    Surface(
        modifier = modifier
            .focusRequester(focusRequester)
            .onFocusChanged { state ->
                focused = state.isFocused
                onFocusChanged(state.isFocused)
            }
            .graphicsLayer {
                scaleX = if (focused) 1.06f else 1f
                scaleY = if (focused) 1.06f else 1f
            }
            .then(if (focused) Modifier.shadow(10.dp, RoundedCornerShape(10.dp), clip = false) else Modifier)
            .testTag(PlayerTestTags.SegmentAction)
            .semantics {
                contentDescription = action.label
                role = Role.Button
            }
            .clickable(onClickLabel = action.label, role = Role.Button, onClick = onClick)
            .focusable(),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(if (focused) 2.dp else 1.dp, Color.White.copy(alpha = if (focused) 1f else .42f)),
    ) {
        Row(
            Modifier.heightIn(min = PLAYER_SEGMENT_ACTION_HEIGHT).padding(horizontal = 18.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (action.kind == PlayerSegmentActionKind.NEXT_EPISODE) {
                    Icons.Rounded.SkipNext
                } else {
                    Icons.Rounded.FastForward
                },
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = contentColor,
            )
            Text(
                text = action.label,
                color = contentColor,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

/** A brief note where Skip intro sits, after Auto-skip passed an intro or recap; it takes no focus. */
@Composable
private fun PlayerAutoSkipNote(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.testTag(PlayerTestTags.AutoSkipNote),
        shape = RoundedCornerShape(10.dp),
        color = Color.Black.copy(alpha = .76f),
        contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = .42f)),
    ) {
        Row(
            Modifier.heightIn(min = PLAYER_SEGMENT_ACTION_HEIGHT).padding(horizontal = 18.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.FastForward, contentDescription = null, modifier = Modifier.size(22.dp), tint = Color.White)
            Text(text, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
internal fun PlayerBufferingOverlay(
    diagnostics: PlaybackDiagnosticsSnapshot,
    modifier: Modifier = Modifier,
    nowMs: Long = SystemClock.elapsedRealtime(),
    onRetry: (() -> Unit)? = null,
) {
    val retryAvailable = onRetry != null && diagnostics.isStalledBuffering(nowMs)
    val retryFocusRequester = remember { FocusRequester() }
    RouteModalActiveEffect(retryAvailable)
    LaunchedEffect(retryAvailable) {
        if (retryAvailable) {
            withFrameNanos { }
            runCatching { retryFocusRequester.requestFocus() }
        }
    }
    Surface(
        modifier = modifier
            .testTag(PlayerTestTags.BufferingOverlay)
            .then(
                if (retryAvailable) {
                    Modifier
                        .focusRequester(retryFocusRequester)
                        .onPreviewKeyEvent { event ->
                            when (stalledBufferingRetryKeyAction(event.nativeKeyEvent.keyCode, event.nativeKeyEvent.action)) {
                                StalledBufferingRetryKeyAction.Consume -> true
                                StalledBufferingRetryKeyAction.Retry -> {
                                    onRetry()
                                    true
                                }
                                null -> false
                            }
                        }
                        .focusable()
                } else {
                    Modifier
                },
            ),
        shape = RoundedCornerShape(24.dp),
        color = Color.Black.copy(alpha = .72f),
        contentColor = Color.White,
    ) {
        Column(Modifier.padding(horizontal = 22.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp, color = Color.White)
                Text(bufferingOverlayLabel(diagnostics, nowMs), Modifier.padding(start = 12.dp), fontWeight = FontWeight.SemiBold)
            }
            if (retryAvailable) {
                TextButton(onClick = onRetry, modifier = Modifier.padding(top = 8.dp).testTag(PlayerTestTags.BufferingRetry)) {
                    Text("Retry")
                }
            }
        }
    }
}

private const val REBUFFER_OVERLAY_DELAY_MS = 350L

internal fun shouldShowBufferingOverlay(diagnostics: PlaybackDiagnosticsSnapshot, nowMs: Long): Boolean =
    if (!diagnostics.sawReady) {
        !diagnostics.renderedFirstFrame || diagnostics.isStalledBuffering(nowMs)
    } else {
        (diagnostics.activeBufferingMs(nowMs) ?: 0L) >= REBUFFER_OVERLAY_DELAY_MS
    }

internal fun bufferingOverlayLabel(diagnostics: PlaybackDiagnosticsSnapshot, nowMs: Long = SystemClock.elapsedRealtime()): String =
    when {
        diagnostics.isStalledBuffering(nowMs) && (diagnostics.sawReady || diagnostics.renderedFirstFrame) -> "Still buffering…"
        diagnostics.isStalledBuffering(nowMs) -> "Still connecting…"
        diagnostics.sawReady || diagnostics.renderedFirstFrame -> "Buffering…"
        else -> "Connecting…"
    }

internal fun shouldAutoHidePlayerControls(
    controlsVisible: Boolean,
    isPlaying: Boolean,
    inPictureInPicture: Boolean,
    accessibilityServicesEnabled: Boolean,
    chromeOverlayOpen: Boolean = false,
): Boolean =
    controlsVisible &&
        isPlaying &&
        !inPictureInPicture &&
        !accessibilityServicesEnabled &&
        !chromeOverlayOpen

internal const val PLAYER_CHROME_AUTO_HIDE_MS = 5_000L

/**
 * Hides playing chrome after [PLAYER_CHROME_AUTO_HIDE_MS] without input. An open overlay (Options,
 * a track dialog, the sleep timer) pauses the timeout; closing it starts a fresh one.
 */
@Composable
internal fun PlayerChromeAutoHideEffect(
    controlsVisible: Boolean,
    isPlaying: Boolean,
    inPictureInPicture: Boolean,
    accessibilityServicesEnabled: Boolean,
    chromeOverlayOpen: Boolean,
    interactionSignal: Int,
    onHide: () -> Unit,
) {
    val latestOnHide by rememberUpdatedState(onHide)
    LaunchedEffect(
        controlsVisible,
        isPlaying,
        inPictureInPicture,
        accessibilityServicesEnabled,
        chromeOverlayOpen,
        interactionSignal,
    ) {
        if (
            shouldAutoHidePlayerControls(
                controlsVisible = controlsVisible,
                isPlaying = isPlaying,
                inPictureInPicture = inPictureInPicture,
                accessibilityServicesEnabled = accessibilityServicesEnabled,
                chromeOverlayOpen = chromeOverlayOpen,
            )
        ) {
            delay(PLAYER_CHROME_AUTO_HIDE_MS)
            latestOnHide()
        }
    }
}

internal enum class PlayerBackAction {
    DeferToModal,
    HideControls,
    /** A channel reached by zapping is stuck: go back to the channel that played before it. */
    ReturnToPreviousChannel,
    ClosePlayback,
}

internal fun playerBackAction(
    controlsVisible: Boolean,
    isTelevision: Boolean,
    inPictureInPicture: Boolean,
    chromeModalVisible: Boolean,
    bufferingRetryVisible: Boolean,
    returnsToZapOrigin: Boolean = false,
): PlayerBackAction =
    when {
        chromeModalVisible -> PlayerBackAction.DeferToModal
        isTelevision && controlsVisible && !inPictureInPicture && !bufferingRetryVisible -> PlayerBackAction.HideControls
        bufferingRetryVisible && returnsToZapOrigin && !inPictureInPicture -> PlayerBackAction.ReturnToPreviousChannel
        else -> PlayerBackAction.ClosePlayback
    }

/**
 * Keys that keep zapping from a channel that failed after a zap, over its error dialog or stalled
 * buffering: the D-pad's Up and Down and the hardware channel keys, as in [hiddenPlayerKeyAction].
 */
internal fun failedZapKeyAction(keyCode: Int): HiddenPlayerKeyAction? =
    hiddenPlayerKeyAction(keyCode, isLive = true)?.takeIf { it in failedZapKeyActions }

private val failedZapKeyActions = setOf(
    HiddenPlayerKeyAction.ChannelUp,
    HiddenPlayerKeyAction.ChannelDown,
    HiddenPlayerKeyAction.PreviousChannel,
)

internal fun isPlayerBackKeyEvent(keyCode: Int, action: Int): Boolean =
    (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) &&
        (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP)

/** The TV remote's Menu key opens the player's Options. */
internal fun isPlayerOptionsKey(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_MENU

/**
 * Whether Up/Down and OK follow [hiddenPlayerKeyAction] although the controls may be on screen:
 * live TV keeps zapping until the viewer moves into the controls (OK), so a zap that showed the
 * channel's name does not turn the next Down into control navigation.
 */
internal fun playerUsesUnfocusedKeys(
    controlsVisible: Boolean,
    controlsNavigationActive: Boolean,
    liveChannelActions: Boolean,
): Boolean = !controlsVisible || (liveChannelActions && !controlsNavigationActive)

internal fun shouldIgnoreRepeatedPlayerChannelSwitchKey(keyCode: Int, repeatCount: Int): Boolean =
    repeatCount > 0 && when (keyCode) {
        KeyEvent.KEYCODE_CHANNEL_UP,
        KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_LAST_CHANNEL,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> true
        else -> false
    }

internal fun playerSeekDeltaMs(
    keyCode: Int,
    seekBackIncrementMs: Long,
    seekForwardIncrementMs: Long,
): Long? = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_MEDIA_REWIND -> -seekBackIncrementMs.coerceAtLeast(1L)
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seekForwardIncrementMs.coerceAtLeast(1L)
    else -> null
}

internal fun shouldHandlePlayerSeekDirectly(
    controlsNavigationActive: Boolean,
    segmentActionFocused: Boolean,
    pendingSeek: Boolean,
): Boolean = pendingSeek || !controlsNavigationActive || segmentActionFocused

internal enum class PlayerSeekSliderKeyAction { SeekBack, SeekForward, Consume, PassThrough }

internal fun playerSeekSliderKeyAction(keyCode: Int, action: Int): PlayerSeekSliderKeyAction {
    val direction = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        -> PlayerSeekSliderKeyAction.SeekBack
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        -> PlayerSeekSliderKeyAction.SeekForward
        else -> return PlayerSeekSliderKeyAction.PassThrough
    }
    return when (action) {
        KeyEvent.ACTION_DOWN -> direction
        KeyEvent.ACTION_UP -> PlayerSeekSliderKeyAction.Consume
        else -> PlayerSeekSliderKeyAction.PassThrough
    }
}

internal fun playerDpadKeyBelongsToVisibleControls(
    controlsVisible: Boolean,
    controlsNavigationActive: Boolean,
    keyCode: Int,
): Boolean = controlsVisible && controlsNavigationActive && keyCode in playerControlDpadKeys

internal enum class HiddenPlayerKeyAction {
    TogglePlayback,
    Play,
    Pause,
    SeekBack,
    SeekForward,
    GoLive,
    ChannelUp,
    ChannelDown,
    PreviousChannel,
    ShowControls,
    /** Shows the controls with focus on them, as OK does on live TV instead of pausing. */
    FocusControls,
}

/** How far past the stream's own live delay a viewer is before Go live is offered. */
internal const val LIVE_BEHIND_TOLERANCE_MS = 10_000L

/** Without a target delay from the stream, an offset this large means the viewer fell behind. */
internal const val LIVE_BEHIND_UNKNOWN_TARGET_MS = 45_000L

/**
 * Whether Go live has anything to do: the broadcast is paused, was paused since the last catch-up
 * (a progressive stream resumes from its buffer and cannot tell how far behind it is), or plays
 * measurably behind the live edge. At the live edge the button is noise.
 */
internal fun liveBehindLiveEdge(
    paused: Boolean,
    pausedSinceLive: Boolean,
    liveOffsetMs: Long?,
    targetOffsetMs: Long?,
): Boolean = paused || pausedSinceLive || liveOffsetMs != null &&
    liveOffsetMs > (targetOffsetMs?.plus(LIVE_BEHIND_TOLERANCE_MS) ?: LIVE_BEHIND_UNKNOWN_TARGET_MS)

internal enum class LiveSourceSyncAction {
    SeekToLiveEdge,
    Reconnect,
}

/** Only an actual missing-resource playback failure warrants bypassing episode caches. */
internal fun PlaybackSpec.shouldRepairEpisodeCache(error: PlaybackException?): Boolean =
    error?.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
        shouldRepairEpisodeCache(httpStatusCode(error.message, error.cause))

internal fun PlaybackSpec.shouldRepairEpisodeCache(httpStatus: Int?): Boolean =
    parentSeriesMediaId != null && !isLive && httpStatus in setOf(404, 410)

/** On-demand media can retry its existing player item; a real live source may need a fresh URI. */
internal fun PlaybackSpec.shouldRetryCurrentMediaItemInPlace(
    capabilities: PlaybackCapabilities,
): Boolean = !isLive || capabilities.correctedLiveCatalogHint

/**
 * Adaptive live windows can discard accumulated delay with a cheap seek to their current default
 * position. Progressive live sources have no live window, so reconnecting is the only reliable
 * way to discard already-buffered media and ask the provider for its newest bytes.
 */
internal fun PlaybackSpec.liveSourceSyncAction(
    capabilities: PlaybackCapabilities,
    canSeekToDefaultPosition: Boolean,
): LiveSourceSyncAction? = when {
    !isLive || capabilities.correctedLiveCatalogHint -> null
    capabilities.timelineKind == PlaybackTimelineKind.LIVE &&
        capabilities.canSeekWithinSession &&
        canSeekToDefaultPosition ->
        LiveSourceSyncAction.SeekToLiveEdge
    else -> LiveSourceSyncAction.Reconnect
}

/**
 * Keys while the viewer is not moving through the controls (hidden, or shown without focus).
 *
 * Live TV is zapped with the remote's D-pad, as a Fire TV remote has no channel keys: Up moves
 * like the on-screen ⌃ chevron and a CH+ key, to the next channel in browse order; Down goes back.
 * OK shows the controls rather than pausing the broadcast; Play/Pause still pauses.
 */
internal fun hiddenPlayerKeyAction(
    keyCode: Int,
    isLive: Boolean,
    canSeekWithinSession: Boolean = !isLive,
): HiddenPlayerKeyAction? = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER -> if (isLive) HiddenPlayerKeyAction.FocusControls else HiddenPlayerKeyAction.TogglePlayback
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> HiddenPlayerKeyAction.TogglePlayback
    KeyEvent.KEYCODE_MEDIA_PLAY -> HiddenPlayerKeyAction.Play
    KeyEvent.KEYCODE_MEDIA_PAUSE -> HiddenPlayerKeyAction.Pause
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_MEDIA_REWIND -> if (canSeekWithinSession) HiddenPlayerKeyAction.SeekBack else HiddenPlayerKeyAction.ShowControls
    KeyEvent.KEYCODE_DPAD_RIGHT -> if (canSeekWithinSession) HiddenPlayerKeyAction.SeekForward else HiddenPlayerKeyAction.ShowControls
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> when {
        canSeekWithinSession -> HiddenPlayerKeyAction.SeekForward
        isLive -> HiddenPlayerKeyAction.GoLive
        else -> HiddenPlayerKeyAction.ShowControls
    }
    KeyEvent.KEYCODE_DPAD_UP -> if (isLive) HiddenPlayerKeyAction.ChannelUp else HiddenPlayerKeyAction.ShowControls
    KeyEvent.KEYCODE_DPAD_DOWN -> if (isLive) HiddenPlayerKeyAction.ChannelDown else HiddenPlayerKeyAction.ShowControls
    KeyEvent.KEYCODE_CHANNEL_DOWN -> if (isLive) HiddenPlayerKeyAction.ChannelDown else HiddenPlayerKeyAction.ShowControls
    KeyEvent.KEYCODE_CHANNEL_UP -> if (isLive) HiddenPlayerKeyAction.ChannelUp else HiddenPlayerKeyAction.ShowControls
    KeyEvent.KEYCODE_LAST_CHANNEL,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (isLive) HiddenPlayerKeyAction.PreviousChannel else HiddenPlayerKeyAction.ShowControls
    else -> null
}

internal enum class StalledBufferingRetryKeyAction { Consume, Retry }

internal fun stalledBufferingRetryKeyAction(keyCode: Int, action: Int): StalledBufferingRetryKeyAction? {
    if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return null
    if (isTvModalEscapingKey(keyCode)) return StalledBufferingRetryKeyAction.Consume
    if (keyCode in stalledBufferingDirectionalKeys) return StalledBufferingRetryKeyAction.Consume
    val isConfirmKey = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
    if (!isConfirmKey) {
        return null
    }
    return when (action) {
        KeyEvent.ACTION_DOWN -> StalledBufferingRetryKeyAction.Consume
        KeyEvent.ACTION_UP -> StalledBufferingRetryKeyAction.Retry
        else -> null
    }
}

private val stalledBufferingDirectionalKeys = setOf(
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
)

private val playerControlDpadKeys = setOf(
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER,
    KeyEvent.KEYCODE_NUMPAD_ENTER,
)

private val playerDirectionalDpadKeys = setOf(
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BoxScope.PlayerControls(
    spec: PlaybackSpec,
    controller: MediaController?,
    isPlaying: Boolean,
    playbackState: Int,
    position: Long,
    duration: Long,
    playbackCapabilities: PlaybackCapabilities,
    sleepDeadline: Long,
    onToggle: () -> Unit,
    onGoLive: () -> Unit,
    onStartOver: (() -> Unit)? = null,
    /** Catch-up's Go live: plays the channel live. Null outside catch-up. */
    onCatchupGoLive: (() -> Unit)? = null,
    onSeek: (Float) -> Unit,
    onSeekFinished: () -> Unit = {},
    onSeekBack: () -> Unit = { controller?.seekBack() },
    onSeekForward: () -> Unit = { controller?.seekForward() },
    previousChannelTitle: String?,
    onPreviousChannel: () -> Unit,
    onChannelDown: () -> Unit,
    onChannelUp: () -> Unit,
    onAudio: () -> Unit,
    onSubtitles: () -> Unit,
    onPip: () -> Unit,
    onExternal: () -> Unit,
    onFavorite: () -> Unit,
    onRecord: () -> Unit,
    onMultiView: () -> Unit,
    onSleep: () -> Unit,
    onClose: () -> Unit,
    pictureInPictureAvailable: Boolean = true,
    audioTrackActionEnabled: Boolean,
    subtitleTrackActionEnabled: Boolean,
    trackMenuSummary: PlayerTrackMenuSummary = PlayerTrackMenuSummary(),
    qualityLabel: String? = null,
    diagnosticsAvailable: Boolean = false,
    diagnosticsVisible: Boolean = false,
    onToggleDiagnostics: () -> Unit = {},
    primaryActionFocusRequester: FocusRequester? = null,
    audioActionFocusRequester: FocusRequester? = null,
    subtitleActionFocusRequester: FocusRequester? = null,
    sleepActionFocusRequester: FocusRequester? = null,
    optionsActionFocusRequester: FocusRequester? = null,
    onOptionsMenuVisibleChange: (Boolean) -> Unit = {},
    playWhenReady: Boolean = isPlaying,
    ratingState: PlayerRatingState? = null,
    ratingMovieEnded: Boolean = false,
    ratingFocusRequesters: List<FocusRequester> = emptyList(),
    ratingEntryIndex: Int = 0,
    onRating: (ContentRating?) -> Unit = {},
    onRatingDismiss: () -> Unit = {},
    onRatingFocusChanged: (Boolean) -> Unit = {},
    onRatingFocused: (Int) -> Unit = {},
    /** The channel a zap is opening, named at once while the old stream still plays. */
    pendingChannelTitle: String? = null,
    /** The remote's Menu key asked for Options; the menu opens once and reports back. */
    optionsMenuRequested: Boolean = false,
    onOptionsMenuRequestHandled: () -> Unit = {},
    /** Options entry for rating a movie or show; null when this playback cannot be rated. */
    ratingMenu: PlayerOptionsRating? = null,
    /** Live playback is paused or behind the broadcast, so Go live has something to do. */
    behindLive: Boolean = true,
    /** Multiview and Record need a second stream; false on an account that allows one. */
    secondStreamActionsAvailable: Boolean = true,
    /** Off · Arabic · English for movies and episodes; receives the bottom-row focus modifier. */
    subtitleQuickBar: (@Composable (itemModifier: Modifier) -> Unit)? = null,
    /** Opens live subtitle timing; null unless a downloaded subtitle is showing. */
    onSubtitleTiming: (() -> Unit)? = null,
    subtitleTimingSummary: String = "",
    /** Reports how high the bottom band's content (timeline and buttons) reaches, in px. */
    onBottomChromeHeightChanged: (Int) -> Unit = {},
    /** Where Up from the timeline goes: Skip Intro while it is on screen, else nowhere. */
    timelineUpFocusRequester: FocusRequester? = null,
) {
    val deviceClass = LocalAppDeviceClass.current
    val isTelevision = deviceClass.isTelevision
    val compactControls = !deviceClass.isTelevision
    val showLiveChannelActions = spec.isLive && !playbackCapabilities.correctedLiveCatalogHint
    val showLiveZappingButtons = showLiveChannelActions && deviceClass.isTelevision
    // Catch-up always has its programme's timeline: a seek the stream cannot make reopens the archive.
    val canSeek = spec.catchup != null || playbackCapabilities.canSeekWithinSession
    val showGoLive = spec.isLive && !playbackCapabilities.correctedLiveCatalogHint
    val playbackMode = playbackModeLabel(spec.isLive, playbackCapabilities, catchup = spec.catchup != null)
    val heading = remember(spec.title, spec.subtitle, spec.isLive, spec.seriesTitle, spec.episodeQueue, spec.selectedEpisodeIndex, spec.catchup) {
        // Catch-up leads with the channel, then the programme and when it aired.
        spec.catchup?.catchupPlayerHeading(System.currentTimeMillis()) ?: spec.playerHeading()
    }
    val secondaryScrollState = rememberScrollState()
    val fallbackPrimaryFocusRequester = remember { FocusRequester() }
    val resolvedPrimaryFocusRequester = primaryActionFocusRequester ?: fallbackPrimaryFocusRequester
    val closeFocusRequester = remember { FocusRequester() }
    val seekFocusRequester = remember { FocusRequester() }
    val timelineVisible = canSeek && duration > 0L
    val bottomRowUpFocusRequester = if (timelineVisible) seekFocusRequester else FocusRequester.Cancel
    val bottomControlFocusModifier = if (deviceClass.isTelevision) {
        Modifier.focusProperties {
            up = bottomRowUpFocusRequester
            down = if (ratingState != null) ratingFocusRequesters[ratingEntryIndex] else FocusRequester.Cancel
        }
    } else {
        Modifier
    }
    var controlHelpLabel by remember { mutableStateOf<String?>(null) }
    var bottomChromeHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    // The fade above the timeline; Skip Intro may sit in it.
    val bottomChromeTopPadding = if (isTelevision) { if (timelineVisible) 32.dp else 4.dp } else 18.dp
    val helpBottomPadding = with(density) { bottomChromeHeightPx.toDp() } + 4.dp
    var timelineFocused by remember { mutableStateOf(false) }
    var controlHelpRequestId by remember { mutableIntStateOf(0) }
    // Ordinary focus shows no label (the focused control's own styling identifies it). Held-OK
    // help is opt-in and belongs to the control it was requested for, so moving focus clears it.
    val onActionFocused: (String, Boolean) -> Unit = { label, focused ->
        if (focused) {
            if (controlHelpLabel != label) controlHelpLabel = null
        } else if (controlHelpLabel == label) {
            controlHelpLabel = null
        }
    }
    val onControlHelpRequested: (String) -> Unit = { label ->
        controlHelpLabel = label
        controlHelpRequestId += 1
    }
    LaunchedEffect(controlHelpRequestId) {
        if (controlHelpRequestId > 0) {
            delay(PLAYER_CONTROL_HELP_DURATION_MS)
            controlHelpLabel = null
        }
    }
    Box(
        Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            // Grows with the title and episode line at large font scales instead of clipping them.
            .heightIn(min = 76.dp)
            .background(
                if (isTelevision) {
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = .78f),
                        .65f to Color.Black.copy(alpha = .68f),
                        1f to Color.Transparent,
                    )
                } else {
                    Brush.verticalGradient(
                        listOf(
                            Color.Black.copy(alpha = .72f),
                            Color.Black.copy(alpha = .38f),
                            Color.Transparent,
                        ),
                    )
                },
            ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = if (isTelevision) 48.dp else 22.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    pendingChannelTitle ?: heading.title,
                    color = Color.White,
                    style = if (isTelevision) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (heading.subtitle.isNotBlank() && pendingChannelTitle == null) {
                    Text(
                        heading.subtitle,
                        color = Color.White.copy(alpha = .8f),
                        style = if (isTelevision) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (playbackMode != null) {
                val modeModifier = Modifier.testTag(PlayerTestTags.PlaybackMode)
                when {
                    playbackMode == CATCHUP_MODE_LABEL -> StatusPill(playbackMode, StatusPillKind.CatchUp, modeModifier)
                    playbackMode.startsWith("LIVE") -> StatusPill(playbackMode, StatusPillKind.Live, modeModifier)
                    else -> PlayerStatusBadge(
                        label = playbackMode,
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = .92f),
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = modeModifier,
                    )
                }
            }
            qualityLabel?.takeIf(String::isNotBlank)?.let { label ->
                PlayerStatusBadge(
                    label = label,
                    containerColor = Color.Black.copy(alpha = .5f),
                    contentColor = Color.White.copy(alpha = .9f),
                    modifier = Modifier.padding(start = 7.dp),
                )
            }
            if (!deviceClass.isTelevision) {
                PlayerChromeIconButton(
                    icon = Icons.Rounded.Close,
                    contentDescription = "Close",
                    onClick = onClose,
                    focusLabel = "Close player",
                    onFocused = onActionFocused,
                    onHelpRequested = onControlHelpRequested,
                    modifier = Modifier
                        .focusRequester(closeFocusRequester)
                        .testTag(PlayerTestTags.Close),
                )
            }
        }
    }
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .onSizeChanged {
                bottomChromeHeightPx = it.height
                onBottomChromeHeightChanged(it.height - with(density) { bottomChromeTopPadding.roundToPx() })
            }
            .background(
                if (isTelevision) {
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        .24f to Color.Black.copy(alpha = .64f),
                        1f to Color.Black.copy(alpha = .76f),
                    )
                } else {
                    Brush.verticalGradient(
                        listOf(
                            Color.Transparent,
                            Color.Black.copy(alpha = .5f),
                            Color.Black.copy(alpha = .78f),
                        ),
                    )
                },
            ),
    ) {
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(
                    start = if (isTelevision) 48.dp else 22.dp,
                    top = bottomChromeTopPadding,
                    end = if (isTelevision) 48.dp else 22.dp,
                    bottom = if (isTelevision) 10.dp else 8.dp,
                ),
        ) {
            if (timelineVisible) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatPlayerTime(position),
                        color = Color.White.copy(alpha = if (isTelevision) .88f else 1f),
                        style = if (isTelevision) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium,
                    )
                    val sliderModifier = Modifier
                        .weight(1f)
                        .padding(horizontal = if (isTelevision) 9.dp else 12.dp)
                        .then(if (isTelevision) Modifier.height(48.dp) else Modifier)
                        .focusRequester(seekFocusRequester)
                        .then(
                            if (isTelevision) {
                                Modifier.focusProperties {
                                    up = timelineUpFocusRequester ?: FocusRequester.Cancel
                                    down = resolvedPrimaryFocusRequester
                                }
                            } else {
                                Modifier
                            },
                        )
                        .onFocusChanged {
                            timelineFocused = it.isFocused
                            onActionFocused("Playback position", it.isFocused)
                        }
                        .playerSeekSliderRemoteKeys(
                            enabled = isTelevision,
                            onSeekBack = onSeekBack,
                            onSeekForward = onSeekForward,
                        )
                        .playerControlLongPress(
                            enabled = isTelevision,
                            label = "Playback position",
                            onLongPress = { onControlHelpRequested("Playback position") },
                        )
                        .tvSliderVerticalDpadNavigation()
                        .testTag(PlayerTestTags.SeekSlider)
                    val sliderValue = position.coerceAtMost(duration).toFloat()
                    val sliderRange = 0f..duration.toFloat().coerceAtLeast(1f)
                    if (isTelevision) Slider(
                        value = sliderValue,
                        onValueChange = onSeek,
                        onValueChangeFinished = onSeekFinished,
                        valueRange = sliderRange,
                        modifier = sliderModifier,
                        thumb = {
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                Box(
                                    Modifier
                                        .size(if (timelineFocused) 14.dp else 10.dp)
                                        .background(
                                            if (timelineFocused) MaterialTheme.colorScheme.primary else Color.White,
                                            CircleShape,
                                        )
                                        .testTag(PlayerTestTags.SeekThumb),
                                )
                            }
                        },
                        track = {
                            PlayerTvTimelineTrack(
                                progress = (sliderValue / duration.toFloat()).coerceIn(0f, 1f),
                            )
                        },
                    ) else Slider(
                        value = position.coerceAtMost(duration).toFloat(),
                        onValueChange = onSeek,
                        onValueChangeFinished = onSeekFinished,
                        valueRange = 0f..duration.toFloat().coerceAtLeast(1f),
                        modifier = sliderModifier,
                    )
                    Text(
                        formatPlayerTime(duration),
                        color = Color.White.copy(alpha = if (isTelevision) .88f else 1f),
                        style = if (isTelevision) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (deviceClass.isTelevision) Modifier.focusGroup() else Modifier)
                    .testTag(PlayerTestTags.PrimaryControls),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (canSeek) {
                    PlayerChromeIconButton(
                        icon = Icons.Rounded.Replay10,
                        contentDescription = "Back 10 seconds",
                        onClick = onSeekBack,
                        containerColor = Color.Black.copy(alpha = .28f),
                        tint = Color.White.copy(alpha = .88f),
                        focusLabel = "Back 10 seconds",
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier.testTag(PlayerTestTags.SeekBack),
                    )
                }
                if (showLiveZappingButtons) {
                    PlayerChromeIconButton(
                        icon = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Channel down",
                        onClick = onChannelDown,
                        containerColor = Color.Black.copy(alpha = .28f),
                        tint = Color.White.copy(alpha = .88f),
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier.testTag(PlayerTestTags.ChannelDown),
                    )
                }
                val toggleModifier = bottomControlFocusModifier
                    .focusRequester(resolvedPrimaryFocusRequester)
                    .testTag(PlayerTestTags.TogglePlayback)
                PlayerChromeIconButton(
                    icon = if (showPausePlaybackAction(playWhenReady, playbackState)) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (showPausePlaybackAction(playWhenReady, playbackState)) "Pause" else "Play",
                    onClick = onToggle,
                    containerColor = if (isTelevision) Color.White.copy(alpha = .16f) else MaterialTheme.colorScheme.primary,
                    tint = if (isTelevision) Color.White else MaterialTheme.colorScheme.onPrimary,
                    focusLabel = "Play / pause",
                    emphasized = isTelevision,
                    visualTestTag = PlayerTestTags.TogglePlaybackVisual,
                    onFocused = onActionFocused,
                    onHelpRequested = onControlHelpRequested,
                    modifier = toggleModifier,
                )
                if (showGoLive && behindLive) {
                    PlayerChromeIconButton(
                        icon = Icons.Rounded.LiveTv,
                        contentDescription = "Go live",
                        onClick = {
                            // Back at the live edge the button leaves; the remote stays on Play/Pause.
                            if (isTelevision) runCatching { resolvedPrimaryFocusRequester.requestFocus() }
                            onGoLive()
                        },
                        containerColor = Color.Black.copy(alpha = .28f),
                        tint = Color.White.copy(alpha = .88f),
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier.testTag(PlayerTestTags.GoLive),
                    )
                }
                if (showGoLive && onStartOver != null) {
                    PlayerChromeIconButton(
                        icon = Icons.Rounded.Replay,
                        contentDescription = "Start over",
                        onClick = onStartOver,
                        containerColor = Color.Black.copy(alpha = .28f),
                        tint = Color.White.copy(alpha = .88f),
                        focusLabel = "Start over",
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier.testTag(PlayerTestTags.StartOver),
                    )
                }
                if (showLiveZappingButtons) {
                    PlayerChromeIconButton(
                        icon = Icons.Rounded.KeyboardArrowUp,
                        contentDescription = "Channel up",
                        onClick = onChannelUp,
                        containerColor = Color.Black.copy(alpha = .28f),
                        tint = Color.White.copy(alpha = .88f),
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier.testTag(PlayerTestTags.ChannelUp),
                    )
                }
                if (canSeek) {
                    PlayerChromeIconButton(
                        icon = Icons.Rounded.Forward10,
                        contentDescription = "Forward 10 seconds",
                        onClick = onSeekForward,
                        containerColor = Color.Black.copy(alpha = .28f),
                        tint = Color.White.copy(alpha = .88f),
                        focusLabel = "Forward 10 seconds",
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier.testTag(PlayerTestTags.SeekForward),
                    )
                }
                if (onCatchupGoLive != null) {
                    PlayerChromeLabelButton(
                        icon = Icons.Rounded.LiveTv,
                        label = "Go live",
                        onClick = onCatchupGoLive,
                        focusLabel = "Watch live",
                        onFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        modifier = bottomControlFocusModifier
                            .padding(start = 8.dp)
                            .testTag(PlayerTestTags.CatchupGoLive),
                    )
                }
                if (!compactControls) {
                    Spacer(Modifier.weight(1f))
                    subtitleQuickBar?.let { quickBar ->
                        quickBar(bottomControlFocusModifier)
                        Spacer(Modifier.width(12.dp))
                    }
                    PlayerSecondaryActions(
                        spec = spec,
                        showLiveChannelActions = showLiveChannelActions,
                        sleepDeadline = sleepDeadline,
                        audioTrackActionEnabled = audioTrackActionEnabled,
                        subtitleTrackActionEnabled = subtitleTrackActionEnabled,
                        trackMenuSummary = trackMenuSummary,
                        onAudio = onAudio,
                        onSubtitles = onSubtitles,
                        onSubtitleTiming = onSubtitleTiming,
                        subtitleTimingSummary = subtitleTimingSummary,
                        onFavorite = onFavorite,
                        onRecord = onRecord,
                        onMultiView = onMultiView,
                        onExternal = onExternal,
                        onSleep = onSleep,
                        onPip = onPip,
                        pictureInPictureAvailable = pictureInPictureAvailable,
                        diagnosticsAvailable = diagnosticsAvailable,
                        diagnosticsVisible = diagnosticsVisible,
                        onDiagnostics = onToggleDiagnostics,
                        previousChannelTitle = previousChannelTitle,
                        onPreviousChannel = onPreviousChannel,
                        modifier = bottomControlFocusModifier,
                        audioActionFocusRequester = audioActionFocusRequester,
                        subtitleActionFocusRequester = subtitleActionFocusRequester,
                        sleepActionFocusRequester = sleepActionFocusRequester,
                        optionsActionFocusRequester = optionsActionFocusRequester,
                        onOptionsMenuVisibleChange = onOptionsMenuVisibleChange,
                        onActionFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        optionsMenuRequested = optionsMenuRequested,
                        onOptionsMenuRequestHandled = onOptionsMenuRequestHandled,
                        ratingMenu = ratingMenu,
                        secondStreamActionsAvailable = secondStreamActionsAvailable,
                    )
                }
            }
            if (ratingState != null) {
                PlayerRatingRow(
                    state = ratingState, movieEnded = ratingMovieEnded,
                    focusRequesters = ratingFocusRequesters,
                    primaryFocusRequester = resolvedPrimaryFocusRequester,
                    onFocused = onRatingFocused, onFocusChanged = onRatingFocusChanged,
                    onRating = onRating, onDismiss = onRatingDismiss,
                )
            }
            if (compactControls) {
                subtitleQuickBar?.let { quickBar ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        quickBar(Modifier)
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .horizontalScroll(secondaryScrollState)
                        .testTag(PlayerTestTags.SecondaryActions),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    PlayerSecondaryActions(
                        spec = spec,
                        showLiveChannelActions = showLiveChannelActions,
                        sleepDeadline = sleepDeadline,
                        audioTrackActionEnabled = audioTrackActionEnabled,
                        subtitleTrackActionEnabled = subtitleTrackActionEnabled,
                        trackMenuSummary = trackMenuSummary,
                        onAudio = onAudio,
                        onSubtitles = onSubtitles,
                        onSubtitleTiming = onSubtitleTiming,
                        subtitleTimingSummary = subtitleTimingSummary,
                        onFavorite = onFavorite,
                        onRecord = onRecord,
                        onMultiView = onMultiView,
                        onExternal = onExternal,
                        onSleep = onSleep,
                        onPip = onPip,
                        pictureInPictureAvailable = pictureInPictureAvailable,
                        diagnosticsAvailable = diagnosticsAvailable,
                        diagnosticsVisible = diagnosticsVisible,
                        onDiagnostics = onToggleDiagnostics,
                        previousChannelTitle = previousChannelTitle,
                        onPreviousChannel = onPreviousChannel,
                        modifier = Modifier,
                        audioActionFocusRequester = audioActionFocusRequester,
                        subtitleActionFocusRequester = subtitleActionFocusRequester,
                        sleepActionFocusRequester = sleepActionFocusRequester,
                        optionsActionFocusRequester = optionsActionFocusRequester,
                        onOptionsMenuVisibleChange = onOptionsMenuVisibleChange,
                        onActionFocused = onActionFocused,
                        onHelpRequested = onControlHelpRequested,
                        optionsMenuRequested = optionsMenuRequested,
                        onOptionsMenuRequestHandled = onOptionsMenuRequestHandled,
                        ratingMenu = ratingMenu,
                        secondStreamActionsAvailable = secondStreamActionsAvailable,
                    )
                }
            }
        }
    }
    if (deviceClass.isTelevision) {
        controlHelpLabel?.let { label ->
            PlayerControlHelpTooltip(
                title = label,
                message = playerControlHelpMessage(label),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = helpBottomPadding)
                    .zIndex(4f),
            )
        }
    }
}

/** How long the slim position line stays after the last seek made with the controls hidden. */
internal const val PLAYER_SEEK_INDICATOR_MS = 2_000L

/**
 * Where a seek made with the controls hidden lands: the time and a thin line along the bottom
 * edge, without the controls' dark band, so the subtitle the viewer went back to (often burned
 * into the picture) stays readable.
 */
@Composable
internal fun PlayerSeekIndicator(positionMs: Long, durationMs: Long, modifier: Modifier = Modifier) {
    val timeStyle = MaterialTheme.typography.labelMedium.copy(
        shadow = Shadow(Color.Black.copy(alpha = .9f), blurRadius = 6f),
    )
    val activeColor = MaterialTheme.colorScheme.primary
    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    Row(
        modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(start = 48.dp, end = 48.dp, bottom = 12.dp)
            .testTag(PlayerTestTags.SeekIndicator),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(formatPlayerTime(positionMs), color = Color.White, style = timeStyle, fontWeight = FontWeight.SemiBold)
        Canvas(Modifier.weight(1f).height(5.dp)) {
            val y = size.height / 2f
            val line = 3.dp.toPx()
            // A faint dark edge keeps the line visible over bright scenes.
            drawLine(Color.Black.copy(alpha = .4f), Offset(0f, y), Offset(size.width, y), strokeWidth = size.height, cap = StrokeCap.Round)
            drawLine(Color.White.copy(alpha = .5f), Offset(0f, y), Offset(size.width, y), strokeWidth = line, cap = StrokeCap.Round)
            if (progress > 0f) {
                drawLine(activeColor, Offset(0f, y), Offset(size.width * progress, y), strokeWidth = line, cap = StrokeCap.Round)
            }
        }
        Text(formatPlayerTime(durationMs), color = Color.White.copy(alpha = .85f), style = timeStyle)
    }
}

@Composable
private fun PlayerTvTimelineTrack(progress: Float) {
    val activeColor = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(3.dp).testTag(PlayerTestTags.SeekTrack)) {
        val y = size.height / 2f
        val strokeWidth = 3.dp.toPx()
        drawLine(
            color = Color.White.copy(alpha = .4f),
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        if (progress > 0f) drawLine(
            color = activeColor,
            start = Offset(0f, y),
            end = Offset(size.width * progress.coerceIn(0f, 1f), y),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun PlayerStatusBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(5.dp),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, Color.White.copy(alpha = .2f)),
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            color = contentColor,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun PlayerChromeIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    containerColor: Color = Color.Transparent,
    tint: Color = Color.White,
    focusLabel: String = contentDescription,
    emphasized: Boolean = false,
    visualTestTag: String? = null,
    onFocused: (String, Boolean) -> Unit = { _, _ -> },
    onHelpRequested: (String) -> Unit = {},
) {
    val deviceClass = LocalAppDeviceClass.current
    var focused by remember { mutableStateOf(false) }
    val resolvedContainerColor = when {
        focused -> MaterialTheme.colorScheme.primary
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = .9f)
        else -> containerColor
    }
    val contentColor = when {
        focused -> MaterialTheme.colorScheme.onPrimary
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> tint
    }
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .then(if (deviceClass.isTelevision) Modifier.size(48.dp) else Modifier)
            .zIndex(if (focused) 1f else 0f)
            .then(
                if (focused && !deviceClass.isTelevision) {
                    Modifier
                        .graphicsLayer {
                            scaleX = 1.08f
                            scaleY = 1.08f
                        }
                        .shadow(8.dp, CircleShape, clip = false)
                        .border(2.dp, Color.White, CircleShape)
                } else {
                    Modifier
                },
            )
            .then(if (selected) Modifier.semantics { this.selected = true } else Modifier)
            .playerControlLongPress(
                enabled = deviceClass.isTelevision && enabled,
                label = focusLabel,
                onLongPress = { onHelpRequested(focusLabel) },
            )
            .onFocusChanged {
                focused = it.isFocused
                onFocused(focusLabel, it.isFocused)
            },
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = if (deviceClass.isTelevision) Color.Transparent else resolvedContainerColor,
            contentColor = contentColor,
            disabledContainerColor = if (deviceClass.isTelevision) Color.Transparent else resolvedContainerColor.copy(alpha = .38f),
            disabledContentColor = Color.White.copy(alpha = .38f),
        ),
    ) {
        if (deviceClass.isTelevision) {
            Box(
                Modifier
                    .size(if (emphasized) 40.dp else 36.dp)
                    .then(
                        if (focused) {
                            Modifier
                                .graphicsLayer {
                                    scaleX = 1.06f
                                    scaleY = 1.06f
                                }
                                .shadow(7.dp, CircleShape, clip = false)
                        } else {
                            Modifier
                        },
                    )
                    .background(resolvedContainerColor, CircleShape)
                    .then(if (focused) Modifier.border(TelevisionFocusBorderWidth, tvFocusRingColor(), CircleShape) else Modifier)
                    .then(visualTestTag?.let { Modifier.testTag(it) } ?: Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription, modifier = Modifier.size(if (emphasized) 22.dp else 20.dp), tint = contentColor)
            }
        } else {
            Icon(icon, contentDescription)
        }
    }
}

/** A chrome action with its name beside its icon, styled like Options, for one that must read at a glance. */
@Composable
private fun PlayerChromeLabelButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusLabel: String = label,
    onFocused: (String, Boolean) -> Unit = { _, _ -> },
    onHelpRequested: (String) -> Unit = {},
) {
    val deviceClass = LocalAppDeviceClass.current
    var focused by remember { mutableStateOf(false) }
    PlayerChromePillButton(
        icon = icon,
        label = label,
        focused = focused,
        onClick = onClick,
        modifier = modifier
            .playerControlLongPress(
                enabled = deviceClass.isTelevision,
                label = focusLabel,
                onLongPress = { onHelpRequested(focusLabel) },
            )
            .onFocusChanged {
                focused = it.isFocused
                onFocused(focusLabel, it.isFocused)
            },
    )
}

/**
 * The 36 dp pill of Options and its kind inside a 48 dp touch target. The pill alone shows focus:
 * the target draws no ripple or focus layer of its own on TV, which read as a second, larger shape.
 */
@Composable
private fun PlayerChromePillButton(
    icon: ImageVector,
    label: String,
    focused: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val shape = RoundedCornerShape(18.dp)
    val contentColor = if (focused) MaterialTheme.colorScheme.onPrimary else Color.White.copy(alpha = .88f)
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = if (television) null else LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 36.dp)
                .background(if (focused) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = .28f), shape)
                .then(
                    if (focused) {
                        Modifier.border(
                            if (television) TelevisionFocusBorderWidth else 2.dp,
                            if (television) tvFocusRingColor() else Color.White,
                            shape,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = contentColor)
            Text(label, style = MaterialTheme.typography.labelLarge, color = contentColor)
        }
    }
}

private fun Modifier.playerSeekSliderRemoteKeys(
    enabled: Boolean,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
): Modifier {
    if (!enabled) return this
    return onPreviewKeyEvent { event ->
        when (playerSeekSliderKeyAction(event.nativeKeyEvent.keyCode, event.nativeKeyEvent.action)) {
            PlayerSeekSliderKeyAction.SeekBack -> {
                onSeekBack()
                true
            }
            PlayerSeekSliderKeyAction.SeekForward -> {
                onSeekForward()
                true
            }
            PlayerSeekSliderKeyAction.Consume -> true
            PlayerSeekSliderKeyAction.PassThrough -> false
        }
    }
}

@Composable
private fun Modifier.playerControlLongPress(
    enabled: Boolean,
    label: String,
    onLongPress: () -> Unit,
): Modifier {
    if (!enabled) return this
    var longPressConsumed by remember(label) { mutableStateOf(false) }
    return this
        .onPreviewKeyEvent { event ->
            when (
                playerControlLongPressKeyAction(
                    keyCode = event.nativeKeyEvent.keyCode,
                    action = event.nativeKeyEvent.action,
                    repeatCount = event.nativeKeyEvent.repeatCount,
                    longPressConsumed = longPressConsumed,
                )
            ) {
                PlayerControlLongPressKeyAction.PassThrough -> false
                PlayerControlLongPressKeyAction.StartPress -> {
                    longPressConsumed = false
                    false
                }
                PlayerControlLongPressKeyAction.ShowHelp -> {
                    longPressConsumed = true
                    onLongPress()
                    true
                }
                PlayerControlLongPressKeyAction.Consume -> true
                PlayerControlLongPressKeyAction.FinishLongPress -> {
                    longPressConsumed = false
                    true
                }
            }
        }
        .semantics {
            onLongClick(label = "Show help for $label") {
                onLongPress()
                true
            }
        }
        .onFocusChanged {
            if (!it.isFocused) longPressConsumed = false
        }
}

@Composable
private fun PlayerControlHelpTooltip(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .widthIn(max = 680.dp)
            .testTag(PlayerTestTags.ControlHelp)
            .semantics {
                paneTitle = "Player control help"
                liveRegion = LiveRegionMode.Polite
            },
        shape = RoundedCornerShape(14.dp),
        color = Color.Black.copy(alpha = .94f),
        contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = .28f)),
        shadowElevation = 12.dp,
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 11.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                message,
                modifier = Modifier.padding(top = 2.dp),
                color = Color.White.copy(alpha = .82f),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlayerTrackMenuText(title: String, summary: String) {
    Column(Modifier.widthIn(max = 320.dp)) {
        Text(title)
        Text(summary, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PlayerSecondaryActions(
    spec: PlaybackSpec,
    showLiveChannelActions: Boolean,
    sleepDeadline: Long,
    audioTrackActionEnabled: Boolean,
    subtitleTrackActionEnabled: Boolean,
    trackMenuSummary: PlayerTrackMenuSummary,
    onAudio: () -> Unit,
    onSubtitles: () -> Unit,
    onSubtitleTiming: (() -> Unit)?,
    subtitleTimingSummary: String,
    onFavorite: () -> Unit,
    onRecord: () -> Unit,
    onMultiView: () -> Unit,
    onExternal: () -> Unit,
    onSleep: () -> Unit,
    onPip: () -> Unit,
    pictureInPictureAvailable: Boolean,
    diagnosticsAvailable: Boolean,
    diagnosticsVisible: Boolean,
    onDiagnostics: () -> Unit,
    previousChannelTitle: String?,
    onPreviousChannel: () -> Unit,
    modifier: Modifier,
    audioActionFocusRequester: FocusRequester?,
    subtitleActionFocusRequester: FocusRequester?,
    sleepActionFocusRequester: FocusRequester?,
    optionsActionFocusRequester: FocusRequester?,
    onOptionsMenuVisibleChange: (Boolean) -> Unit,
    onActionFocused: (String, Boolean) -> Unit,
    onHelpRequested: (String) -> Unit,
    optionsMenuRequested: Boolean = false,
    onOptionsMenuRequestHandled: () -> Unit = {},
    ratingMenu: PlayerOptionsRating? = null,
    secondStreamActionsAvailable: Boolean = true,
) {
    if (LocalAppDeviceClass.current.isTelevision) {
        var expanded by remember { mutableStateOf(false) }
        val latestOptionsMenuRequestHandled by rememberUpdatedState(onOptionsMenuRequestHandled)
        LaunchedEffect(optionsMenuRequested) {
            if (optionsMenuRequested) {
                expanded = true
                latestOptionsMenuRequestHandled()
            }
        }
        var optionsFocused by remember { mutableStateOf(false) }
        RouteModalActiveEffect(expanded)
        val latestOptionsMenuVisibleChange by rememberUpdatedState(onOptionsMenuVisibleChange)
        DisposableEffect(expanded) {
            latestOptionsMenuVisibleChange(expanded)
            // Also clears the report when the menu leaves with its chrome.
            onDispose { if (expanded) latestOptionsMenuVisibleChange(false) }
        }
        fun perform(action: () -> Unit) {
            expanded = false
            action()
        }
        Box {
            PlayerChromePillButton(
                icon = Icons.Rounded.MoreHoriz,
                label = "Options",
                focused = optionsFocused,
                onClick = { expanded = true },
                modifier = modifier
                    .then(optionsActionFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                    .onFocusChanged {
                        optionsFocused = it.isFocused
                        onActionFocused("Options", it.isFocused)
                    }
                    .testTag(PlayerTestTags.OptionsAction),
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .consumeTvModalEscapingKeys(onBack = { expanded = false })
                    .testTag(PlayerTestTags.OptionsMenu),
            ) {
                if (showLiveChannelActions && previousChannelTitle != null) {
                    AppMenuItem(
                        text = { Text("Previous channel · ${parseProviderTitle(previousChannelTitle).displayTitle}") },
                        onClick = { perform(onPreviousChannel) },
                        modifier = Modifier.testTag(PlayerTestTags.PreviousChannel),
                    )
                }
                AppMenuItem(
                    text = { PlayerTrackMenuText("Audio tracks", trackMenuSummary.audio) },
                    enabled = audioTrackActionEnabled,
                    onClick = { perform(onAudio) },
                    modifier = Modifier.testTag(PlayerTestTags.AudioAction),
                )
                AppMenuItem(
                    text = { PlayerTrackMenuText("Subtitles", trackMenuSummary.subtitles) },
                    enabled = subtitleTrackActionEnabled,
                    onClick = { perform(onSubtitles) },
                    modifier = Modifier.testTag(PlayerTestTags.SubtitleAction),
                )
                if (onSubtitleTiming != null) AppMenuItem(
                    text = { PlayerTrackMenuText("Subtitle timing", subtitleTimingSummary) },
                    onClick = { perform(onSubtitleTiming) },
                    modifier = Modifier.testTag(PlayerTestTags.SubtitleTimingAction),
                )
                // TV names favourites "My list", as Details and the browse rows do.
                if (spec.favoriteSupported) AppMenuItem(
                    text = { Text(if (spec.favorite) "Remove from $MY_LIST_LABEL" else "Add to $MY_LIST_LABEL") },
                    onClick = { perform(onFavorite) },
                    modifier = Modifier.testTag(PlayerTestTags.FavoriteAction),
                )
                if (ratingMenu != null) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
                    ThumbsRatingMenuRow(
                        idleTitle = ratingMenu.title,
                        rating = ratingMenu.rating,
                        saving = ratingMenu.saving,
                        failed = ratingMenu.failed,
                        enabled = ratingMenu.enabled,
                        onRating = ratingMenu.onRating,
                        onSettled = { expanded = false },
                        modifier = Modifier.testTag(PlayerTestTags.RateAction),
                    )
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .12f))
                }
                if (showLiveChannelActions && secondStreamActionsAvailable) {
                    AppMenuItem(
                        text = { Text("Record channel") },
                        onClick = { perform(onRecord) },
                        modifier = Modifier.testTag(PlayerTestTags.RecordAction),
                    )
                    AppMenuItem(
                        text = { Text("Multiview") },
                        onClick = { perform(onMultiView) },
                        modifier = Modifier.testTag(PlayerTestTags.MultiViewAction),
                    )
                }
                AppMenuItem(
                    text = { Text("Open in external player") },
                    onClick = { perform(onExternal) },
                    modifier = Modifier.testTag(PlayerTestTags.ExternalAction),
                )
                AppMenuItem(
                    text = { Text(if (sleepDeadline > 0L) "Change sleep timer" else "Sleep timer") },
                    onClick = { perform(onSleep) },
                    modifier = Modifier.testTag(PlayerTestTags.SleepAction),
                )
                if (pictureInPictureAvailable) AppMenuItem(
                    text = { Text("Picture in picture") },
                    onClick = { perform(onPip) },
                    modifier = Modifier.testTag(PlayerTestTags.PictureInPicture),
                )
                if (diagnosticsAvailable) AppMenuItem(
                    text = { Text(if (diagnosticsVisible) "Hide diagnostics" else "Show diagnostics") },
                    onClick = { perform(onDiagnostics) },
                    modifier = Modifier.testTag(PlayerTestTags.DiagnosticsAction),
                )
            }
        }
        return
    }
    PlayerChromeIconButton(
        icon = Icons.Rounded.Audiotrack,
        contentDescription = "Audio",
        onClick = onAudio,
        enabled = audioTrackActionEnabled,
        onFocused = onActionFocused,
        onHelpRequested = onHelpRequested,
        modifier = modifier
            .then(if (audioActionFocusRequester != null) Modifier.focusRequester(audioActionFocusRequester) else Modifier)
            .testTag(PlayerTestTags.AudioAction),
    )
    PlayerChromeIconButton(
        icon = Icons.Rounded.Subtitles,
        contentDescription = "Subtitles",
        onClick = onSubtitles,
        enabled = subtitleTrackActionEnabled,
        onFocused = onActionFocused,
        onHelpRequested = onHelpRequested,
        modifier = modifier
            .then(if (subtitleActionFocusRequester != null) Modifier.focusRequester(subtitleActionFocusRequester) else Modifier)
            .testTag(PlayerTestTags.SubtitleAction),
    )
    if (diagnosticsAvailable) {
        PlayerChromeIconButton(
            icon = Icons.Rounded.Info,
            contentDescription = if (diagnosticsVisible) "Hide playback diagnostics" else "Show playback diagnostics",
            onClick = onDiagnostics,
            selected = diagnosticsVisible,
            onFocused = onActionFocused,
            onHelpRequested = onHelpRequested,
            modifier = modifier.testTag(PlayerTestTags.DiagnosticsAction),
        )
    }
    if (spec.favoriteSupported) {
        PlayerChromeIconButton(
            icon = if (spec.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            contentDescription = if (spec.favorite) "Remove from favorites" else "Add to favorites",
            onClick = onFavorite,
            selected = spec.favorite,
            onFocused = onActionFocused,
            onHelpRequested = onHelpRequested,
            modifier = modifier.testTag(PlayerTestTags.FavoriteAction),
        )
    }
    if (showLiveChannelActions && secondStreamActionsAvailable) {
        PlayerChromeIconButton(
            icon = Icons.Rounded.FiberManualRecord,
            contentDescription = "Record",
            onClick = onRecord,
            tint = LiveStatusRed,
            onFocused = onActionFocused,
            onHelpRequested = onHelpRequested,
            modifier = modifier.testTag(PlayerTestTags.RecordAction),
        )
        PlayerChromeIconButton(
            icon = Icons.Rounded.GridView,
            contentDescription = "Multiview",
            onClick = onMultiView,
            onFocused = onActionFocused,
            onHelpRequested = onHelpRequested,
            modifier = modifier.testTag(PlayerTestTags.MultiViewAction),
        )
    }
    PlayerChromeIconButton(
        icon = Icons.AutoMirrored.Rounded.OpenInNew,
        contentDescription = "External player",
        onClick = onExternal,
        onFocused = onActionFocused,
        onHelpRequested = onHelpRequested,
        modifier = modifier.testTag(PlayerTestTags.ExternalAction),
    )
    PlayerChromeIconButton(
        icon = Icons.Rounded.Timer,
        contentDescription = "Sleep timer",
        onClick = onSleep,
        selected = sleepDeadline > 0L,
        onFocused = onActionFocused,
        onHelpRequested = onHelpRequested,
        modifier = modifier
            .then(if (sleepActionFocusRequester != null) Modifier.focusRequester(sleepActionFocusRequester) else Modifier)
            .testTag(PlayerTestTags.SleepAction),
    )
    if (pictureInPictureAvailable) {
        PlayerChromeIconButton(
            icon = Icons.Rounded.PictureInPicture,
            contentDescription = "Picture in picture",
            onClick = onPip,
            onFocused = onActionFocused,
            onHelpRequested = onHelpRequested,
            modifier = modifier.testTag(PlayerTestTags.PictureInPicture),
        )
    }
}

@Composable
internal fun SleepTimerMenu(
    expanded: Boolean,
    sleepDeadline: Long,
    onSetDeadline: (Long) -> Unit,
    onCancelDeadline: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    val firstOptionFocusRequester = remember { FocusRequester() }
    LaunchedEffect(expanded) {
        if (expanded) {
            withFrameNanos { }
            runCatching { firstOptionFocusRequester.requestFocus() }
        }
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier
            .consumeTvModalEscapingKeys(onBack = onDismiss)
            .testTag(PlayerTestTags.SleepTimerMenu),
    ) {
        listOf(15, 30, 45, 60, 90, 120).forEachIndexed { index, minutes ->
            AppMenuItem(
                text = { Text("Stop after $minutes minutes") },
                onClick = { onSetDeadline(nowMillis() + minutes * 60_000L) },
                modifier = if (index == 0) {
                    Modifier
                        .focusRequester(firstOptionFocusRequester)
                        .testTag(PlayerTestTags.SleepTimerFirstOption)
                } else {
                    Modifier
                },
            )
        }
        if (sleepDeadline > 0L) {
            AppMenuItem(
                text = { Text("Cancel sleep timer") },
                onClick = onCancelDeadline,
                modifier = Modifier.testTag(PlayerTestTags.SleepTimerCancel),
            )
        }
    }
}

@Composable
private fun TrackPickerDialog(
    controller: MediaController?,
    type: Int,
    subtitleSize: SubtitleSize,
    subtitleStyle: SubtitleStyle,
    onlineSubtitles: OnlineSubtitleUiState?,
    onlineSearchAvailable: Boolean,
    onlineSubtitleLanguage: SubtitleLanguage,
    onOnlineLanguageChange: (SubtitleLanguage) -> Unit,
    onSubtitleSizeChange: (SubtitleSize) -> Unit,
    onSubtitleStyleChange: (SubtitleStyle) -> Unit,
    onOnlineQueryChange: (String) -> Unit,
    onOnlineSearch: () -> Unit,
    onOnlineSelect: (dev.mohamed.openiptv.subtitle.SubtitleSearchResult) -> Unit,
    onOnlineClear: () -> Unit,
    onAudioTrackSelected: (AudioTrackPreference) -> Unit,
    onAudioDefault: () -> Unit,
    onEmbeddedSubtitleSelected: (SubtitleTrackDescriptor) -> Unit,
    onSubtitlesOff: () -> Unit,
    onSubtitleDelayChange: (Long) -> Unit,
    onSubtitleDelayReset: () -> Unit,
    onSubtitleSyncLive: (() -> Unit)? = null,
    onToggleStreamSync: (() -> Unit)? = null,
    playbackPositionMs: Long = 0L,
    subtitleTranslationLanguages: List<SubtitleLanguage> = emptyList(),
    onTranslate: ((SubtitleLanguage) -> Unit)? = null,
    onTranslateEmbedded: ((String, String, String, SubtitleLanguage) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    if (controller == null) return
    val groups = controller.currentTracks.groups.filter { it.type == type }
    val embeddedTranslation = if (type == C.TRACK_TYPE_TEXT && onTranslateEmbedded != null && subtitleTranslationLanguages.isNotEmpty()) {
        groups.asSequence()
            .flatMap { group -> (0 until group.length).asSequence().filter(group::isTrackSelected).map(group::getTrackFormat) }
            .firstOrNull()
            ?.let { format ->
                val id = format.id.orEmpty()
                val language = format.language.orEmpty()
                val label = format.label.orEmpty()
                onlineSubtitles?.embeddedTranslationTargets(subtitleTranslationLanguages, capturedSubtitleTrackFor(id, language, label))
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { targets ->
                        EmbeddedTranslationOffer(targets) { target ->
                            onTranslateEmbedded(id, language, label, target)
                            onDismiss()
                        }
                    }
            }
    } else null
    // The built-in text tracks the player has read lines of, checked off the main thread as the
    // dialog opens. Playback itself never runs the check.
    val capturedTracks = remember(type, onlineSubtitles?.streamTimingSync) {
        if (type == C.TRACK_TYPE_TEXT) EmbeddedSubtitleCues.tracks() else emptyList()
    }
    val streamSyncOffer = if (
        type == C.TRACK_TYPE_TEXT &&
        onToggleStreamSync != null &&
        onlineSubtitles?.canSyncTimingToStream(capturedTracks) == true
    ) {
        StreamSubtitleSyncOffer(
            state = onlineSubtitles.currentStreamTimingSync(),
            tracks = capturedTracks,
            playbackPositionMs = playbackPositionMs,
            onToggle = onToggleStreamSync,
        )
    } else null
    val checkedTrackIds = buildMap {
        if (capturedTracks.isEmpty()) return@buildMap
        groups.forEachIndexed { groupIndex, group ->
            for (trackIndex in 0 until group.length) {
                val format = group.getTrackFormat(trackIndex)
                capturedSubtitleTrackFor(format.id.orEmpty(), format.language.orEmpty(), format.label.orEmpty(), capturedTracks)
                    ?.takeIf { it.checkableForOverlaps }
                    ?.let { put("$groupIndex:$trackIndex", it.id) }
            }
        }
    }
    val builtInChecks = rememberBuiltInSubtitleChecks(checkedTrackIds)
    val title = if (type == C.TRACK_TYPE_AUDIO) "Audio track" else "Subtitles"
    val defaultLabel = if (type == C.TRACK_TYPE_TEXT) {
        "Off"
    } else {
        // The language Automatic picked is known only while no track is chosen by hand.
        val automatic = controller.trackSelectionParameters.overrides.values.none { it.type == C.TRACK_TYPE_AUDIO }
        val resolved = groups.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it).language }
        }?.takeIf { automatic }?.let(::trackMenuLanguage)
        listOfNotNull("Automatic", resolved).joinToString(" · ")
    }
    val trackLabels = trackPickerLabels(
        type,
        groups.flatMap { group -> (0 until group.length).map(group::getTrackFormat) },
    )
    var audioOrdinal = 0
    var trackPosition = 0
    val options = groups.flatMapIndexed { groupIndex, group ->
        (0 until group.length).map { trackIndex ->
            val format = group.getTrackFormat(trackIndex)
            val ordinal = if (type == C.TRACK_TYPE_AUDIO) audioOrdinal++ else -1
            TrackPickerUiOption(
                key = "$groupIndex:$trackIndex",
                label = trackLabels[trackPosition++],
                selected = group.isTrackSelected(trackIndex),
                enabled = group.isTrackSupported(trackIndex),
                subtitleCheck = builtInChecks["$groupIndex:$trackIndex"],
                onClick = {
                    if (type == C.TRACK_TYPE_TEXT) onOnlineClear()
                    val audioPreference = format.toAudioTrackPreference(ordinal)
                        .takeIf { type == C.TRACK_TYPE_AUDIO }
                    val builder = controller.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .clearOverridesOfType(type)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(trackIndex)))
                    if (audioPreference != null) {
                        val languages = listOf(audioPreference.language, DEFAULT_AUDIO_LANGUAGE)
                            .filter(String::isNotBlank)
                            .distinct()
                        builder.setPreferredAudioLanguages(*languages.toTypedArray())
                            .setPreferredAudioLabels(*listOf(audioPreference.label).filter(String::isNotBlank).toTypedArray())
                            .setPreferredAudioRoleFlags(audioPreference.roleFlags)
                    }
                    val updatedParameters = builder.build()
                    if (updatedParameters != controller.trackSelectionParameters) {
                        controller.trackSelectionParameters = updatedParameters
                    }
                    when (type) {
                        C.TRACK_TYPE_AUDIO -> audioPreference?.let(onAudioTrackSelected)
                        C.TRACK_TYPE_TEXT -> onEmbeddedSubtitleSelected(format.toSubtitleTrackDescriptor())
                        else -> Unit
                    }
                    onDismiss()
                },
            )
        }
    }
    TrackPickerDialogContent(
        title = title,
        defaultLabel = defaultLabel,
        options = options,
        subtitleSize = subtitleSize.takeIf { type == C.TRACK_TYPE_TEXT },
        onSubtitleSizeChange = onSubtitleSizeChange.takeIf { type == C.TRACK_TYPE_TEXT },
        subtitleStyle = subtitleStyle.takeIf { type == C.TRACK_TYPE_TEXT },
        onSubtitleStyleChange = onSubtitleStyleChange.takeIf { type == C.TRACK_TYPE_TEXT },
        onlineSubtitles = onlineSubtitles.takeIf { type == C.TRACK_TYPE_TEXT },
        onlineSearchAvailable = onlineSearchAvailable,
        onlineSubtitleLanguage = onlineSubtitleLanguage,
        onOnlineLanguageChange = onOnlineLanguageChange,
        onOnlineQueryChange = onOnlineQueryChange,
        onOnlineSearch = onOnlineSearch,
        onOnlineSelect = onOnlineSelect,
        onSubtitleDelayChange = onSubtitleDelayChange,
        onSubtitleDelayReset = onSubtitleDelayReset,
        onSubtitleSyncLive = onSubtitleSyncLive,
        streamSyncOffer = streamSyncOffer,
        subtitleTranslationLanguages = subtitleTranslationLanguages,
        onTranslate = onTranslate,
        embeddedTranslation = embeddedTranslation,
        onDefault = {
            if (type == C.TRACK_TYPE_AUDIO) {
                controller.applyAudioTrackPreference(null)
                onAudioDefault()
            } else {
                onOnlineClear()
                controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(type)
                    .setTrackTypeDisabled(type, true)
                    .build()
                onSubtitlesOff()
            }
            onDismiss()
        },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun TrackPickerDialogContent(
    title: String,
    defaultLabel: String,
    options: List<TrackPickerUiOption>,
    subtitleSize: SubtitleSize? = null,
    onSubtitleSizeChange: ((SubtitleSize) -> Unit)? = null,
    subtitleStyle: SubtitleStyle? = null,
    onSubtitleStyleChange: ((SubtitleStyle) -> Unit)? = null,
    onlineSubtitles: OnlineSubtitleUiState? = null,
    onlineSearchAvailable: Boolean = false,
    onlineSubtitleLanguage: SubtitleLanguage = SubtitleLanguage.ENGLISH,
    onOnlineLanguageChange: (SubtitleLanguage) -> Unit = {},
    onOnlineQueryChange: (String) -> Unit = {},
    onOnlineSearch: () -> Unit = {},
    onOnlineSelect: (dev.mohamed.openiptv.subtitle.SubtitleSearchResult) -> Unit = {},
    onSubtitleDelayChange: (Long) -> Unit = {},
    onSubtitleDelayReset: () -> Unit = {},
    onSubtitleSyncLive: (() -> Unit)? = null,
    streamSyncOffer: StreamSubtitleSyncOffer? = null,
    subtitleTranslationLanguages: List<SubtitleLanguage> = emptyList(),
    onTranslate: ((SubtitleLanguage) -> Unit)? = null,
    embeddedTranslation: EmbeddedTranslationOffer? = null,
    onDefault: () -> Unit,
    onDismiss: () -> Unit,
) {
    val deviceClass = LocalAppDeviceClass.current
    if (deviceClass.isTelevision && (subtitleSize != null || subtitleStyle != null || onlineSearchAvailable)) {
        TvSubtitlePickerDialog(
            options = options,
            subtitleSize = subtitleSize,
            onSubtitleSizeChange = onSubtitleSizeChange,
            subtitleStyle = subtitleStyle,
            onSubtitleStyleChange = onSubtitleStyleChange,
            onlineSubtitles = onlineSubtitles,
            onlineSearchAvailable = onlineSearchAvailable,
            onlineSubtitleLanguage = onlineSubtitleLanguage,
            onOnlineLanguageChange = onOnlineLanguageChange,
            onOnlineQueryChange = onOnlineQueryChange,
            onOnlineSearch = onOnlineSearch,
            onOnlineSelect = onOnlineSelect,
            onSubtitleDelayChange = onSubtitleDelayChange,
            onSubtitleDelayReset = onSubtitleDelayReset,
            onSubtitleSyncLive = onSubtitleSyncLive,
            streamSyncOffer = streamSyncOffer,
            subtitleTranslationLanguages = subtitleTranslationLanguages,
            onTranslate = onTranslate,
            embeddedTranslation = embeddedTranslation,
            onDefault = onDefault,
            onDismiss = onDismiss,
        )
        return
    }
    val translationTargets = if (onlineSearchAvailable && onTranslate != null) {
        onlineSubtitles?.translationTargets(subtitleTranslationLanguages).orEmpty()
    } else emptyList()
    val appliedNotice = rememberAppliedSubtitleCheck(onlineSubtitles)
        ?.notice(builtIn = false, onlineSearch = onlineSearchAvailable)
    val initialFocusRequester = remember { FocusRequester() }
    val appearanceOwnsInitialFocus = deviceClass.isTelevision && (
        (subtitleStyle != null && onSubtitleStyleChange != null) ||
            (subtitleSize != null && onSubtitleSizeChange != null)
    )
    val initiallySelectedOnlineResultId = onlineSubtitles?.let { subtitleState ->
        subtitleState.activeResultId?.takeIf { activeId ->
            subtitleState.results.any { it.id == activeId } && !subtitleState.loading
        }
    }
    val initiallySelectedOptionKey = options
        .firstOrNull { initiallySelectedOnlineResultId == null && it.selected && it.enabled }
        ?.key
    val initialItemIndex = if (appearanceOwnsInitialFocus) {
        1
    } else {
        trackPickerInitialItemIndex(
            leadingItemCount = listOf(
                subtitleStyle != null && onSubtitleStyleChange != null,
                subtitleSize != null && onSubtitleSizeChange != null,
                onlineSearchAvailable && onlineSubtitles != null,
            ).count { it } + translationTargets.size,
            onlineResultIds = onlineSubtitles?.results.orEmpty()
                .takeIf { onlineSearchAvailable }
                .orEmpty()
                .map { it.id },
            selectedOnlineResultId = initiallySelectedOnlineResultId,
            optionKeys = options.map(TrackPickerUiOption::key),
            selectedOptionKey = initiallySelectedOptionKey,
        )
    }
    val listState = rememberLazyListState()
    // Keyed by title alone: Automatic's label may name a language once tracks settle.
    val initialFocus = remember(title) { TrackPickerInitialFocus() }
    val inputModeManager = LocalInputModeManager.current
    var dismissed by remember(title) { mutableStateOf(false) }
    val dismissOnce = {
        if (!dismissed) {
            dismissed = true
            onDismiss()
        }
    }
    LaunchedEffect(title) {
        if (deviceClass.isTelevision) inputModeManager.requestInputMode(InputMode.Keyboard)
    }
    AlertDialog(
        onDismissRequest = dismissOnce,
        containerColor = if (deviceClass.isTelevision) MaterialTheme.colorScheme.surface else AlertDialogDefaults.containerColor,
        modifier = Modifier
            .trackPickerUserMoveGuard(initialFocus)
            .consumeTvModalEscapingKeys(onBack = dismissOnce)
            .testTag(PlayerTestTags.TrackPickerDialog),
        title = { Text(title) },
        text = {
            // The dialog has its own window; its focus state gates the single initial request.
            val windowInfo = LocalWindowInfo.current
            LaunchedEffect(initialFocus) {
                // A selected track below the first viewport is not composed and cannot take focus.
                // Reveal it, with context rows above, only when the opening layout hides it.
                if (listState.trackPickerRowHidden(initialItemIndex) && !initialFocus.settled) {
                    listState.scrollToItem((initialItemIndex - TRACK_PICKER_CONTEXT_ROWS).coerceAtLeast(0))
                }
                initialFocus.place(windowInfo, initialFocusRequester)
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (appearanceOwnsInitialFocus) {
                    item(key = "subtitle-appearance-heading", contentType = "track-picker-heading") {
                        Text(
                            "Appearance",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (subtitleStyle != null && onSubtitleStyleChange != null) {
                    item(key = "subtitle-style", contentType = "subtitle-settings") {
                        EnumSetting(
                            title = "Subtitle appearance",
                            current = subtitleStyle.label,
                            values = SubtitleStyle.entries.map(SubtitleStyle::label),
                            currentDescription = subtitleStyle.description,
                            selectedFocusRequester = initialFocusRequester.takeIf { appearanceOwnsInitialFocus },
                            onSelect = { selected ->
                                SubtitleStyle.entries.firstOrNull { it.label == selected }?.let(onSubtitleStyleChange)
                            },
                        )
                    }
                }
                if (subtitleSize != null && onSubtitleSizeChange != null) {
                    item(key = "subtitle-size", contentType = "subtitle-settings") {
                        EnumSetting(
                            title = "Subtitle size",
                            current = subtitleSize.label,
                            values = SubtitleSize.entries.map(SubtitleSize::label),
                            currentDescription = "Applies immediately and is saved for future playback.",
                            selectedFocusRequester = initialFocusRequester.takeIf { subtitleStyle == null },
                            onSelect = { selected ->
                                SubtitleSize.entries.firstOrNull { it.label == selected }?.let(onSubtitleSizeChange)
                            },
                        )
                    }
                }
                if (onlineSearchAvailable && onlineSubtitles != null) {
                    item(key = "online-controls", contentType = "online-subtitle-controls") {
                        OnlineSubtitleControls(
                            state = onlineSubtitles,
                            language = onlineSubtitleLanguage,
                            onQueryChange = onOnlineQueryChange,
                            onSearch = onOnlineSearch,
                            onLanguageChange = onOnlineLanguageChange,
                            onDelayChange = onSubtitleDelayChange,
                            onDelayReset = onSubtitleDelayReset,
                            onAdjustWhileWatching = onSubtitleSyncLive,
                            streamSyncOffer = streamSyncOffer,
                            appliedNotice = appliedNotice,
                        )
                    }
                }
                if (onTranslate != null) {
                    translationTargets.forEach { target ->
                        item(key = "online-translate-${target.name}", contentType = "subtitle-translate") {
                            val (translation, busy) = onlineSubtitles.translateActionState(target)
                            SubtitleTranslateAction(
                                target = target,
                                state = translation,
                                busy = busy,
                                onTranslate = { onTranslate(target) },
                            )
                        }
                    }
                }
                if (onlineSearchAvailable && onlineSubtitles != null && onlineSubtitles.results.isNotEmpty()) {
                    item(key = "online-results-heading", contentType = "track-picker-heading") {
                        Text(
                            "OpenSubtitles results",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(
                        items = onlineSubtitles.results,
                        key = { result -> "online:${result.id}:${result.fileId}" },
                        contentType = { "online-subtitle-result" },
                    ) { result ->
                        OnlineSubtitleResultRow(
                            result = result,
                            selected = onlineSubtitles.activeResultId == result.id,
                            pending = onlineSubtitles.loading && onlineSubtitles.pendingResultId == result.id,
                            enabled = !onlineSubtitles.loading,
                            onClick = { onOnlineSelect(result) },
                            modifier = Modifier
                                .then(
                                    if (!appearanceOwnsInitialFocus && result.id == initiallySelectedOnlineResultId) {
                                        Modifier.focusRequester(initialFocusRequester)
                                    } else {
                                        Modifier
                                    },
                                )
                                .testTag(PlayerTestTags.onlineSubtitleResult(result.id)),
                        )
                    }
                }
                // The heading only sets the stream's own tracks apart from OpenSubtitles results.
                if (options.isNotEmpty() && onlineSearchAvailable && onlineSubtitles != null && onlineSubtitles.results.isNotEmpty()) {
                    item(key = "embedded-heading", contentType = "track-picker-heading") {
                        Text(
                            "Embedded tracks",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item(key = "default", contentType = "track-picker-default") {
                    TrackPickerOptionButton(
                        label = defaultLabel,
                        selected = onlineSubtitles?.active != true && options.none(TrackPickerUiOption::selected),
                        enabled = true,
                        onClick = onDefault,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (
                                    !appearanceOwnsInitialFocus &&
                                    initiallySelectedOnlineResultId == null &&
                                    initiallySelectedOptionKey == null
                                ) {
                                    Modifier.focusRequester(initialFocusRequester)
                                } else {
                                    Modifier
                                },
                            )
                            .testTag(PlayerTestTags.TrackPickerDefaultOption),
                    )
                }
                items(options, key = { it.key }, contentType = { "track-picker-option" }) { option ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TrackPickerOptionButton(
                            label = option.label,
                            selected = option.selected,
                            enabled = option.enabled,
                            onClick = option.onClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (!appearanceOwnsInitialFocus && option.key == initiallySelectedOptionKey) {
                                        Modifier.focusRequester(initialFocusRequester)
                                    } else {
                                        Modifier
                                    },
                                )
                                .testTag(PlayerTestTags.trackPickerOption(option.key)),
                        )
                        option.subtitleCheck?.notice(builtIn = true, onlineSearch = onlineSearchAvailable)?.let { notice ->
                            SubtitleFileNoticeRow(notice, Modifier.padding(horizontal = 12.dp), showDetail = option.selected)
                        }
                    }
                }
                embeddedTranslation?.targets?.forEach { target ->
                    item(key = "embedded-translate-${target.name}", contentType = "subtitle-translate") {
                        SubtitleTranslateAction(
                            target = target,
                            state = null,
                            onTranslate = { embeddedTranslation.onTranslate(target) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TrackPickerCloseButton(onClick = dismissOnce)
        },
    )
}

@Composable
internal fun OnlineSubtitleControls(
    state: OnlineSubtitleUiState,
    language: SubtitleLanguage,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onLanguageChange: (SubtitleLanguage) -> Unit,
    onDelayChange: (Long) -> Unit,
    onDelayReset: () -> Unit,
    queryModifier: Modifier = Modifier,
    showTiming: Boolean = true,
    onAdjustWhileWatching: (() -> Unit)? = null,
    streamSyncOffer: StreamSubtitleSyncOffer? = null,
    /** What the applied download's timing shows on screen, under the line naming it. */
    appliedNotice: SubtitleFileNotice? = null,
) {
    val television = LocalAppDeviceClass.current.isTelevision
    val searchButton: @Composable (Modifier) -> Unit = { modifier ->
        Button(
            onClick = { if (!state.loading) onSearch() },
            // A remote keeps focus on Search while it runs; touch disables it instead.
            enabled = (television || !state.loading) && state.query.isNotBlank(),
            modifier = modifier.trackPickerActionFocus().testTag(PlayerTestTags.OnlineSubtitleSearch),
        ) {
            Icon(Icons.Rounded.Search, null, Modifier.size(20.dp))
            Text("Search", Modifier.padding(start = 8.dp))
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (television) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SearchTextField(
                    value = state.query,
                    onValueChange = onQueryChange,
                    label = "Search OpenSubtitles",
                    testTag = PlayerTestTags.OnlineSubtitleQuery,
                    modifier = queryModifier.weight(1f),
                )
                searchButton(Modifier)
            }
        } else {
            SearchTextField(
                value = state.query,
                onValueChange = onQueryChange,
                label = "Search OpenSubtitles",
                testTag = PlayerTestTags.OnlineSubtitleQuery,
                modifier = queryModifier,
            )
            searchButton(Modifier)
        }
        OnlineSubtitleLanguageRow(selected = language, onSelect = onLanguageChange)
        OnlineSubtitleSummary(state = state, language = language)
        if (state.active && appliedNotice != null) SubtitleFileNoticeRow(appliedNotice)
        if (state.active && showTiming) {
            val synced = streamSyncOffer?.state?.takeIf { it.status == StreamSubtitleSyncStatus.SYNCED }
            val timingLabel = if (synced != null) {
                streamTimingSyncSummary(synced, streamSyncOffer.playbackPositionMs, state.delayMs)
            } else {
                subtitleTimingLabel(state.delayMs, state.timingFromOtherVersion)
            }
            Text(
                timingLabel,
                modifier = Modifier.testTag(PlayerTestTags.OnlineSubtitleOffset),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            if (streamSyncOffer != null) {
                SubtitleStreamSyncAction(streamSyncOffer)
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SubtitleDelayButton("Earlier 0.50 s", -500L, onDelayChange)
                SubtitleDelayButton("Earlier 0.05 s", -50L, onDelayChange)
                TextButton(
                    onClick = onDelayReset,
                    enabled = state.delayMs != 0L || streamSyncOffer?.state != null,
                    modifier = Modifier.trackPickerActionFocus(),
                ) { Text("Reset") }
                SubtitleDelayButton("Later 0.05 s", 50L, onDelayChange)
                SubtitleDelayButton("Later 0.50 s", 500L, onDelayChange)
            }
            if (onAdjustWhileWatching != null) {
                TextButton(
                    onClick = onAdjustWhileWatching,
                    modifier = Modifier.trackPickerActionFocus().testTag(PlayerTestTags.SubtitleSyncAdjustLive),
                ) { Text("Adjust while watching") }
            }
        }
    }
}

@Composable
internal fun SubtitleDelayButton(
    label: String,
    deltaMs: Long,
    onDelayChange: (Long) -> Unit,
) {
    TextButton(
        onClick = { onDelayChange(deltaMs) },
        modifier = Modifier.trackPickerActionFocus().testTag(PlayerTestTags.subtitleOffset(deltaMs)),
    ) {
        Text(label)
    }
}

/** A track-dialog choice: radio semantics that expose whether it is the applied choice. */
@Composable
internal fun TrackPickerOptionButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TrackPickerRowButton(
        label = label,
        selected = selected,
        enabled = enabled,
        onClick = onClick,
        reserveSelectedMark = true,
        modifier = modifier.semantics {
            role = Role.RadioButton
            this.selected = selected
        },
    )
}

/** A track-dialog command such as Close or Reset: button semantics and never a selected state. */
@Composable
internal fun TrackPickerCommandButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    TrackPickerRowButton(
        label = label,
        selected = false,
        enabled = enabled,
        onClick = onClick,
        reserveSelectedMark = false,
        modifier = modifier,
    )
}

/** The track dialogs' Close: outlined, so on TV it reads as a button rather than a line of text. */
@Composable
internal fun TrackPickerCloseButton(onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.trackPickerActionFocus().testTag(PlayerTestTags.TrackPickerClose),
    ) {
        Text("Close")
    }
}

/**
 * Remote focus uses the app's shared TV outline, as chips, rating, PIN and text dialogs do. The
 * applied choice keeps its own fill plus a check mark, so focus and selection never rely on
 * colour alone and remain distinguishable when they coincide.
 */
@Composable
internal fun TrackPickerRowButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    reserveSelectedMark: Boolean,
    modifier: Modifier,
) {
    TextButton(
        enabled = enabled,
        onClick = onClick,
        modifier = modifier.trackPickerActionFocus(),
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        if (selected) {
            Icon(
                Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(18.dp).testTag(PlayerTestTags.TrackPickerSelectedMark),
            )
            Spacer(Modifier.width(8.dp))
        } else if (reserveSelectedMark) {
            // Keep labels aligned whether or not a row carries the check mark.
            Spacer(Modifier.width(26.dp))
        }
        Text(label, Modifier.fillMaxWidth())
    }
}

/** Full-height TV focus outline for track-dialog actions; other devices keep Material focus. */
@Composable
private fun Modifier.trackPickerActionFocus(): Modifier =
    then(if (LocalAppDeviceClass.current.isTelevision) Modifier.heightIn(min = 48.dp) else Modifier)
        .televisionActionFocusOutline()

private const val TRACK_PICKER_CONTEXT_ROWS = 2
private const val TRACK_PICKER_WINDOW_FOCUS_TIMEOUT_MS = 1_000L
private const val TRACK_PICKER_INITIAL_FOCUS_ATTEMPTS = 5

/** Index of the initially focused row, mirroring the item order of [TrackPickerDialogContent]. */
internal fun trackPickerInitialItemIndex(
    leadingItemCount: Int,
    onlineResultIds: List<String>,
    selectedOnlineResultId: String?,
    optionKeys: List<String>,
    selectedOptionKey: String?,
): Int {
    var index = leadingItemCount
    if (onlineResultIds.isNotEmpty()) {
        index += 1 // "OpenSubtitles results" heading
        val online = selectedOnlineResultId?.let(onlineResultIds::indexOf) ?: -1
        if (online >= 0) return index + online
        index += onlineResultIds.size
        if (optionKeys.isNotEmpty()) index += 1 // "Embedded tracks" heading, only below online results
    }
    val option = selectedOptionKey?.let(optionKeys::indexOf) ?: -1
    // The default/off row precedes the embedded tracks.
    return if (option >= 0) index + 1 + option else index
}

/** Whether the first laid-out viewport leaves row [index] hidden or partly clipped. */
private suspend fun LazyListState.trackPickerRowHidden(index: Int): Boolean {
    val layout = snapshotFlow { layoutInfo }.first { it.totalItemsCount > 0 }
    val row = layout.visibleItemsInfo.firstOrNull { it.index == index } ?: return true
    return row.offset < layout.viewportStartOffset || row.offset + row.size > layout.viewportEndOffset
}

/** Remote keys showing that the viewer is already moving or acting inside a track dialog. */
internal fun isTrackPickerUserFocusKey(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_TAB,
    KeyEvent.KEYCODE_PAGE_UP,
    KeyEvent.KEYCODE_PAGE_DOWN,
    KeyEvent.KEYCODE_MOVE_HOME,
    KeyEvent.KEYCODE_MOVE_END,
    -> true
    else -> isRemoteActivationKey(keyCode)
}

/**
 * Places a track dialog's initial remote focus at most once.
 *
 * The dialog window gains focus asynchronously, so placement waits for it and then requests the
 * selected row. A remote key that reaches the dialog first means the viewer has already moved:
 * their focus wins and the initial target is never reasserted over it.
 */
internal class TrackPickerInitialFocus {
    var settled: Boolean = false
        private set

    fun onKeyDown(keyCode: Int) {
        if (isTrackPickerUserFocusKey(keyCode)) settled = true
    }

    suspend fun place(windowInfo: WindowInfo, target: FocusRequester) {
        withTimeoutOrNull(TRACK_PICKER_WINDOW_FOCUS_TIMEOUT_MS) {
            snapshotFlow { windowInfo.isWindowFocused }.first { it }
        }
        // Retry only while the target row is still attaching; one successful request ends it.
        repeat(TRACK_PICKER_INITIAL_FOCUS_ATTEMPTS) {
            withFrameNanos { }
            if (settled) return
            if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                settled = true
                return
            }
        }
        settled = true
    }
}

/** Records remote keys before they move focus, without consuming them. */
internal fun Modifier.trackPickerUserMoveGuard(initialFocus: TrackPickerInitialFocus): Modifier =
    onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown) initialFocus.onKeyDown(event.nativeKeyEvent.keyCode)
        false
    }

private fun Tracks.selectedVideoFormat(): Format? = groups.firstNotNullOfOrNull { group ->
    (0 until group.length)
        .firstOrNull { index ->
            group.isTrackSelected(index) && group.getTrackFormat(index).sampleMimeType?.startsWith("video/") == true
        }
        ?.let(group::getTrackFormat)
}

private fun Player.selectedVideoFormat(): Format? = currentTracks.selectedVideoFormat()

@Composable
private fun DiagnosticsPanel(
    controller: MediaController,
    revision: Int,
    bufferProfile: BufferProfile,
    diagnostics: PlaybackDiagnosticsSnapshot,
    modifier: Modifier = Modifier,
) {
    val selected = remember(controller, revision) {
        controller.currentTracks.groups.flatMap { group ->
            (0 until group.length).mapNotNull { index -> group.getTrackFormat(index).takeIf { group.isTrackSelected(index) } }
        }
    }
    Surface(
        modifier.testTag(PlayerTestTags.DiagnosticsPanel),
        shape = RoundedCornerShape(10.dp),
        color = Color.Black.copy(alpha = .5f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = .16f)),
    ) {
        Column(Modifier.width(248.dp).padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Playback diagnostics", color = Color.White.copy(alpha = .9f), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            val video = selected.firstOrNull { it.sampleMimeType?.startsWith("video/") == true }
            val audio = selected.firstOrNull { it.sampleMimeType?.startsWith("audio/") == true }
            Text("Profile: ${bufferProfile.label}", color = Color.White.copy(alpha = .72f), style = MaterialTheme.typography.bodySmall)
            Text("State: ${controller.playbackState.stateName()}", color = Color.White.copy(alpha = .72f), style = MaterialTheme.typography.bodySmall)
            diagnostics.activeBufferingMs(SystemClock.elapsedRealtime())?.let { activeMs ->
                Text("Waiting: ${formatDiagnosticDuration(activeMs)}", color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall)
            }
            diagnostics.startupMs?.let { startupMs ->
                Text("Startup: ${formatDiagnosticDuration(startupMs)}", color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "Buffer: ${controller.bufferedPercentage.coerceIn(0, 100)}% · ${formatDiagnosticDuration(controller.totalBufferedDuration)}",
                color = Color.White.copy(alpha = .8f),
                style = MaterialTheme.typography.bodySmall,
            )
            if (diagnostics.rebufferCount > 0) {
                val last = diagnostics.lastRebufferMs?.let { " · last ${formatDiagnosticDuration(it)}" }.orEmpty()
                Text(
                    "Rebuffers: ${diagnostics.rebufferCount} · total ${formatDiagnosticDuration(diagnostics.totalRebufferMs)}$last",
                    color = Color.White.copy(alpha = .8f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            video?.let { format ->
                Text("Video: ${format.width}×${format.height} · ${format.codecs.orEmpty().ifBlank { format.sampleMimeType.orEmpty() }}", color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall)
                if (format.bitrate > 0) Text("Bitrate: ${format.bitrate / 1_000} kbps", color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall)
            }
            audio?.let { format ->
                Text("Audio: ${format.language.orEmpty().ifBlank { "und" }} · ${format.channelCount.takeIf { it > 0 } ?: "?"} ch · ${format.sampleMimeType.orEmpty()}", color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.bodySmall)
            }
            controller.playerError?.let { Text("Error: ${it.errorCodeName}", color = LiveStatusRed, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun PlaybackErrorDialog(
    error: PlaybackException,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    /** Another copy of the failing live channel that may play; it becomes the one clear choice. */
    onWatchAlternative: (() -> Unit)? = null,
    leaveLabel: String = "Close",
) {
    val uiText = remember(error.errorCodeName, error.message, error.cause) { error.playbackErrorUiText() }
    PlaybackDecisionDialog(
        uiText = uiText,
        resetKey = error.errorCodeName to error.message,
        secondary = if (onWatchAlternative != null) {
            PlaybackDialogAction("Try again", PlayerTestTags.PlaybackErrorRetry, onClick = onRetry)
        } else {
            PlaybackDialogAction(leaveLabel, PlayerTestTags.PlaybackErrorClose, onClick = null)
        },
        primary = if (onWatchAlternative != null) {
            PlaybackDialogAction("Watch other copy", PlayerTestTags.PlaybackErrorWatchCopy, onClick = onWatchAlternative)
        } else {
            PlaybackDialogAction("Retry", PlayerTestTags.PlaybackErrorRetry, onClick = onRetry)
        },
        onClose = onClose,
    )
}

/**
 * The error dialog's way out. Live says "Back", as the off-air dialog and the remote do: it returns
 * to the last channel that played, or leaves the player when none has. It never changes with a
 * Retry or a zap.
 */
internal fun playbackErrorLeaveLabel(isLive: Boolean): String = if (isLive) "Back" else "Close"

/** One dialog button; a null [onClick] closes the player. */
internal data class PlaybackDialogAction(val label: String, val testTag: String, val onClick: (() -> Unit)?)

internal fun liveOffAirUiText(channelTitle: String, hasAlternative: Boolean): PlaybackErrorUiText = PlaybackErrorUiText(
    title = "No live event right now",
    message = "${channelTitle.ifBlank { "This channel" }} only shows something while an event is live.",
    guidance = if (hasAlternative) "Another copy of this channel may be on." else "Try again when the event starts.",
)

/**
 * The provider sent its fixed "nothing on" clip instead of the channel. One clear choice: another
 * copy of the channel when one may be on, otherwise Back. Retry stays available for an event that
 * is about to start.
 */
@Composable
internal fun LiveOffAirDialog(
    channelTitle: String,
    hasAlternative: Boolean,
    onWatchAlternative: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    PlaybackDecisionDialog(
        uiText = remember(channelTitle, hasAlternative) { liveOffAirUiText(channelTitle, hasAlternative) },
        resetKey = channelTitle to hasAlternative,
        secondary = if (hasAlternative) {
            PlaybackDialogAction("Back", PlayerTestTags.LiveOffAirBack, onClick = null)
        } else {
            PlaybackDialogAction("Try again", PlayerTestTags.LiveOffAirRetry, onClick = onRetry)
        },
        primary = if (hasAlternative) {
            PlaybackDialogAction("Watch other copy", PlayerTestTags.LiveOffAirWatchCopy, onClick = onWatchAlternative)
        } else {
            PlaybackDialogAction("Back", PlayerTestTags.LiveOffAirBack, onClick = null)
        },
        onClose = onClose,
        paneTitle = "No live event",
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun PlaybackDecisionDialog(
    uiText: PlaybackErrorUiText,
    resetKey: Any,
    secondary: PlaybackDialogAction,
    primary: PlaybackDialogAction,
    onClose: () -> Unit,
    paneTitle: String = "Playback error",
) {
    val closeFocusRequester = remember { FocusRequester() }
    val retryFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val inputModeManager = LocalInputModeManager.current
    val messageScrollState = rememberScrollState()
    val scrollScope = rememberCoroutineScope()
    val messageScrollStep = with(LocalDensity.current) { 64.dp.toPx() }
    var closeActionTop by remember { mutableFloatStateOf(0f) }
    var retryActionTop by remember { mutableFloatStateOf(0f) }
    var closed by remember(resetKey) { mutableStateOf(false) }
    val closeOnce = {
        if (!closed) {
            closed = true
            onClose()
        }
    }
    BackHandler(onBack = closeOnce)
    RouteModalActiveEffect()
    LaunchedEffect(resetKey) {
        inputModeManager.requestInputMode(InputMode.Keyboard)
        repeat(3) {
            withFrameNanos { }
            if (runCatching { retryFocusRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag(PlayerTestTags.PlaybackErrorModal)
            .background(Color.Black.copy(alpha = .54f))
            .pointerInput(Unit) { detectTapGestures(onTap = {}) }
            .semantics { this.paneTitle = paneTitle }
            .consumeTvModalEscapingKeys(onBack = closeOnce)
            .onPreviewKeyEvent { event ->
                val nativeEvent = event.nativeKeyEvent
                val keyAction = nativeEvent.action
                if (keyAction != KeyEvent.ACTION_DOWN && keyAction != KeyEvent.ACTION_UP) return@onPreviewKeyEvent false
                if (nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP || nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (keyAction == KeyEvent.ACTION_DOWN) {
                        val movedBetweenActions = kotlin.math.abs(closeActionTop - retryActionTop) > 1f &&
                            focusManager.moveFocus(if (nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP) FocusDirection.Up else FocusDirection.Down)
                        if (!movedBetweenActions) {
                            val delta = if (nativeEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP) -messageScrollStep else messageScrollStep
                            scrollScope.launch { messageScrollState.scrollBy(delta) }
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                val direction = when (nativeEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> FocusDirection.Left
                    KeyEvent.KEYCODE_DPAD_RIGHT -> FocusDirection.Right
                    KeyEvent.KEYCODE_TAB -> if (nativeEvent.isShiftPressed) FocusDirection.Previous else FocusDirection.Next
                    else -> return@onPreviewKeyEvent false
                }
                // Move real focus using the laid-out controls, including RTL, and keep
                // navigation input inside the modal. The focused Surface owns activation.
                if (keyAction == KeyEvent.ACTION_DOWN) focusManager.moveFocus(direction)
                true
            }
            .focusProperties { onExit = { cancelFocusChange() } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 520.dp)
                .heightIn(max = 360.dp),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(horizontal = 28.dp, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .focusProperties { canFocus = false }
                        .verticalScroll(messageScrollState),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        uiText.title,
                        modifier = Modifier.testTag(PlayerTestTags.PlaybackErrorTitle),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        uiText.message,
                        modifier = Modifier.testTag(PlayerTestTags.PlaybackErrorMessage),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        uiText.guidance,
                        modifier = Modifier.testTag(PlayerTestTags.PlaybackErrorGuidance),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (uiText.detail.isNotBlank()) {
                        Text(
                            uiText.detail,
                            modifier = Modifier.testTag(PlayerTestTags.PlaybackErrorDetail),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .7f),
                        )
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ErrorDialogActionButton(
                        label = secondary.label,
                        primary = false,
                        modifier = Modifier
                            .focusRequester(closeFocusRequester)
                            .focusProperties {
                                next = retryFocusRequester
                                previous = retryFocusRequester
                            }
                            .onGloballyPositioned { closeActionTop = it.positionInRoot().y }
                            .testTag(secondary.testTag),
                        onClick = secondary.onClick ?: closeOnce,
                    )
                    ErrorDialogActionButton(
                        label = primary.label,
                        primary = true,
                        modifier = Modifier
                            .focusRequester(retryFocusRequester)
                            .focusProperties {
                                next = closeFocusRequester
                                previous = closeFocusRequester
                            }
                            .onGloballyPositioned { retryActionTop = it.positionInRoot().y }
                            .testTag(primary.testTag),
                        onClick = primary.onClick ?: closeOnce,
                    )
                }
            }
        }
    }
}

internal data class PlaybackErrorUiText(
    val title: String,
    val message: String,
    val guidance: String,
    /** A short code for support ("HTTP 503"), kept out of the message and shown small. */
    val detail: String = "",
)

internal fun PlaybackException.playbackErrorUiText(): PlaybackErrorUiText =
    playbackErrorUiText(errorCodeName = errorCodeName, message = message, cause = cause)

private fun liveRecoveryPlaybackException() = PlaybackException(
    "Live playback could not recover",
    LiveStreamRecoveryException(),
    PlaybackException.ERROR_CODE_UNSPECIFIED,
)

internal fun playbackErrorUiText(errorCodeName: String, message: String?, cause: Throwable?): PlaybackErrorUiText {
    if (cause is PlayerControllerConnectionException) {
        return PlaybackErrorUiText(
            title = "Player connection failed",
            message = "The player could not start or its connection was interrupted.",
            guidance = "Retry to reconnect, or close the player and open this title again.",
        )
    }
    if (cause is LiveStreamRecoveryException) {
        return PlaybackErrorUiText(
            title = "Live stream stopped responding",
            message = "Playback could not recover after several attempts.",
            guidance = "Retry or choose another channel.",
        )
    }
    val httpStatusCode = httpStatusCode(message, cause)
    if (httpStatusCode == 458) {
        return PlaybackErrorUiText(
            title = "Too many streams at once",
            message = "Your provider allows only so many streams at a time, and they are in use.",
            guidance = "Stop watching on other devices, wait a minute, then try again.",
            detail = "HTTP 458",
        )
    }
    if (httpStatusCode != null) {
        return when (httpStatusCode) {
            404, 410 -> PlaybackErrorUiText(
                title = "This stream is gone",
                message = "The provider no longer has it.",
                guidance = "Choose another channel or title.",
                detail = "HTTP $httpStatusCode",
            )
            in 500..599 -> PlaybackErrorUiText(
                title = "The provider isn't responding",
                message = "It couldn't send this stream just now.",
                guidance = "Try again in a moment, or choose another channel.",
                detail = "HTTP $httpStatusCode",
            )
            else -> PlaybackErrorUiText(
                title = "This stream isn't available",
                message = "The provider didn't send it.",
                guidance = "Try again later, or choose another channel or title.",
                detail = "HTTP $httpStatusCode",
            )
        }
    }
    if ("DECOD" in errorCodeName.uppercase()) {
        return PlaybackErrorUiText(
            title = "This stream format isn't supported",
            message = "This device could not decode the stream's video or audio format.",
            guidance = "Try another copy of the channel or an external player.",
        )
    }
    if (
        errorCodeName.uppercase().let { code ->
            "NETWORK" in code || "TIMEOUT" in code || "CONNECTION" in code
        }
    ) {
        return PlaybackErrorUiText(
            title = "Can't reach the stream",
            message = "The connection to it dropped.",
            guidance = "Check your internet connection, then try again.",
        )
    }
    return PlaybackErrorUiText(
        title = "Unable to play this stream",
        message = "Playback could not start or stopped unexpectedly.",
        guidance = "Try again, or choose another channel or title.",
    )
}

/** HTTP 458: the provider refused a stream because the account's streams are all in use. */
internal fun PlaybackException.isStreamLimitRefusal(): Boolean = httpStatusCode(message, cause) == 458

private fun httpStatusCode(message: String?, cause: Throwable?): Int? =
    cause.httpStatusCodeFromCause()
        ?: message?.httpStatusCodeFromMessage()

private fun Throwable?.httpStatusCodeFromCause(): Int? {
    var current = this
    while (current != null) {
        current.httpStatusCodeField()?.let { return it }
        current.message?.httpStatusCodeFromMessage()?.let { return it }
        current = current.cause
    }
    return null
}

private fun Throwable.httpStatusCodeField(): Int? {
    if (!javaClass.simpleName.contains("InvalidResponseCode", ignoreCase = true)) return null
    return runCatching {
        javaClass.getField("responseCode").getInt(this)
    }.getOrNull()
}

private fun String.httpStatusCodeFromMessage(): Int? {
    val code = Regex("""(?i)(?:response code|http)\D+(\d{3})""")
        .find(this)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
    return code?.takeIf { it in 100..599 }
}

@Composable
internal fun KeepScreenOnWhile(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, active) {
        if (!active) {
            onDispose { }
        } else {
            val previous = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
    }
}

internal fun PlaybackSpec.shouldRecoverBehindLiveWindow(error: PlaybackException): Boolean =
    shouldRecoverBehindLiveWindow(error.errorCode)

internal fun PlaybackSpec.shouldRecoverBehindLiveWindow(errorCode: Int): Boolean =
    isLive && errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW

@Composable
private fun ErrorDialogActionButton(label: String, primary: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(28.dp)
    val background = when {
        primary -> MaterialTheme.colorScheme.primary
        focused -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.surface
    }
    val contentColor = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        shape = shape,
        color = background,
        contentColor = contentColor,
        border = if (focused) {
            BorderStroke(TelevisionFocusBorderWidth, tvFocusRingColor())
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
    ) {
        Text(label, Modifier.padding(horizontal = 28.dp, vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
fun MultiViewScreen(
    specs: List<PlaybackSpec>,
    onClose: () -> Unit,
    subtitleSize: SubtitleSize,
    subtitleStyle: SubtitleStyle = SubtitleStyle.CLEAN,
) {
    val context = LocalContext.current
    val visible = specs.take(4)
    val playerKeys = visible.map { spec -> MultiViewPlayerKey(spec.mediaId, spec.uri, spec.headers, spec.playbackAttempt) }
    val players = remember(playerKeys) {
        visible.map { spec -> createTilePlayer(context, spec) }
    }
    var activeIndex by remember { mutableIntStateOf(0) }
    val rootFocusRequester = remember { FocusRequester() }
    val firstTileFocusRequester = remember { FocusRequester() }
    BackHandler(onBack = onClose)
    DisposableEffect(players) { onDispose { players.forEach(ExoPlayer::release) } }
    LaunchedEffect(visible.map { it.mediaId }) {
        if (visible.isNotEmpty()) {
            withFrameNanos { }
            runCatching { firstTileFocusRequester.requestFocus() }
        } else {
            withFrameNanos { }
            runCatching { rootFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(activeIndex, players) {
        players.forEachIndexed { index, player -> player.volume = if (index == activeIndex) 1f else 0f }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .consumeTvModalEscapingKeys(onBack = onClose)
            .focusRequester(rootFocusRequester)
            .focusable(visible.isEmpty())
            .focusGroup()
            .testTag(PlayerTestTags.MultiViewRoot),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.GridView, null, tint = Color.White)
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text("Multiview", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("Select a tile to hear it", color = Color.White.copy(alpha = .65f), style = MaterialTheme.typography.bodyMedium)
            }
            IconButton(onClick = onClose, modifier = Modifier.televisionActionFocusOutline(colorOverride = Color.White)) {
                Icon(Icons.Rounded.Close, "Close", tint = Color.White)
            }
        }
        Column(Modifier.fillMaxSize().padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            visible.chunked(2).forEachIndexed { rowIndex, rowSpecs ->
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    rowSpecs.forEachIndexed { columnIndex, spec ->
                        val index = rowIndex * 2 + columnIndex
                        MultiViewTile(
                            spec = spec,
                            player = players[index],
                            subtitleSize = subtitleSize,
                            subtitleStyle = subtitleStyle,
                            active = index == activeIndex,
                            onActivate = { activeIndex = index },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .then(if (index == 0) Modifier.focusRequester(firstTileFocusRequester) else Modifier),
                        )
                    }
                    if (rowSpecs.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun MultiViewTile(
    spec: PlaybackSpec,
    player: ExoPlayer,
    subtitleSize: SubtitleSize,
    subtitleStyle: SubtitleStyle,
    active: Boolean,
    onActivate: () -> Unit,
    modifier: Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val borderColor = when {
        focused -> Color.White
        active -> MaterialTheme.colorScheme.primary
        else -> Color.DarkGray
    }
    val borderWidth = when {
        focused -> 4.dp
        active -> 3.dp
        else -> 1.dp
    }
    Box(
        modifier.clip(RoundedCornerShape(12.dp))
            .border(borderWidth, borderColor, RoundedCornerShape(12.dp))
            .background(Color.Black)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                onClickLabel = "Use ${spec.title} audio",
                onClick = onActivate,
            )
            .semantics {
                contentDescription = spec.title
                selected = active
                stateDescription = if (active) "Audio active" else "Audio inactive"
            },
    ) {
        AndroidView(
            factory = { viewContext ->
                PlayerView(viewContext).apply { configurePassivePlaybackSurface(player, subtitleSize, subtitleStyle) }
            },
            update = { it.configurePassivePlaybackSurface(player, subtitleSize, subtitleStyle) },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )
        Surface(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
            color = Color.Black.copy(alpha = .62f),
        ) {
            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (active) Icon(Icons.Rounded.Audiotrack, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Text(spec.title, Modifier.padding(start = if (active) 8.dp else 0.dp), color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

internal fun PlayerView.configurePassivePlaybackSurface(
    attachedPlayer: Player?,
    subtitleSize: SubtitleSize,
    subtitleStyle: SubtitleStyle = SubtitleStyle.CLEAN,
) {
    useController = false
    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
    // AndroidViewHolder and PlayerView's normal parent are FrameLayouts. Both measure their
    // children with margins on older Android/Compose combinations, so a bare ViewGroup.LayoutParams
    // crashes during the first player measure on Fire TV (API 30).
    if (layoutParams !is FrameLayout.LayoutParams) {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
    }
    player = attachedPlayer
    isFocusable = false
    isFocusableInTouchMode = false
    isClickable = false
    isLongClickable = false
    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    subtitleView?.applySubtitleAppearance(subtitleSize, subtitleStyle)
}

internal class SubtitlePlaybackView(context: Context) : FrameLayout(context) {
    val playerView = PlayerView(context)
    internal var thumbnailCapture: dev.mohamed.openiptv.playback.PlaybackThumbnailCapture? = null
    val subtitleOverlay = SubtitleView(context).apply {
        isFocusable = false
        isClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }

    init {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(
            subtitleOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private var appearance: Pair<SubtitleSize, SubtitleStyle>? = null
    private var bottomLiftPx = 0

    /** Raises default-positioned cues to [px] above the bottom (never below their usual place). */
    fun setBottomLift(px: Int) {
        if (bottomLiftPx == px) return
        bottomLiftPx = px
        applyBottomLift()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyBottomLift()
    }

    /** The bottom padding both subtitle views use now, as a share of the view's height. */
    var bottomPaddingFraction = SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION
        private set

    private fun applyBottomLift() {
        val fraction = subtitleBottomPaddingFraction(bottomLiftPx, height)
        bottomPaddingFraction = fraction
        playerView.subtitleView?.setBottomPaddingFraction(fraction)
        subtitleOverlay.setBottomPaddingFraction(fraction)
    }

    private val captioningManager = context.getSystemService(Context.CAPTIONING_SERVICE) as? CaptioningManager
    private val captioningListener = object : CaptioningManager.CaptioningChangeListener() {
        override fun onFontScaleChanged(fontScale: Float) = refreshAppearance()
        override fun onUserStyleChanged(userStyle: CaptioningManager.CaptionStyle) = refreshAppearance()
        override fun onEnabledChanged(enabled: Boolean) = refreshAppearance()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        captioningManager?.addCaptioningChangeListener(captioningListener)
        refreshAppearance()
    }

    override fun onDetachedFromWindow() {
        captioningManager?.removeCaptioningChangeListener(captioningListener)
        super.onDetachedFromWindow()
    }

    private fun refreshAppearance() {
        val (size, style) = appearance ?: return
        playerView.subtitleView?.applySubtitleAppearance(size, style)
        subtitleOverlay.applySubtitleAppearance(size, style)
    }

    fun configure(
        attachedPlayer: Player?,
        subtitleSize: SubtitleSize,
        subtitleStyle: SubtitleStyle = SubtitleStyle.CLEAN,
    ) {
        val requestedAppearance = subtitleSize to subtitleStyle
        if (appearance == requestedAppearance && playerView.player === attachedPlayer) return
        playerView.configurePassivePlaybackSurface(attachedPlayer, subtitleSize, subtitleStyle)
        if (appearance != requestedAppearance) {
            appearance = requestedAppearance
            subtitleOverlay.applySubtitleAppearance(subtitleSize, subtitleStyle)
        }
    }
}

private data class MultiViewPlayerKey(
    val mediaId: String,
    val uri: String,
    val headers: Map<String, String>,
    val playbackAttempt: Long,
)

private fun createTilePlayer(context: Context, spec: PlaybackSpec): ExoPlayer = PlayerFactory.createTile(context, spec)

private fun Player.reprepareCurrentMediaItem(startPositionMs: Long?) {
    // A failed player is already idle; an active stalled load must first be cancelled. Media3
    // stop() retains both the player and its playlist.
    if (playbackState != Player.STATE_IDLE) stop()
    startPositionMs?.let(::seekTo)
    prepare()
    play()
}

private fun validDuration(value: Long): Long = value.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
internal fun Tracks.hasAlternateAudioTracks(): Boolean = supportedTrackCount(C.TRACK_TYPE_AUDIO) > 1
internal fun Tracks.hasSubtitleTracks(): Boolean = supportedTrackCount(C.TRACK_TYPE_TEXT) > 0

private fun Tracks.supportedTrackCount(type: Int): Int =
    groups.sumOf { group ->
        if (group.type != type) {
            0
        } else {
            (0 until group.length).count { trackIndex -> group.isTrackSupported(trackIndex) }
        }
    }

internal data class PlaybackDiagnosticsSnapshot(
    val startupMs: Long? = null,
    val rebufferCount: Int = 0,
    val lastRebufferMs: Long? = null,
    val totalRebufferMs: Long = 0L,
    val bufferingStartedAtMs: Long? = null,
    val sawReady: Boolean = false,
    val renderedFirstFrame: Boolean = false,
) {
    fun activeBufferingMs(nowMs: Long): Long? =
        bufferingStartedAtMs?.let { (nowMs - it).coerceAtLeast(0L) }

    fun isStalledBuffering(nowMs: Long): Boolean =
        activeBufferingMs(nowMs)?.let { it >= STALLED_BUFFERING_THRESHOLD_MS } == true
}

internal fun PlaybackDiagnosticsSnapshot.onPlaybackStateChanged(playbackState: Int, nowMs: Long): PlaybackDiagnosticsSnapshot =
    when (playbackState) {
        Player.STATE_BUFFERING -> {
            if (bufferingStartedAtMs == null) copy(bufferingStartedAtMs = nowMs) else this
        }
        Player.STATE_READY -> {
            val waitMs = activeBufferingMs(nowMs)
            when {
                waitMs == null && !sawReady -> copy(startupMs = 0L, sawReady = true, bufferingStartedAtMs = null)
                waitMs == null -> copy(bufferingStartedAtMs = null)
                !sawReady -> copy(startupMs = waitMs, sawReady = true, bufferingStartedAtMs = null)
                else -> copy(
                    rebufferCount = rebufferCount + 1,
                    lastRebufferMs = waitMs,
                    totalRebufferMs = totalRebufferMs + waitMs,
                    bufferingStartedAtMs = null,
                )
            }
        }
        Player.STATE_IDLE, Player.STATE_ENDED -> copy(bufferingStartedAtMs = null)
        else -> this
    }

private val UNKNOWN_TIMELINE_OBSERVATION = PlaybackTimelineObservation(
    hasTimeline = false,
    isLive = false,
    isDynamic = false,
    isSeekable = false,
    durationMs = null,
)

internal data class PlaybackProgressSnapshot(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

internal data class NextEpisodeCompletion(
    val mediaId: String,
    val progress: PlaybackProgressSnapshot,
)

internal fun nextEpisodeCompletion(
    nextEpisodeStarted: Boolean,
    progressMediaId: String?,
    currentProgress: PlaybackProgressSnapshot,
): NextEpisodeCompletion? {
    val mediaId = progressMediaId?.takeIf(String::isNotBlank) ?: return null
    if (!nextEpisodeStarted) return null
    val durationMs = currentProgress.durationMs.coerceAtLeast(0L)
    return NextEpisodeCompletion(
        mediaId = mediaId,
        progress = PlaybackProgressSnapshot(
            positionMs = durationMs.takeIf { it > 0L } ?: currentProgress.positionMs.coerceAtLeast(0L),
            durationMs = durationMs,
        ),
    )
}

private fun Player.playbackCapabilitiesFor(spec: PlaybackSpec): PlaybackCapabilities {
    return spec.classifyPlaybackCapabilities(observePlaybackTimeline(spec))
}

private fun Player.playbackProgressSnapshot(): PlaybackProgressSnapshot =
    PlaybackProgressSnapshot(
        positionMs = currentPosition.coerceAtLeast(0L),
        durationMs = validDuration(duration),
    )

internal fun PlaybackCapabilities.preferKnown(fallback: PlaybackCapabilities): PlaybackCapabilities =
    if (timelineKind == PlaybackTimelineKind.UNKNOWN) fallback else this

internal fun PlaybackProgressSnapshot.preferUsable(
    fallback: PlaybackProgressSnapshot,
): PlaybackProgressSnapshot = when {
    durationMs <= 0L -> fallback
    positionMs <= 0L && fallback.positionMs > 0L && fallback.durationMs > 0L -> fallback
    else -> this
}

internal fun PlaybackProgressSnapshot.withPendingSeekTarget(
    pendingTargetMs: Long?,
    observedDurationMs: Long,
): PlaybackProgressSnapshot = pendingTargetMs?.let { targetMs ->
    val effectiveDurationMs = observedDurationMs.takeIf { it > 0L } ?: durationMs
    copy(
        positionMs = clampSeekTargetMs(targetMs, effectiveDurationMs),
        durationMs = effectiveDurationMs,
    )
} ?: this

internal fun PlaybackProgressSnapshot.retryStartPositionMs(capabilities: PlaybackCapabilities): Long? =
    positionMs
        .takeIf { capabilities.supportsDurableProgress && durationMs > 0L && it > 0L }
        ?.coerceAtMost((durationMs - 1L).coerceAtLeast(0L))
        ?.minus(PLAYBACK_RETRY_LOOKBACK_MS)
        ?.coerceAtLeast(0L)

private fun PlaybackCapabilities.resumeUpperBoundMs(durationMs: Long): Long =
    if (supportsDurableProgress) (validDuration(durationMs) - 1L).coerceAtLeast(0L) else Long.MAX_VALUE

internal fun PlaybackSpec.progressMediaId(capabilities: PlaybackCapabilities): String? =
    mediaId.takeIf { durableProgressAllowed && capabilities.supportsDurableProgress }

internal fun playbackModeLabel(
    catalogSaysLive: Boolean,
    capabilities: PlaybackCapabilities,
    /** A programme from a channel's archive, whatever its stream's timeline looks like. */
    catchup: Boolean = false,
): String? = when {
    catchup -> CATCHUP_MODE_LABEL
    capabilities.timelineKind == PlaybackTimelineKind.LIVE && capabilities.canSeekWithinSession -> "LIVE · DVR"
    capabilities.timelineKind == PlaybackTimelineKind.LIVE -> "LIVE"
    capabilities.correctedLiveCatalogHint -> "ON DEMAND"
    catalogSaysLive -> "LIVE"
    else -> null
}

internal fun liveHistoryAttemptToRecord(spec: PlaybackSpec, recordedAttempt: Long?, currentlyPlaying: Boolean): Long? =
    spec.playbackAttempt.takeIf {
        spec.isLive && !spec.isOneOff && currentlyPlaying && recordedAttempt != spec.playbackAttempt
    }

internal fun shouldPersistDisposeProgress(progressMediaId: String?, completedProgressMediaId: String?): Boolean =
    progressMediaId != null && progressMediaId != completedProgressMediaId

internal fun shouldPersistFinalProgress(
    progressMediaId: String?,
    completedProgressMediaId: String?,
    snapshot: PlaybackProgressSnapshot,
): Boolean =
    shouldPersistDisposeProgress(progressMediaId, completedProgressMediaId) &&
        snapshot.positionMs > 0L &&
        snapshot.durationMs > 0L

internal fun shouldPersistPeriodicProgress(
    progressMediaId: String?,
    completedProgressMediaId: String?,
    playbackState: Int,
    positionMs: Long,
): Boolean =
    progressMediaId != null &&
        progressMediaId != completedProgressMediaId &&
        playbackState != Player.STATE_IDLE &&
        playbackState != Player.STATE_ENDED &&
        positionMs > 0L

internal const val PLAYBACK_PROGRESS_SAVE_INTERVAL_MS = 10_000L
private const val SUBTITLE_DEMAND_TICK_MS = 5_000L
private const val DEFAULT_PLAYER_SEEK_INCREMENT_MS = 10_000L

private fun formatPlayerTime(milliseconds: Long): String {
    val total = milliseconds.coerceAtLeast(0L) / 1_000L
    val hours = total / 3_600L
    val minutes = total % 3_600L / 60L
    val seconds = total % 60L
    return if (hours > 0) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    else String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

private fun formatDiagnosticDuration(milliseconds: Long): String {
    val safeMs = milliseconds.coerceAtLeast(0L)
    return if (safeMs < 1_000L) "${safeMs} ms" else String.format(Locale.US, "%.1f s", safeMs / 1_000.0)
}

private data class PlayerSubtitleTrackCandidate(
    val group: Tracks.Group,
    val trackIndex: Int,
    val descriptor: SubtitleTrackDescriptor,
)

/** A player quick choice and what applies it: the stream's own track first, else a found file. */
private data class QuickSubtitleChoice(
    val option: QuickSubtitleOption,
    val embedded: PlayerSubtitleTrackCandidate? = null,
    val online: dev.mohamed.openiptv.subtitle.SubtitleSearchResult? = null,
)

private fun quickSubtitleChoices(
    player: Player,
    online: OnlineSubtitleUiState?,
    languages: List<SubtitleLanguage>,
): List<QuickSubtitleChoice> {
    if (languages.isEmpty()) return emptyList()
    val candidates = player.currentTracks.subtitleTrackCandidates()
    val descriptors = candidates.map(PlayerSubtitleTrackCandidate::descriptor)
    val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
    val selectedEmbedded = if (textDisabled) null else player.currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_TEXT }
        .firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it).toSubtitleTrackDescriptor() }
        }
    val onlineActive = online?.active == true
    val activeOnlineLanguage = online?.activeArtifact?.language?.takeIf { onlineActive }
    val choices = languages.mapNotNull { language ->
        val embedded = preferredSubtitleTrackIndex(language.apiCode, descriptors)?.let(candidates::getOrNull)
        val found = online?.quickCandidates?.get(language)
        if (embedded == null && found == null && online?.quickSearching != true) return@mapNotNull null
        val selected = when {
            activeOnlineLanguage != null ->
                primarySubtitleLanguage(activeOnlineLanguage) == primarySubtitleLanguage(language.apiCode)
            selectedEmbedded != null -> preferredSubtitleTrackIndex(language.apiCode, listOf(selectedEmbedded)) != null
            else -> false
        }
        val status = when {
            embedded != null -> QuickSubtitleStatus.Ready
            found == null -> QuickSubtitleStatus.Searching
            online?.loading == true && online.pendingResultId == found.id -> QuickSubtitleStatus.Loading
            else -> QuickSubtitleStatus.Ready
        }
        QuickSubtitleChoice(QuickSubtitleOption(language.name, language.label, selected, status), embedded, found)
    }
    if (choices.isEmpty()) return emptyList()
    val off = QuickSubtitleOption(QUICK_SUBTITLE_OFF, "Off", selected = !onlineActive && selectedEmbedded == null)
    return listOf(QuickSubtitleChoice(off)) + choices
}

private fun Tracks.subtitleTrackCandidates(): List<PlayerSubtitleTrackCandidate> = groups
    .asSequence()
    .filter { it.type == C.TRACK_TYPE_TEXT }
    .flatMap { group ->
        (0 until group.length)
            .asSequence()
            .filter(group::isTrackSupported)
            .map { trackIndex ->
                PlayerSubtitleTrackCandidate(
                    group = group,
                    trackIndex = trackIndex,
                    descriptor = group.getTrackFormat(trackIndex).toSubtitleTrackDescriptor(),
                )
            }
    }
    .toList()

private data class PlayerAudioTrackCandidate(
    val group: Tracks.Group,
    val trackIndex: Int,
    val preference: AudioTrackPreference,
)

private fun Tracks.audioTrackCandidates(): List<PlayerAudioTrackCandidate> {
    var ordinal = 0
    return buildList {
        groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { group ->
            (0 until group.length).forEach { trackIndex ->
                val preference = group.getTrackFormat(trackIndex).toAudioTrackPreference(ordinal++)
                if (group.isTrackSupported(trackIndex)) {
                    add(PlayerAudioTrackCandidate(group, trackIndex, preference))
                }
            }
        }
    }
}

private fun Player.applyAudioTrackPreference(preference: AudioTrackPreference?): Boolean {
    val saved = preference?.normalized()
    val languages = listOf(saved?.language.orEmpty(), DEFAULT_AUDIO_LANGUAGE)
        .filter(String::isNotBlank)
        .distinct()
    val candidates = currentTracks.audioTrackCandidates()
    val selected = saved
        ?.let { wanted -> bestAudioTrackIndex(wanted, candidates.map(PlayerAudioTrackCandidate::preference)) }
        ?.let(candidates::getOrNull)
    val builder = trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        .setPreferredAudioLanguages(*languages.toTypedArray())
        .setPreferredAudioLabels(*listOf(saved?.label.orEmpty()).filter(String::isNotBlank).toTypedArray())
        .setPreferredAudioRoleFlags(saved?.roleFlags ?: 0)
    selected?.let { candidate ->
        builder.setOverrideForType(
            TrackSelectionOverride(candidate.group.mediaTrackGroup, listOf(candidate.trackIndex)),
        )
    }
    val updatedParameters = builder.build()
    if (updatedParameters != trackSelectionParameters) trackSelectionParameters = updatedParameters
    return saved == null || selected != null
}

internal fun Format.toAudioTrackPreference(ordinal: Int = -1): AudioTrackPreference =
    AudioTrackPreference(
        trackId = id.orEmpty(),
        language = language.orEmpty(),
        label = label.orEmpty(),
        mimeType = sampleMimeType.orEmpty(),
        roleFlags = roleFlags,
        channelCount = channelCount,
        ordinal = ordinal,
    ).normalized()

/** The audio and subtitle tracks the stream lists, for the catalog's measured track lists. */
private fun Tracks.measuredTrackLists(): MeasuredTracks = groups
    .flatMap { group -> (0 until group.length).map { group.getTrackFormat(it).containerTrack(group.type) } }
    .measuredTracks()

internal fun Format.toSubtitleTrackDescriptor(): SubtitleTrackDescriptor = SubtitleTrackDescriptor(
    trackId = id.orEmpty(),
    language = language.orEmpty(),
    label = label.orEmpty(),
    mimeType = sampleMimeType.orEmpty(),
    roleFlags = roleFlags,
    selectionFlags = selectionFlags,
    accessibilityChannel = accessibilityChannel,
)

/**
 * What the track dialogs call each of a type's tracks, in list order: the language (or the stream's
 * own name for the track), its role and channel layout, the codec only where two tracks would
 * otherwise read the same, and "Audio 2" / "Subtitles 3" by list position when nothing else tells
 * them apart.
 */
internal fun trackPickerLabels(type: Int, formats: List<Format>): List<String> {
    val fallback = if (type == C.TRACK_TYPE_TEXT) "Subtitles" else "Audio"
    val described = formats.mapIndexed { index, format ->
        val name = format.trackName() ?: "$fallback ${index + 1}"
        (listOf(name) + format.trackDetails(type).filterNot { name.contains(it, ignoreCase = true) })
            .joinToString(" · ")
    }
    val codecs = formats.map { it.trackCodecName() }
    val withCodecs = described.mapIndexed { index, label ->
        val twins = described.indices.filter { described[it] == label }
        val codec = codecs[index]
        if (codec != null && twins.any { codecs[it] != codec }) "$label · $codec" else label
    }
    return withCodecs.mapIndexed { index, label ->
        if (withCodecs.count { it == label } > 1) "$label · $fallback ${index + 1}" else label
    }
}

/** The track's language, with the stream's own name for it when that says more ("English (SDH)"). */
private fun Format.trackName(): String? {
    val languageName = trackMenuLanguage(language)
    // A stream that names a track "ENG" or "eng" only repeats its language code.
    val codes = setOfNotNull(language, language?.let { runCatching { Locale.forLanguageTag(it).getISO3Language() }.getOrNull() })
    val ownName = label?.trim()?.takeIf { name ->
        name.isNotEmpty() &&
            codes.none { name.equals(it, ignoreCase = true) } &&
            name.lowercase(Locale.ROOT) !in setOf("und", "unknown") &&
            // Container handler names ("SoundHandler") are not names for people.
            !name.endsWith("handler", ignoreCase = true)
    }
    return when {
        languageName == null -> ownName
        ownName == null || ownName.contains(languageName, ignoreCase = true) -> ownName ?: languageName
        else -> "$languageName · $ownName"
    }
}

private fun Format.trackDetails(type: Int): List<String> = buildList {
    if ((roleFlags and C.ROLE_FLAG_COMMENTARY) != 0) add("Commentary")
    if (type == C.TRACK_TYPE_AUDIO && (roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) add("Audio description")
    if (type == C.TRACK_TYPE_TEXT && (roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0) add("SDH")
    if (type == C.TRACK_TYPE_TEXT && (selectionFlags and C.SELECTION_FLAG_FORCED) != 0) add("Forced")
    if (type == C.TRACK_TYPE_AUDIO) audioChannelLabel(channelCount)?.let { add(it) }
}

/** "Mono", "Stereo", "5.1", "7.1"; null when the stream does not say. */
internal fun audioChannelLabel(channelCount: Int): String? = when {
    channelCount == 1 -> "Mono"
    channelCount == 2 -> "Stereo"
    channelCount == 6 -> "5.1"
    channelCount == 8 -> "7.1"
    channelCount > 2 -> "$channelCount channels"
    else -> null
}

/** The codec's everyday name; null for one without a name people would know. */
private fun Format.trackCodecName(): String? {
    // Subtitles parsed while extracting keep their original format in codecs.
    val mime = (if (sampleMimeType == MEDIA3_CUES_MIME_TYPE) codecs else sampleMimeType)
        ?.lowercase(Locale.ROOT) ?: return null
    return when {
        mime == "audio/mp4a-latm" || mime == "audio/aac" -> "AAC"
        mime == "audio/ac3" -> "Dolby Digital"
        mime == "audio/eac3" -> "Dolby Digital Plus"
        mime == "audio/eac3-joc" -> "Dolby Atmos"
        mime == "audio/true-hd" -> "Dolby TrueHD"
        mime == "audio/vnd.dts" -> "DTS"
        mime.startsWith("audio/vnd.dts") -> "DTS-HD"
        mime == "audio/opus" -> "Opus"
        mime == "audio/mpeg" -> "MP3"
        mime == "audio/mpeg-l2" -> "MP2"
        mime == "audio/flac" -> "FLAC"
        mime == "audio/vorbis" -> "Vorbis"
        mime == "application/x-subrip" -> "SRT"
        mime == "text/vtt" -> "WebVTT"
        mime == "text/x-ssa" -> "SSA"
        mime == "application/pgs" -> "PGS"
        mime == "application/dvbsubs" -> "DVB"
        mime == "application/vobsub" -> "VobSub"
        mime == "application/ttml+xml" -> "TTML"
        mime == "application/cea-608" || mime == "application/cea-708" -> "Closed captions"
        else -> null
    }
}

private const val MEDIA3_CUES_MIME_TYPE = "application/x-media3-cues"

private fun Int.stateName(): String = when (this) {
    Player.STATE_IDLE -> "idle"
    Player.STATE_BUFFERING -> "buffering"
    Player.STATE_READY -> "ready"
    Player.STATE_ENDED -> "ended"
    else -> toString()
}

/** Options' rating row: the player's rating state for the playing title, or its series. */
internal class PlayerOptionsRating(
    val title: String,
    val rating: ContentRating?,
    val saving: Boolean,
    val failed: Boolean,
    val enabled: Boolean,
    val onRating: (ContentRating?) -> Unit,
)
